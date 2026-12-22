package com.shilapi.xcertplay.media

import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.MicrophoneCounters
import com.shilapi.xcertplay.airplay.MicrophonePacketizer
import com.shilapi.xcertplay.airplay.toHexString
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures one PCM microphone stream and sends it back to the phone as sealed CarPlay RTP.
 *
 * The recorder runs only while the matching audio stream is active, so callers start this after
 * the first downlink audio packet and close it on stream teardown.
 */
internal class MicrophoneUplink(
    private val config: MicrophoneConfig,
    private val enabled: Boolean = false,
    private val echoCanceler: Boolean = true,
    private val noiseSuppressor: Boolean = true,
) : Closeable {
    private val running = AtomicBoolean(false)
    private val firstPacketLogged = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var opusEncoder: OpusEncoder? = null
    private var thread: Thread? = null
    private var framesLogged = 0
    private val effects = ArrayList<AudioEffect>()
    private var sendFailingSinceNs = 0L

    fun start(): Boolean {
        if (!enabled) {
            // Qonecta Unit safety invariant (Leapmotor C10):
            // Keep AudioRecord uplink OFF unless explicitly opted in via lab setting + permission.
            Log.i(TAG, "microphone uplink disabled (using phone/BT mic)")
            return false
        }
        return startWithVoiceCommunication()
    }

    private fun startWithVoiceCommunication(): Boolean {
        if (!running.compareAndSet(false, true)) return true

        val channelMask = if (config.channels >= 2) {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        } else {
            AndroidAudioFormat.CHANNEL_IN_MONO
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            config.sampleRate,
            channelMask,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            Log.w(TAG, "microphone unavailable rate=${config.sampleRate} channels=${config.channels}")
            running.set(false)
            return false
        }

        // Qualcomm msmnile / Leapmotor C10 override (CPC200-CCPA): use VOICE_COMMUNICATION (7)
        // for CarPlay mic capture so Qualcomm HAL routes the cabin mic cleanly.
        val source = MediaRecorder.AudioSource.VOICE_COMMUNICATION
        val nextEncoder = if (config.codec == AudioCodecKind.OPUS) {
            OpusEncoder(config.bitrate ?: 48_000).takeIf { it.available }
        } else {
            null
        }
        if (config.codec == AudioCodecKind.OPUS && nextEncoder == null) {
            Log.w(TAG, "microphone Opus encoder is unavailable")
            running.set(false)
            return false
        }
        val bufferSize = maxOf(minBuffer * 2, config.frameBytes * 4)
        val nextRecorder = try {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AndroidAudioFormat.Builder()
                        .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(config.sampleRate)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
        } catch (error: Exception) {
            Log.e(TAG, "microphone recorder creation failed", error)
            nextEncoder?.close()
            running.set(false)
            return false
        }
        if (nextRecorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "microphone recorder failed to initialize")
            nextRecorder.release()
            nextEncoder?.close()
            running.set(false)
            return false
        }

        val nextSocket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            }
        } catch (error: Exception) {
            Log.e(TAG, "microphone socket creation failed", error)
            nextRecorder.release()
            nextEncoder?.close()
            running.set(false)
            return false
        }

        // Same voice priority as the receive side, so a busy car network does not queue speech behind video.
        runCatching { nextSocket.trafficClass = DSCP_EF_AUDIO }
        attachEffects(nextRecorder.audioSessionId)
        recorder = nextRecorder
        socket = nextSocket
        opusEncoder = nextEncoder
        return try {
            nextRecorder.startRecording()
            thread = Thread({ capture(nextRecorder, nextSocket) }, "carplay-mic").apply {
                isDaemon = true
                start()
            }
            Log.i(
                TAG,
                "microphone uplink started type=${config.audioType} " +
                    "rate=${config.sampleRate} channels=${config.channels} " +
                    "frameMs=${config.frameMillis} port=${config.port}",
            )
            true
        } catch (error: Exception) {
            Log.e(TAG, "microphone recording failed", error)
            release()
            false
        }
    }

    /** Android Auto's car microphone already did this; CarPlay calls sent the speakers' sound back as echo. */
    private fun attachEffects(sessionId: Int) {
        if (echoCanceler) runCatching {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId)?.let { effects.add(it) }
        }
        if (noiseSuppressor) runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId)?.let { effects.add(it) }
        }
        effects.forEach { runCatching { it.enabled = true } }
        Log.i(TAG, "microphone effects attached=${effects.size}")
    }

    private fun capture(recorder: AudioRecord, socket: DatagramSocket) {
        val frame = ByteArray(config.frameBytes)
        // One frame per read. The old 2,048-byte read held speech for 64 ms at 16 kHz and sent it in lumps.
        val readBuffer = ByteArray(frame.size)
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        }
        val counters = MicrophoneCounters()
        var filled = 0
        var restarts = 0
        var lastAudioNs = System.nanoTime()
        try {
            while (running.get()) {
                val count = recorder.read(readBuffer, 0, readBuffer.size, AudioRecord.READ_BLOCKING)
                if (count <= 0) {
                    if (!running.get()) return
                    // One bad read as the car enters call mode used to end the microphone for the whole call, and
                    // empty reads (seen on a Leapmotor T03) spun this thread forever without sending anything.
                    val now = System.nanoTime()
                    if (count < 0 || now - lastAudioNs > MIC_SILENCE_NS) {
                        if (count == AudioRecord.ERROR_DEAD_OBJECT || restarts >= MAX_MIC_RESTARTS) {
                            Log.e(TAG, "microphone read failed code=$count restarts=$restarts")
                            return
                        }
                        restarts++
                        lastAudioNs = now
                        Log.w(TAG, "microphone read code=$count; restarting capture ($restarts)")
                        runCatching { recorder.stop() }
                        Thread.sleep(MIC_RETRY_MS * restarts)
                        if (!running.get()) return
                        runCatching { recorder.startRecording() }
                    } else Thread.sleep(MIC_EMPTY_READ_MS)
                    continue
                }
                lastAudioNs = System.nanoTime()
                var offset = 0
                while (offset < count && running.get()) {
                    val copied = minOf(frame.size - filled, count - offset)
                    readBuffer.copyInto(frame, filled, offset, offset + copied)
                    filled += copied
                    offset += copied
                    if (filled == frame.size) {
                        if (framesLogged < 3) {
                            framesLogged++
                            val (peak, rms) = com.andrerinas.openheadunit.decoder.MicRecorder.measurePcm16(frame, frame.size)
                            Log.i(TAG, "microphone frame#$framesLogged bytes=${frame.size} peak=$peak rms=$rms")
                        }
                        sendFrame(socket, counters, frame)
                        filled = 0
                    }
                }
            }
        } catch (error: Exception) {
            if (running.get()) Log.e(TAG, "microphone capture failed", error)
        } finally {
            running.set(false)
            release()
        }
    }

    private fun sendFrame(socket: DatagramSocket, counters: MicrophoneCounters, frame: ByteArray) {
        val bodies = if (config.codec == AudioCodecKind.OPUS) {
            opusEncoder?.encode(frame).orEmpty()
        } else {
            listOf(MicrophonePacketizer.toWirePcm(frame))
        }
        bodies.forEach { body ->
            sendPacket(
                socket = socket,
                counters = counters,
                body = body,
                samples = config.rtpSamplesPerPacket,
            )
        }
    }

    private fun sendPacket(
        socket: DatagramSocket,
        counters: MicrophoneCounters,
        body: ByteArray,
        samples: Int,
    ) {
        val packet = MicrophonePacketizer.sealPacket(
            key = config.key,
            payloadType = config.payloadType,
            counters = counters,
            body = body,
            samples = samples,
        )
        try {
            socket.send(DatagramPacket(packet, packet.size, config.host, config.port))
            sendFailingSinceNs = 0L
            if (firstPacketLogged.compareAndSet(false, true)) {
                Log.i(
                    TAG,
                    "microphone first packet bytes=${packet.size} body=${body.size} " +
                        "head=${packet.copyOf(minOf(packet.size, 16)).toHexString()} " +
                        "port=${config.port}",
                )
            }
        } catch (error: Exception) {
            if (!running.get()) return
            // A Wi-Fi hiccup fails one send (network unreachable). It must cost one frame, not the whole call.
            val now = System.nanoTime()
            if (sendFailingSinceNs == 0L) {
                sendFailingSinceNs = now
                Log.w(TAG, "microphone send failed; keeping the call microphone open", error)
            }
            if (now - sendFailingSinceNs > SEND_GIVE_UP_NS) throw error
            return
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            release()
            return
        }
        try {
            recorder?.stop()
        } catch (_: Exception) {
            // Best effort; release below is authoritative.
        }
        try {
            socket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        thread?.let { worker ->
            try {
                worker.join(CLOSE_JOIN_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (worker.isAlive) worker.interrupt()
        }
        release()
    }

    @Synchronized
    private fun release() {
        running.set(false)
        effects.forEach { runCatching { it.release() } }
        effects.clear()
        val currentRecorder = recorder
        recorder = null
        try {
            currentRecorder?.release()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentSocket = socket
        socket = null
        try {
            currentSocket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentEncoder = opusEncoder
        opusEncoder = null
        currentEncoder?.close()
    }

    private companion object {
        const val MAX_MIC_RESTARTS = 5
        const val MIC_SILENCE_NS = 1_000_000_000L
        const val MIC_RETRY_MS = 60L
        const val MIC_EMPTY_READ_MS = 10L
        const val TAG = "xcertplay-usb"
        const val DSCP_EF_AUDIO = 0xB8
        const val SEND_GIVE_UP_NS = 15_000_000_000L
        const val CLOSE_JOIN_MILLIS = 500L
    }
}

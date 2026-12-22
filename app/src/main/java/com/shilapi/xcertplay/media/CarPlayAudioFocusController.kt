package com.shilapi.xcertplay.media

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Unified single-request Android AudioFocus coordinator for Apple CarPlay.
 *
 * Guarantees at most ONE live [AudioFocusRequest] (never steals focus from itself across
 * simultaneous media + navigation/alert CarPlay audio streams) and cleanly pauses/ducks
 * the head unit's FM/DAB radio when CarPlay plays, then releases focus when all streams stop.
 */
internal class CarPlayAudioFocusController(
    private val audioManager: AudioManager?,
    private val onExternalFocusLoss: () -> Unit = {},
    /** False while taking focus would make the car's Bluetooth player pause the very iPhone we play. */
    private val focusAllowed: () -> Boolean = { true },
) {
    private val lock = Any()
    private val activeChannels = mutableMapOf<Int, AudioChannel>()
    private var currentRequest: AudioFocusRequest? = null
    private var currentFocusGain: Int = AudioManager.AUDIOFOCUS_NONE
    private var requestGeneration: Long = 0L
    private var lostToOtherApp = false
    private var transientlyLost = false
    private val lastActivityMs = mutableMapOf<Int, Long>()
    private var nextRetryMs = 0L

    private fun priorityOf(gain: Int): Int = when (gain) {
        AudioManager.AUDIOFOCUS_GAIN -> 3
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT -> 2
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK -> 1
        else -> 0
    }

    internal fun desiredFocusGainFor(channels: Collection<AudioChannel>): Int {
        if (channels.isEmpty()) return AudioManager.AUDIOFOCUS_NONE
        return if (AudioChannel.MEDIA in channels || AudioChannel.PHONE in channels) {
            // GAIN_TRANSIENT pauses the C10's FM/DAB radio while CarPlay music or phone calls play
            // and allows the radio to resume automatically once CarPlay stops.
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        } else {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        }
    }

    fun onStreamStarted(streamType: Int, channel: AudioChannel) {
        val manager = audioManager ?: return
        val desiredGain: Int
        val oldRequest: AudioFocusRequest?
        val generation: Long
        val hasPhone = synchronized(lock) {
            activeChannels[streamType] = channel
            lostToOtherApp = false
            desiredGain = desiredFocusGainFor(activeChannels.values)
            if (desiredGain == AudioManager.AUDIOFOCUS_NONE ||
                priorityOf(currentFocusGain) >= priorityOf(desiredGain)
            ) {
                return
            }
            oldRequest = currentRequest
            currentRequest = null
            transientlyLost = false
            requestGeneration += 1
            generation = requestGeneration
            currentFocusGain = desiredGain
            AudioChannel.PHONE in activeChannels.values && AudioChannel.MEDIA !in activeChannels.values
        }
        abandonQuietly(manager, oldRequest)
        requestFocus(manager, desiredGain, generation, isPhone = hasPhone)
    }

    fun onStreamStopped(streamType: Int) {
        val manager = audioManager ?: return
        val desiredGain: Int
        val oldRequest: AudioFocusRequest?
        val generation: Long
        val hasPhone = synchronized(lock) {
            activeChannels.remove(streamType)
            lastActivityMs.remove(streamType)
            if (activeChannels.isEmpty()) {
                lostToOtherApp = false
                transientlyLost = false
            }
            desiredGain = desiredFocusGainFor(activeChannels.values)
            if (desiredGain == currentFocusGain) return
            oldRequest = currentRequest
            currentRequest = null
            requestGeneration += 1
            generation = requestGeneration
            currentFocusGain = desiredGain
            AudioChannel.PHONE in activeChannels.values && AudioChannel.MEDIA !in activeChannels.values
        }
        abandonQuietly(manager, oldRequest)
        if (desiredGain != AudioManager.AUDIOFOCUS_NONE) {
            requestFocus(manager, desiredGain, generation, isPhone = hasPhone)
        }
    }

    /**
     * Sound arrived on an open stream. The iPhone can keep one stream open across pauses, so a stream start alone
     * is not enough to win focus back after the radio took it, or after a request the car refused.
     * After a loss we asked the phone to pause: only sound that resumes after a silence is the driver's choice.
     */
    fun onAudioActivity(nowMs: Long, streamType: Int) {
        val manager = audioManager ?: return
        val gain: Int
        val generation: Long
        val isPhone: Boolean
        synchronized(lock) {
            val previous = lastActivityMs.put(streamType, nowMs)
            if (streamType !in activeChannels || currentFocusGain != AudioManager.AUDIOFOCUS_NONE) return
            if (lostToOtherApp) {
                if (previous == null || nowMs - previous < RESUME_SILENCE_MS) return
                lostToOtherApp = false
            } else if (nowMs < nextRetryMs) return
            gain = desiredFocusGainFor(activeChannels.values)
            if (gain == AudioManager.AUDIOFOCUS_NONE) return
            nextRetryMs = nowMs + RETRY_MS
            requestGeneration += 1
            generation = requestGeneration
            currentFocusGain = gain
            isPhone = AudioChannel.PHONE in activeChannels.values && AudioChannel.MEDIA !in activeChannels.values
        }
        requestFocus(manager, gain, generation, isPhone)
    }

    /** The car stopped taking our sound although we believe we hold focus: ask again with the new track. */
    fun onOutputLost() {
        val manager = audioManager ?: return
        val old: AudioFocusRequest?
        synchronized(lock) {
            // Another app owns the speakers: that is not a fault, and must not turn into a fight over them.
            if (lostToOtherApp || transientlyLost) return
            old = currentRequest
            currentRequest = null
            currentFocusGain = AudioManager.AUDIOFOCUS_NONE
            requestGeneration += 1
            nextRetryMs = 0L
        }
        abandonQuietly(manager, old)
    }

    fun releaseAll() {
        val manager = audioManager ?: return
        val oldRequest: AudioFocusRequest?
        synchronized(lock) {
            activeChannels.clear()
            lastActivityMs.clear()
            lostToOtherApp = false
            transientlyLost = false
            oldRequest = currentRequest
            currentRequest = null
            currentFocusGain = AudioManager.AUDIOFOCUS_NONE
            requestGeneration += 1
        }
        abandonQuietly(manager, oldRequest)
    }

    private fun requestFocus(manager: AudioManager, focusGain: Int, generation: Long, isPhone: Boolean = false) {
        if (!runCatching(focusAllowed).getOrDefault(true)) {
            synchronized(lock) {
                if (generation == requestGeneration) currentFocusGain = AudioManager.AUDIOFOCUS_NONE
            }
            return
        }
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            handleFocusChange(change, generation)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(
                    if (focusGain == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK) {
                        AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                    } else {
                        AudioAttributes.USAGE_MEDIA
                    },
                )
                .setContentType(
                    if (focusGain == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK || isPhone) {
                        AudioAttributes.CONTENT_TYPE_SPEECH
                    } else {
                        AudioAttributes.CONTENT_TYPE_MUSIC
                    },
                )
                .build()
            val req = AudioFocusRequest.Builder(focusGain)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(listener)
                .build()
            val result = runCatching { manager.requestAudioFocus(req) }
                .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            val channelsSnapshot = synchronized(lock) { activeChannels.values.toSet() }
            val focusMsg = "CarPlay audio focus request gain=$focusGain result=$result channels=$channelsSnapshot"
            Log.i(TAG, focusMsg)
            runCatching { AppLog.i("[CarPlayAudioFocus] $focusMsg") }
            synchronized(lock) {
                if (generation == requestGeneration && result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    currentRequest = req
                } else if (generation == requestGeneration) {
                    currentFocusGain = AudioManager.AUDIOFOCUS_NONE
                } else {
                    abandonQuietly(manager, req)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val result = runCatching {
                manager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, focusGain)
            }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            val legacyMsg = "CarPlay audio focus request (legacy) gain=$focusGain result=$result"
            Log.i(TAG, legacyMsg)
            runCatching { AppLog.i("[CarPlayAudioFocus] $legacyMsg") }
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                synchronized(lock) {
                    if (generation == requestGeneration) currentFocusGain = AudioManager.AUDIOFOCUS_NONE
                }
            }
        }
    }

    internal fun handleFocusChange(change: Int, generation: Long) {
        val shouldYield: Boolean
        val oldRequest: AudioFocusRequest?
        synchronized(lock) {
            // Ignore callbacks from superseded internal focus transitions.
            if (generation != requestGeneration) return
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    // Keep the request: abandoning it here meant AUDIOFOCUS_GAIN could never come back.
                    shouldYield = !transientlyLost
                    transientlyLost = true
                    oldRequest = null
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    shouldYield = false
                    transientlyLost = false
                    oldRequest = null
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    shouldYield = true
                    transientlyLost = false
                    lostToOtherApp = true
                    oldRequest = currentRequest
                    currentRequest = null
                    currentFocusGain = AudioManager.AUDIOFOCUS_NONE
                    requestGeneration += 1
                }
                else -> {
                    shouldYield = false
                    oldRequest = null
                }
            }
        }
        if (shouldYield) {
            val yieldMsg = "CarPlay yielding audio focus to external car audio ($change)"
            Log.i(TAG, yieldMsg)
            runCatching { AppLog.w("[CarPlayAudioFocus] $yieldMsg") }
            audioManager?.let { abandonQuietly(it, oldRequest) }
            runCatching { onExternalFocusLoss() }
        }
    }

    private fun abandonQuietly(manager: AudioManager, request: AudioFocusRequest?) {
        if (request == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { manager.abandonAudioFocusRequest(request) }
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val RESUME_SILENCE_MS = 800L
        const val RETRY_MS = 2_000L
    }
}

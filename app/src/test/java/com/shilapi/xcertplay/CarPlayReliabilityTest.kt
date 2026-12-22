package com.shilapi.xcertplay

import android.net.wifi.p2p.WifiP2pManager
import com.shilapi.xcertplay.airplay.AudioReorderBuffer
import com.shilapi.xcertplay.media.AudioOutputWatchdog
import com.shilapi.xcertplay.media.CallLatencyGuard
import com.shilapi.xcertplay.network.P2pCreateRejected
import com.shilapi.xcertplay.network.P2pCreationMode
import com.shilapi.xcertplay.network.P2pCreationRequest
import com.shilapi.xcertplay.network.P2pStartupRecovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayReliabilityTest {
    private val second = 1_000_000_000L

    @Test
    fun watchdogReportsATrackThatPlaysButTakesNothing() {
        val dog = AudioOutputWatchdog()
        for (i in 0..5) dog.refused(i * second / 2, i * second / 2 + 1, head = 0)
        assertNull(dog.pendingReason())
        dog.refused(3 * second, 3 * second + 1, head = 0)
        assertEquals(AudioOutputWatchdog.Reason.NOT_CONSUMING, dog.takeDue(3 * second))
    }

    @Test
    fun watchdogUnblocksOnlyAWriteThatIsStillStuck() {
        val dog = AudioOutputWatchdog()
        var unblocked = 0
        for (i in 0..200) dog.packetArrived(i * 21_000_000L) { unblocked++ }
        assertEquals(0, unblocked)
        dog.writeStarted()
        for (i in 201..400) dog.packetArrived(i * 21_000_000L) { unblocked++ }
        assertEquals(1, unblocked)
    }

    @Test
    fun watchdogBacksOffAndResetsAfterRealPlayback() {
        val dog = AudioOutputWatchdog()
        val r = AudioOutputWatchdog.Reason.WRITE_ERROR
        dog.request(r); assertNotNull(dog.takeDue(second))
        dog.request(r); assertNull(dog.takeDue(second + 1))
        assertNotNull(dog.takeDue(2 * second))
        dog.progressed(playedFrames = 44_100L * 6, sampleRate = 44_100)
        dog.request(r); assertNotNull(dog.takeDue(2 * second + 1))
    }

    @Test
    fun lostPacketExpiresWhileMusicKeepsArriving() {
        val buffer = AudioReorderBuffer<Int>()
        buffer.insert(0, 0, 1_000L)
        val releasedAt = (2..40).first { buffer.insert(it, it, 1_000L + it * 21L).ready.isNotEmpty() }
        assertTrue((releasedAt - 2) * 21 in 180..205)
    }

    @Test
    fun wifiDirectLeavesABusyBandAndDoesNotStickTo24Ghz() {
        val used = P2pStartupRecovery.create(null, {}) {
            if ((it.frequencyMHz ?: 0) > 5_000) throw P2pCreateRejected(WifiP2pManager.BUSY, "busy")
        }
        assertEquals(2437, used.frequencyMHz)
        val next = P2pStartupRecovery.plan(null, P2pCreationRequest(P2pCreationMode.FIXED_2_GHZ, 2437))
        assertEquals(5180, next.first().frequencyMHz)
    }

    @Test
    fun callDelayIsWorkedOffButAHealthyCallIsLeftAlone() {
        val healthy = CallLatencyGuard()
        assertTrue((0..500).none { healthy.shouldDrop(it * 20L, 120 + it % 5 * 20, 20, quiet = false) })
        val late = CallLatencyGuard()
        var backlog = 800
        for (i in 0..200) if (late.shouldDrop(i * 20L, backlog, 20, quiet = i % 50 >= 40)) backlog -= 20
        assertTrue("backlog=$backlog", backlog <= CallLatencyGuard.KEEP_MS)
    }
}

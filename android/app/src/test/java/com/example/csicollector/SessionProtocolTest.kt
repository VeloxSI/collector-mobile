package com.example.csicollector

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Date
import java.util.TimeZone

class SessionProtocolTest {
    private fun status(type: Int = 0x83): ByteArray = ByteArray(256).also { bytes ->
        ClockProtocol.request(ClockProtocol.STATUS, 19).copyInto(bytes)
        bytes[5] = type.toByte()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        b.putLong(12, 42).putLong(20, 100).putLong(28, 101)
        bytes[36] = 3
        bytes[37] = 2
        b.putShort(38, 6).putInt(40, 5000)
        repeat(3) { i ->
            val at = 44 + i * 40
            bytes[at] = (i + 1).toByte()
            bytes[at + 1] = 1
            b.putInt(at + 4, 1000).putInt(at + 8, 2000)
            b.putInt(at + 12, -1)
        }
        bytes[164] = ClockProtocol.ACTIVE.toByte()
        b.putShort(166, 96).putInt(168, 7).putInt(172, 55)
        b.putLong(176, 10000)
        "walk_20261005_140000_123".toByteArray().copyInto(bytes, 192)
    }

    @Test fun extendedStatusKeepsReceiverStatsAndSessionIdentity() {
        val s = ClockProtocol.parseStatus(status(), 256, 19, 800)!!
        assertEquals(42L, s.bootId)
        assertEquals(96, s.writerQueueCapacity)
        assertEquals(3, s.receivers.size)
        assertEquals(4294967295L, s.receivers[0].recordsWritten)
        assertEquals(1000L, s.receivers[2].dataRateTenths)
        assertEquals(7L, s.session!!.generation)
        assertEquals("walk_20261005_140000_123", s.session.name)
    }

    @Test fun statusFlagsExposeFileServiceAndReservationWithoutChangingPacketSize() {
        val reply = status()
        reply[37] = (2 or 4 or 8).toByte()
        reply[164] = ClockProtocol.IDLE.toByte()
        val parsed = ClockProtocol.parseStatus(reply, 256, 19, 800)!!
        assertTrue(parsed.filesBusy)
        assertTrue(parsed.fileManagerSupported)
        assertTrue(parsed.storageReady)
        assertFalse(parsed.mockStorage)
        assertEquals(ClockProtocol.IDLE, parsed.session!!.state)
        val legacy = ClockProtocol.parseStatus(status().copyOf(164), 164, 19, 800)!!
        assertFalse(legacy.fileManagerSupported)
        assertFalse(legacy.filesBusy)
    }

    @Test fun malformedAndOutOfOrderDatagramsAreIgnored() {
        val s = status()
        assertNull(ClockProtocol.parseStatus(s, 255, 19, 800))
        assertNull(ClockProtocol.parseStatus(s, 257, 19, 800))
        assertNull(ClockProtocol.parseStatus(s, 256, 18, 800))
        assertNull(ClockProtocol.parseStatus(s.copyOf(10), 256, 19, 800))
        s.fill('x'.code.toByte(), 192, 256)
        assertNull(ClockProtocol.parseStatus(s, 256, 19, 800))
    }

    @Test fun oldCollectorIsDetectedWithoutPretendingItSupportsSessions() {
        val s = ClockProtocol.parseStatus(status().copyOf(164), 164, 19, 800)!!
        assertNull(s.session)
        assertEquals(3, s.receivers.size)
    }

    @Test fun startAndStopRepliesMustMatchTheirRequestType() {
        assertNull(ClockProtocol.parseStatus(status(0x84), 256, 19, 800))
        assertNotNull(ClockProtocol.parseStatus(status(0x84), 256, 19, 800, 0x84))
        assertNull(ClockProtocol.parseStatus(status(0x85), 256, 19, 800, 0x84))
    }

    @Test fun controlsCarryBootAndGenerationAndKeepTheSameIdAcrossRetries() {
        val c = ClockProtocol.Control(ClockProtocol.STOP, 42, 55, 7, "walk")
        val first = ClockProtocol.controlRequest(c, 19)
        val retry = ClockProtocol.controlRequest(c, 20)
        assertEquals(96, first.size)
        assertArrayEquals(first.copyOfRange(16, 96), retry.copyOfRange(16, 96))
        val b = ByteBuffer.wrap(first).order(ByteOrder.BIG_ENDIAN)
        assertEquals(42L, b.getLong(16))
        assertEquals(55, b.getInt(24))
        assertEquals(7, b.getInt(28))
        assertEquals("walk", String(first, 32, 4))
        assertFalse(ClockProtocol.validName("../escape"))
        assertFalse(ClockProtocol.validName("x".repeat(64)))
    }

    @Test fun filenamesUsePhoneLocalTimeAndSafeOptionalLabel() {
        val date = Date(0)
        assertEquals("walk_test_19700101_053000_000", SessionNames.create("walk test", date, TimeZone.getTimeZone("Asia/Colombo")))
        assertEquals("CSI_19700101_000000_000", SessionNames.create("", date, TimeZone.getTimeZone("UTC")))
        assertNull(SessionNames.create("../unsafe", date))
        assertNull(SessionNames.create("x".repeat(33), date))
    }

    private val held = ClockEstimate(42, 2_000_000, 1000, 1_000_000, "192.168.4.1")

    @Test fun outageKeepsAnAdvancingEstimateAndResyncRestoresFreshLabel() {
        val before = ClockLabel.recordingDisplay(held, held, 42, 2_000_000, 2_000_000, true)
        assertTrue(before.fresh)
        val outage = ClockLabel.recordingDisplay(null, held, 42, 20_000_000, 20_000_000, true)
        assertEquals("ESTIMATE - SYNC LOST", outage.title)
        assertEquals("~ D0 00:00:22.000", outage.time)
        assertFalse(outage.restarted)
        val next = held.copy(sampledAtPhoneUs = 20_000_000)
        assertTrue(ClockLabel.recordingDisplay(next, held, 42, 20_100_000, 20_100_000, true).fresh)
    }

    @Test fun rebootNeverLabelsNewBootAsTheOriginalSessionClock() {
        val next = held.copy(bootId = 43, sampledAtPhoneUs = 20_000_000)
        val display = ClockLabel.recordingDisplay(next, held, 43, 20_100_000, 20_100_000, true)
        assertEquals("COLLECTOR RESTARTED", display.time)
        assertTrue(display.restarted)
        assertFalse(display.fresh)
        assertTrue(ClockLabel.recordingDisplay(next, held, 42, 20_100_000, 20_100_000, true).restarted)
    }

    @Test fun clockFreshnessIncludesExpiryAndMonotonicRollback() {
        assertTrue(ClockLabel.fresh(held, 6_999_999))
        assertFalse(ClockLabel.fresh(held, 7_000_000))
        assertFalse(ClockLabel.fresh(held, 999_999))
        assertFalse(ClockLabel.fresh(null, 1_000_000))
        assertEquals("D1 00:00:00.123", ClockLabel.format(86_400_123_000L))
    }
}

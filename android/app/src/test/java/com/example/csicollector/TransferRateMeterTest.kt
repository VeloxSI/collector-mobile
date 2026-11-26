package com.example.csicollector

import org.junit.Assert.*
import org.junit.Test

class TransferRateMeterTest {
    @Test fun rateUsesElapsedTimeAndDoesNotDivideByZero() {
        var now = 0L
        val meter = TransferRateMeter { now }
        assertEquals(0.0, meter.sample(0), 0.0)
        now = 2_000_000_000L
        assertEquals(1_500_000.0, meter.sample(3_000_000), 0.001)
        now = 4_000_000_000L
        assertEquals(750_000.0, meter.sample(3_000_000), 0.001)
    }

    @Test fun folderRateIncludesEarlierFilesAndFinalOutputFlushTime() {
        var now = 0L
        val meter = TransferRateMeter { now }
        now = 1_000_000_000L
        assertEquals(100_000.0, meter.sample(100_000), 0.001)
        now = 2_000_000_000L
        assertEquals(150_000.0, meter.sample(300_000), 0.001)
        now = 3_000_000_000L
        assertEquals(100_000.0, meter.sample(300_000), 0.001)
    }

    @Test fun longDownloadsDoNotOverflowIntegerByteArithmetic() {
        var now = 0L
        val meter = TransferRateMeter { now }
        now = 1_000_000_000L
        assertEquals(5_000_000_000.0, meter.sample(5_000_000_000L), 0.001)
    }

    @Test(expected = IllegalArgumentException::class)
    fun aNewFilesByteCounterCannotResetTheWholeFoldersRate() {
        val meter = TransferRateMeter { 1L }
        meter.sample(1000)
        meter.sample(1)
    }
}

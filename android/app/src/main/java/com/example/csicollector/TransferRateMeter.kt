package com.example.csicollector

/** Average delivered payload rate across one file or a whole folder download. */
internal class TransferRateMeter(private val nowNanos: () -> Long = System::nanoTime) {
    private val startedAt = nowNanos()
    private var deliveredBytes = 0L

    fun sample(totalBytes: Long): Double {
        require(totalBytes >= deliveredBytes) { "Download byte count must be cumulative" }
        deliveredBytes = totalBytes
        val elapsed = nowNanos() - startedAt
        return if (elapsed > 0) totalBytes.toDouble() * 1_000_000_000.0 / elapsed else 0.0
    }
}

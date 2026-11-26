package com.example.csicollector

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object SessionNames {
    fun create(label: String, date: Date = Date(), zone: TimeZone = TimeZone.getDefault()): String? {
        val prefix = label.trim().replace(' ', '_').ifEmpty { "CSI" }
        if (prefix.length > 32 || !ClockProtocol.validName(prefix)) return null
        val time = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).apply { timeZone = zone }.format(date)
        return "${prefix}_$time"
    }
}

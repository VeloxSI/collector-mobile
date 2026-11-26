package com.example.csicollector

import android.os.SystemClock
import java.util.Locale

internal object ClockLabel {
    fun nowUs(): Long = SystemClock.elapsedRealtimeNanos() / 1000L

    fun fresh(estimate: ClockEstimate?, phoneNowUs: Long = nowUs()): Boolean =
        estimate != null && phoneNowUs >= estimate.sampledAtPhoneUs &&
            phoneNowUs - estimate.sampledAtPhoneUs < 6_000_000L

    data class Display(val title: String, val time: String, val fresh: Boolean, val restarted: Boolean)

    fun recordingDisplay(live: ClockEstimate?, held: ClockEstimate?, observedBoot: Long?,
                         phoneNowUs: Long, framePhoneUs: Long, cameraTime: Boolean): Display {
        val boot = held?.bootId
        val restarted = boot != null && ((observedBoot != null && observedBoot != boot) ||
            (live != null && live.bootId != boot))
        val valid = fresh(live, phoneNowUs) && (boot == null || live?.bootId == boot) && !restarted
        val clock = if (valid) live else held
        val time = when {
            restarted -> "COLLECTOR RESTARTED"
            clock == null -> "WAITING FOR SYNC"
            valid -> at(clock, framePhoneUs)
            else -> "~ " + at(clock, framePhoneUs)
        }
        val title = when {
            restarted -> "SESSION CLOCK ENDED"
            !valid -> "ESTIMATE - SYNC LOST"
            cameraTime -> "COLLECTOR UPTIME"
            else -> "COLLECTOR UPTIME ~"
        }
        return Display(title, time, valid, restarted)
    }

    fun at(estimate: ClockEstimate, phoneTimeUs: Long): String =
        format((phoneTimeUs + estimate.offsetUs).coerceAtLeast(0L))

    fun format(collectorTimeUs: Long): String {
        val totalMs = collectorTimeUs / 1000L
        val days = totalMs / 86_400_000L
        val hour = (totalMs / 3_600_000L) % 24L
        val minute = (totalMs / 60_000L) % 60L
        val second = (totalMs / 1000L) % 60L
        val millisecond = totalMs % 1000L
        return String.format(Locale.US, "D%d %02d:%02d:%02d.%03d",
            days, hour, minute, second, millisecond)
    }
}

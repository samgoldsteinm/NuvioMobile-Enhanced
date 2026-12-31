package com.nuvio.app.core.format

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

enum class ClockFormat(val code: String) {
    Device("device"),
    TwelveHour("12h"),
    TwentyFourHour("24h"),
    ;

    companion object {
        fun fromCode(code: String?): ClockFormat = entries.firstOrNull { it.code == code } ?: Device
    }
}

/** Compose state, so every time on screen follows a change at once. */
object ClockFormatSetting {
    var selected by mutableStateOf(ClockFormat.Device)
        internal set

    val uses24Hours: Boolean
        get() = when (selected) {
            ClockFormat.Device -> deviceUses24HourClock()
            ClockFormat.TwelveHour -> false
            ClockFormat.TwentyFourHour -> true
        }
}

/** What the phone or tablet itself is set to. */
internal expect fun deviceUses24HourClock(): Boolean

internal fun formatClock(hour: Int, minute: Int, uses24Hours: Boolean): String {
    val minutes = minute.toString().padStart(2, '0')
    if (uses24Hours) return "${hour.toString().padStart(2, '0')}:$minutes"
    val hourOnDial = if (hour % 12 == 0) 12 else hour % 12
    // A no-break space keeps the time on one line.
    return "$hourOnDial:$minutes\u00A0${if (hour < 12) "AM" else "PM"}"
}

fun formatLocalTime(epochMs: Long): String {
    val time = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(TimeZone.currentSystemDefault())
    return formatClock(time.hour, time.minute, ClockFormatSetting.uses24Hours)
}

fun formatLocalDateTime(epochMs: Long): String = "${formatLocalDate(epochMs)}, ${formatLocalTime(epochMs)}"

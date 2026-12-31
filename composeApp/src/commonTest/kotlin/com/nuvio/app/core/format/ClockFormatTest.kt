package com.nuvio.app.core.format

import kotlin.test.Test
import kotlin.test.assertEquals

class ClockFormatTest {
    @Test
    fun `both clocks show midnight noon and evening`() {
        val times = listOf(0 to 5, 9 to 0, 12 to 0, 15 to 30, 23 to 59)
        assertEquals(
            listOf("12:05 AM", "9:00 AM", "12:00 PM", "3:30 PM", "11:59 PM"),
            times.map { (hour, minute) -> formatClock(hour, minute, uses24Hours = false).replace('\u00A0', ' ') },
        )
        assertEquals(
            listOf("00:05", "09:00", "12:00", "15:30", "23:59"),
            times.map { (hour, minute) -> formatClock(hour, minute, uses24Hours = true) },
        )
    }

    @Test
    fun `an unknown choice follows the device`() {
        assertEquals(ClockFormat.TwelveHour, ClockFormat.fromCode("12h"))
        assertEquals(ClockFormat.Device, ClockFormat.fromCode(null))
        assertEquals(ClockFormat.Device, ClockFormat.fromCode("other"))
    }
}

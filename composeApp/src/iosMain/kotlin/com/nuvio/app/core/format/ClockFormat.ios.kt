package com.nuvio.app.core.format

import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterNoStyle
import platform.Foundation.NSDateFormatterShortStyle

/** The pattern of a short time has an "a" (AM or PM) only on a 12-hour clock. */
internal actual fun deviceUses24HourClock(): Boolean {
    val pattern = NSDateFormatter().apply {
        dateStyle = NSDateFormatterNoStyle
        timeStyle = NSDateFormatterShortStyle
    }.dateFormat
    return 'a' !in pattern
}

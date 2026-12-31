package com.nuvio.app.core.format

import android.content.Context
import android.text.format.DateFormat

internal object DeviceClock {
    private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    fun uses24Hours(): Boolean = appContext?.let(DateFormat::is24HourFormat) ?: true
}

internal actual fun deviceUses24HourClock(): Boolean = DeviceClock.uses24Hours()

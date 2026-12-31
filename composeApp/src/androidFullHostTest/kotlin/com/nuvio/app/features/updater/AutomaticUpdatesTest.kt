package com.nuvio.app.features.updater

import android.app.Application
import android.content.Context
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AutomaticUpdatesTest {
    private lateinit var context: Context

    @BeforeTest
    fun initialize() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("nuvio_updater", Context.MODE_PRIVATE).edit().clear().commit()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        AndroidAppUpdaterPlatform.initialize(context)
    }

    @Test
    fun checksOnlyOnWifiWhileTheDeviceIsUnused() {
        assertTrue(AppUpdaterPlatform.automaticUpdates)
        AppUpdaterPlatform.scheduleAutomaticUpdates()
        AppUpdaterPlatform.scheduleAutomaticUpdates()

        val work = work().single()
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals(NetworkType.UNMETERED, work.constraints.requiredNetworkType)
        assertTrue(work.constraints.requiresDeviceIdle())
    }

    @Test
    fun turningItOffStopsTheChecks() {
        AppUpdaterPlatform.scheduleAutomaticUpdates()
        AppUpdaterPlatform.automaticUpdates = false

        assertFalse(AppUpdaterPlatform.automaticUpdates)
        assertTrue(work().all { it.state == WorkInfo.State.CANCELLED })

        AppUpdaterPlatform.automaticUpdates = true
        assertEquals(1, work().count { it.state == WorkInfo.State.ENQUEUED })
    }

    private fun work(): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork("nuvio_automatic_update").get()
}

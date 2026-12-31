package com.nuvio.app.features.updater

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.nuvio.app.core.build.AppVersionConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

private const val TAG = "AutomaticUpdates"

/** Updates the app by itself, on Wi-Fi and only while the device lies unused, as installing closes the app. */
internal object AutomaticUpdates {
    private const val WORK_NAME = "nuvio_automatic_update"

    /** From Android 12 on, an app may update itself without a confirmation. */
    val isSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    fun schedule(context: Context, enabled: Boolean) {
        val workManager = WorkManager.getInstance(context)
        if (!enabled || !isSupported) {
            workManager.cancelUniqueWork(WORK_NAME)
            return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresDeviceIdle(true)
            .setRequiresBatteryNotLow(true)
            .build()
        workManager.enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<AutomaticUpdateWorker>(12, TimeUnit.HOURS).setConstraints(constraints).build(),
        )
    }

    /** On screen, in picture-in-picture, playing sound or downloading. */
    fun isAppInUse(): Boolean {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        return state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                val result = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    Intent(context, AutomaticUpdateReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(result.intentSender)
            }
        } catch (error: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw error
        }
    }
}

internal class AutomaticUpdateWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        AndroidAppUpdaterPlatform.initialize(applicationContext)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !AndroidAppUpdaterPlatform.automaticUpdates ||
            !AndroidAppUpdaterPlatform.canRequestPackageInstalls()
        ) {
            return Result.success()
        }
        val update = AppUpdaterRepository.getLatestChannelUpdate(UpdatePreferences.shared.channel.value).getOrElse { error ->
            if (error is NoChannelReleaseException) return Result.success()
            Log.w(TAG, "Update check failed", error)
            return Result.retry()
        }
        if (!VersionUtils.isRemoteNewer(update.tag, AppVersionConfig.VERSION_NAME)) return Result.success()
        val path = AndroidAppUpdaterPlatform.downloadApk(update.assetUrl, update.assetName) { _, _ -> }.getOrElse { error ->
            Log.w(TAG, "Update download failed", error)
            return Result.retry()
        }
        if (AutomaticUpdates.isAppInUse()) return Result.retry()
        return try {
            withContext(Dispatchers.IO) { AutomaticUpdates.install(applicationContext, File(path)) }
            Result.success()
        } catch (error: Exception) {
            Log.w(TAG, "Update install failed", error)
            Result.success()
        }
    }
}

class AutomaticUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        Log.i(TAG, "Install status $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()}")
        // Nobody is there to confirm. The update banner still offers the update when the app is opened.
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
            runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
        }
    }
}

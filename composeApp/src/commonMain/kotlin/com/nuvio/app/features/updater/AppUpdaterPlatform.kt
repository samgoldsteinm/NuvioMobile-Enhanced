package com.nuvio.app.features.updater

expect object AppUpdaterPlatform {
    val isSupported: Boolean
    val isDebugBuild: Boolean
    val packageExtension: String
    val installsFromShareSheet: Boolean

    fun getSupportedAbis(): List<String>

    fun getIgnoredTag(): String?

    fun setIgnoredTag(tag: String?)

    fun getUpdateChannel(): String?

    fun setUpdateChannel(channel: String)

    fun getWhatsNewCache(): String?

    fun setWhatsNewCache(payload: String?)

    fun deleteDownloadedApk(path: String)

    fun retainDownloadedUpdate(update: AppUpdate?): String?

    suspend fun downloadApk(
        assetUrl: String,
        assetName: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ): Result<String>

    /** Whether updates can install by themselves while the device is not in use. */
    val supportsAutomaticUpdates: Boolean

    var automaticUpdates: Boolean

    fun scheduleAutomaticUpdates()

    fun canRequestPackageInstalls(): Boolean

    fun openUnknownSourcesSettings()

    fun installDownloadedApk(path: String): Result<Unit>
}

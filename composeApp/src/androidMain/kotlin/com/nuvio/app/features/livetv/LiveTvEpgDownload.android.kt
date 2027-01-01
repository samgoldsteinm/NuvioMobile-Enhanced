package com.nuvio.app.features.livetv

import com.nuvio.app.features.addons.AddonHttpClientProvider
import java.io.BufferedInputStream
import java.io.EOFException
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Request

internal actual suspend fun liveTvDownloadGuide(
    url: String,
    headers: Map<String, String>,
    onBytes: (bytes: ByteArray, length: Int) -> Unit,
) = withContext(Dispatchers.IO) {
    val request = Request.Builder().url(url)
        .cacheControl(CacheControl.Builder().noStore().build())
        .apply { headers.forEach { (key, value) -> header(key, value) } }
        .build()
    AddonHttpClientProvider.get().newCall(request).execute().use { response ->
        require(response.isSuccessful) { "Guide request failed with HTTP ${response.code}" }
        val body = BufferedInputStream(response.body.byteStream(), 64 * 1024)
        body.mark(2)
        val isGzip = body.read() == 0x1F && body.read() == 0x8B
        body.reset()
        val input = if (isGzip) GZIPInputStream(body, 64 * 1024) else body
        val buffer = ByteArray(64 * 1024)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                ensureActive()
                onBytes(buffer, read)
            }
        } catch (_: EOFException) {
            // What arrived of a cut off file is still of use.
        }
    }
}

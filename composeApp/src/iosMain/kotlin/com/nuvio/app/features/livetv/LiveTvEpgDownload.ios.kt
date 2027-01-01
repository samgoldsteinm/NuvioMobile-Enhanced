package com.nuvio.app.features.livetv

import com.nuvio.app.features.addons.addonHttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.memset
import platform.zlib.MAX_WBITS
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2_
import platform.zlib.z_stream
import platform.zlib.zlibVersion

internal actual suspend fun liveTvDownloadGuide(
    url: String,
    headers: Map<String, String>,
    onBytes: (bytes: ByteArray, length: Int) -> Unit,
) {
    addonHttpClient.prepareGet(url) {
        headers.forEach { (key, value) -> header(key, value) }
        timeout { requestTimeoutMillis = 300_000 }
    }.execute { response ->
        require(response.status.isSuccess()) { "Guide request failed with HTTP ${response.status.value}" }
        val channel = response.bodyAsChannel()
        val buffer = ByteArray(64 * 1024)
        var filled = 0
        // The first two bytes tell whether the file is gzipped.
        while (filled < 2) {
            val read = channel.readAvailable(buffer, filled, buffer.size - filled)
            if (read < 0) break
            filled += read
        }
        val isGzip = filled >= 2 && buffer[0] == 0x1F.toByte() && buffer[1] == 0x8B.toByte()
        val unzipper = if (isGzip) GuideUnzipper() else null
        try {
            while (filled >= 0) {
                if (filled > 0) unzipper?.unzip(buffer, filled, onBytes) ?: onBytes(buffer, filled)
                filled = channel.readAvailable(buffer, 0, buffer.size)
            }
        } finally {
            unzipper?.close()
        }
        channel.closedCause?.let { throw it }
    }
}

@OptIn(ExperimentalForeignApi::class)
private class GuideUnzipper {
    private val stream = nativeHeap.alloc<z_stream>()
    private val output = ByteArray(128 * 1024)
    private var isFinished = false

    init {
        memset(stream.ptr, 0, sizeOf<z_stream>().convert())
        val result = inflateInit2_(stream.ptr, 16 + MAX_WBITS, zlibVersion()?.toKString(), sizeOf<z_stream>().toInt())
        if (result != Z_OK) {
            nativeHeap.free(stream)
            error("Unable to decompress guide data.")
        }
    }

    fun unzip(bytes: ByteArray, length: Int, onBytes: (ByteArray, Int) -> Unit) {
        if (isFinished) return
        bytes.usePinned { input ->
            stream.next_in = input.addressOf(0).reinterpret()
            stream.avail_in = length.convert()
            while (!isFinished) {
                val result = output.usePinned { pinned ->
                    stream.next_out = pinned.addressOf(0).reinterpret()
                    stream.avail_out = output.size.convert()
                    inflate(stream.ptr, Z_NO_FLUSH)
                }
                val produced = output.size - stream.avail_out.toInt()
                if (produced > 0) onBytes(output, produced)
                if (result != Z_OK) {
                    // Z_BUF_ERROR only says that more input is needed.
                    isFinished = result != platform.zlib.Z_BUF_ERROR
                    break
                }
                if (stream.avail_in.toInt() == 0 && produced < output.size) break
            }
        }
    }

    fun close() {
        inflateEnd(stream.ptr)
        nativeHeap.free(stream)
    }
}

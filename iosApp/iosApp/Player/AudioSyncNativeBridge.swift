import AetherLibavcodec
import AetherLibavformat
import AetherLibavutil
import AetherLibswresample
import ComposeApp
import CryptoKit
import Foundation
import Network
import SherpaOnnxC

private let audioSyncSampleRate: Int32 = 16_000
private let audioSyncNoTimestamp = Int64.min
private let audioSyncMaxSeekMissMs: Int64 = 30_000
private let audioSyncMinSpeedRatio = 3.0
// Raw FFmpeg avio_alloc_context read callbacks expect AVERROR_EOF (-FFERRTAG('E','O','F',' ')), not 0.
private let audioSyncAvErrorEOF: Int32 = -541_478_725
private let audioSyncAvErrorIO: Int32 = -5
private let audioSyncAvSeekSize: Int32 = 0x10000

enum AudioSyncNativeRegistration {
    static func register() {
        AudioSyncNativeRegistry.shared.register(bridge: AudioSyncNativeBridgeImpl())
    }
}

final class AudioSyncNativeBridgeImpl: NSObject, AudioSyncNativeBridge {
    private let monitor = NWPathMonitor()
    private let monitorQueue = DispatchQueue(label: "NuvioAudioSyncNetwork")
    private let pathLock = NSLock()
    private var hasPathUpdate = false
    private var unmetered = false

    override init() {
        super.init()
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            self.pathLock.lock()
            self.hasPathUpdate = true
            self.unmetered = path.status == .satisfied && !path.isExpensive && !path.isConstrained
            self.pathLock.unlock()
        }
        monitor.start(queue: monitorQueue)
    }

    func isNetworkUnmetered() -> Bool {
        pathLock.lock()
        let updated = hasPathUpdate
        let cached = unmetered
        pathLock.unlock()
        if updated {
            return cached
        }
        let path = monitor.currentPath
        return path.status == .satisfied && !path.isExpensive && !path.isConstrained
    }

    func readSpots(
        url: String,
        headers: [String: String],
        spotsMs: [KotlinLong],
        spotMs: Int64,
        targetBytes: Int64,
        maxBytes: Int64,
        minSpotMs: Int64,
        audioLanguage: String?,
        sink: any AudioSyncNativePcmSink
    ) -> AudioSyncNativeSpotResult {
        AudioSyncSpotDecoder(url: url, headers: headers, audioLanguage: audioLanguage).read(
            spotsMs: spotsMs.map { $0.int64Value },
            spotMs: spotMs,
            targetBytes: targetBytes,
            maxBytes: maxBytes,
            minSpotMs: minSpotMs,
            sink: sink
        )
    }

    func createRecognizer(
        encoder: String,
        decoder: String,
        joiner: String,
        tokens: String,
        threads: Int32,
        provider: String
    ) -> (any AudioSyncNativeRecognizer)? {
        AudioSyncSherpaRecognizer(
            encoder: encoder,
            decoder: decoder,
            joiner: joiner,
            tokens: tokens,
            threads: threads,
            provider: provider
        )
    }

    func downloadFile(
        url: String,
        destinationPath: String,
        expectedSize: Int64,
        sha256: String,
        progress: any AudioSyncNativeDownloadProgress
    ) -> String? {
        AudioSyncModelDownload(
            url: url,
            destinationPath: destinationPath,
            expectedSize: expectedSize,
            sha256: sha256,
            progress: progress
        ).run()
    }
}

// MARK: - Custom AVIO byte readers (AetherLibavformat is built with --disable-network)

private protocol AudioSyncByteReader: AnyObject {
    var isSeekable: Bool { get }
    var bytesDownloaded: Int64 { get }
    func read(into buffer: UnsafeMutablePointer<UInt8>, maxLength: Int) -> Int32
    func seek(offset: Int64, whence: Int32) -> Int64
    func close()
}

private final class AudioSyncReaderBox {
    let reader: any AudioSyncByteReader

    init(_ reader: any AudioSyncByteReader) {
        self.reader = reader
    }
}

private func audioSyncAvioRead(
    opaque: UnsafeMutableRawPointer?,
    buf: UnsafeMutablePointer<UInt8>?,
    bufSize: Int32
) -> Int32 {
    guard let opaque, let buf, bufSize > 0 else { return audioSyncAvErrorIO }
    let box = Unmanaged<AudioSyncReaderBox>.fromOpaque(opaque).takeUnretainedValue()
    return box.reader.read(into: buf, maxLength: Int(bufSize))
}

private func audioSyncAvioSeek(
    opaque: UnsafeMutableRawPointer?,
    offset: Int64,
    whence: Int32
) -> Int64 {
    guard let opaque else { return -1 }
    let box = Unmanaged<AudioSyncReaderBox>.fromOpaque(opaque).takeUnretainedValue()
    return box.reader.seek(offset: offset, whence: whence)
}

private final class AudioSyncFileReader: AudioSyncByteReader {
    private let handle: FileHandle
    private let fileSize: Int64
    private let isCancelled: () -> Bool
    private var position: Int64 = 0
    private(set) var bytesDownloaded: Int64 = 0

    var isSeekable: Bool { fileSize >= 0 }

    init?(path: String, isCancelled: @escaping () -> Bool) {
        guard let handle = FileHandle(forReadingAtPath: path) else { return nil }
        let attrs = try? FileManager.default.attributesOfItem(atPath: path)
        self.handle = handle
        self.fileSize = (attrs?[.size] as? NSNumber)?.int64Value ?? -1
        self.isCancelled = isCancelled
    }

    func read(into buffer: UnsafeMutablePointer<UInt8>, maxLength: Int) -> Int32 {
        if isCancelled() { return audioSyncAvErrorIO }
        let data: Data
        do {
            data = try handle.read(upToCount: maxLength) ?? Data()
        } catch {
            return audioSyncAvErrorIO
        }
        guard !data.isEmpty else { return audioSyncAvErrorEOF }
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            buffer.update(from: base.assumingMemoryBound(to: UInt8.self), count: data.count)
        }
        position += Int64(data.count)
        bytesDownloaded += Int64(data.count)
        return Int32(data.count)
    }

    func seek(offset: Int64, whence: Int32) -> Int64 {
        if whence & audioSyncAvSeekSize != 0 {
            return fileSize
        }
        let target: Int64
        switch whence & 0xFF {
        case 0: target = offset // SEEK_SET
        case 1: target = position + offset // SEEK_CUR
        case 2:
            guard fileSize >= 0 else { return -1 }
            target = fileSize + offset // SEEK_END
        default:
            return -1
        }
        guard target >= 0 else { return -1 }
        if fileSize >= 0 && target > fileSize { return -1 }
        do {
            try handle.seek(toOffset: UInt64(target))
            position = target
            return target
        } catch {
            return -1
        }
    }

    func close() {
        try? handle.close()
    }
}

private final class AudioSyncHttpRangeReader: AudioSyncByteReader {
    private let originalURL: String
    private let headers: [String: String]
    private let isCancelled: () -> Bool

    private static let chunkSize: Int64 = 512 * 1024
    private static let probeTimeout: TimeInterval = 12
    private static let readTimeout: TimeInterval = 15

    private var resolvedURL: URL?
    private var totalSize: Int64 = -1
    private(set) var isSeekable = false
    private var position: Int64 = 0
    private var bufferStart: Int64 = 0
    private var bufferData = Data()
    private(set) var bytesDownloaded: Int64 = 0

    init(url: String, headers: [String: String], isCancelled: @escaping () -> Bool) {
        self.originalURL = url
        self.headers = headers
        self.isCancelled = isCancelled
    }

    enum OpenResult {
        case success
        case failure(String)
    }

    func open() -> OpenResult {
        let targetString = SeekPreviewLinkResolver.shared.directURL(for: originalURL, headers: headers) ?? originalURL
        guard let targetURL = URL(string: targetString),
              let scheme = targetURL.scheme?.lowercased(),
              scheme == "http" || scheme == "https" else {
            return .failure("invalid media URL")
        }
        if SeekPreviewHlsPlaylist.looksLikeHls(url: targetURL)
            || SeekPreviewLinkResolver.shared.contentType(for: originalURL)?.contains("mpegurl") == true {
            return .failure("HLS audio sync unsupported")
        }

        var request = URLRequest(url: targetURL, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: Self.probeTimeout)
        request.httpMethod = "GET"
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
        request.setValue("bytes=0-0", forHTTPHeaderField: "Range")

        let catcher = AudioSyncProbeCatcher()
        let session = URLSession(configuration: .ephemeral, delegate: catcher, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let task = session.dataTask(with: request)
        task.resume()

        let deadline = Date().addingTimeInterval(Self.probeTimeout + 2)
        while catcher.done.wait(timeout: .now() + 0.15) == .timedOut {
            if isCancelled() {
                task.cancel()
                return .failure("cancelled")
            }
            if Date() >= deadline {
                task.cancel()
                return .failure("stream probe timed out")
            }
        }

        guard let response = catcher.response as? HTTPURLResponse else {
            return .failure(catcher.errorText ?? "stream could not be opened")
        }
        guard (200..<300).contains(response.statusCode) else {
            return .failure("HTTP \(response.statusCode)")
        }

        resolvedURL = response.url ?? targetURL
        if let contentType = response.value(forHTTPHeaderField: "Content-Type")?.lowercased(),
           contentType.contains("mpegurl") {
            return .failure("HLS audio sync unsupported")
        }

        if response.statusCode == 206 {
            isSeekable = true
            if let contentRange = response.value(forHTTPHeaderField: "Content-Range"),
               let parsedTotal = Self.parseTotalSize(fromContentRange: contentRange) {
                totalSize = parsedTotal
            }
        } else {
            if let lengthStr = response.value(forHTTPHeaderField: "Content-Length"),
               let parsed = Int64(lengthStr), parsed >= 0 {
                totalSize = parsed
            }
            let acceptRanges = response.value(forHTTPHeaderField: "Accept-Ranges")?.lowercased() ?? ""
            isSeekable = acceptRanges.contains("bytes") && totalSize >= 0
        }
        guard isSeekable else {
            return .failure("stream cannot seek")
        }
        return .success
    }

    func read(into buffer: UnsafeMutablePointer<UInt8>, maxLength: Int) -> Int32 {
        if isCancelled() { return audioSyncAvErrorIO }
        if totalSize >= 0 && position >= totalSize { return audioSyncAvErrorEOF }

        let bufferEnd = bufferStart + Int64(bufferData.count)
        if position < bufferStart || position >= bufferEnd {
            guard fetchChunk(at: position) else {
                if totalSize >= 0 && position >= totalSize { return audioSyncAvErrorEOF }
                if bufferData.isEmpty && lastFetchWasEOF { return audioSyncAvErrorEOF }
                return audioSyncAvErrorIO
            }
        }

        let offsetInBuffer = Int(position - bufferStart)
        let available = bufferData.count - offsetInBuffer
        guard available > 0 else { return audioSyncAvErrorEOF }
        let count = min(maxLength, available)
        bufferData.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            buffer.update(from: base.advanced(by: offsetInBuffer).assumingMemoryBound(to: UInt8.self), count: count)
        }
        position += Int64(count)
        return Int32(count)
    }

    func seek(offset: Int64, whence: Int32) -> Int64 {
        if whence & audioSyncAvSeekSize != 0 {
            return totalSize >= 0 ? totalSize : -1
        }
        guard isSeekable else { return -1 }
        let target: Int64
        switch whence & 0xFF {
        case 0: target = offset // SEEK_SET
        case 1: target = position + offset // SEEK_CUR
        case 2:
            guard totalSize >= 0 else { return -1 }
            target = totalSize + offset // SEEK_END
        default:
            return -1
        }
        guard target >= 0 else { return -1 }
        if totalSize >= 0 && target > totalSize { return -1 }
        position = target
        return target
    }

    func close() {
        bufferData = Data()
    }

    private var lastFetchWasEOF = false

    private func fetchChunk(at startOffset: Int64) -> Bool {
        lastFetchWasEOF = false
        guard let url = resolvedURL else { return false }
        let endOffset: Int64
        if totalSize > 0 {
            guard startOffset < totalSize else {
                lastFetchWasEOF = true
                bufferStart = startOffset
                bufferData = Data()
                return false
            }
            endOffset = min(startOffset + Self.chunkSize - 1, totalSize - 1)
        } else {
            endOffset = startOffset + Self.chunkSize - 1
        }

        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: Self.readTimeout)
        request.httpMethod = "GET"
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
        request.setValue("bytes=\(startOffset)-\(endOffset)", forHTTPHeaderField: "Range")

        let semaphore = DispatchSemaphore(value: 0)
        let box = AudioSyncRangeResultBox()
        let task = URLSession.shared.dataTask(with: request) { data, response, error in
            box.set(data: data, response: response, error: error)
            semaphore.signal()
        }
        task.resume()

        let deadline = Date().addingTimeInterval(Self.readTimeout + 2)
        while semaphore.wait(timeout: .now() + 0.15) == .timedOut {
            if isCancelled() || Date() >= deadline {
                task.cancel()
                return false
            }
        }

        guard let http = box.response as? HTTPURLResponse, box.error == nil else {
            return false
        }
        if http.statusCode == 416 {
            lastFetchWasEOF = true
            bufferStart = startOffset
            bufferData = Data()
            return false
        }
        // Reject a 200 full-file body when seeking past byte 0 so non-range servers cannot stall memory.
        if http.statusCode == 200 && startOffset > 0 {
            return false
        }
        guard (200..<300).contains(http.statusCode), let data = box.data else {
            return false
        }
        bytesDownloaded += Int64(data.count)
        if data.isEmpty {
            lastFetchWasEOF = true
            bufferStart = startOffset
            bufferData = Data()
            return false
        }
        bufferStart = startOffset
        bufferData = data
        return true
    }

    private static func parseTotalSize(fromContentRange header: String) -> Int64? {
        guard let slash = header.lastIndex(of: "/") else { return nil }
        let tail = header[header.index(after: slash)...].trimmingCharacters(in: .whitespaces)
        guard tail != "*" else { return nil }
        return Int64(tail)
    }
}

private final class AudioSyncRangeResultBox: @unchecked Sendable {
    private let lock = NSLock()
    var data: Data?
    var response: URLResponse?
    var error: Error?

    func set(data: Data?, response: URLResponse?, error: Error?) {
        lock.lock()
        self.data = data
        self.response = response
        self.error = error
        lock.unlock()
    }
}

private final class AudioSyncProbeCatcher: NSObject, URLSessionDataDelegate {
    let done = DispatchSemaphore(value: 0)
    private let stateLock = NSLock()
    private var signalled = false
    private var caughtResponse: URLResponse?
    private var caughtError: String?

    var response: URLResponse? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return caughtResponse
    }

    var errorText: String? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return caughtError
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        stateLock.lock()
        caughtResponse = response
        stateLock.unlock()
        completionHandler(.cancel)
        finish()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error {
            stateLock.lock()
            if caughtResponse == nil { caughtError = error.localizedDescription }
            stateLock.unlock()
        }
        finish()
    }

    private func finish() {
        stateLock.lock()
        defer { stateLock.unlock() }
        guard !signalled else { return }
        signalled = true
        done.signal()
    }
}

// MARK: - Spot decoder & resampler (AetherLibav* over custom AVIO)

private final class AudioSyncSpotDecoder {
    private let url: String
    private let headers: [String: String]
    private let audioLanguage: String?
    private let microseconds = AVRational(num: 1, den: 1_000_000)

    init(url: String, headers: [String: String], audioLanguage: String?) {
        self.url = url
        self.headers = headers
        self.audioLanguage = audioLanguage
    }

    func read(
        spotsMs: [Int64],
        spotMs: Int64,
        targetBytes: Int64,
        maxBytes: Int64,
        minSpotMs: Int64,
        sink: any AudioSyncNativePcmSink
    ) -> AudioSyncNativeSpotResult {
        let reader: any AudioSyncByteReader
        if let parsed = URL(string: url),
           let scheme = parsed.scheme?.lowercased(),
           scheme == "http" || scheme == "https" {
            let httpReader = AudioSyncHttpRangeReader(url: url, headers: headers) { sink.isCancelled() }
            if case .failure(let message) = httpReader.open() {
                return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: message)
            }
            reader = httpReader
        } else {
            let path: String
            if let parsed = URL(string: url), parsed.isFileURL {
                path = parsed.path
            } else {
                path = url
            }
            guard let fileReader = AudioSyncFileReader(path: path, isCancelled: { sink.isCancelled() }) else {
                return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: "stream could not be opened")
            }
            reader = fileReader
        }

        let readerBox = AudioSyncReaderBox(reader)
        return withExtendedLifetime(readerBox) {
            let avioBufferSize: Int32 = 64 * 1024
            guard let avioRawBuffer = av_malloc(Int(avioBufferSize))?.assumingMemoryBound(to: UInt8.self) else {
                reader.close()
                return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: "out of memory")
            }
            let readCallback: @convention(c) (UnsafeMutableRawPointer?, UnsafeMutablePointer<UInt8>?, Int32) -> Int32 = audioSyncAvioRead
            let seekCallback: (@convention(c) (UnsafeMutableRawPointer?, Int64, Int32) -> Int64)?
            if reader.isSeekable {
                seekCallback = audioSyncAvioSeek
            } else {
                seekCallback = nil
            }
            var avioContext = avio_alloc_context(
                avioRawBuffer,
                avioBufferSize,
                0,
                Unmanaged.passUnretained(readerBox).toOpaque(),
                readCallback,
                nil,
                seekCallback
            )
            guard let io = avioContext else {
                av_free(avioRawBuffer)
                reader.close()
                return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: "out of memory")
            }

            var formatContext = avformat_alloc_context()
            guard let allocated = formatContext else {
                if let buf = io.pointee.buffer { av_free(buf) }
                avio_context_free(&avioContext)
                reader.close()
                return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: "out of memory")
            }
            allocated.pointee.pb = io
            allocated.pointee.flags |= AVFMT_FLAG_CUSTOM_IO

            defer {
                if formatContext != nil {
                    avformat_close_input(&formatContext)
                }
                // Free the current buffer pointer (FFmpeg may reallocate it), never avioRawBuffer.
                if let remainingIO = avioContext {
                    if let buf = remainingIO.pointee.buffer {
                        av_free(buf)
                    }
                    avio_context_free(&avioContext)
                }
                reader.close()
            }

            let opened = avformat_open_input(&formatContext, nil, nil, nil)
            guard opened >= 0, let context = formatContext else {
                return AudioSyncNativeSpotResult(sampled: 0, bytes: reader.bytesDownloaded, failure: "stream could not be opened")
            }
            guard avformat_find_stream_info(context, nil) >= 0 else {
                return AudioSyncNativeSpotResult(sampled: 0, bytes: reader.bytesDownloaded, failure: "stream info unavailable")
            }
            guard let streamIndex = chooseAudioStream(context),
                  let stream = context.pointee.streams[streamIndex],
                  let parameters = stream.pointee.codecpar,
                  let codec = avcodec_find_decoder(parameters.pointee.codec_id) else {
                return AudioSyncNativeSpotResult(sampled: 0, bytes: reader.bytesDownloaded, failure: "no audio track")
            }
            for index in 0..<Int(context.pointee.nb_streams) where index != streamIndex {
                context.pointee.streams[index]?.pointee.discard = AVDISCARD_ALL
            }
            var codecContext = avcodec_alloc_context3(codec)
            defer { avcodec_free_context(&codecContext) }
            guard let decoder = codecContext,
                  avcodec_parameters_to_context(decoder, parameters) >= 0,
                  avcodec_open2(decoder, codec, nil) >= 0 else {
                return AudioSyncNativeSpotResult(sampled: 0, bytes: reader.bytesDownloaded, failure: "audio decoder unavailable")
            }
            var packetStorage = av_packet_alloc()
            var frameStorage = av_frame_alloc()
            defer {
                av_packet_free(&packetStorage)
                av_frame_free(&frameStorage)
            }
            guard let packet = packetStorage, let frame = frameStorage else {
                return AudioSyncNativeSpotResult(sampled: 0, bytes: reader.bytesDownloaded, failure: "out of memory")
            }

            let timeBase = stream.pointee.time_base
            let startTimeUs: Int64 = context.pointee.start_time != audioSyncNoTimestamp
                ? context.pointee.start_time
                : 0
            let startedAt = Date()
            var sampled: Int32 = 0
            var failure: String?
            for (index, spotStartMs) in spotsMs.enumerated() {
                if sink.isCancelled() || reader.bytesDownloaded >= maxBytes { break }
                let seekTargetUs = spotStartMs * 1_000 + startTimeUs
                guard av_seek_frame(context, -1, seekTargetUs, AVSEEK_FLAG_BACKWARD) >= 0 else {
                    failure = "stream cannot seek"
                    break
                }
                avcodec_flush_buffers(decoder)
                let resampler = AudioSyncResampler()
                let spotStartBytes = reader.bytesDownloaded
                let share = max(0, targetBytes - spotStartBytes) / Int64(spotsMs.count - index)
                let endUs = (spotStartMs + spotMs) * 1_000
                var firstUs: Int64?
                var seekMissed = false
                while !sink.isCancelled() {
                    if av_read_frame(context, packet) < 0 { break }
                    defer { av_packet_unref(packet) }
                    guard packet.pointee.stream_index == Int32(streamIndex) else { continue }
                    let rawTime = packet.pointee.pts != audioSyncNoTimestamp ? packet.pointee.pts : packet.pointee.dts
                    guard rawTime != audioSyncNoTimestamp else { continue }
                    let timeUs = av_rescale_q(rawTime, timeBase, microseconds) - startTimeUs
                    if firstUs == nil {
                        if abs(timeUs / 1_000 - spotStartMs) > audioSyncMaxSeekMissMs {
                            seekMissed = true
                            break
                        }
                        firstUs = timeUs
                    }
                    if timeUs >= endUs { break }
                    let readBytes = reader.bytesDownloaded
                    if readBytes >= maxBytes { break }
                    let spotBytes = readBytes - spotStartBytes
                    if spotBytes >= share && !wantsMore(
                        spotBytes: spotBytes,
                        readUs: timeUs - (firstUs ?? timeUs),
                        minSpotMs: minSpotMs,
                        downloadedBytes: readBytes,
                        startedAt: startedAt
                    ) {
                        break
                    }
                    decode(
                        packet: packet,
                        decoder: decoder,
                        frame: frame,
                        resampler: resampler,
                        timeBase: timeBase,
                        startTimeUs: startTimeUs,
                        sink: sink
                    )
                }
                if !seekMissed && !sink.isCancelled() {
                    decode(
                        packet: nil,
                        decoder: decoder,
                        frame: frame,
                        resampler: resampler,
                        timeBase: timeBase,
                        startTimeUs: startTimeUs,
                        sink: sink
                    )
                }
                resampler.close()
                if seekMissed {
                    failure = "stream cannot seek"
                    break
                }
                if firstUs != nil { sampled += 1 }
                sink.onSpotEnd()
            }
            return AudioSyncNativeSpotResult(sampled: sampled, bytes: reader.bytesDownloaded, failure: failure)
        }
    }

    private func wantsMore(spotBytes: Int64, readUs: Int64, minSpotMs: Int64, downloadedBytes: Int64, startedAt: Date) -> Bool {
        if readUs <= 0 || readUs >= minSpotMs * 1_000 { return false }
        let streamBytesPerSecond = Double(spotBytes) * 1_000_000.0 / Double(readUs)
        let elapsed = Date().timeIntervalSince(startedAt)
        let downloadBytesPerSecond = elapsed > 0 ? Double(downloadedBytes) / elapsed : 0
        return downloadBytesPerSecond >= audioSyncMinSpeedRatio * streamBytesPerSecond
    }

    private func decode(
        packet: UnsafeMutablePointer<AVPacket>?,
        decoder: UnsafeMutablePointer<AVCodecContext>,
        frame: UnsafeMutablePointer<AVFrame>,
        resampler: AudioSyncResampler,
        timeBase: AVRational,
        startTimeUs: Int64,
        sink: any AudioSyncNativePcmSink
    ) {
        guard avcodec_send_packet(decoder, packet.map { UnsafePointer($0) }) >= 0 else { return }
        while avcodec_receive_frame(decoder, frame) >= 0 {
            defer { av_frame_unref(frame) }
            let sampleCount = frame.pointee.nb_samples
            guard sampleCount > 0 else { continue }
            let bestEffort = frame.pointee.best_effort_timestamp
            let rawTime = bestEffort != audioSyncNoTimestamp ? bestEffort : frame.pointee.pts
            guard rawTime != audioSyncNoTimestamp else { continue }
            let timeUs = av_rescale_q(rawTime, timeBase, microseconds) - startTimeUs
            guard timeUs >= 0 else { continue }
            guard let samples = resampler.convert(frame: frame), !samples.isEmpty else { continue }
            let data = samples.withUnsafeBytes { Data($0) }
            sink.onPcm(samples: data, frames: Int32(samples.count), sampleRate: audioSyncSampleRate, timeUs: timeUs)
        }
    }

    private func chooseAudioStream(_ context: UnsafeMutablePointer<AVFormatContext>) -> Int? {
        let wanted = normalizedLanguage(audioLanguage)
        var first: Int?
        for index in 0..<Int(context.pointee.nb_streams) {
            guard let stream = context.pointee.streams[index],
                  let parameters = stream.pointee.codecpar,
                  parameters.pointee.codec_type == AVMEDIA_TYPE_AUDIO else { continue }
            if first == nil { first = index }
            guard let wanted,
                  let entry = av_dict_get(stream.pointee.metadata, "language", nil, 0),
                  let value = entry.pointee.value else { continue }
            if normalizedLanguage(String(cString: value)) == wanted { return index }
        }
        let best = av_find_best_stream(context, AVMEDIA_TYPE_AUDIO, -1, -1, nil, 0)
        return best >= 0 ? Int(best) : first
    }

    private func normalizedLanguage(_ language: String?) -> String? {
        guard let value = language?.trimmingCharacters(in: .whitespaces).lowercased(), !value.isEmpty,
              !["und", "mul", "zxx", "mis", "unknown"].contains(value) else { return nil }
        return value.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init)
    }
}

private final class AudioSyncResampler {
    private var context: OpaquePointer?
    private var inputRate: Int32 = 0
    private var inputFormat: Int32 = -1
    private var inputChannels: Int32 = 0

    func convert(frame: UnsafeMutablePointer<AVFrame>) -> [Float]? {
        let rate = frame.pointee.sample_rate
        let format = frame.pointee.format
        let channels = frame.pointee.ch_layout.nb_channels
        guard rate > 0, channels > 0 else { return nil }
        if context == nil || rate != inputRate || format != inputFormat || channels != inputChannels {
            close()
            guard open(frame: frame) else { return nil }
            inputRate = rate
            inputFormat = format
            inputChannels = channels
        }
        let inputCount = frame.pointee.nb_samples
        let capacity = swr_get_out_samples(context, inputCount)
        guard capacity > 0, let extended = frame.pointee.extended_data else { return nil }
        var output = [Float](repeating: 0, count: Int(capacity))
        let produced: Int32 = output.withUnsafeMutableBytes { raw -> Int32 in
            var outputPointer: UnsafeMutablePointer<UInt8>? = raw.baseAddress?.assumingMemoryBound(to: UInt8.self)
            let input = UnsafeRawPointer(extended).assumingMemoryBound(to: UnsafePointer<UInt8>?.self)
            return swr_convert(context, &outputPointer, capacity, input, inputCount)
        }
        guard produced > 0 else { return nil }
        return Array(output.prefix(Int(produced)))
    }

    func close() {
        if context != nil { swr_free(&context) }
        context = nil
    }

    private func open(frame: UnsafeMutablePointer<AVFrame>) -> Bool {
        var outputLayout = AVChannelLayout()
        var inputLayout = AVChannelLayout()
        defer {
            av_channel_layout_uninit(&outputLayout)
            av_channel_layout_uninit(&inputLayout)
        }
        av_channel_layout_default(&outputLayout, 1)
        if frame.pointee.ch_layout.order != AV_CHANNEL_ORDER_UNSPEC {
            guard av_channel_layout_copy(&inputLayout, &frame.pointee.ch_layout) >= 0 else { return false }
        } else {
            av_channel_layout_default(&inputLayout, frame.pointee.ch_layout.nb_channels)
        }
        var created: OpaquePointer?
        let status = swr_alloc_set_opts2(
            &created,
            &outputLayout,
            AV_SAMPLE_FMT_FLT,
            audioSyncSampleRate,
            &inputLayout,
            AVSampleFormat(rawValue: frame.pointee.format),
            frame.pointee.sample_rate,
            0,
            nil
        )
        guard status >= 0, created != nil, swr_init(created) >= 0 else {
            swr_free(&created)
            return false
        }
        context = created
        return true
    }

    deinit {
        close()
    }
}

final class AudioSyncSherpaRecognizer: NSObject, AudioSyncNativeRecognizer {
    private let lock = NSLock()
    private var recognizer: OpaquePointer?

    init?(encoder: String, decoder: String, joiner: String, tokens: String, threads: Int32, provider: String) {
        let strings = [encoder, decoder, joiner, tokens, provider, "transducer", "greedy_search"].map { $0.withCString { strdup($0) } }
        defer { strings.forEach { free($0) } }
        var config = SherpaOnnxOfflineRecognizerConfig()
        config.feat_config.sample_rate = audioSyncSampleRate
        config.feat_config.feature_dim = 80
        config.model_config.transducer.encoder = UnsafePointer(strings[0])
        config.model_config.transducer.decoder = UnsafePointer(strings[1])
        config.model_config.transducer.joiner = UnsafePointer(strings[2])
        config.model_config.tokens = UnsafePointer(strings[3])
        config.model_config.num_threads = threads
        config.model_config.provider = UnsafePointer(strings[4])
        config.model_config.model_type = UnsafePointer(strings[5])
        config.decoding_method = UnsafePointer(strings[6])
        config.max_active_paths = 4
        guard let created = SherpaOnnxCreateOfflineRecognizer(&config) else { return nil }
        recognizer = created
        super.init()
    }

    func transcribe(samples: Data, frames: Int32) -> AudioSyncNativeTranscript {
        lock.lock()
        defer { lock.unlock() }
        let empty = AudioSyncNativeTranscript(tokens: [], timestamps: [])
        guard let recognizer, frames > 0, let stream = SherpaOnnxCreateOfflineStream(recognizer) else { return empty }
        defer { SherpaOnnxDestroyOfflineStream(stream) }
        samples.withUnsafeBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: Float.self) else { return }
            SherpaOnnxAcceptWaveformOffline(stream, audioSyncSampleRate, base, frames)
        }
        SherpaOnnxDecodeOfflineStream(recognizer, stream)
        guard let result = SherpaOnnxGetOfflineStreamResult(stream) else { return empty }
        defer { SherpaOnnxDestroyOfflineRecognizerResult(result) }
        let count = Int(result.pointee.count)
        var tokens: [String] = []
        var timestamps: [KotlinDouble] = []
        if let array = result.pointee.tokens_arr {
            for index in 0..<count {
                tokens.append(array[index].map { String(cString: $0) } ?? "")
            }
        }
        if let times = result.pointee.timestamps {
            for index in 0..<count {
                timestamps.append(KotlinDouble(value: Double(times[index])))
            }
        }
        return AudioSyncNativeTranscript(tokens: tokens, timestamps: timestamps)
    }

    func close() {
        lock.lock()
        defer { lock.unlock() }
        if let recognizer {
            SherpaOnnxDestroyOfflineRecognizer(recognizer)
        }
        recognizer = nil
    }

    deinit {
        if let recognizer {
            SherpaOnnxDestroyOfflineRecognizer(recognizer)
        }
    }
}

private final class AudioSyncModelDownload: NSObject, URLSessionDownloadDelegate {
    private let url: String
    private let destinationPath: String
    private let expectedSize: Int64
    private let sha256: String
    private let progress: any AudioSyncNativeDownloadProgress
    private let finished = DispatchSemaphore(value: 0)
    private var downloadedFile: URL?
    private var failure: String?
    private var lastReported: Int64 = 0

    init(url: String, destinationPath: String, expectedSize: Int64, sha256: String, progress: any AudioSyncNativeDownloadProgress) {
        self.url = url
        self.destinationPath = destinationPath
        self.expectedSize = expectedSize
        self.sha256 = sha256
        self.progress = progress
    }

    func run() -> String? {
        guard let source = URL(string: url) else { return "invalid model URL" }
        let fileManager = FileManager.default
        let destination = URL(fileURLWithPath: destinationPath)
        let directory = destination.deletingLastPathComponent()
        do {
            try fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
        } catch {
            return error.localizedDescription
        }
        let session = URLSession(configuration: .default, delegate: self, delegateQueue: nil)
        session.downloadTask(with: source).resume()
        finished.wait()
        session.finishTasksAndInvalidate()
        if let failure { return failure }
        guard let file = downloadedFile else { return "model download failed" }
        defer { try? fileManager.removeItem(at: file) }
        guard let handle = try? FileHandle(forReadingFrom: file) else { return "could not read the downloaded model file" }
        var hasher = SHA256()
        var size: Int64 = 0
        while true {
            let chunk = handle.readData(ofLength: 1 << 20)
            if chunk.isEmpty { break }
            size += Int64(chunk.count)
            hasher.update(data: chunk)
        }
        try? handle.close()
        guard size == expectedSize else { return "Model file size \(size) != \(expectedSize)" }
        let hash = hasher.finalize().map { String(format: "%02x", $0) }.joined()
        guard hash == sha256 else { return "Model file checksum mismatch" }
        do {
            if fileManager.fileExists(atPath: destination.path) {
                try fileManager.removeItem(at: destination)
            }
            try fileManager.moveItem(at: file, to: destination)
        } catch {
            return error.localizedDescription
        }
        var excluded = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? excluded.setResourceValues(values)
        progress.onBytes(written: size)
        return nil
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        if let response = downloadTask.response as? HTTPURLResponse, !(200..<300).contains(response.statusCode) {
            failure = "HTTP \(response.statusCode)"
            return
        }
        let copy = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        do {
            try FileManager.default.moveItem(at: location, to: copy)
            downloadedFile = copy
        } catch {
            failure = error.localizedDescription
        }
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        if totalBytesWritten > expectedSize {
            failure = "Model file exceeds expected size"
            downloadTask.cancel()
            return
        }
        if totalBytesWritten - lastReported >= 512 * 1_024 {
            lastReported = totalBytesWritten
            progress.onBytes(written: totalBytesWritten)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error, failure == nil {
            failure = error.localizedDescription
        }
        finished.signal()
    }
}

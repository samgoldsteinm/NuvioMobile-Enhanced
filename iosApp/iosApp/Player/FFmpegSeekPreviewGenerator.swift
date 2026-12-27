import AetherEngine
import ComposeApp
import CoreGraphics
import Foundation
import UIKit

// MARK: - Seek-bar preview frames (AetherEngine FrameExtractor)

/// Seek-bar thumbnails backed by AetherEngine's `FrameExtractor` (keyframe seek, VideoToolbox decode,
/// HDR/Dolby Vision tone-mapped to SDR stills). Progressive files (MKV/MP4/WebM/TS) are read directly
/// with HTTP range requests. HLS playlists are not accepted by the extractor's VOD path, so for those
/// the covering media segment is resolved from the playlist and its first keyframe is decoded instead.
final class FFmpegSeekPreviewGenerator: NSObject, NuvioSeekPreviewGenerator, @unchecked Sendable {
    private let url: String
    private let headers: [String: String]
    private let abortFlag = SeekPreviewAbortFlag()
    private let lock = NSLock()

    private static let jpegQuality: CGFloat = 0.82
    private static let decodeTimeout: TimeInterval = 20
    private static let cleanupQueue = DispatchQueue(label: "NuvioSeekPreviewCleanup", qos: .utility)

    private var extractor: FrameExtractor?
    private var didAttemptOpen = false
    private var openErrorMessage: String?
    private var lastErrorMessage: String?
    private var lastTimingNote: String?
    private var videoDescription: String?
    private var usingDirectLink = false
    private var inputURL: String?
    private var hlsPlaylist: SeekPreviewHlsPlaylist?
    private var hlsSegmentExtractors: [String: FrameExtractor] = [:]
    private var hlsSegmentOrder: [String] = []
    private static let maxCachedSegmentExtractors = 2
    private let waitLock = NSLock()
    private var activeWait: SeekPreviewWaitHandle?
    private let observerLock = NSLock()
    private var memoryWarningObserver: NSObjectProtocol?

    init(url: String, headers: [String: String]) {
        self.url = url
        self.headers = headers
        super.init()
        registerMemoryWarningObserver()
    }

    deinit {
        removeMemoryWarningObserver()
        releaseResources()
    }

    func frameJpeg(positionMs: Int64, maxWidth: Int32) -> Data? {
        lock.lock()
        defer {
            if abortFlag.isSet {
                releaseResources()
            }
            lock.unlock()
        }
        lastErrorMessage = nil
        lastTimingNote = nil
        guard !abortFlag.isSet else {
            lastErrorMessage = "cancelled"
            return nil
        }
        let callStart = Date()
        let opensNow = !didAttemptOpen
        guard openIfNeeded() else {
            lastErrorMessage = openErrorMessage ?? "stream could not be opened"
            return nil
        }
        guard !abortFlag.isSet else {
            lastErrorMessage = "cancelled"
            return nil
        }
        let afterOpen = Date()
        let width = max(16, Int(maxWidth))
        let seconds = Double(max(0, positionMs)) / 1000.0

        var image: CGImage?
        var stepNote = "keyframe decode"
        if let playlist = hlsPlaylist {
            guard let (segment, extractor) = hlsExtractor(for: seconds, playlist: playlist) else {
                lastErrorMessage = lastErrorMessage ?? "HLS segment unavailable"
                return nil
            }
            guard !abortFlag.isSet else {
                lastErrorMessage = "cancelled"
                return nil
            }
            stepNote = "HLS segment #\(segment.index) keyframe decode"
            image = runBlocking { await extractor.thumbnailOutcome(at: 0, maxWidth: width).image }
        } else if let extractor {
            image = runBlocking { await extractor.thumbnailOutcome(at: seconds, maxWidth: width).image }
        }
        let afterDecode = Date()
        guard let image else {
            lastErrorMessage = lastErrorMessage ?? (abortFlag.isSet ? "cancelled" : "no keyframe decoded")
            handleDirectLinkFailure()
            return nil
        }
        if videoDescription == nil {
            videoDescription = "\(image.width)x\(image.height) preview via AetherEngine"
                + (hlsPlaylist != nil ? " (HLS segments)" : "")
        }
        let data = autoreleasepool {
            UIImage(cgImage: image).jpegData(compressionQuality: Self.jpegQuality)
        }
        var parts: [String] = []
        if opensNow { parts.append("connect \(Self.ms(callStart, afterOpen)) ms") }
        parts.append("\(stepNote) \(Self.ms(afterOpen, afterDecode)) ms")
        parts.append("jpeg \(Self.ms(afterDecode, Date())) ms")
        parts.append(usingDirectLink ? "direct link" : "normal link")
        lastTimingNote = parts.joined(separator: ", ")
        if data == nil { lastErrorMessage = "frame conversion failed" }
        return data
    }

    func lastTimings() -> String? {
        lock.lock()
        defer { lock.unlock() }
        return lastTimingNote
    }

    func describe() -> String? {
        lock.lock()
        defer { lock.unlock() }
        guard let videoDescription else { return nil }
        return videoDescription + "; decoding on video chip (VideoToolbox)"
    }

    func lastError() -> String? {
        lock.lock()
        defer { lock.unlock() }
        return lastErrorMessage
    }

    func cancel() {
        abortFlag.set()
        cancelActiveWait()
    }

    func close() {
        abortFlag.set()
        removeMemoryWarningObserver()
        cancelActiveWait()
        if lock.try() {
            releaseResources()
            lock.unlock()
        } else {
            Self.cleanupQueue.async { [weak self] in
                guard let self else { return }
                self.lock.lock()
                self.releaseResources()
                self.lock.unlock()
            }
        }
    }

    // MARK: Opening

    private func openIfNeeded() -> Bool {
        if extractor != nil || hlsPlaylist != nil { return true }
        if didAttemptOpen { return false }
        didAttemptOpen = true

        let isRemote = URL(string: url).map { ["http", "https"].contains($0.scheme?.lowercased() ?? "") } ?? false
        var address = url
        if isRemote, let direct = SeekPreviewLinkResolver.shared.directURL(for: url, headers: headers) {
            address = direct
            usingDirectLink = true
        }
        inputURL = address

        let resolvedURL: URL
        if let parsed = URL(string: address), parsed.scheme != nil {
            resolvedURL = parsed
        } else {
            resolvedURL = URL(fileURLWithPath: address)
        }

        if isRemote, SeekPreviewHlsPlaylist.looksLikeHls(url: resolvedURL)
            || SeekPreviewLinkResolver.shared.contentType(for: url)?.contains("mpegurl") == true {
            switch SeekPreviewHlsPlaylist.load(url: resolvedURL, headers: headers) {
            case .success(let playlist):
                hlsPlaylist = playlist
                return true
            case .failure(let message):
                openErrorMessage = "HLS playlist: \(message)"
                return false
            }
        }

        extractor = FrameExtractor(url: resolvedURL, httpHeaders: isRemote ? headers : [:])
        return true
    }

    private func hlsExtractor(
        for seconds: Double,
        playlist: SeekPreviewHlsPlaylist
    ) -> (SeekPreviewHlsPlaylist.Segment, FrameExtractor)? {
        guard let segment = playlist.segment(covering: seconds) else {
            lastErrorMessage = "no HLS segment covers \(Int(seconds)) s"
            return nil
        }
        let key = segment.url.absoluteString
        if let cached = hlsSegmentExtractors[key] { return (segment, cached) }
        let extractor: FrameExtractor
        if let initURL = segment.initSectionURL {
            // fMP4 segments are only decodable with their init section in front of them.
            guard let initData = SeekPreviewHttp.fetch(initURL, headers: headers, range: segment.initByteRange),
                  let segmentData = SeekPreviewHttp.fetch(segment.url, headers: headers, range: segment.byteRange) else {
                lastErrorMessage = "HLS fMP4 segment download failed"
                return nil
            }
            var combined = initData
            combined.append(segmentData)
            extractor = FrameExtractor(reader: SeekPreviewMemoryReader(data: combined), formatHint: "mp4")
        } else if let range = segment.byteRange {
            guard let segmentData = SeekPreviewHttp.fetch(segment.url, headers: headers, range: range) else {
                lastErrorMessage = "HLS segment download failed"
                return nil
            }
            extractor = FrameExtractor(reader: SeekPreviewMemoryReader(data: segmentData), formatHint: "mpegts")
        } else {
            extractor = FrameExtractor(url: segment.url, httpHeaders: headers)
        }
        hlsSegmentExtractors[key] = extractor
        hlsSegmentOrder.append(key)
        while hlsSegmentOrder.count > Self.maxCachedSegmentExtractors {
            let evicted = hlsSegmentOrder.removeFirst()
            if let old = hlsSegmentExtractors.removeValue(forKey: evicted) {
                Task { await old.shutdown() }
            }
        }
        return (segment, extractor)
    }

    // MARK: Helpers

    private func runBlocking(_ work: @escaping @Sendable () async -> CGImage?) -> CGImage? {
        guard !abortFlag.isSet else { return nil }
        let waitHandle = SeekPreviewWaitHandle()
        let box = SeekPreviewImageBox()
        setActiveWait(waitHandle)
        defer { setActiveWait(nil) }
        if abortFlag.isSet {
            return nil
        }
        let task = Task<CGImage?, Never> {
            let image = await work()
            box.set(image)
            waitHandle.finish()
            return image
        }
        waitHandle.attach(task)
        if waitHandle.wait(timeout: .now() + Self.decodeTimeout) == .timedOut {
            waitHandle.cancel()
            lastErrorMessage = "timed out after \(Int(Self.decodeTimeout)) s"
            return nil
        }
        if abortFlag.isSet {
            return nil
        }
        return box.get()
    }

    private func setActiveWait(_ handle: SeekPreviewWaitHandle?) {
        waitLock.lock()
        activeWait = handle
        waitLock.unlock()
    }

    private func cancelActiveWait() {
        waitLock.lock()
        let handle = activeWait
        waitLock.unlock()
        handle?.cancel()
    }

    private func registerMemoryWarningObserver() {
        let token = NotificationCenter.default.addObserver(
            forName: UIApplication.didReceiveMemoryWarningNotification,
            object: nil,
            queue: nil
        ) { [weak self] _ in
            self?.handleMemoryWarning()
        }
        observerLock.lock()
        memoryWarningObserver = token
        observerLock.unlock()
    }

    private func removeMemoryWarningObserver() {
        observerLock.lock()
        let token = memoryWarningObserver
        memoryWarningObserver = nil
        observerLock.unlock()
        if let token {
            NotificationCenter.default.removeObserver(token)
        }
    }

    private func handleMemoryWarning() {
        if lock.try() {
            flushCachesLocked()
            lock.unlock()
        } else {
            Self.cleanupQueue.async { [weak self] in
                guard let self else { return }
                self.lock.lock()
                self.flushCachesLocked()
                self.lock.unlock()
            }
        }
    }

    private func flushCachesLocked() {
        if abortFlag.isSet {
            releaseResources()
            return
        }
        let extractors = Array(hlsSegmentExtractors.values) + (extractor.map { [$0] } ?? [])
        hlsSegmentExtractors = [:]
        hlsSegmentOrder = []
        extractor = nil
        if hlsPlaylist == nil {
            didAttemptOpen = false
        }
        for item in extractors {
            Task { await item.shutdown() }
        }
    }

    /// A direct link can expire (signed CDN address); forget it so the next picture
    /// reopens and looks it up again instead of failing over and over.
    private func handleDirectLinkFailure() {
        guard usingDirectLink, !abortFlag.isSet else { return }
        InAppLogBridge.shared.warn(
            tag: "Player/SeekPreview/Link",
            message: "direct link produced no picture (\(lastErrorMessage ?? "unknown")); will look it up again"
        )
        SeekPreviewLinkResolver.shared.forget(url)
        releaseResources()
        didAttemptOpen = false
        usingDirectLink = false
    }

    private static func ms(_ from: Date, _ to: Date) -> Int {
        Int((to.timeIntervalSince(from) * 1000).rounded())
    }

    private func releaseResources() {
        let extractors = Array(hlsSegmentExtractors.values) + (extractor.map { [$0] } ?? [])
        extractor = nil
        hlsSegmentExtractors = [:]
        hlsSegmentOrder = []
        hlsPlaylist = nil
        for item in extractors {
            Task { await item.shutdown() }
        }
    }
}

private final class SeekPreviewWaitHandle: @unchecked Sendable {
    private let semaphore = DispatchSemaphore(value: 0)
    private let lock = NSLock()
    private var signalled = false
    private var task: Task<CGImage?, Never>?

    func attach(_ task: Task<CGImage?, Never>) {
        lock.lock()
        let alreadyCancelled = signalled
        self.task = task
        lock.unlock()
        if alreadyCancelled {
            task.cancel()
        }
    }

    func finish() {
        lock.lock()
        let shouldSignal = !signalled
        signalled = true
        lock.unlock()
        if shouldSignal {
            semaphore.signal()
        }
    }

    func cancel() {
        lock.lock()
        let shouldSignal = !signalled
        signalled = true
        let activeTask = task
        lock.unlock()
        activeTask?.cancel()
        if shouldSignal {
            semaphore.signal()
        }
    }

    func wait(timeout: DispatchTime) -> DispatchTimeoutResult {
        semaphore.wait(timeout: timeout)
    }
}

private final class SeekPreviewImageBox: @unchecked Sendable {
    private let lock = NSLock()
    private var image: CGImage?
    func set(_ value: CGImage?) { lock.lock(); image = value; lock.unlock() }
    func get() -> CGImage? { lock.lock(); defer { lock.unlock() }; return image }
}

private final class SeekPreviewAbortFlag {
    private let lock = NSLock()
    private var value = false

    var isSet: Bool {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func set() {
        lock.lock()
        value = true
        lock.unlock()
    }
}

// MARK: - In-memory reader (HLS segments)

/// Serves an already downloaded HLS segment (plus fMP4 init section) to the FrameExtractor.
final class SeekPreviewMemoryReader: IOReader, @unchecked Sendable {
    private let data: Data
    private var position: Int = 0
    private let lock = NSLock()
    private static let avseekSize: Int32 = 0x10000

    init(data: Data) {
        self.data = data
    }

    func read(_ buffer: UnsafeMutablePointer<UInt8>?, size: Int32) -> Int32 {
        lock.lock()
        defer { lock.unlock() }
        guard let buffer, size > 0 else { return 0 }
        let remaining = data.count - position
        guard remaining > 0 else { return 0 }
        let count = min(Int(size), remaining)
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            buffer.update(from: base.advanced(by: position).assumingMemoryBound(to: UInt8.self), count: count)
        }
        position += count
        return Int32(count)
    }

    func seek(offset: Int64, whence: Int32) -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        if whence & Self.avseekSize != 0 { return Int64(data.count) }
        let target: Int64
        switch whence & 0xFF {
        case 0: target = offset // SEEK_SET
        case 1: target = Int64(position) + offset // SEEK_CUR
        case 2: target = Int64(data.count) + offset // SEEK_END
        default: return -1
        }
        guard target >= 0, target <= Int64(data.count) else { return -1 }
        position = Int(target)
        return target
    }

    func close() {}
    func cancel() {}

    func makeIndependentReader() -> IOReader? {
        SeekPreviewMemoryReader(data: data)
    }

    var discImageProbeEnabled: Bool { false }
}

// MARK: - HLS playlist (seek previews)

struct SeekPreviewHlsPlaylist {
    struct Segment {
        let index: Int
        let start: Double
        let duration: Double
        let url: URL
        let byteRange: ClosedRange<Int64>?
        let initSectionURL: URL?
        let initByteRange: ClosedRange<Int64>?
    }

    enum LoadResult {
        case success(SeekPreviewHlsPlaylist)
        case failure(String)
    }

    let segments: [Segment]

    static func looksLikeHls(url: URL) -> Bool {
        url.pathExtension.lowercased() == "m3u8" || url.absoluteString.lowercased().contains(".m3u8")
    }

    func segment(covering seconds: Double) -> Segment? {
        guard !segments.isEmpty else { return nil }
        if let hit = segments.last(where: { $0.start <= seconds }) { return hit }
        return segments.first
    }

    static func load(url: URL, headers: [String: String], depth: Int = 0) -> LoadResult {
        guard depth < 3 else { return .failure("too many nested playlists") }
        guard let data = SeekPreviewHttp.fetch(url, headers: headers, range: nil),
              let text = String(data: data, encoding: .utf8) else {
            return .failure("download failed")
        }
        guard text.hasPrefix("#EXTM3U") || text.contains("#EXTM3U") else {
            return .failure("not an HLS playlist")
        }
        let lines = text.components(separatedBy: .newlines).map { $0.trimmingCharacters(in: .whitespaces) }
        if lines.contains(where: { $0.hasPrefix("#EXT-X-STREAM-INF") }) {
            // Master playlist: pick the lowest-bandwidth video variant (thumbnails only need a small picture).
            var best: (bandwidth: Int, url: URL)?
            var pendingBandwidth: Int?
            for line in lines {
                if line.hasPrefix("#EXT-X-STREAM-INF") {
                    pendingBandwidth = attribute("BANDWIDTH", in: line).flatMap { Int($0) } ?? Int.max
                } else if let bandwidth = pendingBandwidth, !line.isEmpty, !line.hasPrefix("#") {
                    if let variant = URL(string: line, relativeTo: url)?.absoluteURL,
                       best == nil || bandwidth < best!.bandwidth {
                        best = (bandwidth, variant)
                    }
                    pendingBandwidth = nil
                }
            }
            guard let best else { return .failure("no variants") }
            return load(url: best.url, headers: headers, depth: depth + 1)
        }

        var segments: [Segment] = []
        var cursor = 0.0
        var pendingDuration: Double?
        var pendingRange: ClosedRange<Int64>?
        var lastRangeEnd: Int64 = 0
        var initURL: URL?
        var initRange: ClosedRange<Int64>?
        for line in lines {
            if line.hasPrefix("#EXT-X-KEY"), let method = attribute("METHOD", in: line), method != "NONE" {
                return .failure("encrypted HLS (\(method)) previews unsupported")
            } else if line.hasPrefix("#EXT-X-MAP") {
                if let uri = attribute("URI", in: line) {
                    initURL = URL(string: uri, relativeTo: url)?.absoluteURL
                }
                initRange = attribute("BYTERANGE", in: line).flatMap { parseRange($0, previousEnd: 0) }
            } else if line.hasPrefix("#EXTINF:") {
                let value = line.dropFirst("#EXTINF:".count).split(separator: ",").first.map(String.init) ?? ""
                pendingDuration = Double(value)
            } else if line.hasPrefix("#EXT-X-BYTERANGE:") {
                let value = String(line.dropFirst("#EXT-X-BYTERANGE:".count))
                pendingRange = parseRange(value, previousEnd: lastRangeEnd)
            } else if let duration = pendingDuration, !line.isEmpty, !line.hasPrefix("#") {
                if let segmentURL = URL(string: line, relativeTo: url)?.absoluteURL {
                    segments.append(Segment(
                        index: segments.count,
                        start: cursor,
                        duration: duration,
                        url: segmentURL,
                        byteRange: pendingRange,
                        initSectionURL: initURL,
                        initByteRange: initRange
                    ))
                }
                if let range = pendingRange { lastRangeEnd = range.upperBound + 1 }
                cursor += duration
                pendingDuration = nil
                pendingRange = nil
            }
        }
        guard !segments.isEmpty else { return .failure("no segments") }
        return .success(SeekPreviewHlsPlaylist(segments: segments))
    }

    private static func attribute(_ name: String, in line: String) -> String? {
        guard let colon = line.firstIndex(of: ":") else { return nil }
        let body = line[line.index(after: colon)...]
        var key = ""
        var value = ""
        var readingValue = false
        var quoted = false
        func matches() -> String? { key.trimmingCharacters(in: .whitespaces) == name ? value : nil }
        for char in body {
            if readingValue {
                if char == "\"" { quoted.toggle(); continue }
                if char == "," && !quoted {
                    if let hit = matches() { return hit }
                    key = ""; value = ""; readingValue = false
                    continue
                }
                value.append(char)
            } else if char == "=" {
                readingValue = true
            } else {
                key.append(char)
            }
        }
        return readingValue ? matches() : nil
    }

    /// `length[@offset]` -> closed byte range.
    private static func parseRange(_ value: String, previousEnd: Int64) -> ClosedRange<Int64>? {
        let parts = value.split(separator: "@")
        guard let length = Int64(parts.first ?? ""), length > 0 else { return nil }
        let offset = parts.count > 1 ? (Int64(parts[1]) ?? previousEnd) : previousEnd
        return offset...(offset + length - 1)
    }
}

enum SeekPreviewHttp {
    static func fetch(_ url: URL, headers: [String: String], range: ClosedRange<Int64>?) -> Data? {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 12)
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
        if let range {
            request.setValue("bytes=\(range.lowerBound)-\(range.upperBound)", forHTTPHeaderField: "Range")
        }
        let semaphore = DispatchSemaphore(value: 0)
        let box = SeekPreviewDataBox()
        let task = URLSession.shared.dataTask(with: request) { data, response, _ in
            if let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) {
                box.data = data
            }
            semaphore.signal()
        }
        task.resume()
        if semaphore.wait(timeout: .now() + 14) == .timedOut {
            task.cancel()
            return nil
        }
        return box.data
    }
}

private final class SeekPreviewDataBox: @unchecked Sendable {
    var data: Data?
}

// MARK: - Resolve the addon link once

/// Many addon links forward ("302") to a debrid or CDN server. Asking once where the file really is
/// (headers only, the body is cancelled) and sharing the answer between picture-makers for 30 minutes
/// saves a connection per seek-bar picture. Only server names are logged: the links can contain account keys.
final class SeekPreviewLinkResolver {
    static let shared = SeekPreviewLinkResolver()
    private static let lifetime: TimeInterval = 30 * 60
    private let lock = NSLock()
    private var cache: [String: (direct: String?, contentType: String?, at: Date)] = [:]

    /// The direct address [original] forwards to, or nil when it doesn't forward (or the check failed).
    func directURL(for original: String, headers: [String: String]) -> String? {
        guard let originalURL = URL(string: original),
              let scheme = originalURL.scheme?.lowercased(), scheme == "http" || scheme == "https" else {
            return nil
        }
        // One check at a time: the other picture-makers wait here and reuse the answer.
        lock.lock()
        defer { lock.unlock() }
        if let hit = cache[original], Date().timeIntervalSince(hit.at) < Self.lifetime {
            return hit.direct
        }
        let started = Date()
        let (finalURL, status, contentType) = Self.lookUp(originalURL, headers: headers)
        let took = Int((Date().timeIntervalSince(started) * 1000).rounded())
        let from = originalURL.host ?? "?"
        var direct: String?
        if let finalURL, finalURL.absoluteString != original, finalURL.host != nil {
            direct = finalURL.absoluteString
        }
        cache[original] = (direct, contentType, Date())
        if let direct, let to = URL(string: direct)?.host {
            InAppLogBridge.shared.info(
                tag: "Player/SeekPreview/Link",
                message: "link resolved once in \(took) ms: \(from) -> \(to) direct (every picture skips \(from))"
            )
        } else if finalURL != nil {
            InAppLogBridge.shared.info(
                tag: "Player/SeekPreview/Link",
                message: "link checked in \(took) ms: \(from) serves the file itself (nothing to skip)"
            )
        } else {
            InAppLogBridge.shared.warn(
                tag: "Player/SeekPreview/Link",
                message: "link check failed after \(took) ms (\(status)); using the normal link"
            )
        }
        return direct
    }

    /// Lower-cased Content-Type seen by the last successful check of [original], if any.
    func contentType(for original: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return cache[original]?.contentType
    }

    func forget(_ original: String) {
        lock.lock()
        cache[original] = nil
        lock.unlock()
    }

    private static func lookUp(_ url: URL, headers: [String: String]) -> (URL?, String, String?) {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
        request.httpMethod = "GET"
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
        request.setValue("bytes=0-0", forHTTPHeaderField: "Range")
        let catcher = SeekPreviewResponseCatcher()
        let session = URLSession(configuration: .ephemeral, delegate: catcher, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        session.dataTask(with: request).resume()
        guard catcher.done.wait(timeout: .now() + 9) == .success else { return (nil, "timed out", nil) }
        guard let response = catcher.response as? HTTPURLResponse else {
            return (nil, catcher.errorText ?? "no answer", nil)
        }
        guard (200..<300).contains(response.statusCode) else { return (nil, "HTTP \(response.statusCode)", nil) }
        let contentType = (response.value(forHTTPHeaderField: "Content-Type"))?.lowercased()
        return (response.url, "HTTP \(response.statusCode)", contentType)
    }
}

/// Takes the first response's headers (after any forwarding) and cancels the body.
private final class SeekPreviewResponseCatcher: NSObject, URLSessionDataDelegate {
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

final class FFmpegSeekPreviewGeneratorCreator: NSObject, NuvioSeekPreviewGeneratorCreator {
    func createGenerator(url: String, headers: [String: String]) -> (any NuvioSeekPreviewGenerator)? {
        FFmpegSeekPreviewGenerator(url: url, headers: headers)
    }
}

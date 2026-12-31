import ComposeApp
import CryptoKit
import Foundation
import MpvMedia
import Network
import SherpaOnnxC

private let audioSyncSampleRate: Int32 = 16_000

enum AudioSyncNativeRegistration {
    static func register() {
        AudioSyncNativeRegistry.shared.register(bridge: AudioSyncNativeBridgeImpl())
    }
}

final class AudioSyncNativeBridgeImpl: NSObject, AudioSyncNativeBridge {
    private let monitor = NWPathMonitor()
    private let monitorQueue = DispatchQueue(label: "NuvioAudioSyncNetwork")
    private let pathLock = NSLock()
    private var unmetered = false

    override init() {
        super.init()
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            self.pathLock.lock()
            self.unmetered = path.status == .satisfied && !path.isExpensive && !path.isConstrained
            self.pathLock.unlock()
        }
        monitor.start(queue: monitorQueue)
    }

    func isNetworkUnmetered() -> Bool {
        pathLock.lock()
        defer { pathLock.unlock() }
        return unmetered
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
        let result = AudioSyncSpotDecoder(url: url, headers: headers, audioLanguage: audioLanguage).read(
            spotsMs: spotsMs.map { $0.int64Value },
            spotMs: spotMs,
            targetBytes: targetBytes,
            maxBytes: maxBytes,
            minSpotMs: minSpotMs,
            sink: AudioSyncSpotSink(
                isCancelled: { sink.isCancelled() },
                onPcm: { sink.onPcm(samples: $0, frames: $1, sampleRate: $2, timeUs: $3) },
                onSpotEnd: { sink.onSpotEnd() }
            )
        )
        return AudioSyncNativeSpotResult(sampled: result.sampled, bytes: result.bytes, failure: result.failure)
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

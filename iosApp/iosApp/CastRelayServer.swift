import Darwin
import Foundation
import Network

/// LAN HTTP relay for Google Cast receivers on iOS (mirrors Android's `CastRelay`).
///
/// Serves `http://<iphone-lan-ipv4>:<port>/c/<token>` so a Chromecast on the same Wi-Fi can stream:
/// - YouTube `googlevideo.com` URLs (using the iPhone's proxied/WireGuard URLSession, minting client headers,
///   and bounded 2 MiB byte-range chunks to prevent 403s and open-ended ~15 KB/s throttling),
/// - Lossless / addon streams requiring custom HTTP headers (using direct WireGuard-bypass URLSession),
/// - Downloaded local audio files (`file://`) directly off the iPhone's storage, and
/// - Tidal / long-stream HLS playlists (`TidalHlsServer.shared`), bridged from loopback onto LAN.
final class CastRelayServer {
    static let shared = CastRelayServer()

    private enum Source {
        case remote(url: URL, headers: [String: String], mimeType: String, totalLength: Int64?)
        case localFile(url: URL, mimeType: String)
        case tidalHls(playlistId: String)
    }

    private let queue = DispatchQueue(label: "laya.cast-relay")
    private var listener: NWListener?
    private var port: UInt16?
    private var targets: [String: Source] = [:]
    private var targetOrder: [String] = []
    private var activeTasks: [ObjectIdentifier: URLSessionTask] = [:]

    private lazy var proxiedSession: URLSession = makeSession(bypassWireGuard: false)
    private lazy var directSession: URLSession = makeSession(bypassWireGuard: true)

    private func makeSession(bypassWireGuard: Bool) -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 25
        config.timeoutIntervalForResource = 120
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        if bypassWireGuard {
            config.httpAdditionalHeaders = ["X-Manychord-Bypass-WireGuard": "1"]
        }
        return URLSession(configuration: config)
    }

    func start() {
        queue.async { self.startIfNeeded() }
    }

    private func startIfNeeded() {
        if listener != nil, port != nil { return }
        if listener == nil {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            guard let listener = try? NWListener(using: params) else { return }
            self.listener = listener
            listener.stateUpdateHandler = { [weak self, weak listener] state in
                guard let self, let listener else { return }
                switch state {
                case .ready:
                    self.port = listener.port?.rawValue
                case .failed, .cancelled:
                    self.port = nil
                    self.listener = nil
                default:
                    break
                }
            }
            listener.newConnectionHandler = { [weak self] conn in self?.accept(conn) }
            listener.start(queue: queue)
        }
    }

    private func ensureListeningPort() -> UInt16? {
        if let port = queue.sync(execute: { () -> UInt16? in
            startIfNeeded()
            return self.port
        }) {
            return port
        }
        // Wait briefly on first registration for NWListener to reach .ready.
        for _ in 0..<25 {
            usleep(10_000)
            if let port = queue.sync(execute: { self.port }) { return port }
        }
        return nil
    }

    /// Registers a stream (remote URL, `file://` download, or loopback `TidalHlsServer` playlist)
    /// and returns a LAN URL + MIME type reachable by a Chromecast receiver on the same Wi-Fi.
    func register(url rawUrl: String, headers: [String: String], mimeType: String) -> (url: String, mimeType: String)? {
        guard let host = Self.lanIPv4Address(),
              let listenPort = ensureListeningPort(),
              let parsed = URL(string: rawUrl) else {
            return nil
        }

        // Case 1: Loopback HLS served by TidalHlsServer (`http://127.0.0.1:<p>/tidal/<id>/playlist.m3u8`).
        if parsed.scheme == "http", parsed.host == "127.0.0.1", parsed.lastPathComponent == "playlist.m3u8" {
            let parts = parsed.pathComponents
            if let tidalIdx = parts.firstIndex(of: "tidal"), tidalIdx + 1 < parts.count {
                let playlistId = parts[tidalIdx + 1]
                let token = storeTarget(.tidalHls(playlistId: playlistId))
                return ("http://\(host):\(listenPort)/c/\(token)/playlist.m3u8", "application/x-mpegurl")
            }
        }

        // Case 2: Local downloaded audio file (`file://...`).
        if parsed.isFileURL {
            guard FileManager.default.fileExists(atPath: parsed.path) else { return nil }
            let token = storeTarget(.localFile(url: parsed, mimeType: mimeType))
            return ("http://\(host):\(listenPort)/c/\(token)", mimeType)
        }

        // Case 3: Remote HTTP(S) stream (YouTube, Qobuz, JioSaavn, Addons).
        guard parsed.scheme == "http" || parsed.scheme == "https" else { return nil }
        let clen = URLComponents(url: parsed, resolvingAgainstBaseURL: false)?
            .queryItems?
            .first(where: { $0.name == "clen" })?
            .value
            .flatMap(Int64.init)
        let resolvedMime = URLComponents(url: parsed, resolvingAgainstBaseURL: false)?
            .queryItems?
            .first(where: { $0.name == "mime" })?
            .value ?? mimeType
        let token = storeTarget(.remote(url: parsed, headers: headers, mimeType: resolvedMime, totalLength: clen))
        return ("http://\(host):\(listenPort)/c/\(token)", resolvedMime)
    }

    private func storeTarget(_ source: Source) -> String {
        var bytes = [UInt8](repeating: 0, count: 16)
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        let token = bytes.map { String(format: "%02x", $0) }.joined()
        queue.sync {
            targets[token] = source
            targetOrder.append(token)
            if targetOrder.count > 64 {
                targets.removeValue(forKey: targetOrder.removeFirst())
            }
        }
        return token
    }

    // MARK: - Connection handling

    private func accept(_ connection: NWConnection) {
        if !Self.isAllowedPeer(connection.endpoint) {
            connection.cancel()
            return
        }
        let key = ObjectIdentifier(connection)
        connection.stateUpdateHandler = { [weak self] state in
            switch state {
            case .failed, .cancelled:
                self?.activeTasks.removeValue(forKey: key)?.cancel()
            default:
                break
            }
        }
        connection.start(queue: queue)
        readRequest(connection, accumulated: Data())
    }

    private func readRequest(_ connection: NWConnection, accumulated: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, complete, error in
            guard let self, error == nil, let data else {
                connection.cancel()
                return
            }
            var buffer = accumulated
            buffer.append(data)
            if buffer.count > 16384 {
                self.sendSimple(connection, status: "400 Bad Request")
                return
            }
            if let end = buffer.range(of: Data("\r\n\r\n".utf8)) {
                let headerText = String(decoding: buffer[..<end.lowerBound], as: UTF8.self)
                self.handleRequest(connection, rawRequest: headerText)
            } else if complete {
                connection.cancel()
            } else {
                self.readRequest(connection, accumulated: buffer)
            }
        }
    }

    private func handleRequest(_ connection: NWConnection, rawRequest: String) {
        let lines = rawRequest.components(separatedBy: "\r\n")
        guard let requestLine = lines.first else {
            sendSimple(connection, status: "400 Bad Request")
            return
        }
        let parts = requestLine.split(separator: " ")
        guard parts.count >= 2 else {
            sendSimple(connection, status: "400 Bad Request")
            return
        }
        let method = parts[0].uppercased()
        if method == "OPTIONS" {
            let cors = "HTTP/1.1 204 No Content\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Range, Content-Type\r\n" +
                "Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Type\r\n" +
                "Connection: close\r\n\r\n"
            connection.send(content: Data(cors.utf8), completion: .contentProcessed { _ in connection.cancel() })
            return
        }
        guard method == "GET" || method == "HEAD" else {
            sendSimple(connection, status: "405 Method Not Allowed")
            return
        }
        let isHead = (method == "HEAD")
        let rawPath = String(parts[1]).split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
        let segments = rawPath.split(separator: "/").map(String.init)
        guard segments.count >= 2, segments[0] == "c", let target = targets[segments[1]] else {
            sendSimple(connection, status: "404 Not Found")
            return
        }
        let rangeHeader = lines.dropFirst()
            .first(where: { $0.lowercased().hasPrefix("range:") })
            .map { String($0.dropFirst(6)).trimmingCharacters(in: .whitespaces) }

        switch target {
        case .localFile(let fileUrl, let mimeType):
            serveLocalFile(connection, fileUrl: fileUrl, mimeType: mimeType, rangeHeader: rangeHeader, isHead: isHead)
        case .tidalHls(let playlistId):
            let subFile = segments.count >= 3 ? segments[2] : "playlist.m3u8"
            serveTidalHls(connection, playlistId: playlistId, file: subFile, rangeHeader: rangeHeader, isHead: isHead)
        case .remote(let url, let headers, let mimeType, let totalLength):
            if let totalLength, totalLength > 0, Self.isYouTubeMediaHost(url.host) {
                serveChunkedYouTube(connection, url: url, headers: headers, mimeType: mimeType, total: totalLength, rangeHeader: rangeHeader, isHead: isHead)
            } else {
                serveRemotePassthrough(connection, url: url, headers: headers, mimeType: mimeType, rangeHeader: rangeHeader, isHead: isHead)
            }
        }
    }

    // MARK: - Local file serving

    private func serveLocalFile(_ connection: NWConnection, fileUrl: URL, mimeType: String, rangeHeader: String?, isHead: Bool) {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: fileUrl.path),
              let totalNum = attrs[.size] as? NSNumber else {
            sendSimple(connection, status: "404 Not Found")
            return
        }
        let total = totalNum.int64Value
        guard total > 0 else {
            sendSimple(connection, status: "404 Not Found")
            return
        }
        let parsedRange = Self.parseRange(rangeHeader, total: total)
        if rangeHeader != nil && parsedRange == nil {
            let err = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(total)\r\nContent-Length: 0\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
            connection.send(content: Data(err.utf8), completion: .contentProcessed { _ in connection.cancel() })
            return
        }
        let start = parsedRange?.start ?? 0
        let end = parsedRange?.end ?? (total - 1)
        let length = end - start + 1

        var header = parsedRange != nil ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n"
        header += "Content-Type: \(mimeType)\r\n"
        header += "Content-Length: \(length)\r\n"
        header += "Accept-Ranges: bytes\r\n"
        if parsedRange != nil { header += "Content-Range: bytes \(start)-\(end)/\(total)\r\n" }
        header += Self.corsTail

        if isHead {
            connection.send(content: Data(header.utf8), completion: .contentProcessed { _ in connection.cancel() })
            return
        }
        guard let handle = try? FileHandle(forReadingFrom: fileUrl) else {
            sendSimple(connection, status: "500 Internal Server Error")
            return
        }
        try? handle.seek(toOffset: UInt64(start))
        connection.send(content: Data(header.utf8), completion: .contentProcessed { [weak self] err in
            guard let self, err == nil else {
                try? handle.close()
                connection.cancel()
                return
            }
            self.streamFileChunk(connection, handle: handle, remaining: length)
        })
    }

    private func streamFileChunk(_ connection: NWConnection, handle: FileHandle, remaining: Int64) {
        if remaining <= 0 {
            try? handle.close()
            connection.send(content: nil, isComplete: true, completion: .contentProcessed { _ in connection.cancel() })
            return
        }
        let chunk = Int(min(65536, remaining))
        guard let data = try? handle.read(upToCount: chunk), !data.isEmpty else {
            try? handle.close()
            connection.cancel()
            return
        }
        connection.send(content: data, completion: .contentProcessed { [weak self] err in
            guard let self, err == nil else {
                try? handle.close()
                connection.cancel()
                return
            }
            self.queue.async {
                self.streamFileChunk(connection, handle: handle, remaining: remaining - Int64(data.count))
            }
        })
    }

    // MARK: - Tidal HLS loopback bridge

    private func serveTidalHls(_ connection: NWConnection, playlistId: String, file: String, rangeHeader: String?, isHead: Bool) {
        guard let loopbackUrl = TidalHlsServer.shared.loopbackUrl(playlistId: playlistId, file: file) else {
            sendSimple(connection, status: "404 Not Found")
            return
        }
        var req = URLRequest(url: loopbackUrl)
        req.httpMethod = isHead ? "HEAD" : "GET"
        if let rangeHeader { req.setValue(rangeHeader, forHTTPHeaderField: "Range") }
        let key = ObjectIdentifier(connection)
        let task = directSession.dataTask(with: req) { [weak self] data, response, _ in
            guard let self else { return }
            self.queue.async {
                self.activeTasks.removeValue(forKey: key)
                guard let http = response as? HTTPURLResponse, [200, 206].contains(http.statusCode) else {
                    self.sendSimple(connection, status: "502 Bad Gateway")
                    return
                }
                let body = data ?? Data()
                let status = http.statusCode == 206 ? "206 Partial Content" : "200 OK"
                let mime = file.hasSuffix(".m3u8") ? "application/x-mpegurl" : (http.value(forHTTPHeaderField: "Content-Type") ?? "audio/mp4")
                let len = isHead && http.expectedContentLength >= 0 ? http.expectedContentLength : Int64(body.count)
                var header = "HTTP/1.1 \(status)\r\nContent-Type: \(mime)\r\nContent-Length: \(len)\r\nAccept-Ranges: bytes\r\n"
                if let cr = http.value(forHTTPHeaderField: "Content-Range") { header += "Content-Range: \(cr)\r\n" }
                header += Self.corsTail
                var payload = Data(header.utf8)
                if !isHead { payload.append(body) }
                connection.send(content: payload, completion: .contentProcessed { _ in connection.cancel() })
            }
        }
        activeTasks[key] = task
        task.resume()
    }

    // MARK: - Bounded-chunk YouTube media streaming

    private func serveChunkedYouTube(
        _ connection: NWConnection,
        url: URL,
        headers: [String: String],
        mimeType: String,
        total: Int64,
        rangeHeader: String?,
        isHead: Bool
    ) {
        let parsedRange = Self.parseRange(rangeHeader, total: total)
        if rangeHeader != nil && parsedRange == nil {
            let err = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(total)\r\nContent-Length: 0\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
            connection.send(content: Data(err.utf8), completion: .contentProcessed { _ in connection.cancel() })
            return
        }
        let start = parsedRange?.start ?? 0
        let end = parsedRange?.end ?? (total - 1)
        let totalSpan = end - start + 1
        let chunkSize: Int64 = 2 * 1024 * 1024 // 2 MiB bounded range avoids googlevideo trickle throttling

        fetchYouTubeChunk(
            connection: connection,
            url: url,
            headers: headers,
            mimeType: mimeType,
            totalFileBytes: total,
            rangeStart: start,
            rangeEnd: end,
            totalSpan: totalSpan,
            isRangeRequest: parsedRange != nil,
            cursor: start,
            chunkSize: chunkSize,
            isHead: isHead,
            headerSent: false
        )
    }

    private func fetchYouTubeChunk(
        connection: NWConnection,
        url: URL,
        headers: [String: String],
        mimeType: String,
        totalFileBytes: Int64,
        rangeStart: Int64,
        rangeEnd: Int64,
        totalSpan: Int64,
        isRangeRequest: Bool,
        cursor: Int64,
        chunkSize: Int64,
        isHead: Bool,
        headerSent: Bool
    ) {
        if cursor > rangeEnd {
            connection.send(content: nil, isComplete: true, completion: .contentProcessed { _ in connection.cancel() })
            return
        }
        let chunkEnd = min(rangeEnd, cursor + chunkSize - 1)
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        for (k, v) in headers where k.lowercased() != "range" {
            req.setValue(v, forHTTPHeaderField: k)
        }
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        req.setValue("bytes=\(cursor)-\(chunkEnd)", forHTTPHeaderField: "Range")

        let key = ObjectIdentifier(connection)
        let expectedBytes = Int(chunkEnd - cursor + 1)
        let task = proxiedSession.dataTask(with: req) { [weak self] data, response, _ in
            guard let self else { return }
            self.queue.async {
                self.activeTasks.removeValue(forKey: key)
                guard let http = response as? HTTPURLResponse, [200, 206].contains(http.statusCode), let data else {
                    if !headerSent {
                        let code = (response as? HTTPURLResponse)?.statusCode ?? 502
                        self.sendSimple(connection, status: "\(code) Bad Gateway")
                    } else {
                        connection.cancel()
                    }
                    return
                }
                let slice = data.count > expectedBytes ? data.prefix(expectedBytes) : data
                if slice.isEmpty && !isHead {
                    connection.cancel()
                    return
                }
                var outbound = Data()
                if !headerSent {
                    let status = isRangeRequest ? "206 Partial Content" : "200 OK"
                    let ct = http.value(forHTTPHeaderField: "Content-Type") ?? mimeType
                    var head = "HTTP/1.1 \(status)\r\n"
                    head += "Content-Type: \(ct)\r\n"
                    head += "Content-Length: \(totalSpan)\r\n"
                    head += "Accept-Ranges: bytes\r\n"
                    if isRangeRequest {
                        head += "Content-Range: bytes \(rangeStart)-\(rangeEnd)/\(totalFileBytes)\r\n"
                    }
                    head += Self.corsTail
                    outbound.append(Data(head.utf8))
                    if isHead {
                        connection.send(content: outbound, completion: .contentProcessed { _ in connection.cancel() })
                        return
                    }
                }
                outbound.append(slice)
                let nextCursor = cursor + Int64(slice.count)
                connection.send(content: outbound, completion: .contentProcessed { [weak self] err in
                    guard let self, err == nil else {
                        connection.cancel()
                        return
                    }
                    self.queue.async {
                        self.fetchYouTubeChunk(
                            connection: connection,
                            url: url,
                            headers: headers,
                            mimeType: mimeType,
                            totalFileBytes: totalFileBytes,
                            rangeStart: rangeStart,
                            rangeEnd: rangeEnd,
                            totalSpan: totalSpan,
                            isRangeRequest: isRangeRequest,
                            cursor: nextCursor,
                            chunkSize: chunkSize,
                            isHead: false,
                            headerSent: true
                        )
                    }
                })
            }
        }
        activeTasks[key] = task
        task.resume()
    }

    // MARK: - Remote passthrough streaming (FLAC / Qobuz / JioSaavn / Addons)

    private final class StreamForwarder: NSObject, URLSessionDataDelegate {
        private let connection: NWConnection
        private let queue: DispatchQueue
        private let fallbackMime: String
        private let isHead: Bool
        private let onDone: () -> Void
        private var headerSent = false

        init(connection: NWConnection, queue: DispatchQueue, fallbackMime: String, isHead: Bool, onDone: @escaping () -> Void) {
            self.connection = connection
            self.queue = queue
            self.fallbackMime = fallbackMime
            self.isHead = isHead
            self.onDone = onDone
        }

        func urlSession(
            _ session: URLSession,
            dataTask: URLSessionDataTask,
            didReceive response: URLResponse,
            completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
        ) {
            guard let http = response as? HTTPURLResponse else {
                completionHandler(.cancel)
                queue.async {
                    self.onDone()
                    self.connection.cancel()
                }
                return
            }
            headerSent = true
            var head = "HTTP/1.1 \(http.statusCode) \(HTTPURLResponse.localizedString(forStatusCode: http.statusCode))\r\n"
            let ct = http.value(forHTTPHeaderField: "Content-Type") ?? fallbackMime
            head += "Content-Type: \(ct)\r\n"
            if let cl = http.value(forHTTPHeaderField: "Content-Length") {
                head += "Content-Length: \(cl)\r\n"
            } else if http.expectedContentLength > 0 {
                head += "Content-Length: \(http.expectedContentLength)\r\n"
            }
            if let cr = http.value(forHTTPHeaderField: "Content-Range") {
                head += "Content-Range: \(cr)\r\n"
            }
            head += "Accept-Ranges: \(http.value(forHTTPHeaderField: "Accept-Ranges") ?? "bytes")\r\n"
            head += CastRelayServer.corsTail

            if isHead {
                completionHandler(.cancel)
                connection.send(content: Data(head.utf8), completion: .contentProcessed { _ in
                    self.queue.async { self.onDone() }
                    self.connection.cancel()
                })
                return
            }
            connection.send(content: Data(head.utf8), completion: .contentProcessed { err in
                if err != nil {
                    dataTask.cancel()
                    self.connection.cancel()
                }
            })
            completionHandler(.allow)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            guard !isHead, !data.isEmpty else { return }
            dataTask.suspend()
            connection.send(content: data, completion: .contentProcessed { err in
                if err != nil {
                    dataTask.cancel()
                    self.connection.cancel()
                } else {
                    dataTask.resume()
                }
            })
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            queue.async {
                self.onDone()
                if !self.headerSent {
                    let msg = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                    self.connection.send(content: Data(msg.utf8), completion: .contentProcessed { _ in self.connection.cancel() })
                } else if !self.isHead {
                    self.connection.send(content: nil, isComplete: true, completion: .contentProcessed { _ in self.connection.cancel() })
                }
                session.finishTasksAndInvalidate()
            }
        }
    }

    private func serveRemotePassthrough(
        _ connection: NWConnection,
        url: URL,
        headers: [String: String],
        mimeType: String,
        rangeHeader: String?,
        isHead: Bool
    ) {
        var req = URLRequest(url: url)
        req.httpMethod = isHead ? "HEAD" : "GET"
        for (k, v) in headers where k.lowercased() != "range" {
            req.setValue(v, forHTTPHeaderField: k)
        }
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        if let rangeHeader { req.setValue(rangeHeader, forHTTPHeaderField: "Range") }

        let bypassWg = !Self.isYouTubeMediaHost(url.host)
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 25
        config.timeoutIntervalForResource = 600
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        if bypassWg {
            config.httpAdditionalHeaders = ["X-Manychord-Bypass-WireGuard": "1"]
        }
        let key = ObjectIdentifier(connection)
        let delegate = StreamForwarder(connection: connection, queue: queue, fallbackMime: mimeType, isHead: isHead) { [weak self] in
            self?.activeTasks.removeValue(forKey: key)
        }
        let streamingSession = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
        let task = streamingSession.dataTask(with: req)
        activeTasks[key] = task
        task.resume()
    }

    // MARK: - Helpers

    private static let corsTail =
        "Access-Control-Allow-Origin: *\r\n" +
        "Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Type\r\n" +
        "Connection: close\r\n\r\n"

    private func sendSimple(_ connection: NWConnection, status: String) {
        let head = "HTTP/1.1 \(status)\r\nContent-Length: 0\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
        connection.send(content: Data(head.utf8), completion: .contentProcessed { _ in connection.cancel() })
    }

    private static func isYouTubeMediaHost(_ host: String?) -> Bool {
        guard let h = host?.lowercased() else { return false }
        return h == "googlevideo.com" || h.hasSuffix(".googlevideo.com") || h == "gvt1.com" || h.hasSuffix(".gvt1.com")
    }

    private static func parseRange(_ raw: String?, total: Int64) -> (start: Int64, end: Int64)? {
        guard let raw = raw?.trimmingCharacters(in: .whitespaces),
              raw.lowercased().hasPrefix("bytes=") else { return nil }
        let spec = raw.dropFirst(6).split(separator: ",").first.map(String.init)?.trimmingCharacters(in: .whitespaces) ?? ""
        guard let dash = spec.firstIndex(of: "-") else { return nil }
        let left = spec[..<dash].trimmingCharacters(in: .whitespaces)
        let right = spec[spec.index(after: dash)...].trimmingCharacters(in: .whitespaces)
        if left.isEmpty {
            guard let suffix = Int64(right), suffix > 0 else { return nil }
            let start = max(0, total - suffix)
            return (start, total - 1)
        }
        guard let start = Int64(left), start >= 0, start < total else { return nil }
        let end: Int64
        if right.isEmpty {
            end = total - 1
        } else {
            guard let parsedEnd = Int64(right) else { return nil }
            end = min(parsedEnd, total - 1)
        }
        guard end >= start else { return nil }
        return (start, end)
    }

    private static func isAllowedPeer(_ endpoint: NWEndpoint) -> Bool {
        guard case let .hostPort(host, _) = endpoint else { return false }
        switch host {
        case .ipv4(let v4):
            let b = [UInt8](v4.rawValue)
            guard b.count == 4 else { return false }
            // RFC1918 (10/8, 172.16/12, 192.168/16), link-local (169.254/16), loopback (127/8)
            return b[0] == 10 ||
                (b[0] == 172 && (16...31).contains(b[1])) ||
                (b[0] == 192 && b[1] == 168) ||
                (b[0] == 169 && b[1] == 254) ||
                b[0] == 127
        case .ipv6(let v6):
            let b = [UInt8](v6.rawValue)
            guard b.count == 16 else { return false }
            // IPv4-mapped IPv6 (::ffff:a.b.c.d) or link-local/ULA (fe80::/10, fc00::/7) or ::1
            if b[0..<10].allSatisfy({ $0 == 0 }) && b[10] == 0xff && b[11] == 0xff {
                let v4 = [b[12], b[13], b[14], b[15]]
                return v4[0] == 10 ||
                    (v4[0] == 172 && (16...31).contains(v4[1])) ||
                    (v4[0] == 192 && v4[1] == 168) ||
                    (v4[0] == 169 && v4[1] == 254) ||
                    v4[0] == 127
            }
            return (b[0] & 0xfe) == 0xfc || (b[0] == 0xfe && (b[1] & 0xc0) == 0x80) ||
                (b[0..<15].allSatisfy({ $0 == 0 }) && b[15] == 1)
        default:
            return false
        }
    }

    /// Active Wi-Fi / LAN IPv4 address of this iPhone/iPad (`en0` preferred).
    static func lanIPv4Address() -> String? {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return nil }
        defer { freeifaddrs(first) }

        var candidates: [(rank: Int, ip: String)] = []
        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let current = cursor {
            defer { cursor = current.pointee.ifa_next }
            let flags = Int32(current.pointee.ifa_flags)
            guard (flags & IFF_UP) != 0,
                  (flags & IFF_LOOPBACK) == 0,
                  (flags & IFF_POINTOPOINT) == 0,
                  let addr = current.pointee.ifa_addr,
                  addr.pointee.sa_family == UInt8(AF_INET) else { continue }

            let name = String(cString: current.pointee.ifa_name)
            if name.hasPrefix("utun") || name.hasPrefix("ipsec") || name.hasPrefix("ppp") || name.hasPrefix("pdp_ip") {
                continue
            }

            var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            guard getnameinfo(
                addr,
                socklen_t(addr.pointee.sa_len),
                &hostname,
                socklen_t(hostname.count),
                nil,
                0,
                NI_NUMERICHOST
            ) == 0 else { continue }

            let ip = String(cString: hostname)
            let octets = ip.split(separator: ".").compactMap { UInt8($0) }
            guard octets.count == 4 else { continue }
            let isPrivate = octets[0] == 10 ||
                (octets[0] == 172 && (16...31).contains(octets[1])) ||
                (octets[0] == 192 && octets[1] == 168)
            guard isPrivate else { continue }

            let rank: Int
            if name == "en0" { rank = 0 }
            else if name.hasPrefix("en") { rank = 1 }
            else if name.hasPrefix("bridge") { rank = 2 }
            else { rank = 3 }
            candidates.append((rank, ip))
        }
        return candidates.sorted { $0.rank < $1.rank }.first?.ip
    }
}

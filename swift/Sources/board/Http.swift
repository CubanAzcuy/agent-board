import Foundation
#if canImport(Glibc)
import Glibc
private let streamType = Int32(SOCK_STREAM.rawValue)
#elseif canImport(Musl)
import Musl
private let streamType = Int32(SOCK_STREAM)
#else
import Darwin
private let streamType = SOCK_STREAM
#endif

// A small HTTP/1.1 server on plain sockets: one thread per request, the connection closed after each answer.

struct Request {
    var method: String
    var path: String            // without the query, percent-decoded
    var query: [String: String]
    var headers: [String: String]   // names in lower case
    var body: Data
    var target = ""             // as it was sent: the path and the query, nothing decoded
    var peer = ""               // the address it came from
    var host: String { (headers["host"] ?? "").replacingOccurrences(of: ":\\d+$", with: "", options: .regularExpression) }
    var isJson: Bool { (headers["content-type"] ?? "").lowercased().before(first: ";").trimmed == "application/json" }
}

struct Response {
    var code = 200
    var type = "application/json"
    var body = Data()
    var headers: [String: String] = [:]
    /// Sent from disk piece by piece instead of `body`: `length` bytes of the file, from `from`.
    var file: String? = nil
    var from: Int64 = 0
    var length: Int64 = 0
    static func json<T: Encodable>(_ v: T, _ code: Int = 200) -> Response { Response(code: code, body: encode(v)) }
    static func text(_ s: String, _ type: String = "text/plain; charset=UTF-8") -> Response { Response(type: type, body: Data(s.utf8)) }
    static let empty = Response(code: 204, type: "")
}

private let reasons = [200: "OK", 201: "Created", 204: "No Content", 206: "Partial Content", 416: "Range Not Satisfiable", 400: "Bad Request", 401: "Unauthorized", 403: "Forbidden", 404: "Not Found", 405: "Method Not Allowed",
                       409: "Conflict", 303: "See Other", 429: "Too Many Requests", 503: "Service Unavailable", 413: "Payload Too Large", 415: "Unsupported Media Type", 500: "Internal Server Error", 502: "Bad Gateway", 504: "Gateway Timeout"]

@discardableResult
private func sendAll(_ fd: Int32, _ data: Data) -> Bool {
    data.withUnsafeBytes { raw in
        var sent = 0
        while sent < raw.count {
            let n = send(fd, raw.baseAddress! + sent, raw.count - sent, 0)
            if n <= 0 { return false }
            sent += n
        }
        return true
    }
}

private func sendFile(_ fd: Int32, _ path: String, _ from: Int64, _ length: Int64) {
    guard let handle = FileHandle(forReadingAtPath: path) else { return }
    defer { try? handle.close() }
    try? handle.seek(toOffset: UInt64(from))
    var left = length
    while left > 0 {
        guard let piece = try? handle.read(upToCount: Int(min(left, 262_144))), !piece.isEmpty, sendAll(fd, piece) else { return }
        left -= Int64(piece.count)
    }
}

private func readRequest(_ fd: Int32, lenient: Bool) -> Request? {
    var buffer = Data()
    var chunk = [UInt8](repeating: 0, count: 65536)
    let end = Data("\r\n\r\n".utf8)
    var headEnd: Range<Data.Index>?
    while headEnd == nil {
        let n = recv(fd, &chunk, chunk.count, 0)
        if n <= 0 { return nil }
        buffer.append(contentsOf: chunk[0..<n])
        headEnd = buffer.range(of: end)
        if headEnd == nil && buffer.count > 64_000 { return nil }
    }
    let lines = String(decoding: buffer[..<headEnd!.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
    let first = lines[0].split(separator: " ")
    guard first.count == 3 else { return nil }
    var headers: [String: String] = [:]
    for l in lines.dropFirst() { if let c = l.firstIndex(of: ":") { headers[l[..<c].lowercased()] = String(l[l.index(after: c)...]).trimmed } }
    let length = Int(headers["content-length"] ?? "0") ?? 0
    if length < 0 || length > 11_000_000 { return nil }
    var body = Data(buffer[headEnd!.upperBound...])
    while body.count < length {
        let n = recv(fd, &chunk, chunk.count, 0)
        if n <= 0 { return nil }
        body.append(contentsOf: chunk[0..<n])
    }
    let target = String(first[1])
    let rawPath = target.before(first: "?")
    guard let path = rawPath.removingPercentEncoding ?? (lenient ? rawPath : nil) else { return nil }
    var query: [String: String] = [:]
    if target.contains("?") {
        for pair in target.after(first: "?").split(separator: "&") {
            let p = String(pair)
            query[p.before(first: "=").removingPercentEncoding ?? ""] = p.contains("=") ? (p.after(first: "=").replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? "") : ""
        }
    }
    return Request(method: String(first[0]), path: path, query: query, headers: headers, body: body.prefix(length), target: target)
}

/// `lenient` hands on an address that is not well formed, so the handler can refuse it in words (the door does).
func serve(host: String, port: Int, lenient: Bool = false, handler: @escaping (Request) -> Response) throws -> Never {
    signal(SIGPIPE, SIG_IGN)
    let fd = socket(AF_INET, streamType, 0)
    var yes: Int32 = 1
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
    var addr = sockaddr_in()
    addr.sin_family = sa_family_t(AF_INET)
    addr.sin_port = in_port_t(port).bigEndian
    if inet_pton(AF_INET, host == "localhost" ? "127.0.0.1" : host, &addr.sin_addr) != 1 { throw Problem(500, "HOST must be an IPv4 address, not '\(host)'") }
    let bound = withUnsafePointer(to: &addr) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) } }
    if bound != 0 || listen(fd, 128) != 0 { throw Problem(500, "Port \(port) on \(host) can't be used: \(String(cString: strerror(errno)))") }
    while true {
        var from = sockaddr_in()
        var fromSize = socklen_t(MemoryLayout<sockaddr_in>.size)
        let client = withUnsafeMutablePointer(to: &from) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { accept(fd, $0, &fromSize) } }
        if client < 0 { continue }
        var name = [CChar](repeating: 0, count: 64)
        inet_ntop(AF_INET, &from.sin_addr, &name, socklen_t(name.count))
        let peer = String(cString: name)
        Thread.detachNewThread {
            var wait = timeval(tv_sec: 30, tv_usec: 0)
            setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
            setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
            defer { close(client) }
            guard var request = readRequest(client, lenient: lenient) else { return }
            request.peer = peer
            let r = handler(request)
            var head = "HTTP/1.1 \(r.code) \(reasons[r.code] ?? "Status")\r\nContent-Length: \(r.file == nil ? Int64(r.body.count) : r.length)\r\nConnection: close\r\n"
            if !r.type.isEmpty { head += "Content-Type: \(r.type)\r\n" }
            for (k, v) in r.headers { head += "\(k): \(v)\r\n" }
            if let file = r.file {
                if sendAll(client, Data((head + "\r\n").utf8)), request.method != "HEAD" { sendFile(client, file, r.from, r.length) }
            } else {
                sendAll(client, Data((head + "\r\n").utf8) + (request.method == "HEAD" ? Data() : r.body))
            }
        }
    }
}

/// True once the bytes hold a whole answer: a server may keep the connection open after it, and waiting for it to close would wait for nothing.
private func whole(_ all: Data, _ method: String) -> Bool {
    guard let headEnd = all.range(of: Data("\r\n\r\n".utf8)) else { return false }
    let head = String(decoding: all[..<headEnd.lowerBound], as: UTF8.self).lowercased()
    let lines = head.components(separatedBy: "\r\n")
    let code = lines[0].split(separator: " ").dropFirst().first.flatMap { Int($0) } ?? 0
    if method == "HEAD" || code == 204 || code == 304 || (100..<200).contains(code) { return true }
    let have = all.count - all.distance(from: all.startIndex, to: headEnd.upperBound)
    if lines.contains(where: { $0.hasPrefix("transfer-encoding:") && $0.contains("chunked") }) { return all.suffix(5) == Data("0\r\n\r\n".utf8) }
    if let l = lines.first(where: { $0.hasPrefix("content-length:") }), let n = Int(l.after(first: ":").trimmed) { return have >= n }
    return false
}

/// A connection to a numeric address, or nil. Close it when done.
func connected(_ host: String, _ port: Int, timeout: Int) -> Int32? {
    var hints = addrinfo()
    hints.ai_flags = AI_NUMERICHOST
    hints.ai_socktype = streamType
    var found: UnsafeMutablePointer<addrinfo>?
    guard getaddrinfo(host, String(port), &hints, &found) == 0, let a = found else { return nil }
    defer { freeaddrinfo(found) }
    let fd = socket(a.pointee.ai_family, streamType, 0)
    if fd < 0 { return nil }
    var wait = timeval(tv_sec: timeout, tv_usec: 0)
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
    if connect(fd, a.pointee.ai_addr, a.pointee.ai_addrlen) != 0 { close(fd); return nil }
    return fd
}

/// Asks a server (on this computer unless `host` names another numeric address) and reads the whole answer. nil when it does not answer.
func ask(host: String = "127.0.0.1", port: Int, method: String, target: String, headers: [String: String] = [:], body: Data = Data(), timeout: Int = 30) -> (code: Int, headers: [String: String], body: Data)? {
    guard let fd = connected(host, port, timeout: timeout) else { return nil }
    defer { close(fd) }
    var head = "\(method) \(target) HTTP/1.1\r\nHost: \(host.contains(":") ? "[" + host + "]" : host):\(port)\r\nConnection: close\r\n"
    for (k, v) in headers { head += "\(k): \(v)\r\n" }
    if !body.isEmpty || ["POST", "PUT", "PATCH"].contains(method) { head += "Content-Length: \(body.count)\r\n" }
    sendAll(fd, Data((head + "\r\n").utf8) + body)
    var all = Data()
    var chunk = [UInt8](repeating: 0, count: 65536)
    while true {
        let n = recv(fd, &chunk, chunk.count, 0)
        if n < 0 { return nil }
        if n == 0 { break }
        all.append(contentsOf: chunk[0..<n])
        if all.count > 64_000_000 { return nil }
        if whole(all, method) { break }
    }
    guard let headEnd = all.range(of: Data("\r\n\r\n".utf8)) else { return nil }
    let lines = String(decoding: all[..<headEnd.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
    let first = lines[0].split(separator: " ")
    guard first.count >= 2, let code = Int(first[1]) else { return nil }
    var got: [String: String] = [:]
    for l in lines.dropFirst() { if let c = l.firstIndex(of: ":") { got[l[..<c].lowercased()] = String(l[l.index(after: c)...]).trimmed } }
    var rest = Data(all[headEnd.upperBound...])
    if (got["transfer-encoding"] ?? "").lowercased().contains("chunked") {
        var out = Data()
        while let lineEnd = rest.range(of: Data("\r\n".utf8)) {
            let size = Int(String(decoding: rest[..<lineEnd.lowerBound], as: UTF8.self).before(first: ";").trimmed, radix: 16) ?? 0
            if size == 0 { break }
            let from = lineEnd.upperBound
            guard rest.distance(from: from, to: rest.endIndex) >= size else { return nil }
            let to = rest.index(from, offsetBy: size)
            out.append(rest[from..<to])
            rest = Data(rest[to...].dropFirst(2))
        }
        rest = out
    } else if let n = Int(got["content-length"] ?? ""), n >= 0, n <= rest.count { rest = rest.prefix(n) }
    return (code, got, method == "HEAD" ? Data() : rest)
}

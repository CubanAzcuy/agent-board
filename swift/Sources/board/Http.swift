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
    var host: String { (headers["host"] ?? "").replacingOccurrences(of: ":\\d+$", with: "", options: .regularExpression) }
    var isJson: Bool { (headers["content-type"] ?? "").lowercased().before(first: ";").trimmed == "application/json" }
}

struct Response {
    var code = 200
    var type = "application/json"
    var body = Data()
    var headers: [String: String] = [:]
    static func json<T: Encodable>(_ v: T, _ code: Int = 200) -> Response { Response(code: code, body: encode(v)) }
    static func text(_ s: String, _ type: String = "text/plain; charset=UTF-8") -> Response { Response(type: type, body: Data(s.utf8)) }
    static let empty = Response(code: 204, type: "")
}

private let reasons = [200: "OK", 201: "Created", 204: "No Content", 400: "Bad Request", 401: "Unauthorized", 403: "Forbidden", 404: "Not Found", 405: "Method Not Allowed",
                       409: "Conflict", 413: "Payload Too Large", 415: "Unsupported Media Type", 500: "Internal Server Error", 502: "Bad Gateway", 504: "Gateway Timeout"]

private func sendAll(_ fd: Int32, _ data: Data) {
    data.withUnsafeBytes { raw in
        var sent = 0
        while sent < raw.count {
            let n = send(fd, raw.baseAddress! + sent, raw.count - sent, 0)
            if n <= 0 { return }
            sent += n
        }
    }
}

private func readRequest(_ fd: Int32) -> Request? {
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
    guard let path = rawPath.removingPercentEncoding else { return nil }
    var query: [String: String] = [:]
    if target.contains("?") {
        for pair in target.after(first: "?").split(separator: "&") {
            let p = String(pair)
            query[p.before(first: "=").removingPercentEncoding ?? ""] = p.contains("=") ? (p.after(first: "=").replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? "") : ""
        }
    }
    return Request(method: String(first[0]), path: path, query: query, headers: headers, body: body.prefix(length))
}

func serve(host: String, port: Int, handler: @escaping (Request) -> Response) throws -> Never {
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
        let client = accept(fd, nil, nil)
        if client < 0 { continue }
        Thread.detachNewThread {
            var wait = timeval(tv_sec: 30, tv_usec: 0)
            setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
            setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
            defer { close(client) }
            guard let request = readRequest(client) else { return }
            let r = handler(request)
            var head = "HTTP/1.1 \(r.code) \(reasons[r.code] ?? "Status")\r\nContent-Length: \(r.body.count)\r\nConnection: close\r\n"
            if !r.type.isEmpty { head += "Content-Type: \(r.type)\r\n" }
            for (k, v) in r.headers { head += "\(k): \(v)\r\n" }
            sendAll(client, Data((head + "\r\n").utf8) + (request.method == "HEAD" ? Data() : r.body))
        }
    }
}

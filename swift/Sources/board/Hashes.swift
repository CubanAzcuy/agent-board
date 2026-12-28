import Foundation

// The few hash functions the door needs, written out so the board keeps needing Foundation only:
// SHA-256, SHA-1, HMAC, PBKDF2 and base32. Each is checked against known answers by `board door check`.

private func rotl(_ x: UInt32, _ n: UInt32) -> UInt32 { (x << n) | (x >> (32 - n)) }
private func rotr(_ x: UInt32, _ n: UInt32) -> UInt32 { (x >> n) | (x << (32 - n)) }

private let k256: [UInt32] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2]

private func bytesOf(_ words: [UInt32]) -> [UInt8] {
    var out: [UInt8] = []
    for w in words { out.append(UInt8(w >> 24)); out.append(UInt8(w >> 16 & 255)); out.append(UInt8(w >> 8 & 255)); out.append(UInt8(w & 255)) }
    return out
}

/// One hash function: its starting state, how it mixes a 64-byte block in, and how many words of the state are the answer.
struct Hash {
    let start: [UInt32]
    let mix: (inout [UInt32], UnsafePointer<UInt32>) -> Void       // the block as 16 words, big-endian already read
    static let sha256 = Hash(start: [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19]) { h, m in
        withUnsafeTemporaryAllocation(of: UInt32.self, capacity: 64) { w in
            for i in 0..<16 { w[i] = m[i] }
            for i in 16..<64 {
                let s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3)
                let s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10)
                w[i] = w[i - 16] &+ s0 &+ w[i - 7] &+ s1
            }
            var a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7]
            k256.withUnsafeBufferPointer { k in
                for i in 0..<64 {
                    let t1 = hh &+ (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) &+ ((e & f) ^ (~e & g)) &+ k[i] &+ w[i]
                    let t2 = (rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) &+ ((a & b) ^ (a & c) ^ (b & c))
                    hh = g; g = f; f = e; e = d &+ t1; d = c; c = b; b = a; a = t1 &+ t2
                }
            }
            h[0] &+= a; h[1] &+= b; h[2] &+= c; h[3] &+= d; h[4] &+= e; h[5] &+= f; h[6] &+= g; h[7] &+= hh
        }
    }
    static let sha1 = Hash(start: [0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476, 0xc3d2e1f0]) { h, m in
        withUnsafeTemporaryAllocation(of: UInt32.self, capacity: 80) { w in
            for i in 0..<16 { w[i] = m[i] }
            for i in 16..<80 { w[i] = rotl(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1) }
            var a = h[0], b = h[1], c = h[2], d = h[3], e = h[4]
            for i in 0..<80 {
                let f: UInt32, k: UInt32
                switch i {
                case 0..<20: f = (b & c) | (~b & d); k = 0x5a827999
                case 20..<40: f = b ^ c ^ d; k = 0x6ed9eba1
                case 40..<60: f = (b & c) | (b & d) | (c & d); k = 0x8f1bbcdc
                default: f = b ^ c ^ d; k = 0xca62c1d6
                }
                let t = rotl(a, 5) &+ f &+ e &+ k &+ w[i]
                e = d; d = c; c = rotl(b, 30); b = a; a = t
            }
            h[0] &+= a; h[1] &+= b; h[2] &+= c; h[3] &+= d; h[4] &+= e
        }
    }

    /// The state after `bytes` (a whole number of 64-byte blocks) went in.
    func absorb(_ state: [UInt32], _ bytes: [UInt8]) -> [UInt32] {
        var h = state
        var block = [UInt32](repeating: 0, count: 16)
        var at = 0
        while at + 64 <= bytes.count {
            for i in 0..<16 {
                let j = at + 4 * i
                let a = UInt32(bytes[j]) << 24, b = UInt32(bytes[j + 1]) << 16, c = UInt32(bytes[j + 2]) << 8, d = UInt32(bytes[j + 3])
                block[i] = a | b | c | d
            }
            block.withUnsafeBufferPointer { mix(&h, $0.baseAddress!) }
            at += 64
        }
        return h
    }

    /// The hash of `tail`, continuing from `state`, which already took `before` bytes in.
    func finish(_ state: [UInt32], _ tail: [UInt8], before: Int = 0) -> [UInt8] {
        var m = tail
        let bits = UInt64(before + tail.count) * 8
        m.append(0x80)
        while m.count % 64 != 56 { m.append(0) }
        for i in (0..<8).reversed() { m.append(UInt8(truncatingIfNeeded: bits >> UInt64(8 * i))) }
        return bytesOf(absorb(state, m))
    }

    func of(_ bytes: [UInt8]) -> [UInt8] { finish(start, bytes) }

    /// The two half-done states an HMAC with this key starts from, so a key is mixed in once however often it is used.
    func keyed(_ key: [UInt8]) -> (inner: [UInt32], outer: [UInt32]) {
        var k = key.count > 64 ? of(key) : key
        k += [UInt8](repeating: 0, count: 64 - k.count)
        return (absorb(start, k.map { $0 ^ 0x36 }), absorb(start, k.map { $0 ^ 0x5c }))
    }

    func hmac(_ key: [UInt8], _ message: [UInt8]) -> [UInt8] {
        let (inner, outer) = keyed(key)
        return finish(outer, finish(inner, message, before: 64), before: 64)
    }
}

/// PBKDF2 with HMAC-SHA-256, one block (32 bytes) of output: what Python's hashlib.pbkdf2_hmac("sha256", …) gives.
func pbkdf2(_ password: [UInt8], _ salt: [UInt8], rounds: Int) -> [UInt8] {
    let h = Hash.sha256
    let (inner, outer) = h.keyed(password)
    // After the first, every round hashes exactly 32 bytes on top of a key block: one mix each for the inner and the outer hash.
    var block = [UInt32](repeating: 0, count: 16)
    block[8] = 0x80000000
    block[15] = UInt32((64 + 32) * 8)
    func round(_ words: inout [UInt32]) {
        for i in 0..<8 { block[i] = words[i] }
        var a = inner
        block.withUnsafeBufferPointer { h.mix(&a, $0.baseAddress!) }
        for i in 0..<8 { block[i] = a[i] }
        var b = outer
        block.withUnsafeBufferPointer { h.mix(&b, $0.baseAddress!) }
        words = b
    }
    let first = h.finish(outer, h.finish(inner, salt + [0, 0, 0, 1], before: 64), before: 64)
    var u = [UInt32](repeating: 0, count: 8)
    for i in 0..<8 {
        let a = UInt32(first[4 * i]) << 24, b = UInt32(first[4 * i + 1]) << 16, c = UInt32(first[4 * i + 2]) << 8, d = UInt32(first[4 * i + 3])
        u[i] = a | b | c | d
    }
    var out = u
    if rounds > 1 { for _ in 1..<rounds { round(&u); for i in 0..<8 { out[i] ^= u[i] } } }
    return bytesOf(out)
}

func hex(_ bytes: [UInt8]) -> String { bytes.map { String(format: "%02x", $0) }.joined() }
func unhex(_ s: String) -> [UInt8]? {
    let c = Array(s.utf8)
    if c.count % 2 != 0 { return nil }
    var out: [UInt8] = []
    for i in stride(from: 0, to: c.count, by: 2) { guard let b = UInt8(String(decoding: c[i..<i + 2], as: UTF8.self), radix: 16) else { return nil }; out.append(b) }
    return out
}

private let b32 = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".utf8)
func base32(_ bytes: [UInt8]) -> String {
    var out: [UInt8] = [], buffer = 0, bits = 0
    for b in bytes { buffer = buffer << 8 | Int(b); bits += 8; while bits >= 5 { bits -= 5; out.append(b32[buffer >> bits & 31]) } }
    if bits > 0 { out.append(b32[buffer << (5 - bits) & 31]) }
    while out.count % 8 != 0 { out.append(UInt8(ascii: "=")) }
    return String(decoding: out, as: UTF8.self)
}
func unbase32(_ s: String) -> [UInt8]? {
    var out: [UInt8] = [], buffer = 0, bits = 0
    for c in s.utf8 where c != UInt8(ascii: "=") {
        guard let v = b32.firstIndex(of: c) else { return nil }
        buffer = (buffer << 5 | v) & 0xffff; bits += 5
        if bits >= 8 { bits -= 8; out.append(UInt8(buffer >> bits & 255)) }
    }
    return out
}

/// Bytes nobody can guess, from the system.
func randomBytes(_ n: Int) -> [UInt8] { var g = SystemRandomNumberGenerator(); return (0..<n).map { _ in UInt8.random(in: 0...255, using: &g) } }

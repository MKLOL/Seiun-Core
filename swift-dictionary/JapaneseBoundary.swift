// SPDX-License-Identifier: GPL-3.0-or-later

import CHoshiDicts
import CryptoKit
import Foundation
import OSLog

/// Score an existing dictionary alternative from the characters around its boundary.
/// The bundled signed-byte weights use the same feature indices as JapaneseBoundary on Android.
nonisolated struct JapaneseBoundary {
    static let shared: JapaneseBoundary? = {
        guard let url = Bundle.main.url(forResource: "JapaneseBoundary", withExtension: "bin"),
              let data = try? Data(contentsOf: url), let model = fromBundledData(data) else {
            Logger(subsystem: "moe.sui.study", category: "Dictionary").error(
                "Missing or invalid JapaneseBoundary.bin. Using dictionary rules without the boundary model.")
            return nil
        }
        return model
    }()

    // The file is a fixed-size vector with no header. A stale or corrupt
    // version of exactly the right size otherwise silently changes rankings.
    static func fromBundledData(_ data: Data) -> JapaneseBoundary? {
        guard data.count == 65_536,
              SHA256.hash(data: data).elementsEqual([
                0x81, 0x4c, 0xb6, 0x13, 0x5c, 0xce, 0x85, 0xb2, 0x58, 0x99, 0xfb, 0x3d, 0x26, 0x97, 0x59, 0xfd,
                0x87, 0x29, 0xb4, 0x23, 0x59, 0x7e, 0x95, 0xf8, 0x4b, 0x10, 0x00, 0x7c, 0x09, 0xed, 0x78, 0x5c
              ]) else { return nil }
        return JapaneseBoundary(data: data)
    }

    private let weights: [Int8]

    init?(data: Data) {
        guard data.count == 65_536 else { return nil }
        weights = data.withUnsafeBytes { Array($0.bindMemory(to: Int8.self)) }
    }

    /// Native rows are ordered by decreasing matched length. Score only the first
    /// entry at each length, so equal-length choices keep dictionary ordering.
    func select(scan: String, precedingText: String, top: String, hits: [LookupResult],
                complete: Bool = true, lookup: (String) -> [LookupResult] = { _ in [] }) -> LookupResult? {
        let n = top.utf16.count
        guard n >= 2, hits.count > 1, scan.hasPrefix(top), let unit = top.unicodeScalars.first,
              Self.symbol(unit) < 93, let first = hits.first else { return nil }
        // Kana folding can mistake はオレ for 羽織れ. A script change
        // inside a clause needs a literal particle in these same results.
        if !precedingText.isEmpty, let initial = top.unicodeScalars.first,
           "はをのがにもとでへかや".unicodeScalars.contains(initial), scan.utf16.count >= 3 {
            let tail = scan.unicodeScalars.dropFirst()
            if tail.first.map(Self.symbol) == 91, let next = tail.dropFirst().first,
               (90...91).contains(Self.symbol(next)), top != cxxStringToSwift(first.term.expression) {
                let particle = String(initial)
                if let row = hits.dropFirst().first(where: {
                    cxxStringToSwift($0.matched) == particle && cxxStringToSwift($0.term.expression) == particle &&
                        $0.trace.isEmpty
                }) { return row }
            }
        }
        guard first.trace.isEmpty else { return nil }
        // Sentence-initial はい is usually an acknowledgement. Inside
        // a clause, は may still be the topic particle before いい.
        if top == "はい", (precedingText.unicodeScalars.last.map(Self.symbol) ?? 93) == 93 { return nil }
        // Keep the formal copula together before a sentence-final particle.
        if top == "である", scan.dropFirst(top.count).first.map({
            $0.isWhitespace || "ぞよなねか。！？!?、…」』）．〜～".contains($0)
        }) ?? complete {
            return nil
        }
        var previous = n
        var winner: LookupResult?
        let topLiteral = top == cxxStringToSwift(first.term.expression)
        // Require stronger evidence when splitting a verbatim dictionary entry.
        var best = topLiteral ? 22 : 16
        let left = Self.symbols(String(precedingText.suffix(3)))
        let input = Self.symbols(scan)
        for hit in hits.dropFirst() {
            let word = cxxStringToSwift(hit.matched)
            let k = word.utf16.count
            guard k > 0, k < previous, top.hasPrefix(word) else { continue }
            previous = k
            let shortLiteral = word == cxxStringToSwift(hit.term.expression)
            let shape = (topLiteral ? 4 : 0) | (hit.trace.isEmpty ? 0 : 2) | (shortLiteral ? 1 : 0)
            let value = score(left: left, scan: input, n: n, k: k, shape: shape)
            if value > best {
                best = value
                winner = hit
            }
            if k == 1 { break }
        }
        // The result cap can hide a one-character particle behind homophones.
        // Only make a second query for a high-confidence split, and require the
        // actual literal particle instead of another character with the same reading.
        if previous > 1, hits.count >= 16, let initial = top.first, "はがをにもへのとで".contains(initial) {
            let shape = (topLiteral ? 4 : 0) | 1
            let value = score(left: left, scan: input, n: n, k: 1, shape: shape)
            if value > max(best, 32) {
                let particle = String(initial)
                if let row = lookup(particle).first(where: {
                    cxxStringToSwift($0.matched) == particle && cxxStringToSwift($0.term.expression) == particle
                        && $0.trace.isEmpty
                }) {
                    best = value
                    winner = row
                }
            }
        }
        // In the uncertain band, keep an independently verified grammar
        // construction intact. A strong break can still split a homophone.
        if winner != nil, best <= (topLiteral ? 66 : 50),
           let grammar = JapaneseTap.grammarForm(top: top, scan: scan, hits: hits) {
            return grammar
        }
        return winner
    }

    // Use the scalar's class for both UTF-16 units of supplementary characters.
    private static func symbols(_ text: String) -> [Int] {
        var result = [Int]()
        result.reserveCapacity(text.utf16.count)
        for scalar in text.unicodeScalars {
            let value = symbol(scalar)
            result.append(value)
            if scalar.value > 0xFFFF { result.append(value) }
        }
        return result
    }

    private static func symbol(_ scalar: Unicode.Scalar) -> Int {
        let unit = scalar.value
        switch unit {
        case 0x3041...0x3096: return Int(unit) - 0x3041 + 1
        case 0x30FC: return 90
        case 0x30A1...0x30FA: return 91
        case 0x3005: return 92
        default: return scalar.properties.isIdeographic ? 92 : 93
        }
    }

    private func score(left: [Int], scan: [Int], n: Int, k: Int, shape: Int) -> Int {
        func kind(_ symbol: Int) -> Int { symbol == 0 ? 0 : symbol < 90 ? 1 : symbol - 88 }
        func at(_ i: Int) -> Int { scan.indices.contains(i) ? scan[i] : 0 }
        let l = left.last ?? 0, m = left.dropLast().last ?? 0
        let a = at(0), b = at(1), c = at(2)
        let u = k == 1 ? l : at(k - 2)
        let v = at(k - 1), w = at(k), x = at(k + 1)
        let y = at(n - 1), z = at(n)
        let len = min(n, 7) * 8 + min(k, 7)

        // Java's hash uses wrapping 32-bit multiplication and logical right shifts.
        var sum = 0
        func add(_ id: Int, _ a: Int = 0, _ b: Int = 0, _ c: Int = 0) {
            var key = UInt32((id << 21) | (a << 14) | (b << 7) | c)
            key ^= key >> 16
            key &*= 0x7feb352d
            key ^= key >> 15
            sum += Int(weights[Int(key & 0xffff)])
        }
        add(1)
        add(2, len)
        add(3, shape)
        add(4, shape, len)
        add(5, l)
        add(6, a)
        add(7, v)
        add(8, w)
        add(9, z)
        add(10, l, a)
        add(11, m, l, a)
        add(12, a, b)
        add(13, a, b, c)
        add(14, u, v)
        add(15, v, w)
        add(16, w, x)
        add(17, u, v, w)
        add(18, v, w, x)
        add(19, y, z)
        add(20, len, v, w)
        add(21, len, a, b)
        add(22, shape, a, b)
        add(23, shape, v, w)
        add(24, len, kind(l), a)
        add(25, len, kind(u), kind(v))
        add(26, len, kind(w), kind(x))
        add(27, len, kind(y), kind(z))
        add(28, shape, kind(v), kind(w))
        add(29, kind(l), a, b)
        add(30, kind(u), v, w)
        add(31, v, w, kind(x))
        add(32, a, b, kind(z))
        add(33, len, y, z)
        add(34, shape, a, y)
        add(35, kind(l), kind(a), kind(b))
        add(36, kind(v), kind(w), kind(x))
        return sum
    }
}

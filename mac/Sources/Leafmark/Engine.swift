import CLeafmark
import CoreGraphics
import Foundation

struct Failure: LocalizedError { let text: String; init(_ t: String) { text = t }; var errorDescription: String? { text } }

struct Meta: Decodable { var format = "", title = "", author = "", series = "", series_index: Float = 0, language = "", description = "", publisher = "", year = "" ; var cover: Bool? }
struct TocItem: Decodable, Hashable { let title: String, href: String, depth: Int }
struct Chapter: Decodable { let href: String, title: String, chars: Int }
struct Content: Decodable { let kind: String, meta: Meta, chapters: [Chapter], toc: [TocItem] }
struct Hit: Decodable { let chapter: Int, nth: Int, before: String, text: String, after: String }
struct Sense: Decodable { let pos: String, text: String, example: String, synonyms: [String] }
struct WordEntry: Decodable { let word: String, ipa: String, senses: [Sense] }

/// The shared Rust engine. Calls block, so use them away from the main thread.
enum Engine {
    static func json(_ request: [String: Any]) throws -> Any {
        let q = String(decoding: try JSONSerialization.data(withJSONObject: request), as: UTF8.self)
        guard let p = leafmark_call(q) else { throw Failure("the engine did not answer") }
        defer { leafmark_free(p) }
        let o = try JSONSerialization.jsonObject(with: Data(bytes: p, count: strlen(p))) as? [String: Any] ?? [:]
        if let e = o["error"] as? String { throw Failure(e.prefix(1).uppercased() + e.dropFirst()) }
        return o["ok"] ?? NSNull()
    }
    static func call<T: Decodable>(_ request: [String: Any]) throws -> T {
        try JSONDecoder().decode(T.self, from: JSONSerialization.data(withJSONObject: json(request), options: .fragmentsAllowed))
    }
    static func define(_ word: String) -> [WordEntry] {
        guard let d = Bundle.main.path(forResource: "dict", ofType: "bin") else { return [] }
        return (try? call(["op": "define", "dict": d, "word": word])) ?? []
    }
}

/// A DjVu document. Calls are serialised.
final class DjvuFile {
    private let d: OpaquePointer
    private let lock = NSLock()
    struct Info: Decodable { let sizes: [[Int]], toc: [TocItem] }
    let info: Info
    init(_ path: String) throws {
        guard let p = leafmark_djvu_open(path) else { throw Failure("This DjVu file is damaged.") }
        d = p
        guard let s = leafmark_djvu_info(p) else { leafmark_djvu_close(p); throw Failure("This DjVu file is damaged.") }
        defer { leafmark_free(s) }
        do { info = try JSONDecoder().decode(Info.self, from: Data(bytes: s, count: strlen(s))) } catch { leafmark_djvu_close(p); throw error }
    }
    deinit { leafmark_djvu_close(d) }
    func text(_ page: Int) -> String {
        lock.lock(); defer { lock.unlock() }
        guard let s = leafmark_djvu_text(d, page) else { return "" }
        defer { leafmark_free(s) }
        return String(cString: s)
    }
    func image(_ page: Int, width: Int) -> CGImage? {
        lock.lock(); defer { lock.unlock() }
        var w: UInt32 = 0, h: UInt32 = 0
        guard let p = leafmark_djvu_render(d, page, UInt32(width), &w, &h) else { return nil }
        let n = Int(w) * Int(h) * 4
        let data = Data(bytes: p, count: n)
        leafmark_pixels_free(p, n)
        guard let src = CGDataProvider(data: data as CFData) else { return nil }
        return CGImage(width: Int(w), height: Int(h), bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: Int(w) * 4, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipLast.rawValue), provider: src, decode: nil, shouldInterpolate: true, intent: .defaultIntent)
    }
}

#if SELFTEST
// Test driver, only in builds made with `-Xswiftc -DSELFTEST`: reads commands from $LEAFMARK_HOME/in, writes answers to out.
import AppKit
import WebKit

@MainActor enum SelfTest {
    /// Test windows sit behind others, where WebKit would stop painting.
    static weak var reader: Reader? { didSet { if let w = reader?.view as? WKWebView { _ = w.perform(NSSelectorFromString("_setWindowOcclusionDetectionEnabled:"), with: nil) } } }
    static func start() { Task {
        let d = Library.shared.home, i = d.appending(path: "in"), o = d.appending(path: "out")
        while true {
            if let c = try? String(contentsOf: i, encoding: .utf8), !c.isEmpty { try? FileManager.default.removeItem(at: i); let r = await run(c.trimmingCharacters(in: .newlines)); try? r.write(to: o, atomically: true, encoding: .utf8) }
            try? await Task.sleep(for: .milliseconds(80))
        }
    } }
    private static func run(_ line: String) async -> String {
        let p = line.split(separator: " ", maxSplits: 1).map(String.init), a = p.count > 1 ? p[1] : "", lib = Library.shared, r = reader
        switch p[0] {
        case "snap":
            typealias F = @convention(c) (CGRect, UInt32, UInt32, UInt32) -> Unmanaged<CGImage>?
            let f = unsafeBitCast(dlsym(dlopen(nil, RTLD_NOW), "CGWindowListCreateImage"), to: F.self)
            guard let w = NSApp.windows.filter({ $0.isVisible && $0.frame.width > 300 }).max(by: { $0.orderedIndex > $1.orderedIndex }), let i = f(.null, 8, UInt32(w.windowNumber), 1)?.takeRetainedValue() else { return "no window" }
            try? NSBitmapImageRep(cgImage: i).representation(using: .png, properties: [:])?.write(to: URL(filePath: a)); return "\(i.width)x\(i.height) \(w.title)"
        case "add": return "\(await lib.add(a.split(separator: "|").map { URL(filePath: String($0)) })) \(lib.message ?? "")"
        case "books": return lib.db.books().map { "\($0.id) \($0.format) \($0.title) ch\($0.chapter) o\($0.offset) \(String(format: "%.3f", $0.progress)) fav\($0.favorite) st\($0.status) \(lib.links[$0.id]?.count ?? 0)" }.joined(separator: "\n")
        case "paths": return lib.db.books().map { "\($0.id) \($0.path) \(lib.canOpen($0))" }.joined(separator: "\n")
        case "unpack": guard let b = lib.db.book(Int64(a) ?? 0) else { return "no book" }; do { _ = try await lib.open(b); return "ok" } catch { return error.localizedDescription }
        case "remove": if let b = lib.db.book(Int64(a) ?? 0) { lib.remove(b) }; return lib.message ?? "ok"
        case "marks": return lib.db.everyMark().map { "\($0.uid.prefix(8)) b\($0.book) k\($0.kind) ch\($0.chapter) \($0.start)-\($0.end) \($0.text.prefix(40)) | \($0.note) del\($0.deleted)" }.joined(separator: "\n")
        case "state": guard let r else { return "no reader" }; return "\(r.book.title) ch\(r.chapter) o\(r.offset) \(String(format: "%.3f", r.progress)) [\(r.footer)] [\(r.place)] moved\(r.hasMoved) picked=\(r.picked?.text ?? "-") marks\(r.marks.count) toast=\(r.toast ?? "-") note=\(r.note?.text.prefix(60) ?? "-") speak=\(r.speaker.active)/\(r.speaker.playing)"
        case "js": guard let w = r?.view as? WKWebView else { return "not a web page" }; do { return "\(try await w.evaluateJavaScript(a, in: nil, contentWorld: .world(name: "leafmark")) ?? "nil")" } catch { return "\((error as NSError).userInfo)" }
        case "turn": r?.turn(Int(a) ?? 1); return "ok"
        case "go": let x = a.split(separator: " ").compactMap { Int($0) }; r?.jump { r?.go(x[0], x[1]) }; return "ok"
        case "progress": r?.goProgress(Double(a) ?? 0); return "ok"
        case "toc": return r.map { "\($0.toc.count): " + $0.toc.prefix(4).map(\.title).joined(separator: " / ") } ?? "-"
        case "gotoc": if let r { r.goToc(r.toc[Int(a) ?? 0]) }; return "ok"
        case "find": r?.query = a; let h = await r?.find(a) ?? []; r?.hits = h; return "\(h.count) \(h.first.map { "\($0.chapter): \($0.before)[\($0.text)]\($0.after)" } ?? "")"
        case "hit": if let r { r.goHit(r.hits[Int(a) ?? 0]) }; return "ok"
        case "quote": return "\(r?.quote(Int(a) ?? 0)?.id ?? -1)"
        case "bookmark": r?.toggleBookmark(); return "ok"
        case "speak": r?.speaker.start(); return "ok"
        case "sleep": r?.speaker.sleepIn(Int(a) ?? 1); return "ok"
        case "stop": r?.speaker.stop(); return "ok"
        case "set": let k = a.split(separator: "="); if let n = Double(k[1]) { UserDefaults.standard.set(n, forKey: String(k[0])) } else { UserDefaults.standard.set(String(k[1]), forKey: String(k[0])) }; Settings.shared.objectWillChange.send(); return "ok"
        case "size": let x = a.split(separator: " ").compactMap { Double($0) }; NSApp.windows.first { $0.isVisible }?.setContentSize(NSSize(width: x[0], height: x[1])); return "ok"
        case "join": do { try await lib.cloud.join(a); return "ok" } catch { return error.localizedDescription }
        case "sync": lib.sync(); try? await Task.sleep(for: .seconds(1)); return "\(lib.cloudStatus)"
        case "define": return Engine.define(a).map(\.word).joined(separator: ",")
        default: return "?"
        }
    }
}
#endif

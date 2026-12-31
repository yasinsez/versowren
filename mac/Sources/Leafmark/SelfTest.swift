#if SELFTEST
// Test driver, only in builds made with `-Xswiftc -DSELFTEST`: reads commands from $LEAFMARK_HOME/in, writes answers to out.
import AppKit
import PDFKit
import WebKit

@MainActor enum SelfTest {
    /// Test windows sit behind others, where WebKit would stop painting.
    static weak var reader: Reader? { didSet { if let w = reader?.view as? WKWebView { _ = w.perform(NSSelectorFromString("_setWindowOcclusionDetectionEnabled:"), with: nil) } } }
    static var menu = ""
    static func start() { Task {
        let d = Library.shared.home, i = d.appending(path: "in"), o = d.appending(path: "out")
        while true {
            if let c = try? String(contentsOf: i, encoding: .utf8), !c.isEmpty { try? FileManager.default.removeItem(at: i); let r = await run(c.trimmingCharacters(in: .newlines)); try? r.write(to: o, atomically: true, encoding: .utf8) }
            try? await Task.sleep(for: .milliseconds(80))
        }
    } }
    private static func tools(_ w: NSWindow) -> String {
            guard let t = w.toolbar else { return "\(w.title): no toolbar" }
            let seen = Set((t.visibleItems ?? []).map(ObjectIdentifier.init))
            return "\(Int(w.frame.width)) \(w.title): " + t.items.map { i in let v = i.view, on = seen.contains(ObjectIdentifier(i)) && (v == nil || v!.window != nil && v!.frame.width > 4); return "\(i.label.isEmpty ? i.itemIdentifier.rawValue.suffix(12).description : i.label)\(on ? "" : "(HIDDEN)")" }.joined(separator: " | ")
    }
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
        case "state": guard let r else { return "no reader" }; return "\(r.book.title) ch\(r.chapter) o\(r.offset) \(String(format: "%.3f", r.progress)) [\(r.footer)] [\(r.place)] picked=\(r.picked?.text ?? "-") marks\(r.marks.count) toast=\(r.toast ?? "-") note=\(r.note?.text.prefix(60) ?? "-") speak=\(r.speaker.active)/\(r.speaker.playing)"
        case "js": guard let w = r?.view as? WKWebView else { return "not a web page" }; do { return "\(try await w.evaluateJavaScript(a, in: nil, contentWorld: .world(name: "leafmark")) ?? "nil")" } catch { return "\((error as NSError).userInfo)" }
        // Mouse input at window points from the top left of the page: drag x y x2 y2, double x y, click x y, menu x y.
        case "drag", "double", "click", "menu":
            guard let v = r?.view, let w = v.window else { return "no reader" }
            let x = a.split(separator: " ").compactMap { Double($0) }
            func send(_ t: NSEvent.EventType, _ i: Int, _ n: Int) async {
                let e = NSEvent.mouseEvent(with: t, location: v.convert(CGPoint(x: x[i], y: v.isFlipped ? x[i + 1] : v.bounds.height - x[i + 1]), to: nil), modifierFlags: [], timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: w.windowNumber, context: nil, eventNumber: 0, clickCount: n, pressure: 1)!
                switch t { case .leftMouseDown: v.mouseDown(with: e); case .leftMouseDragged: v.mouseDragged(with: e); case .rightMouseDown: v.rightMouseDown(with: e); default: v.mouseUp(with: e) }
                try? await Task.sleep(for: .milliseconds(60))
            }
            if p[0] == "menu" { menu = "no menu"; await send(.rightMouseDown, 0, 1); try? await Task.sleep(for: .milliseconds(500)); return menu }
            await send(.leftMouseDown, 0, 1)
            if p[0] == "drag" { await send(.leftMouseDragged, 2, 1) }
            await send(.leftMouseUp, p[0] == "drag" ? 2 : 0, 1)
            if p[0] == "double" { await send(.leftMouseDown, 0, 2); await send(.leftMouseUp, 0, 2) }
            return "ok"
        case "words": return lib.words.map { "\($0.word) \($0.forms) b\($0.book) \($0.meaning.prefix(40))" }.joined(separator: "\n")
        case "annotations": guard let v = r?.view as? PDFView, let d = v.document else { return "not a PDF" }; return "shown \(v.visiblePages.map { d.index(for: $0) }) " + (0..<min(5, d.pageCount)).map { "\(d.page(at: $0)!.annotations.count)" }.joined(separator: ",")
        case "forget": if let w = lib.words.first(where: { $0.word == a }) { lib.forget(w) }; return "ok"
        case "match": let q = a.components(separatedBy: "|"); return WordFinder(q[0].split(separator: ",").map { Word(id: 0, word: String($0), forms: [], meaning: "", book: 0, created: 0) }).ranges(in: q[1]).map { (q[1] as NSString).substring(with: $0) }.joined(separator: ",")
        // The library window: open a book by id, go back with no id, or list what its toolbar really shows.
        case "open": NotificationCenter.default.post(name: .init("selftest.open"), object: Int64(a)); return "ok"
        case "window": NotificationCenter.default.post(name: .init("selftest.window"), object: Int64(a)); return "ok"
        case "cmd": guard let w = NSApp.keyWindow ?? NSApp.windows.first(where: { $0.isVisible && $0.toolbar != nil }), let e = NSEvent.keyEvent(with: .keyDown, location: .zero, modifierFlags: .command, timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: w.windowNumber, context: nil, characters: a, charactersIgnoringModifiers: a, isARepeat: false, keyCode: 0) else { return "no window" }; return "\(w.performKeyEquivalent(with: e))"
        case "full": NSApp.windows.first { $0.isVisible && $0.toolbar != nil }?.toggleFullScreen(nil); return "ok"
        case "close": NSApp.windows.first { $0.isVisible && $0.toolbar != nil }?.performClose(nil); return "ok"
        case "windows": return NSApp.windows.map { "\($0.title) \(type(of: $0)) \($0.isVisible ? "visible" : "hidden") toolbar\($0.toolbar != nil)" }.joined(separator: "\n")
        case "quit": NSApp.terminate(nil); return "ok"
        case "tools":
            return NSApp.windows.filter { $0.isVisible && $0.frame.width > 300 }.map(tools).joined(separator: "\n")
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
        case "create": let x = a.split(separator: " ").map(String.init); do { try await lib.cloud.create(address: x[0], password: x[1]); return await lib.cloud.pairing } catch { return error.localizedDescription }
        case "join": do { try await lib.cloud.join(a); return "ok" } catch { return error.localizedDescription }
        case "sync": lib.sync(); try? await Task.sleep(for: .seconds(1)); return "\(lib.cloudStatus)"
        case "define": return Engine.define(a).map(\.word).joined(separator: ",")
        default: return "?"
        }
    }
}
#endif

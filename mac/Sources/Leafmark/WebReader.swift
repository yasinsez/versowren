import SwiftUI
import UniformTypeIdentifiers
import WebKit

/// Reflowable books: the same page script as the Android app, in a WebKit view.
@MainActor final class WebReader: Reader, WKNavigationDelegate, WKScriptMessageHandler {
    private static let origin = "leafmark://book"
    /// Our script runs apart from the page, so a book can never talk to the app.
    private static let world = WKContentWorld.world(name: "leafmark")
    private let dir: URL, content: Content, web: PageView
    private var before = [0], total = 1
    private var loaded = -1, ready = false, arriving = false, begun = false, target = "0", chapterLength = 0, pageTop = 0, pageEnd = 0, pendingFraction = -1.0
    private var laidOut = CGSize.zero, started = false
    private var waiting: [CheckedContinuation<Void, Never>] = []

    final class PageView: WKWebView {
        var resized: () -> Void = {}
        override func setFrameSize(_ s: NSSize) { super.setFrameSize(s); resized() }
        override func willOpenMenu(_ m: NSMenu, with e: NSEvent) { m.items.removeAll { ["WKMenuItemIdentifierReload", "WKMenuItemIdentifierGoBack", "WKMenuItemIdentifierGoForward", "WKMenuItemIdentifierOpenLink", "WKMenuItemIdentifierOpenLinkInNewWindow", "WKMenuItemIdentifierDownloadLinkedFile", "WKMenuItemIdentifierSearchWeb"].contains($0.identifier?.rawValue) }
            #if SELFTEST
            SelfTest.menu = m.items.map(\.title).joined(separator: ","); m.removeAllItems()
            #endif
        }
    }

    init(_ b: Book, dir: URL, content: Content) {
        self.dir = dir; self.content = content
        let c = WKWebViewConfiguration()
        c.websiteDataStore = .nonPersistent()
        c.setURLSchemeHandler(BookFiles(dir.appending(path: "r")), forURLScheme: "leafmark")
        c.preferences.javaScriptCanOpenWindowsAutomatically = false
        web = PageView(frame: CGRect(x: 0, y: 0, width: 800, height: 900), configuration: c)
        super.init(b)
        c.userContentController.add(Weak(self), contentWorld: Self.world, name: "host")
        web.navigationDelegate = self
        web.setValue(false, forKey: "drawsBackground")
        web.resized = { [weak self] in self?.resized() }
        for x in content.chapters { before.append(before.last! + x.chars) }
        total = max(1, before.last!)
        chapter = max(0, min(content.chapters.count - 1, chapter))
        toc = content.toc.filter { index($0.href) != nil }
    }
    private final class Weak: NSObject, WKScriptMessageHandler {
        weak var to: WebReader?
        init(_ t: WebReader) { to = t }
        func userContentController(_ c: WKUserContentController, didReceive m: WKScriptMessage) { to?.userContentController(c, didReceive: m) }
    }
    override var view: NSView { web }

    private func index(_ href: String) -> Int? { let p = href.prefix { $0 != "#" }; return content.chapters.firstIndex { $0.href == p } ?? content.chapters.firstIndex { $0.href.lowercased() == p.lowercased() } }

    // ---- page setup ----

    private func resized() {
        guard web.bounds.width > 50, web.bounds.height > 50 else { return }
        if !started { started = true; load(chapter, "\(offset)", reading: false); return }
        NSObject.cancelPreviousPerformRequests(withTarget: self, selector: #selector(settle), object: nil)
        perform(#selector(settle), with: nil, afterDelay: 0.12)
    }
    @objc private func settle() { if ready && laidOut != web.bounds.size { restyle() } }

    /// `reading`: the reader or the voice asked for this chapter, so arriving there counts as reading.
    private func load(_ ch: Int, _ at: String, reading: Bool = true) {
        // `begun` turns true once the script runs in the new page; anything heard before that is from the old one.
        chapter = ch; loaded = ch; target = at; arriving = reading; begun = false; ready = false; picked = nil
        guard let p = content.chapters[ch].href.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed), let u = URL(string: "\(Self.origin)/b/\(p)") else { return }
        web.load(URLRequest(url: u))
    }
    private func js(_ s: String) { web.evaluateJavaScript(s, in: nil, in: Self.world) { r in if case .failure(let e) = r { NSLog("page script: %@", (e as NSError).userInfo.description) } } }
    private func quoted(_ s: String) -> String { String(decoding: (try? JSONEncoder().encode(s)) ?? Data("\"\"".utf8), as: UTF8.self) }
    private func json(_ o: Any) -> String { String(decoding: (try? JSONSerialization.data(withJSONObject: o)) ?? Data("[]".utf8), as: UTF8.self) }

    private func style() -> String {
        let s = Settings.shared, t = currentTheme(), w = web.bounds.width, h = web.bounds.height
        laidOut = web.bounds.size
        // A window taller than it is wide, as on a monitor turned upright, shows one page.
        let two = s.mode == "paged" && s.twoColumns && w > 900 && w > h
        // Long lines are hard to read, so a wide window grows its margins instead.
        let margin = two ? max(s.margin, (w - 1500) / 4) : max(s.margin, (w - s.fontSize * 40) / 2)
        let hex = { (c: UInt32) in String(format: "#%06x", c) }
        let font = ["sans": "-apple-system,sans-serif", "mono": "ui-monospace,monospace", "rounded": "ui-rounded,sans-serif", "newyork": "ui-serif,serif", "serif": "Georgia,serif"][s.font] ?? "'\(s.font.replacingOccurrences(of: "'", with: ""))',serif"
        return json(["width": w, "height": h, "paged": s.mode == "paged", "columns": two ? 2 : 1, "margin": Int(margin), "top": 28, "bottom": 40, "bg": hex(t.bg), "fg": hex(t.fg), "accent": hex(t.accent), "light": !t.dark && t.id == "day", "dim": t.dark,
                     "font": font, "size": s.fontSize, "line": s.lineHeight, "gap": s.gap, "indent": s.indent, "spacing": 0, "align": s.align, "hyphens": s.hyphens, "bold": false, "publisher": s.publisher, "animate": s.animate, "edge": false, "lang": book.language])
    }
    private func marksJson() -> String { json(marks.filter { $0.kind == 1 && $0.chapter == chapter }.map { ["id": $0.id, "start": $0.start, "end": $0.end, "color": $0.color] as [String: Any] }) }

    private static let script: String = {
        let page = Bundle.main.url(forResource: "reader", withExtension: "js").flatMap { try? String(contentsOf: $0, encoding: .utf8) } ?? ""
        // The page script calls Host.name(...); here that becomes a message. Trackpad and mouse wheel turn pages.
        return """
        window.Host = new Proxy({}, { get: (_, n) => (...a) => webkit.messageHandlers.host.postMessage([n, ...a]) });
        \(page)
        (() => { let sum = 0, last = 0, held = 0;
          addEventListener('wheel', e => { if (!window.LM_PAGED) return; e.preventDefault(); const now = Date.now(); if (now - last > 200) { sum = 0; held = 0; } last = now;
            const d = Math.abs(e.deltaX) > Math.abs(e.deltaY) ? e.deltaX : e.deltaY; sum += d; if (now > held && Math.abs(sum) > 30) { LM.turn(sum > 0 ? 1 : -1); sum = 0; held = now + 450; } }, { passive: false }); })();
        """
    }()
    func webView(_ w: WKWebView, didFinish n: WKNavigation!) { if loaded == chapter { begun = true; js(Self.script + ";LM_PAGED=\(Settings.shared.mode == "paged");LM.init(\(style()),\(target),\(marksJson()));") } }
    func webView(_ w: WKWebView, decidePolicyFor a: WKNavigationAction) async -> WKNavigationActionPolicy { a.navigationType == .other && a.request.url?.absoluteString.hasPrefix(Self.origin + "/b/") == true ? .allow : .cancel }
    func webViewWebContentProcessDidTerminate(_ w: WKWebView) { load(chapter, "\(offset)", reading: false) }

    override func restyle() { if ready { js("LM_PAGED=\(Settings.shared.mode == "paged");LM.style(\(style()))") } }
    override func marksChanged() { if ready { js("LM.marks(\(marksJson()))") } }
    override func wordsChanged() {
        guard ready else { return }
        let f = finder, c = chapter
        if f.isEmpty { js("LM.words([])"); return }
        web.evaluateJavaScript("LM.blocks()", in: nil, in: Self.world) { [weak self] r in
            let s = (try? r.get()) as? String ?? "[]"
            Task {
                let found = await Task.detached { ((try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [[Any]] ?? []).flatMap { b in
                    let o = b.first as? Int ?? 0
                    return f.ranges(in: b.last as? String ?? "").map { [o + $0.location, o + NSMaxRange($0)] }
                } }.value
                if let self, self.ready, self.chapter == c { self.js("LM.words(\(self.json(found)))") }
            }
        }
    }
    override func clearSelection() { super.clearSelection(); if ready { js("LM.clearSel()") } }

    // ---- moving ----

    override func turn(_ d: Int) { if ready { js("LM.turn(\(d))") } }
    private func edge(_ d: Int) {
        let n = chapter + d
        guard content.chapters.indices.contains(n) else { if d > 0 { progress = 1; footer = "The end"; read() }; return }
        load(n, d < 0 ? "-1" : "0")
    }
    override func go(_ c: Int, _ o: Int, reading: Bool = true) { let c = max(0, min(content.chapters.count - 1, c)); if c == chapter && ready { js("LM.goto(\(o),\(reading))") } else { load(c, "\(o)", reading: reading) } }
    override func goProgress(_ p: Double) {
        let want = Int(p * Double(total)), c = max(0, min(content.chapters.count - 1, (before.lastIndex { $0 <= want } ?? 0))), n = content.chapters[c].chars
        pendingFraction = n > 0 ? max(0, min(1, Double(want - before[c]) / Double(n))) : 0
        if c == chapter && ready { applyFraction() } else { load(c, "0") }
    }
    private func applyFraction() { let f = pendingFraction; pendingFraction = -1; if f >= 0 { js("LM.goto(\(Int(f * Double(chapterLength))))") } }
    private func open(_ href: String) {
        guard let c = index(href) else { return }
        let id = href.firstIndex(of: "#").map { String(href[href.index(after: $0)...]) } ?? ""
        if c == chapter && ready { js(id.isEmpty ? "LM.goto(0)" : "LM.gotoId(\(quoted(id)))") } else { load(c, id.isEmpty ? "0" : "{id:\(quoted(id))}") }
    }
    override func goToc(_ t: TocItem) { jump { open(t.href) } }
    override func goHit(_ h: Hit) { jump { if h.chapter == chapter && ready { js("LM.find(\(quoted(query)),\(h.nth))") } else { load(h.chapter, "{find:\(quoted(query)),nth:\(h.nth)}") } } }
    override func tocIndex() -> Int? { toc.lastIndex { (index($0.href) ?? 0) <= chapter } }
    override func find(_ q: String) async -> [Hit] { let d = dir.path; return await Task.detached { (try? Engine.call(["op": "search", "dir": d, "query": q])) ?? [] }.value }

    override func bookmarkHere() -> Mark? { marks.first { $0.kind == 0 && $0.chapter == chapter && $0.start >= pageTop && $0.start <= max(pageTop, pageEnd) } }
    override func addBookmark() {
        let (c, o) = (chapter, pageTop)
        web.evaluateJavaScript("LM.snippet()", in: nil, in: Self.world) { r in let t = (try? r.get()) as? String ?? ""; self.change { try $0.addMark(self.book.id, kind: 0, chapter: c, start: o, end: o, text: t) } }
    }
    func followNote() { if let l = note?.link { note = nil; jump { follow(l) } } }
    private func follow(_ link: String) { guard let u = URLComponents(string: link) else { return }; open(String(u.path.dropFirst(3)) + (u.fragment.map { "#\($0)" } ?? "")) }

    // ---- reading aloud ----

    override func sentences() async -> (from: Int, list: [Sentence])? {
        // A page that is still opening would look empty, and the voice would skip its chapter.
        if !ready && !closed { await withCheckedContinuation { waiting.append($0) } }
        let s = await withCheckedContinuation { k in web.evaluateJavaScript("LM.speech()", in: nil, in: Self.world) { k.resume(returning: (try? $0.get()) as? String ?? "") } }
        guard !closed, let o = (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any], let l = o["list"] as? [[Any]] else { return nil }
        return (o["from"] as? Int ?? 0, l.compactMap { a in a.count == 3 ? Sentence(start: a[0] as? Int ?? 0, end: a[1] as? Int ?? 0, text: a[2] as? String ?? "") : nil })
    }
    override func speaking(_ s: Sentence?) { if ready { js(s.map { "LM.speakAt(\($0.start),\($0.end))" } ?? "LM.speakAt(-1,-1)") } }
    override func spoke(_ s: Sentence, _ k: Int) { if ready { js("LM.follow(\(s.start),\(k))") } }
    override func advance() async -> Bool {
        guard chapter + 1 < content.chapters.count else { return false }
        await withCheckedContinuation { waiting.append($0); load(chapter + 1, "0") }
        return true
    }
    private var closed = false
    override func close() { closed = true; waiting.forEach { $0.resume() }; waiting = []; super.close(); web.configuration.userContentController.removeAllScriptMessageHandlers(); web.stopLoading() }

    /// Messages from reader.js.
    func userContentController(_ c: WKUserContentController, didReceive m: WKScriptMessage) {
        guard let a = m.body as? [Any], let name = a.first as? String else { return }
        func n(_ i: Int) -> Double { a.indices.contains(i) ? (a[i] as? NSNumber)?.doubleValue ?? 0 : 0 }
        func s(_ i: Int) -> String { a.indices.contains(i) ? a[i] as? String ?? "" : "" }
        switch name {
        case "ready":
            ready = true
            if laidOut != web.bounds.size { restyle() }
            if pendingFraction >= 0 { applyFraction() } else if arriving { read() }
            arriving = false
            marksChanged(); wordsChanged()
            waiting.forEach { $0.resume() }; waiting = []
        case "position":
            guard begun else { return }
            let page = Int(n(3)), pages = max(1, Int(n(4))), len = Int(n(5)), end = n(6) != 0
            offset = Int(n(1)); pageTop = Int(n(2)); chapterLength = len
            pageEnd = page + 1 >= pages ? len : pageTop + len / pages * 3 / 4
            let ch = content.chapters[chapter].chars, within = end ? ch : len > 0 ? offset * ch / len : 0
            progress = end && chapter == content.chapters.count - 1 ? 1 : max(0, min(0.999, Double(before[chapter] + within) / Double(total)))
            place = tocIndex().map { toc[$0].title } ?? ""
            footer = "\(page + 1) of \(pages)  ·  \(String(format: "%.1f", progress * 100))%"
            if ready && n(7) != 0 { read() }
        case "edge": edge(Int(n(1)))
        case "tap": if picked != nil { clearSelection() } else if n(1) < 0.25 { turn(-1) } else if n(1) > 0.75 { turn(1) }
        case "mark": editing = marks.first { $0.id == Int64(n(1)) }
        case "note": note = (s(1), s(2))
        case "selection": picked = s(1).isEmpty ? nil : Picked(text: s(1), start: Int(n(2)), end: Int(n(3)), top: n(4))
        case "link":
            if s(1).hasPrefix(Self.origin + "/b/") { jump { follow(s(1)) } } else if let u = URL(string: s(1)), ["http", "https", "mailto"].contains(u.scheme) { NSWorkspace.shared.open(u) }
        case "image": if let u = URLComponents(string: s(1)) { NSWorkspace.shared.open(dir.appending(path: "r/" + u.path.dropFirst(3))) }
        default: break
        }
    }
}

/// Serves one unpacked book, and nothing else, to its page.
private final class BookFiles: NSObject, WKURLSchemeHandler {
    private let root: URL
    init(_ r: URL) { root = r.resolvingSymlinksInPath() }
    func webView(_ w: WKWebView, stop t: any WKURLSchemeTask) {}
    func webView(_ w: WKWebView, start t: any WKURLSchemeTask) {
        guard let u = t.request.url, u.path.hasPrefix("/b/"), let f = file(String(u.path.dropFirst(3))), let d = try? Data(contentsOf: f) else { t.didFailWithError(URLError(.fileDoesNotExist)); return }
        let e = f.pathExtension.lowercased()
        let mime = ["html", "htm", "xhtml", "xml"].contains(e) ? "text/html; charset=utf-8" : e == "css" ? "text/css; charset=utf-8" : UTType(filenameExtension: e)?.preferredMIMEType ?? "application/octet-stream"
        // Books are untrusted: their own scripts, frames, forms and any network access are refused.
        let csp = "default-src 'none'; img-src leafmark: data:; style-src leafmark: 'unsafe-inline'; font-src leafmark: data:; media-src leafmark:; connect-src leafmark:; form-action 'none'; base-uri 'none'"
        t.didReceive(HTTPURLResponse(url: u, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: ["Content-Type": mime, "Content-Length": "\(d.count)", "Content-Security-Policy": csp, "Access-Control-Allow-Origin": "*"])!)
        t.didReceive(d); t.didFinish()
    }
    private func file(_ rel: String) -> URL? {
        var f = root.appending(path: rel)
        if !FileManager.default.fileExists(atPath: f.path) {
            f = root
            for part in rel.split(separator: "/") where part != ".." { guard let n = try? FileManager.default.contentsOfDirectory(atPath: f.path).first(where: { $0.lowercased() == part.lowercased() }) else { return nil }; f.append(path: n) }
        }
        let r = f.resolvingSymlinksInPath().path
        return r.hasPrefix(root.path + "/") ? URL(filePath: r) : nil
    }
}

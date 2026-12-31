import PDFKit
import SwiftUI

/// A PDF page drawn from a picture, so DjVu books and comics share the PDF view.
private final class PicturePage: PDFPage {
    private let size: CGSize, words: String
    private let picture: () -> CGImage?
    private static let cache: NSCache<PicturePage, CGImage> = { let c = NSCache<PicturePage, CGImage>(); c.countLimit = 12; return c }()
    init(size: CGSize, words: String, picture: @escaping () -> CGImage?) { self.size = size; self.words = words; self.picture = picture; super.init() }
    override func bounds(for box: PDFDisplayBox) -> CGRect { CGRect(origin: .zero, size: size) }
    override var string: String? { words }
    override var numberOfCharacters: Int { 0 }
    override func draw(with box: PDFDisplayBox, to c: CGContext) {
        let r = CGRect(origin: .zero, size: size)
        c.setFillColor(.white); c.fill(r)
        guard let i = Self.cache.object(forKey: self) ?? picture() else { return }
        Self.cache.setObject(i, forKey: self)
        c.interpolationQuality = .high
        c.draw(i, in: r)
    }
}

/// PDF, DjVu and comics. The "chapter" of a position is the page number.
@MainActor final class PagesReader: Reader {
    private final class SizedView: PDFView {
        var resized: () -> Void = {}
        override func setFrameSize(_ s: NSSize) { super.setFrameSize(s); resized() }
    }
    private let pdf = SizedView(), doc: PDFDocument
    private var observers: [NSObjectProtocol] = [], restoring = true, opened = false
    private var searchable: [String]? // page texts of a DjVu book

    /// `password` is asked for by the window when `Locked` is thrown.
    struct Locked: Error {}
    static func open(_ b: Book, password: String?) async throws -> PagesReader {
        switch b.format {
        case "pdf":
            guard let d = PDFDocument(url: URL(filePath: b.path)) else { throw Failure("This PDF is damaged and cannot be opened.") }
            if d.isLocked, !d.unlock(withPassword: password ?? "") { throw Locked() }
            struct Info: Decodable { let toc: [TocItem] }
            let toc: [TocItem] = await Task.detached { ((try? Engine.call(["op": "pdf_info", "path": b.path])) as Info?)?.toc ?? [] }.value
            return PagesReader(b, d, toc, nil)
        case "djvu":
            let (f, texts) = try await Task.detached { let f = try DjvuFile(b.path); return (f, f.info.sizes.indices.map { f.text($0) }) }.value
            let d = PDFDocument()
            for (i, s) in f.info.sizes.enumerated() {
                let w = CGFloat(max(1, s[0])), h = CGFloat(max(1, s[1])), k = 612 / w
                d.insert(PicturePage(size: CGSize(width: 612, height: h * k), words: texts[i]) { f.image(i, width: min(2400, max(1200, Int(w)))) }, at: i)
            }
            return PagesReader(b, d, f.info.toc, texts)
        default:
            let (dir, c) = try await Library.shared.open(b)
            let d = PDFDocument()
            for (i, p) in c.chapters.enumerated() {
                let u = dir.appending(path: "r/\(p.href)")
                let src = CGImageSourceCreateWithURL(u as CFURL, nil), o = src.flatMap { CGImageSourceCopyPropertiesAtIndex($0, 0, nil) } as? [CFString: Any]
                let w = (o?[kCGImagePropertyPixelWidth] as? CGFloat) ?? 600, h = (o?[kCGImagePropertyPixelHeight] as? CGFloat) ?? 900
                d.insert(PicturePage(size: CGSize(width: 612, height: h * 612 / max(1, w)), words: "") { CGImageSourceCreateWithURL(u as CFURL, nil).flatMap { CGImageSourceCreateImageAtIndex($0, 0, nil) } }, at: i)
            }
            return PagesReader(b, d, c.toc, nil)
        }
    }
    private init(_ b: Book, _ d: PDFDocument, _ t: [TocItem], _ texts: [String]?) {
        doc = d; searchable = texts
        super.init(b)
        toc = t
        pdf.document = d; pdf.autoScales = true; pdf.displaysPageBreaks = true
        restyle()
        pdf.resized = { [weak self] in DispatchQueue.main.async { self?.arrange(); self?.underline() } }
        observers.append(NotificationCenter.default.addObserver(forName: .PDFViewPageChanged, object: pdf, queue: .main) { [weak self] _ in MainActor.assumeIsolated { self?.moved() } })
        observers.append(NotificationCenter.default.addObserver(forName: .PDFViewVisiblePagesChanged, object: pdf, queue: .main) { [weak self] _ in MainActor.assumeIsolated { self?.underline() } })
        observers.append(NotificationCenter.default.addObserver(forName: .PDFViewSelectionChanged, object: pdf, queue: .main) { [weak self] _ in MainActor.assumeIsolated { self?.selected() } })
        chapter = max(0, min(d.pageCount - 1, chapter))
        describe(); marksChanged(); wordsChanged()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { [weak self] in guard let self else { return }; if let p = doc.page(at: chapter) { pdf.go(to: p) }; DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { self.opened = true; self.restoring = false; self.underline() } }
    }
    override var view: NSView { pdf }

    /// Pages on screen. Side by side, both count as the place being read.
    private var visible: [Int] { pdf.displayMode == .singlePageContinuous ? pdf.currentPage.map { [doc.index(for: $0)] } ?? [] : pdf.visiblePages.map { doc.index(for: $0) }.sorted() }
    private func describe() {
        let n = doc.pageCount, end = pdf.displayMode != .singlePageContinuous && visible.contains(chapter) && visible.last == n - 1
        progress = n <= 1 || end ? 1 : Double(chapter) / Double(n - 1)
        place = tocIndex().map { toc[$0].title } ?? ""
        footer = "\(chapter + 1) of \(n)  ·  \(Int(progress * 100))%"
    }
    private func moved() { if !restoring, let i = visible.first, !visible.contains(chapter) { settle(i) } }
    private func settle(_ i: Int, reading: Bool = true) {
        chapter = i; offset = 0
        describe()
        if reading { read() }
    }
    private var pick: DispatchWorkItem?
    private func selected() {
        pick?.cancel()
        let w = DispatchWorkItem { [weak self] in
            guard let self else { return }
            guard let s = pdf.currentSelection, let t = s.string, !t.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, let p = s.pages.first else { picked = nil; return }
            let r = pdf.convert(s.bounds(for: p), from: p), c = p.characterIndex(at: CGPoint(x: s.bounds(for: p).minX + 1, y: s.bounds(for: p).midY))
            picked = Picked(text: t, start: max(0, c), end: max(0, c) + t.utf16.count, top: pdf.isFlipped ? r.minY / pdf.bounds.height : 1 - r.maxY / pdf.bounds.height)
        }
        pick = w
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25, execute: w)
    }

    override func turn(_ d: Int) { if d > 0 { pdf.goToNextPage(nil) } else { pdf.goToPreviousPage(nil) } }
    /// How far down a page is differs from screen to screen, so other devices agree on the page only.
    override func isAt(_ b: Book) -> Bool { b.chapter == chapter }
    override func go(_ c: Int, _ o: Int, reading: Bool = true) {
        guard let p = doc.page(at: max(0, min(doc.pageCount - 1, c))) else { return }
        chapter = doc.index(for: p) // first, so the page change this causes is not taken for the reader's
        pdf.go(to: p)
        settle(chapter, reading: reading)
    }
    override func goProgress(_ p: Double) { go(Int((p * Double(doc.pageCount - 1)).rounded()), 0) }
    override func goToc(_ t: TocItem) { jump { go(Int(t.href) ?? 0, 0) } }
    override func goHit(_ h: Hit) {
        jump { go(h.chapter, 0) }
        if let p = doc.page(at: h.chapter), let r = ranges(of: query, in: p.string ?? "").dropFirst(h.nth).first, searchable == nil, let s = p.selection(for: r) { pdf.go(to: s); pdf.highlightedSelections = [s]; s.color = .systemOrange }
    }
    override func tocIndex() -> Int? { toc.lastIndex { (Int($0.href) ?? 0) <= chapter } }

    /// Finds text even where the page breaks a line inside it.
    private nonisolated func ranges(of q: String, in t: String) -> [NSRange] {
        let words = q.split(whereSeparator: \.isWhitespace).map { NSRegularExpression.escapedPattern(for: String($0)) }.joined(separator: "\\s+")
        guard !words.isEmpty, let x = try? NSRegularExpression(pattern: words, options: .caseInsensitive) else { return [] }
        return x.matches(in: t, range: NSRange(t.startIndex..., in: t)).map(\.range)
    }
    override func find(_ q: String) async -> [Hit] {
        var out: [Hit] = []
        for i in 0..<doc.pageCount {
            if i % 20 == 0 { await Task.yield(); if query.trimmingCharacters(in: .whitespaces) != q { return [] } }
            let t = (searchable?[i] ?? doc.page(at: i)?.string ?? "") as NSString
            for (n, r) in ranges(of: q, in: t as String).enumerated() {
                let a = max(0, r.location - 40), b = min(t.length, NSMaxRange(r) + 60)
                let flat = { (x: NSRange) in t.substring(with: x).replacingOccurrences(of: "\n", with: " ") }
                out.append(Hit(chapter: i, nth: n, before: flat(NSRange(location: a, length: r.location - a)), text: flat(r), after: flat(NSRange(location: NSMaxRange(r), length: b - NSMaxRange(r)))))
                if out.count >= 500 { return out }
            }
        }
        return out
    }

    override func restyle() {
        let t = currentTheme()
        pdf.backgroundColor = NSColor(hex: t.bg).blended(withFraction: 0.08, of: .black) ?? .windowBackgroundColor
        arrange()
        // Dark themes turn the pages dark as well, keeping colours recognisable.
        if t.dark { let i = CIFilter(name: "CIColorInvert")!, h = CIFilter(name: "CIHueAdjust", parameters: ["inputAngle": Float.pi])!; pdf.contentFilters = [i, h]; pdf.backgroundColor = .white } else { pdf.contentFilters = [] }
    }
    /// One page, two or a scroll. A window taller than it is wide, as on a monitor turned upright, shows one page.
    private func arrange() {
        let s = Settings.shared, two = s.mode == "paged" && s.twoColumns && pdf.bounds.width >= pdf.bounds.height
        let m: PDFDisplayMode = s.mode == "paged" ? (two ? .twoUp : .singlePage) : .singlePageContinuous
        guard pdf.displayMode != m else { return }
        let c = chapter
        restoring = true; pdf.displayMode = m; pdf.displaysAsBook = two; pdf.autoScales = true
        if let p = doc.page(at: c) { pdf.go(to: p) }
        DispatchQueue.main.async { self.restoring = !self.opened }
    }
    private var drawn: [(PDFPage, PDFAnnotation)] = []
    override func marksChanged() {
        for (p, a) in drawn { p.removeAnnotation(a) }
        drawn = []
        for m in marks where m.kind == 1 {
            guard let p = doc.page(at: m.chapter), searchable == nil, let r = ranges(of: m.text, in: p.string ?? "").min(by: { abs($0.location - m.start) < abs($1.location - m.start) }), let s = p.selection(for: r) else { continue }
            for l in s.selectionsByLine() {
                let a = PDFAnnotation(bounds: l.bounds(for: p), forType: m.color == 4 ? .underline : .highlight, withProperties: nil)
                a.color = NSColor(hex: markColors[max(0, min(4, m.color))]).withAlphaComponent(m.color == 4 ? 1 : 0.5)
                p.addAnnotation(a); drawn.append((p, a))
            }
        }
    }
    private var underlined: [Int: [PDFAnnotation]] = [:], words = WordFinder([])
    override func wordsChanged() {
        for (i, l) in underlined { for a in l { doc.page(at: i)?.removeAnnotation(a) } }
        underlined = [:]; words = finder
        underline()
    }
    /// Looked-up words are marked on a page when it first comes into view. DjVu pages do not say where their words are.
    private func underline() {
        guard searchable == nil, !words.isEmpty else { return }
        for p in pdf.visiblePages {
            let i = doc.index(for: p)
            guard underlined[i] == nil else { continue }
            underlined[i] = words.ranges(in: p.string ?? "").compactMap { p.selection(for: $0) }.flatMap { $0.selectionsByLine() }.map { l in
                let a = PDFAnnotation(bounds: l.bounds(for: p), forType: .underline, withProperties: nil)
                a.color = NSColor(hex: 0x0F766E).withAlphaComponent(0.8)
                p.addAnnotation(a)
                return a
            }
        }
    }
    override func clearSelection() { super.clearSelection(); pdf.clearSelection() }
    override func bookmarkHere() -> Mark? { marks.first { $0.kind == 0 && $0.chapter == chapter } }
    override func addBookmark() { let c = chapter; change { try $0.addMark(book.id, kind: 0, chapter: c, start: 0, end: 0, text: "Page \(c + 1)") } }

    // ---- reading aloud ----

    override func sentences() async -> (from: Int, list: [Sentence])? {
        let t = searchable?[chapter] ?? doc.page(at: chapter)?.string ?? ""
        var out: [Sentence] = []
        let flat = t.replacingOccurrences(of: "\n", with: " ")
        flat.enumerateSubstrings(in: flat.startIndex..., options: .bySentences) { s, r, _, _ in if let s, s.contains(where: \.isLetter) { out.append(Sentence(start: r.lowerBound.utf16Offset(in: flat), end: r.upperBound.utf16Offset(in: flat), text: s)) } }
        if out.isEmpty && !toast_shown { toast_shown = true; show("This page has no text to read aloud") }
        return (0, out)
    }
    private var toast_shown = false
    override func speaking(_ s: Sentence?) {
        guard searchable == nil, let s, let p = doc.page(at: chapter), let x = p.selection(for: NSRange(location: s.start, length: s.text.utf16.count)) else { pdf.highlightedSelections = nil; return }
        x.color = NSColor(hex: currentTheme().accent).withAlphaComponent(0.35)
        pdf.highlightedSelections = [x]
    }
    override func advance() async -> Bool {
        // Skip pages without text, such as pictures, but give up at the end.
        var n = chapter + 1
        while n < doc.pageCount { if (searchable?[n] ?? doc.page(at: n)?.string ?? "").contains(where: \.isLetter) { go(n, 0); return true }; n += 1 }
        return false
    }
    override func close() { observers.forEach(NotificationCenter.default.removeObserver); observers = []; super.close() }
}

import AppKit
import Observation
import PDFKit
import SwiftUI

/// Settings shared by every window.
final class Settings: ObservableObject {
    static let shared = Settings()
    @AppStorage("theme") var theme = "day"
    @AppStorage("followNight") var followNight = false
    @AppStorage("font") var font = "serif"
    @AppStorage("fontSize") var fontSize = 19.0
    @AppStorage("lineHeight") var lineHeight = 1.5
    @AppStorage("margin") var margin = 48.0
    @AppStorage("gap") var gap = 0.4
    @AppStorage("indent") var indent = 1.2
    @AppStorage("align") var align = "justify"
    @AppStorage("hyphens") var hyphens = true
    @AppStorage("publisher") var publisher = false
    @AppStorage("mode") var mode = "paged"
    @AppStorage("columns") var twoColumns = true
    @AppStorage("underlineWords") var underlineWords = true
    @AppStorage("animate") var animate = true
    @AppStorage("sort") var sort = "opened"
    @AppStorage("folders") var folders = ""
    @AppStorage("translateTo") var translateTo = ""
    @AppStorage("voice") var voice = ""
    @AppStorage("rate") var rate = 0.5
    @AppStorage("sleepMinutes") var sleepMinutes = 45
    var folderList: [String] { get { folders.split(separator: "\n").map(String.init) } set { folders = newValue.joined(separator: "\n") } }
}

@MainActor @Observable final class Library {
    static let shared = Library()
    nonisolated static let types = ["epub", "pdf", "mobi", "azw", "azw3", "prc", "fb2", "fbz", "djvu", "djv", "doc", "docx", "odt", "rtf", "chm", "cbz", "cbr", "txt", "md", "markdown", "html", "htm", "xhtml", "zip"]
    /// Folders are not searched for plain text files, which are rarely books.
    private nonisolated static let scanned = Set(types).subtracting(["txt", "md", "markdown", "html", "htm", "xhtml", "zip"])

    private(set) var books: [Book] = []
    private(set) var shelves: [Shelf] = []
    private(set) var links: [Int64: Set<Int64>] = [:]
    private(set) var version = 0
    private(set) var words: [Word] = []
    var cloudStatus = CloudStatus()
    var busy: String?
    var message: String?

    @ObservationIgnored let home: URL
    @ObservationIgnored let db: Database
    @ObservationIgnored private(set) var cloud: Cloud!

    private init() {
        // LEAFMARK_HOME lets tests use a library of their own.
        home = ProcessInfo.processInfo.environment["LEAFMARK_HOME"].map { URL(filePath: $0) } ?? URL.applicationSupportDirectory.appending(path: "Leafmark")
        do {
            for d in ["books", "covers", "cache"] { try FileManager.default.createDirectory(at: home.appending(path: d), withIntermediateDirectories: true) }
            db = try Database(home.appending(path: "library.db").path)
        } catch { fatalError("The library folder cannot be used: \(error.localizedDescription)") }
        cloud = Cloud(db, folder: home) { s in Task { @MainActor in Library.shared.cloudStatus = s } }
        refresh()
    }

    func refresh() { books = db.books(); shelves = db.shelves(); links = db.shelfLinks(); words = db.words(); version += 1 }
    /// Keeps a looked-up word, together with the spelling it was selected in.
    func learn(_ seen: String, _ e: WordEntry, in book: Int64) {
        let seen = seen.trimmingCharacters(in: .whitespacesAndNewlines.union(.punctuationCharacters)).replacingOccurrences(of: "\n", with: " ").lowercased(), old = words.first { $0.word == e.word }
        guard old?.forms.contains(seen) != true else { return }
        do { try db.putWord(e.word, forms: (old?.forms ?? []) + [seen], meaning: e.senses.first?.text ?? "", book: book) } catch { message = error.localizedDescription }
        wordsChanged()
    }
    func forget(_ w: Word) { do { try db.removeWord(w.id) } catch { message = error.localizedDescription }; wordsChanged() }
    private func wordsChanged() { words = db.words(); NotificationCenter.default.post(name: .words, object: nil) }
    func edit(_ f: (Database) throws -> Void) { do { try f(db) } catch { message = error.localizedDescription }; refresh() }
    func cover(_ b: Book) -> URL { home.appending(path: "covers/\(b.id).jpg") }

    @ObservationIgnored private var wait: Task<Void, Never>?
    /// Sync now, or shortly after the last of several quick changes.
    func sync(after seconds: Double = 0) {
        wait?.cancel()
        wait = Task {
            if seconds > 0 { try? await Task.sleep(for: .seconds(seconds)) }
            guard !Task.isCancelled else { return }
            let work = Task { await self.cloud.sync() } // finishes even if a newer request replaces this one
            if await work.value { self.refresh(); NotificationCenter.default.post(name: .synced, object: nil) }
        }
    }

    @ObservationIgnored private var placed: Task<Void, Never>?
    /// Sends a new place within 15 seconds, however often it changes until then: a voice moves it with every sentence.
    private func syncPlace() {
        guard placed == nil else { return }
        placed = Task { try? await Task.sleep(for: .seconds(15)); placed = nil; sync() }
    }

    // ---- adding books ----

    @discardableResult func add(_ urls: [URL], quiet: Bool = false) async -> [Int64] {
        var files: [URL] = [], failed: [String] = [], ids: [Int64] = []
        for u in urls {
            var dir: ObjCBool = false
            FileManager.default.fileExists(atPath: u.path, isDirectory: &dir)
            if !dir.boolValue { files.append(u); continue }
            files += await Task.detached { Self.contents(u) }.value
        }
        for (n, f) in files.enumerated() {
            if files.count > 1 { busy = "Adding \(n + 1) of \(files.count)" }
            let db = db, home = home
            do { ids.append(try await Task.detached { try Self.add(f, db, home) }.value) } catch { failed.append("\(f.lastPathComponent): \(error.localizedDescription)") }
            if n % 10 == 9 { refresh() }
        }
        busy = nil
        refresh()
        if !failed.isEmpty && !quiet { message = failed.prefix(5).joined(separator: "\n") + (failed.count > 5 ? "\nand \(failed.count - 5) more" : "") }
        if !ids.isEmpty { sync(after: 2) }
        return ids
    }
    func rescan() async { await keepAll(); let f = Settings.shared.folderList; if !f.isEmpty { await add(f.map { URL(filePath: $0) }, quiet: true) } }

    /// Copies in books that older versions left where they were. Those on a disk that is not connected wait for another start.
    private func keepAll() async {
        let db = db, home = home, old = books.filter { !Self.isKept($0, home) }
        guard !old.isEmpty else { return }
        await Task.detached {
            for b in old where FileManager.default.isReadableFile(atPath: b.path) {
                let f = URL(filePath: b.path), s = Self.stat(f)
                do { try db.set(b.id, ["path": Self.keep(f, b.hash, home)]); try db.setSource(f.path, s.size, s.modified, b.id) } catch { NSLog("Could not keep a copy of book \(b.id): \(error.localizedDescription)") }
            }
        }.value
        refresh()
    }
    private nonisolated static func isKept(_ b: Book, _ home: URL) -> Bool { b.path.hasPrefix(home.appending(path: "books").path + "/") }
    private nonisolated static func stat(_ f: URL) -> (size: Int64, modified: Int64) {
        let a = try? FileManager.default.attributesOfItem(atPath: f.resolvingSymlinksInPath().path)
        return ((a?[.size] as? NSNumber)?.int64Value ?? -1, Int64(((a?[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0) * 1000))
    }
    /// Copies a file into the library, so the book survives when the original is moved or deleted.
    private nonisolated static func keep(_ f: URL, _ hash: String, _ home: URL) throws -> String {
        let m = FileManager.default, dir = home.appending(path: "books/\(hash)"), dest = dir.appending(path: f.lastPathComponent)
        if m.fileExists(atPath: dest.path) { return dest.path }
        try m.createDirectory(at: dir, withIntermediateDirectories: true)
        let tmp = dir.appending(path: ".incoming-\(UUID().uuidString)")
        defer { try? m.removeItem(at: tmp) }
        try m.copyItem(at: f.resolvingSymlinksInPath(), to: tmp)
        try m.moveItem(at: tmp, to: dest)
        return dest.path
    }

    private nonisolated static func contents(_ u: URL) -> [URL] {
        let e = FileManager.default.enumerator(at: u, includingPropertiesForKeys: [.isRegularFileKey], options: [.skipsHiddenFiles, .skipsPackageDescendants])
        return (e?.allObjects as? [URL] ?? []).filter { scanned.contains($0.pathExtension.lowercased()) || $0.lastPathComponent.lowercased().hasSuffix(".fb2.zip") }
    }
    private nonisolated static func add(_ f: URL, _ db: Database, _ home: URL) throws -> Int64 {
        let s = stat(f)
        if let id = db.source(f.path, s.size, s.modified), let b = db.book(id), FileManager.default.fileExists(atPath: b.path) { return id }
        let hash: String = try Engine.call(["op": "fingerprint", "path": f.path])
        // The same book again: keep one entry, and restore its file if that was lost.
        if let b = db.books(hash: hash).first {
            if !isKept(b, home) || !FileManager.default.fileExists(atPath: b.path) { try db.set(b.id, ["path": keep(f, hash, home)]) }
            try db.setSource(f.path, s.size, s.modified, b.id)
            return b.id
        }
        let tmp = home.appending(path: "covers/tmp-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tmp) }
        let m: Meta = try Engine.call(["op": "probe", "path": f.path, "cover": tmp.path])
        let id = try db.insert(path: keep(f, hash, home), hash: hash, meta: m)
        try db.setSource(f.path, s.size, s.modified, id)
        var img = m.cover == true ? NSImage(contentsOf: tmp) : nil
        if m.format == "pdf", let p = PDFDocument(url: f)?.page(at: 0) { img = p.thumbnail(of: CGSize(width: 400, height: 600), for: .cropBox) }
        if m.format == "djvu", let c = try? DjvuFile(f.path).image(0, width: 400) { img = NSImage(cgImage: c, size: .zero) }
        if let img, let c = img.cgImage(forProposedRect: nil, context: nil, hints: nil), c.width > 0 {
            let w = min(400, c.width), h = max(1, c.height * w / c.width)
            if let x = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) {
                x.interpolationQuality = .high
                x.setFillColor(.white); x.fill(CGRect(x: 0, y: 0, width: w, height: h)); x.draw(c, in: CGRect(x: 0, y: 0, width: w, height: h))
                if let o = x.makeImage(), let d = NSBitmapImageRep(cgImage: o).representation(using: .jpeg, properties: [.compressionFactor: 0.85]) { try? d.write(to: home.appending(path: "covers/\(id).jpg")); try db.set(id, ["cover": true]) }
            }
        }
        return id
    }

    /// Takes the book off this Mac's list. The library's copy goes to the Trash, as it may be the last one; the original is not touched.
    func remove(_ b: Book) {
        edit { try $0.remove(b.id) }
        guard db.book(b.id) == nil else { return }
        let f = URL(filePath: b.path)
        if Self.isKept(b, home), FileManager.default.fileExists(atPath: f.path) {
            do { try FileManager.default.trashItem(at: f, resultingItemURL: nil); try? FileManager.default.removeItem(at: f.deletingLastPathComponent()) } catch { message = error.localizedDescription }
        }
        try? FileManager.default.removeItem(at: cover(b)); try? FileManager.default.removeItem(at: home.appending(path: "cache/\(b.id)"))
    }

    // ---- opening ----

    private nonisolated static let cacheVersion = 2
    /// A book that was unpacked before can be read even if its file is lost.
    func canOpen(_ b: Book) -> Bool { FileManager.default.isReadableFile(atPath: b.path) || FileManager.default.fileExists(atPath: home.appending(path: "cache/\(b.id)/v\(Self.cacheVersion)").path) }
    /// Unpacked form of a reflowable book or comic, converted on first use.
    func open(_ b: Book) async throws -> (URL, Content) {
        let dir = home.appending(path: "cache/\(b.id)"), stamp = dir.appending(path: "v\(Self.cacheVersion)")
        return try await Task.detached {
            if FileManager.default.fileExists(atPath: stamp.path), let c = try? JSONDecoder().decode(Content.self, from: Data(contentsOf: dir.appending(path: "book.json"))) { return (dir, c) }
            try? FileManager.default.removeItem(at: dir)
            do { let c: Content = try Engine.call(["op": "convert", "path": b.path, "dir": dir.path]); try Data().write(to: stamp); return (dir, c) } catch { try? FileManager.default.removeItem(at: dir); throw error }
        }.value
    }

    /// `at` is when the reader got there, or 0 if the book was only opened.
    func savePosition(_ id: Int64, _ chapter: Int, _ offset: Int, _ progress: Double, at: Int64) {
        guard let b = db.book(id) else { return }
        let status = progress >= 0.995 || b.status == Status.done ? Status.done : Status.reading
        // Only real reading counts as moving; see Library.kt.
        if at > b.moved && (b.chapter != chapter || b.offset != offset || b.progress != progress) { try? db.set(id, ["chapter": chapter, "pos": offset, "progress": progress, "opened": nowMs(), "moved": at, "status": status]); syncPlace() }
        else { try? db.set(id, ["opened": nowMs(), "status": status]) }
        if let i = books.firstIndex(where: { $0.id == id }), let n = db.book(id) { books[i] = n }
    }

    func exportQuotes(_ marks: [Mark]) -> String {
        Dictionary(grouping: marks, by: \.book).compactMap { id, m in db.book(id).map { ($0, m) } }.sorted { $0.0.title < $1.0.title }.map { b, m in
            "# \(b.title)\n" + (b.author.isEmpty ? "" : "\(b.author)\n") + "\n" + m.sorted { ($0.chapter, $0.start) < ($1.chapter, $1.start) }.map { "> " + $0.text.replacingOccurrences(of: "\n", with: "\n> ") + "\n" + ($0.note.isEmpty ? "" : "\n\($0.note)\n") }.joined(separator: "\n")
        }.joined(separator: "\n")
    }
}
extension Notification.Name { static let synced = Notification.Name("leafmark.synced") }

struct PageTheme { let id: String, name: String, bg: UInt32, fg: UInt32, accent: UInt32, dark: Bool }
let pageThemes = [
    PageTheme(id: "day", name: "Day", bg: 0xFDFDFB, fg: 0x1B1F1E, accent: 0x0F766E, dark: false), PageTheme(id: "paper", name: "Paper", bg: 0xF6EFDF, fg: 0x33291B, accent: 0xA3561B, dark: false),
    PageTheme(id: "sage", name: "Sage", bg: 0xDDE8DB, fg: 0x21302A, accent: 0x1F6B52, dark: false), PageTheme(id: "dusk", name: "Dusk", bg: 0x2B3238, fg: 0xC9D1D3, accent: 0xF2A541, dark: true),
    PageTheme(id: "night", name: "Night", bg: 0x14191B, fg: 0xA9B4B3, accent: 0x5FBFAE, dark: true), PageTheme(id: "black", name: "Black", bg: 0x000000, fg: 0x9A9A9A, accent: 0xD98E3A, dark: true),
]
@MainActor func currentTheme() -> PageTheme {
    let s = Settings.shared, night = NSApp.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua
    let t = pageThemes.first { $0.id == s.theme } ?? pageThemes[0]
    return s.followNight && night && !t.dark ? pageThemes[4] : t
}
extension Color { init(hex: UInt32) { self.init(red: Double(hex >> 16 & 255) / 255, green: Double(hex >> 8 & 255) / 255, blue: Double(hex & 255) / 255) } }
extension NSColor { convenience init(hex: UInt32) { self.init(srgbRed: CGFloat(hex >> 16 & 255) / 255, green: CGFloat(hex >> 8 & 255) / 255, blue: CGFloat(hex & 255) / 255, alpha: 1) } }
let markColors: [UInt32] = [0xF5CF5A, 0x7ECB8F, 0x7DB7EE, 0xF0958F, 0x8A9A98]

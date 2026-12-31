import AVFoundation
import Observation
import PDFKit
import SwiftUI
import WebKit

struct Picked: Equatable { var text: String, start: Int, end: Int, top: Double }
func isEnglish(_ language: String) -> Bool { language.isEmpty || language.lowercased().hasPrefix("en") }
struct Sentence { let start: Int, end: Int, text: String }

/// What the reader window needs, whichever kind of book is open.
@MainActor @Observable class Reader: NSObject {
    let book: Book
    let lib = Library.shared
    var toc: [TocItem] = []
    var chapter: Int
    var offset: Int
    var progress: Double
    var footer = ""
    var place = ""
    var marks: [Mark] = []
    var picked: Picked?
    var note: (text: String, link: String)?
    var editing: Mark?
    var hits: [Hit] = []
    var searching = false
    var query = ""
    var canGoBack = false
    var toast: String?
    @ObservationIgnored private var history: [(Int, Int)] = []
    /// When the place shown here was reached, on this device or another.
    @ObservationIgnored private var known: Int64
    @ObservationIgnored lazy var speaker = Speaker(self)

    init(_ b: Book) { book = b; chapter = b.chapter; offset = b.offset; progress = b.progress; known = b.moved; super.init(); marks = lib.db.marks(b.id) }

    // Each kind of book supplies these.
    var view: NSView { fatalError() }
    func turn(_ d: Int) {}
    /// `reading` is false when a sync moves the page, which must not count as reading.
    func go(_ chapter: Int, _ offset: Int, reading: Bool = true) {}
    func isAt(_ b: Book) -> Bool { b.chapter == chapter && b.offset == offset }
    func goProgress(_ p: Double) {}
    func goToc(_ t: TocItem) {}
    func goHit(_ h: Hit) {}
    func tocIndex() -> Int? { nil }
    func find(_ q: String) async -> [Hit] { [] }
    func restyle() {}
    func marksChanged() {}
    func wordsChanged() {}
    /// Looked-up words to underline here. The dictionary is English, so other languages have none.
    var finder: WordFinder { WordFinder(Settings.shared.underlineWords && isEnglish(book.language) ? lib.words : []) }
    func clearSelection() { picked = nil }
    func bookmarkHere() -> Mark? { nil }
    func addBookmark() {}
    /// The text to read aloud, and the letter to begin at. Nil if the book was closed meanwhile.
    func sentences() async -> (from: Int, list: [Sentence])? { nil }
    func speaking(_ s: Sentence?) {}
    func spoke(_ s: Sentence, _ k: Int) {}
    func advance() async -> Bool { false }
    func close() { speaker.stop(); save(); lib.sync() }

    /// Notes that the book was opened, without claiming that its place was read just now.
    func save() { lib.savePosition(book.id, chapter, offset, progress, at: 0) }
    /// The reader or the voice has moved to the current place.
    func read() {
        known = max(nowMs(), known + 1) // always later than the place it follows, even if the other device's clock runs ahead
        lib.savePosition(book.id, chapter, offset, progress, at: known)
    }
    func jump(_ f: () -> Void) { history.append((chapter, offset)); if history.count > 50 { history.removeFirst() }; canGoBack = true; f() }
    func back() { guard let (c, o) = history.popLast() else { return }; canGoBack = !history.isEmpty; go(c, o) }
    func loadMarks() { marks = lib.db.marks(book.id); marksChanged() }
    func change(_ f: (Database) throws -> Void) { do { try f(lib.db) } catch { lib.message = error.localizedDescription }; loadMarks(); lib.sync(after: 4) }
    func toggleBookmark() { if let b = bookmarkHere() { change { try $0.removeMark(b.id) } } else { addBookmark() } }
    @discardableResult func quote(_ color: Int) -> Mark? {
        guard let s = picked else { return nil }
        var id: Int64 = 0
        change { id = try $0.addMark(book.id, kind: 1, chapter: chapter, start: s.start, end: s.end, text: s.text.trimmingCharacters(in: .whitespacesAndNewlines), color: color) }
        clearSelection()
        return marks.first { $0.id == id }
    }
    /// Take over a newer place or newer notes that a sync brought in while this book was open.
    func synced() {
        loadMarks()
        guard let b = lib.db.book(book.id), b.moved > known else { return } // newer than the last page turned here
        known = b.moved
        guard !isAt(b) else { return }
        jump { go(b.chapter, b.offset, reading: false) }
        show("Moved to where you stopped on another device")
    }
    func show(_ t: String) { toast = t; Task { try? await Task.sleep(for: .seconds(4)); if toast == t { toast = nil } } }
    func search() { let q = query.trimmingCharacters(in: .whitespaces); guard q.count > 1 else { hits = []; return }; searching = true; Task { let h = await find(q); if query.trimmingCharacters(in: .whitespaces) == q { hits = h }; searching = false } }
}

/// Reads aloud with the system voices and keeps the page on the spoken word.
@MainActor @Observable final class Speaker: NSObject, AVSpeechSynthesizerDelegate {
    private(set) var active = false
    private(set) var playing = false { didSet { if playing != oldValue { stayAwake(playing) } } }
    private(set) var stopAt: Date?
    private(set) var sleepMinutes = 0
    @ObservationIgnored private weak var reader: Reader?
    @ObservationIgnored private let synth = AVSpeechSynthesizer()
    @ObservationIgnored private var list: [Sentence] = []
    @ObservationIgnored private var at = 0
    @ObservationIgnored private var current: AVSpeechUtterance?
    @ObservationIgnored private var awake: NSObjectProtocol?
    init(_ r: Reader) { reader = r; super.init(); synth.delegate = self }

    /// The display and the Mac do not idle to sleep while a book is being read aloud.
    private func stayAwake(_ on: Bool) {
        if let a = awake { ProcessInfo.processInfo.endActivity(a); awake = nil }
        if on { awake = ProcessInfo.processInfo.beginActivity(options: [.idleDisplaySleepDisabled, .idleSystemSleepDisabled], reason: "Reading aloud") }
    }

    func sleepIn(_ m: Int) { sleepMinutes = m; stopAt = m == 0 ? nil : Date().addingTimeInterval(Double(m) * 60) }
    @ObservationIgnored private var run = 0
    func start() { run += 1; let n = run; Task { await load(n) } }
    private func load(_ n: Int) async {
        guard let s = await reader?.sentences(), n == run else { return } // stopped or closed meanwhile
        list = s.list
        at = list.firstIndex { $0.end > s.from } ?? list.count
        active = true; playing = true
        say()
    }
    private func say() {
        guard active, playing else { return }
        guard at < list.count else {
            current = nil
            let n = run
            Task { let more = await reader?.advance() == true; guard n == run else { return }; if more { await load(n) } else { stop() } }
            return
        }
        let s = Settings.shared, u = AVSpeechUtterance(string: list[at].text)
        let lang = reader?.book.language ?? ""
        u.voice = AVSpeechSynthesisVoice(identifier: s.voice).flatMap { lang.isEmpty || $0.language.prefix(2) == lang.prefix(2) ? $0 : nil } ?? AVSpeechSynthesisVoice(language: lang.isEmpty ? nil : lang.replacingOccurrences(of: "_", with: "-"))
        u.rate = Float(s.rate)
        #if SELFTEST
        u.volume = 0
        #endif
        current = u
        reader?.speaking(list[at])
        synth.speak(u)
    }
    private func hush() { current = nil; synth.stopSpeaking(at: .immediate) }
    func toggle() { if playing { playing = false; hush() } else { playing = true; say() } }
    func skip(_ d: Int) { at = max(0, min(list.count - 1, at + d)); hush(); if playing { say() } else if list.indices.contains(at) { reader?.speaking(list[at]) } }
    func retune() { if playing { hush(); say() } }
    func stop() { run += 1; active = false; playing = false; stopAt = nil; sleepMinutes = 0; hush(); reader?.speaking(nil); list = [] }

    nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, didFinish u: AVSpeechUtterance) { Task { @MainActor in
        guard u === self.current else { return }
        self.at += 1
        if let t = self.stopAt, Date() >= t { self.stopAt = nil; self.sleepMinutes = 0; self.playing = false; self.current = nil } else { self.say() }
    } }
    nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, willSpeakRangeOfSpeechString r: NSRange, utterance u: AVSpeechUtterance) { Task { @MainActor in
        if u === self.current, self.list.indices.contains(self.at) { self.reader?.spoke(self.list[self.at], r.location) }
    } }
}

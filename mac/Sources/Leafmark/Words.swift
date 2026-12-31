import SwiftUI

/// A word met while reading and looked up in the dictionary. `forms` holds the spellings it was selected in, such as "went" for "go".
struct Word: Identifiable, Hashable { let id: Int64, word: String, forms: [String], meaning: String, book: Int64, created: Int64 }

extension Notification.Name { static let words = Notification.Name("leafmark.words") }

/// Finds looked-up words in a text, also with the regular English endings.
struct WordFinder: Sendable {
    private var single = Set<String>()
    private var phrases: [String: [[String]]] = [:] // by first word
    private static let token = try! NSRegularExpression(pattern: "[\\p{L}\\p{M}\\p{N}\\u00AD]+(?:['’][\\p{L}\\p{M}\\u00AD]+)*")
    private static let gap = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "-\u{2010}\u{2011}\u{AD}"))

    init(_ words: [Word]) {
        for f in words.flatMap({ [$0.word] + $0.forms }) {
            let t = Self.tokens(f as NSString).map(\.0)
            if t.count == 1 { single.insert(t[0]) } else if t.count > 1 { phrases[t[0], default: []].append(t) }
        }
    }
    var isEmpty: Bool { single.isEmpty && phrases.isEmpty }

    private static func tokens(_ s: NSString) -> [(String, NSRange)] {
        token.matches(in: s as String, range: NSRange(location: 0, length: s.length)).map { m in
            var w = s.substring(with: m.range).replacingOccurrences(of: "\u{AD}", with: "").replacingOccurrences(of: "’", with: "'").lowercased()
            if w.hasSuffix("'s") { w.removeLast(2) }
            return (w, m.range)
        }
    }
    /// The word itself, then what it may be an inflection of.
    private static func bases(_ w: String) -> [String] {
        var out = [w]
        func cut(_ end: String, _ add: [String], _ least: Int) {
            guard w.hasSuffix(end) else { return }
            let s = String(w.dropLast(end.count))
            guard s.count >= least else { return }
            out += add.map { s + $0 }
            if end == "ed" || end == "ing", s.count > 2, let l = s.last, s.dropLast().last == l { out.append(String(s.dropLast())) }
        }
        if !w.hasSuffix("ss") { cut("s", [""], 3) }
        cut("es", [""], 2); cut("ies", ["y"], 2); cut("ied", ["y"], 2); cut("ed", ["", "e"], 3); cut("ing", ["", "e"], 2)
        return out
    }
    func ranges(in text: String) -> [NSRange] {
        guard !isEmpty else { return [] }
        let s = text as NSString, t = Self.tokens(s)
        var out: [NSRange] = [], i = 0
        while i < t.count {
            let b = Self.bases(t[i].0)
            var n = 0
            for p in b.flatMap({ phrases[$0] ?? [] }) where p.count > n && i + p.count <= t.count {
                if (1..<p.count).allSatisfy({ k in let a = NSMaxRange(t[i + k - 1].1); return t[i + k].0 == p[k] && s.substring(with: NSRange(location: a, length: t[i + k].1.location - a)).unicodeScalars.allSatisfy(Self.gap.contains) }) { n = p.count }
            }
            if n == 0, b.contains(where: single.contains) { n = 1 }
            if n > 0 { out.append(NSUnionRange(t[i].1, t[i + n - 1].1)) }
            i += max(1, n)
        }
        return out
    }
}

struct WordsView: View {
    let query: String, open: (Int64) -> Void
    private let lib = Library.shared
    var body: some View {
        let words = lib.words.filter { query.isEmpty || "\($0.word) \($0.meaning)".localizedStandardContains(query) }, titles = Dictionary(uniqueKeysWithValues: lib.books.map { ($0.id, $0.title) })
        if words.isEmpty { ContentUnavailableView(query.isEmpty ? "No words yet" : "No matching words", systemImage: "character.book.closed", description: Text(query.isEmpty ? "Select a word in a book to see its meaning. It is then kept here and underlined wherever it appears." : "")) }
        else {
            List(words) { w in
                HStack(alignment: .top) {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(w.word).font(.title3.weight(.semibold)).fontDesign(.serif)
                        Text(w.meaning).textSelection(.enabled)
                        if let t = titles[w.book] { Text(t).font(.caption).foregroundStyle(.secondary) }
                    }
                    Spacer()
                    Button("Remove \(w.word)", systemImage: "trash") { lib.forget(w) }.labelStyle(.iconOnly).buttonStyle(.borderless).help("Remove from the list and stop underlining")
                }.padding(.vertical, 4).contentShape(.rect)
                .contextMenu { if titles[w.book] != nil { Button("Open the book") { open(w.book) } }; Button("Copy") { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(w.word, forType: .string) }; Button("Remove", role: .destructive) { lib.forget(w) } }
            }
        }
    }
}

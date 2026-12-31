import Foundation
import SQLite3

enum Status { static let none = 0, toRead = 1, reading = 2, done = 3 }

struct Book: Identifiable, Hashable {
    var id: Int64, path: String, hash: String, title: String, author: String, series: String, seriesIndex: Double, language: String, format: String
    var added: Int64, opened: Int64, moved: Int64, cover: Bool, chapter: Int, offset: Int, progress: Double, status: Int, favorite: Bool, rating: Int, review: String
    var isPaged: Bool { ["pdf", "djvu", "cbz", "cbr"].contains(format) }
}
/// kind 0 is a bookmark, kind 1 a highlighted quote.
struct Mark: Identifiable, Hashable {
    var id: Int64, uid: String, book: Int64, kind: Int, chapter: Int, start: Int, end: Int, text: String, note: String, color: Int, created: Int64, updated: Int64, deleted: Bool
}
struct Shelf: Identifiable, Hashable { let id: Int64, name: String, count: Int }

func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

/// SQLite storage. Safe to call from any thread.
final class Database {
    private var h: OpaquePointer?
    private let lock = NSRecursiveLock()
    private var depth = 0

    init(_ path: String) throws {
        guard sqlite3_open(path, &h) == SQLITE_OK else { throw Failure("The library could not be opened.") }
        sqlite3_busy_timeout(h, 5000)
        for s in ["PRAGMA journal_mode=WAL", "PRAGMA foreign_keys=ON",
            """
            CREATE TABLE IF NOT EXISTS books(id INTEGER PRIMARY KEY, path TEXT UNIQUE NOT NULL, hash TEXT NOT NULL, title TEXT NOT NULL, author TEXT NOT NULL DEFAULT '', series TEXT NOT NULL DEFAULT '', series_index REAL NOT NULL DEFAULT 0,
            language TEXT NOT NULL DEFAULT '', format TEXT NOT NULL, added INTEGER NOT NULL, opened INTEGER NOT NULL DEFAULT 0, moved INTEGER NOT NULL DEFAULT 0, cover INTEGER NOT NULL DEFAULT 0, chapter INTEGER NOT NULL DEFAULT 0, pos INTEGER NOT NULL DEFAULT 0,
            progress REAL NOT NULL DEFAULT 0, status INTEGER NOT NULL DEFAULT 0, favorite INTEGER NOT NULL DEFAULT 0, rating INTEGER NOT NULL DEFAULT 0, review TEXT NOT NULL DEFAULT '')
            """,
            "CREATE INDEX IF NOT EXISTS books_hash ON books(hash)",
            // Files already copied into the library, so a folder can be looked through again without reading every book.
            "CREATE TABLE IF NOT EXISTS sources(path TEXT PRIMARY KEY, size INTEGER NOT NULL, modified INTEGER NOT NULL, book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS shelves(id INTEGER PRIMARY KEY, name TEXT UNIQUE NOT NULL)",
            "CREATE TABLE IF NOT EXISTS shelf_books(shelf INTEGER NOT NULL REFERENCES shelves(id) ON DELETE CASCADE, book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE, PRIMARY KEY(shelf, book))",
            """
            CREATE TABLE IF NOT EXISTS marks(id INTEGER PRIMARY KEY, uid TEXT UNIQUE NOT NULL, book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE, kind INTEGER NOT NULL, chapter INTEGER NOT NULL, start INTEGER NOT NULL, stop INTEGER NOT NULL,
            text TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', color INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL, updated INTEGER NOT NULL, deleted INTEGER NOT NULL DEFAULT 0)
            """,
            "CREATE INDEX IF NOT EXISTS marks_book ON marks(book)",
            "CREATE TABLE IF NOT EXISTS words(id INTEGER PRIMARY KEY, word TEXT UNIQUE NOT NULL, forms TEXT NOT NULL, meaning TEXT NOT NULL, book INTEGER REFERENCES books(id) ON DELETE SET NULL, created INTEGER NOT NULL)"] { try run(s) }
    }

    struct Row {
        let s: OpaquePointer
        func int(_ i: Int32) -> Int { Int(sqlite3_column_int64(s, i)) }
        func long(_ i: Int32) -> Int64 { sqlite3_column_int64(s, i) }
        func real(_ i: Int32) -> Double { sqlite3_column_double(s, i) }
        func text(_ i: Int32) -> String { sqlite3_column_text(s, i).map { String(cString: $0) } ?? "" }
        func bool(_ i: Int32) -> Bool { int(i) != 0 }
    }
    private func each(_ sql: String, _ args: [Any], _ f: (Row) -> Void) throws {
        lock.lock(); defer { lock.unlock() }
        var s: OpaquePointer?
        guard sqlite3_prepare_v2(h, sql, -1, &s, nil) == SQLITE_OK, let s else { throw Failure(String(cString: sqlite3_errmsg(h))) }
        defer { sqlite3_finalize(s) }
        let copy = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
        for (n, a) in args.enumerated() {
            let i = Int32(n + 1)
            switch a {
            case let v as String: sqlite3_bind_text(s, i, v, -1, copy)
            case let v as Bool: sqlite3_bind_int64(s, i, v ? 1 : 0)
            case let v as Int: sqlite3_bind_int64(s, i, Int64(v))
            case let v as Int64: sqlite3_bind_int64(s, i, v)
            case let v as Double: sqlite3_bind_double(s, i, v)
            default: fatalError("unsupported value")
            }
        }
        while true {
            switch sqlite3_step(s) {
            case SQLITE_ROW: f(Row(s: s))
            case SQLITE_DONE: return
            default: throw Failure(String(cString: sqlite3_errmsg(h)))
            }
        }
    }
    func run(_ sql: String, _ args: Any...) throws { try each(sql, args) { _ in } }
    private func query<T>(_ sql: String, _ args: Any..., map: (Row) -> T) -> [T] { var out: [T] = []; try? each(sql, args) { out.append(map($0)) }; return out }
    func transaction<T>(_ f: () throws -> T) throws -> T {
        lock.lock(); defer { lock.unlock() }
        if depth > 0 { return try f() }
        try run("BEGIN IMMEDIATE"); depth += 1
        defer { depth -= 1 }
        do { let r = try f(); try run("COMMIT"); return r } catch { try? run("ROLLBACK"); throw error }
    }

    private static let bookColumns = "id,path,hash,title,author,series,series_index,language,format,added,opened,moved,cover,chapter,pos,progress,status,favorite,rating,review"
    private func book(_ r: Row) -> Book {
        Book(id: r.long(0), path: r.text(1), hash: r.text(2), title: r.text(3), author: r.text(4), series: r.text(5), seriesIndex: r.real(6), language: r.text(7), format: r.text(8), added: r.long(9), opened: r.long(10), moved: r.long(11),
             cover: r.bool(12), chapter: r.int(13), offset: r.int(14), progress: r.real(15), status: r.int(16), favorite: r.bool(17), rating: r.int(18), review: r.text(19))
    }
    func books() -> [Book] { query("SELECT \(Self.bookColumns) FROM books", map: book) }
    func book(_ id: Int64) -> Book? { query("SELECT \(Self.bookColumns) FROM books WHERE id=?", id, map: book).first }
    func source(_ path: String, _ size: Int64, _ modified: Int64) -> Int64? { query("SELECT book FROM sources WHERE path=? AND size=? AND modified=?", path, size, modified) { $0.long(0) }.first }
    func setSource(_ path: String, _ size: Int64, _ modified: Int64, _ book: Int64) throws { try run("INSERT OR REPLACE INTO sources(path,size,modified,book) VALUES(?,?,?,?)", path, size, modified, book) }
    func books(hash: String) -> [Book] { hash.isEmpty ? [] : query("SELECT \(Self.bookColumns) FROM books WHERE hash=?", hash, map: book) }
    func insert(path: String, hash: String, meta m: Meta) throws -> Int64 {
        lock.lock(); defer { lock.unlock() }
        try run("INSERT INTO books(path,hash,title,author,series,series_index,language,format,added) VALUES(?,?,?,?,?,?,?,?,?)", path, hash, m.title, m.author, m.series, Double(m.series_index), m.language, m.format, nowMs())
        return sqlite3_last_insert_rowid(h)
    }
    func set(_ id: Int64, _ values: KeyValuePairs<String, Any>) throws { try each("UPDATE books SET " + values.map { "\($0.key)=?" }.joined(separator: ",") + " WHERE id=?", values.map(\.value) + [id]) { _ in } }
    func remove(_ id: Int64) throws { try run("DELETE FROM books WHERE id=?", id) }

    func shelves() -> [Shelf] { query("SELECT s.id, s.name, COUNT(x.book) FROM shelves s LEFT JOIN shelf_books x ON x.shelf=s.id GROUP BY s.id ORDER BY s.name COLLATE NOCASE") { Shelf(id: $0.long(0), name: $0.text(1), count: $0.int(2)) } }
    func shelfLinks() -> [Int64: Set<Int64>] { var o: [Int64: Set<Int64>] = [:]; for (b, s) in query("SELECT book, shelf FROM shelf_books", map: { ($0.long(0), $0.long(1)) }) { o[b, default: []].insert(s) }; return o }
    func addShelf(_ name: String) throws -> Int64 { try run("INSERT OR IGNORE INTO shelves(name) VALUES(?)", name); return query("SELECT id FROM shelves WHERE name=?", name) { $0.long(0) }.first ?? 0 }
    func renameShelf(_ id: Int64, _ name: String) throws { try run("UPDATE OR IGNORE shelves SET name=? WHERE id=?", name, id) }
    func removeShelf(_ id: Int64) throws { try run("DELETE FROM shelves WHERE id=?", id) }
    func put(_ book: Int64, on shelf: Int64, _ on: Bool) throws { try run(on ? "INSERT OR IGNORE INTO shelf_books(shelf,book) VALUES(?,?)" : "DELETE FROM shelf_books WHERE shelf=? AND book=?", shelf, book) }

    func words() -> [Word] { query("SELECT id,word,forms,meaning,book,created FROM words ORDER BY created DESC, id DESC") { Word(id: $0.long(0), word: $0.text(1), forms: $0.text(2).split(separator: "\n").map(String.init), meaning: $0.text(3), book: $0.long(4), created: $0.long(5)) } }
    func putWord(_ word: String, forms: [String], meaning: String, book: Int64) throws {
        try run("INSERT INTO words(word,forms,meaning,book,created) VALUES(?,?,?,?,?) ON CONFLICT(word) DO UPDATE SET forms=excluded.forms", word, forms.joined(separator: "\n"), meaning, book, nowMs())
    }
    func removeWord(_ id: Int64) throws { try run("DELETE FROM words WHERE id=?", id) }

    private func mark(_ r: Row) -> Mark { Mark(id: r.long(0), uid: r.text(1), book: r.long(2), kind: r.int(3), chapter: r.int(4), start: r.int(5), end: r.int(6), text: r.text(7), note: r.text(8), color: r.int(9), created: r.long(10), updated: r.long(11), deleted: r.bool(12)) }
    func marks(_ book: Int64) -> [Mark] { query("SELECT * FROM marks WHERE book=? AND deleted=0 ORDER BY chapter, start, created", book, map: mark) }
    func quotes() -> [Mark] { query("SELECT * FROM marks WHERE deleted=0 AND (kind=1 OR note<>'') ORDER BY created DESC", map: mark) }
    func everyMark() -> [Mark] { query("SELECT * FROM marks ORDER BY uid", map: mark) }
    @discardableResult func addMark(_ book: Int64, kind: Int, chapter: Int, start: Int, end: Int, text: String, color: Int = 0) throws -> Int64 {
        lock.lock(); defer { lock.unlock() }
        let n = nowMs()
        try run("INSERT INTO marks(uid,book,kind,chapter,start,stop,text,color,created,updated) VALUES(?,?,?,?,?,?,?,?,?,?)", UUID().uuidString.lowercased(), book, kind, chapter, start, end, text, color, n, n)
        return sqlite3_last_insert_rowid(h)
    }
    func editMark(_ id: Int64, note: String, color: Int) throws { try run("UPDATE marks SET note=?, color=?, updated=? WHERE id=?", note, color, nowMs(), id) }
    /// Kept as a tombstone so the removal reaches other devices.
    func removeMark(_ id: Int64) throws { try run("UPDATE marks SET deleted=1, updated=? WHERE id=?", nowMs(), id) }
    /// Store a mark exactly as merged elsewhere.
    func putMark(_ m: Mark) throws {
        try run("INSERT OR IGNORE INTO marks(uid,book,kind,chapter,start,stop,text,created,updated) VALUES(?,?,?,?,?,?,?,?,?)", m.uid, m.book, m.kind, m.chapter, m.start, m.end, m.text, m.created, m.updated)
        try run("UPDATE marks SET kind=?, chapter=?, start=?, stop=?, text=?, note=?, color=?, created=?, updated=?, deleted=? WHERE uid=?", m.kind, m.chapter, m.start, m.end, m.text, m.note, m.color, m.created, m.updated, m.deleted, m.uid)
    }
}

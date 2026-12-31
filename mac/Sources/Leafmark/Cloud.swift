import Foundation

struct CloudStatus: Equatable { var on = false, busy = false; var last: Date? = nil; var error: String? = nil }

/// Sync through the user's own small server (see /sync). Merging and encryption happen in the
/// Rust engine; this only moves data between the database, the engine and the network.
actor Cloud {
    private struct Conf: Codable { var url: String, code: String; var last: Date? = nil }
    private let db: Database, confFile: URL, stateFile: URL
    private var conf: Conf?
    private var running = false, again = false
    private let report: @Sendable (CloudStatus) -> Void

    init(_ db: Database, folder: URL, report: @escaping @Sendable (CloudStatus) -> Void) {
        self.db = db; self.report = report
        confFile = folder.appending(path: "cloud.json"); stateFile = folder.appending(path: "cloud-state.json")
        conf = try? JSONDecoder().decode(Conf.self, from: Data(contentsOf: confFile))
        if let conf { report(CloudStatus(on: true, last: conf.last)) }
    }
    var pairing: String { conf.map { "\($0.url)#\($0.code)" } ?? "" }

    func create(address: String, password: String) async throws {
        let u = try check(address), c: String = try Engine.call(["op": "sync_code"])
        _ = try await http(u, "/v1/vault", c, JSONSerialization.data(withJSONObject: ["password": password]))
        try start(u, c)
    }
    func join(_ text: String) async throws {
        let p = text.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: "#", omittingEmptySubsequences: false).map(String.init)
        guard p.count == 2 else { throw Failure("Paste the whole pairing text from the other device.") }
        let u = try check(p[0])
        _ = try await http(u, "/v1/sync", p[1], Data(#"{"since":0,"changes":[]}"#.utf8))
        try start(u, p[1])
    }
    private func start(_ u: String, _ c: String) throws { try? FileManager.default.removeItem(at: stateFile); conf = Conf(url: u, code: c); try save(); report(CloudStatus(on: true)) }
    func off(erase: Bool) async throws {
        guard let c = conf else { return }
        if erase { _ = try await http(c.url, "/v1/vault", c.code, nil, "DELETE") }
        conf = nil
        for f in [confFile, stateFile] { try? FileManager.default.removeItem(at: f) }
        report(CloudStatus())
    }
    /// The code unlocks everything that is synced, so only this user may read the file.
    private func save() throws { try JSONEncoder().encode(conf).write(to: confFile, options: .atomic); try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: confFile.path) }

    /// Returns true if something in the library changed.
    @discardableResult func sync() async -> Bool {
        // Something changed while a sync was under way: that one runs once more, so the change is not left behind.
        guard !running else { again = true; return false }
        running = true; defer { running = false }
        var changed = false
        repeat { again = false; if await once() { changed = true } } while again
        return changed
    }
    /// Syncs once more and returns when nothing is under way.
    func finish() async { await sync(); while running { try? await Task.sleep(for: .milliseconds(30)) } }
    private func once() async -> Bool {
        guard let c = conf else { return false }
        report(CloudStatus(on: true, busy: true, last: c.last))
        do {
            let changed = try await exchange(c)
            if conf?.code == c.code { conf?.last = Date(); try save(); report(CloudStatus(on: true, last: conf?.last)) }
            return changed
        } catch { if conf != nil { report(CloudStatus(on: true, last: c.last, error: error is Failure ? error.localizedDescription : "The sync server could not be reached.")) }; return false }
    }

    private func exchange(_ c: Conf) async throws -> Bool {
        var changed = false
        attempt: for _ in 1...4 {
            var state = (try? String(contentsOf: stateFile, encoding: .utf8)) ?? "", response: String?
            for _ in 0..<500 {
                let local = db.syncRecords()
                guard let s = try Engine.json(["op": "sync_step", "code": c.code, "state": state, "local": local, "response": response ?? NSNull() as Any]) as? [String: Any], let next = s["state"] as? String else { throw Failure("The sync answer could not be read.") }
                let apply = s["apply"] as? [[String: Any]] ?? []
                if !apply.isEmpty {
                    // If the reader changed something meanwhile, start again from the last saved state.
                    let clean = try db.transaction { guard (db.syncRecords() as NSArray).isEqual(to: local) else { return false }; for r in apply { try db.syncApply(r) }; return true }
                    if !clean { continue attempt }
                    changed = true
                }
                state = next
                if response != nil { try Data(state.utf8).write(to: stateFile, options: .atomic) }
                guard let q = s["request"] as? String else { return changed }
                response = String(decoding: try await http(c.url, "/v1/sync", c.code, Data(q.utf8)), as: UTF8.self)
            }
        }
        return changed
    }

    private func check(_ a: String) throws -> String {
        var s = a.trimmingCharacters(in: .whitespacesAndNewlines)
        while s.hasSuffix("/") { s.removeLast() }
        if !s.contains("://") { s = "https://" + s }
        guard let u = URL(string: s), let host = u.host, !host.isEmpty else { throw Failure("That server address is not valid.") }
        guard u.scheme == "https" || (u.scheme == "http" && ["localhost", "127.0.0.1"].contains(host)) else { throw Failure("The server address must start with https://") }
        return s
    }
    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ s: URLSession, task: URLSessionTask, willPerformHTTPRedirection r: HTTPURLResponse, newRequest q: URLRequest) async -> URLRequest? { nil }
    }
    private func http(_ base: String, _ path: String, _ code: String, _ body: Data?, _ method: String = "POST") async throws -> Data {
        let token: String = try Engine.call(["op": "sync_token", "code": code])
        guard let u = URL(string: base + path) else { throw Failure("That server address is not valid.") }
        var q = URLRequest(url: u, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 30)
        q.httpMethod = method; q.httpBody = body
        q.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization"); q.setValue("application/json", forHTTPHeaderField: "Content-Type")
        let (d, r) = try await URLSession.shared.data(for: q, delegate: NoRedirect())
        let s = (r as? HTTPURLResponse)?.statusCode ?? 0
        if s == 200 { return d }
        throw Failure(((try? JSONSerialization.jsonObject(with: d)) as? [String: Any])?["error"] as? String ?? "The sync server answered with error \(s).")
    }
}

extension Database {
    /// Everything that syncs, in a fixed order. A file held twice counts once: the copy read last.
    fileprivate func syncRecords() -> [[String: Any]] {
        let names = Dictionary(uniqueKeysWithValues: shelves().map { ($0.id, $0.name) }), links = shelfLinks()
        var out: [[String: Any]] = [], hash: [Int64: String] = [:], seen = Set<String>()
        for b in books().sorted(by: { ($1.moved, $0.id) < ($0.moved, $1.id) }) where !b.hash.isEmpty {
            hash[b.id] = b.hash
            guard seen.insert(b.hash).inserted else { continue }
            out.append(["k": "book", "hash": b.hash, "title": b.title, "author": b.author, "series": b.series, "series_index": b.seriesIndex, "chapter": b.chapter, "offset": b.offset, "progress": b.progress, "opened": b.moved,
                        "status": b.status, "favorite": b.favorite, "rating": b.rating, "review": b.review, "shelves": (links[b.id] ?? []).compactMap { names[$0] }.sorted()])
        }
        for m in everyMark() { if let h = hash[m.book] {
            out.append(["k": "mark", "uid": m.uid, "hash": h, "kind": m.kind, "chapter": m.chapter, "start": m.start, "end": m.end, "text": m.text, "note": m.note, "color": m.color, "created": m.created, "updated": m.updated, "deleted": m.deleted])
        } }
        return out
    }
    fileprivate func syncApply(_ r: [String: Any]) throws {
        func s(_ k: String) -> String { r[k] as? String ?? "" }
        func n(_ k: String) -> NSNumber { r[k] as? NSNumber ?? 0 }
        let copies = books(hash: s("hash"))
        if s("k") == "mark" {
            guard let b = copies.min(by: { ($1.moved, $0.id) < ($0.moved, $1.id) }) else { return }
            return try putMark(Mark(id: 0, uid: s("uid"), book: b.id, kind: n("kind").intValue, chapter: n("chapter").intValue, start: n("start").intValue, end: n("end").intValue, text: s("text"), note: s("note"), color: n("color").intValue, created: n("created").int64Value, updated: n("updated").int64Value, deleted: n("deleted").boolValue))
        }
        let want = Set(try (r["shelves"] as? [String] ?? []).map(addShelf))
        for b in copies {
            try set(b.id, ["title": s("title").isEmpty ? b.title : s("title"), "author": s("author"), "series": s("series"), "series_index": n("series_index").doubleValue, "chapter": n("chapter").intValue, "pos": n("offset").intValue, "progress": n("progress").doubleValue,
                           "moved": n("opened").int64Value, "opened": max(b.opened, n("opened").int64Value), "status": n("status").intValue, "favorite": n("favorite").boolValue, "rating": n("rating").intValue, "review": s("review")])
            let have = shelfLinks()[b.id] ?? []
            for x in want.subtracting(have) { try put(b.id, on: x, true) }
            // A collection renamed or removed elsewhere leaves nothing behind here.
            for x in have.subtracting(want) { try put(b.id, on: x, false); if shelves().first(where: { $0.id == x })?.count == 0 { try removeShelf(x) } }
        }
    }
}

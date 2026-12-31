import AVFoundation
import SwiftUI
import UniformTypeIdentifiers

enum AVFoundationVoices { static func all() -> [(AVSpeechSynthesisVoice)] { AVSpeechSynthesisVoice.speechVoices().sorted { ($0.language, $0.name) < ($1.language, $1.name) } } }

final class Delegate: NSObject, NSApplicationDelegate {
    #if SELFTEST
    func applicationDidFinishLaunching(_ n: Notification) { SelfTest.start() }
    #endif
    func applicationDidBecomeActive(_ n: Notification) { Task { @MainActor in Library.shared.sync() } }
    /// Sends the last place to the other devices before the app goes, but holds it up for three seconds at most.
    /// It works off the main thread and is waited for here, so quitting cannot get stuck on it.
    func applicationWillTerminate(_ n: Notification) {
        guard let cloud = MainActor.assumeIsolated({ Library.shared.cloudStatus.on ? Library.shared.cloud : nil }) else { return }
        let done = DispatchSemaphore(value: 0)
        Task.detached { await cloud.finish(); done.signal() }
        _ = done.wait(timeout: .now() + 3)
    }
    func applicationShouldTerminateAfterLastWindowClosed(_ a: NSApplication) -> Bool { false }
}

@main struct LeafmarkApp: App {
    @NSApplicationDelegateAdaptor(Delegate.self) private var delegate
    var body: some Scene {
        Window("Versowren", id: "library") { LibraryView().frame(minWidth: 640, minHeight: 420) }
            .defaultSize(width: 1080, height: 720)
            .commands {
                CommandGroup(replacing: .newItem) { Button("Add Books…") { pick() }.keyboardShortcut("o") }
                CommandGroup(after: .newItem) { Button("Sync Now") { Library.shared.sync() }.keyboardShortcut("r") }
            }
        WindowGroup("Book", id: "book", for: Int64.self) { $id in if let id { ReaderWindow(id: id) } }
            .defaultSize(width: 980, height: 840)
            .handlesExternalEvents(matching: [])
        SwiftUI.Settings { SettingsView() }
    }
}

@MainActor func pick() {
    let p = NSOpenPanel()
    p.allowsMultipleSelection = true; p.canChooseDirectories = true
    p.message = "Choose books, or a folder of books"
    p.allowedContentTypes = Library.types.compactMap { UTType(filenameExtension: $0) }
    guard p.runModal() == .OK else { return }
    remember(p.urls)
    Task { await Library.shared.add(p.urls) }
}
/// Folders are looked through again each time the app starts.
@MainActor private func remember(_ urls: [URL]) {
    let dirs = urls.filter(\.hasDirectoryPath).map(\.path)
    Settings.shared.folderList = Array(Set(Settings.shared.folderList + dirs)).sorted()
}

struct LibraryView: View {
    private let lib = Library.shared
    @ObservedObject private var settings = Settings.shared
    @State private var section: String? = "all"
    @State private var query = ""
    @State private var naming: Shelf?
    @State private var name = ""
    @State private var info: Book?
    @State private var reading: Int64?
    @Environment(\.openWindow) private var openWindow

    private var shown: [Book] {
        var b = lib.books
        switch section ?? "all" {
        case "reading": b = b.filter { $0.status == Status.reading }
        case "favorites": b = b.filter(\.favorite)
        case "toread": b = b.filter { $0.status == Status.toRead }
        case "done": b = b.filter { $0.status == Status.done }
        case let s where s.hasPrefix("shelf:"): let id = Int64(s.dropFirst(6)) ?? 0; b = b.filter { lib.links[$0.id]?.contains(id) == true }
        default: break
        }
        if !query.isEmpty { b = b.filter { "\($0.title) \($0.author) \($0.series)".localizedStandardContains(query) } }
        return b.sorted { x, y in
            switch settings.sort {
            case "title": x.title.localizedStandardCompare(y.title) == .orderedAscending
            case "author": (x.author, x.series, x.seriesIndex, x.title) < (y.author, y.series, y.seriesIndex, y.title)
            case "added": x.added > y.added
            default: (max(x.opened, x.moved), x.added) > (max(y.opened, y.moved), y.added)
            }
        }
    }

    /// A book opens in place of the library, in the same window.
    var body: some View {
        Group { if let id = reading { ReaderWindow(id: id) { reading = nil; lib.refresh() }.id(id) } else { library } }
            .task { await lib.rescan(); lib.sync() }
            .onOpenURL { u in Task { if let id = await lib.add([u]).first { reading = id } } }
            #if SELFTEST
            .onReceive(NotificationCenter.default.publisher(for: .init("selftest.open"))) { reading = $0.object as? Int64; if reading == nil { lib.refresh() } }
            .onReceive(NotificationCenter.default.publisher(for: .init("selftest.window"))) { openWindow(id: "book", value: $0.object as! Int64) }
            #endif
    }
    private var library: some View {
        NavigationSplitView {
            List(selection: $section) {
                Section("Library") {
                    Label("All books", systemImage: "books.vertical").tag("all").badge(lib.books.count)
                    Label("Reading now", systemImage: "book").tag("reading")
                    Label("To read", systemImage: "clock").tag("toread")
                    Label("Favourites", systemImage: "heart").tag("favorites")
                    Label("Finished", systemImage: "checkmark.circle").tag("done")
                    Label("Quotes and notes", systemImage: "quote.opening").tag("quotes")
                    Label("Looked-up words", systemImage: "character.book.closed").tag("words").badge(lib.words.count)
                }
                Section("Collections") {
                    ForEach(lib.shelves) { s in Label(s.name, systemImage: "square.stack").tag("shelf:\(s.id)").badge(s.count).contextMenu {
                        Button("Rename…") { name = s.name; naming = s }
                        Button("Delete collection", role: .destructive) { lib.edit { try $0.removeShelf(s.id) }; section = "all"; lib.sync(after: 2) }
                    } }
                    Button("New collection…", systemImage: "plus") { name = ""; naming = Shelf(id: 0, name: "", count: 0) }.buttonStyle(.plain).foregroundStyle(.secondary)
                }
            }.navigationSplitViewColumnWidth(min: 190, ideal: 220)
            .safeAreaInset(edge: .bottom) { status.padding(10) }
        } detail: {
            Group {
                if section == "quotes" { QuotesView(query: query) { reading = $0 } }
                else if section == "words" { WordsView(query: query) { reading = $0 } }
                else if lib.books.isEmpty { ContentUnavailableView { Label("No books yet", systemImage: "books.vertical") } description: { Text("Drop books or folders here, or choose them.") } actions: { Button("Add Books…") { pick() }.buttonStyle(.borderedProminent) } }
                else if shown.isEmpty { ContentUnavailableView(query.isEmpty ? "Nothing here yet" : "No matching books", systemImage: "book.closed") }
                else { grid }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .dropDestination(for: URL.self) { u, _ in remember(u); Task { await lib.add(u) }; return true }
        }
        .searchable(text: $query, prompt: "Search the library")
        .toolbar {
            Picker("Sort", selection: $settings.sort) { Text("Recently read").tag("opened"); Text("Title").tag("title"); Text("Author").tag("author"); Text("Date added").tag("added") }
            Button("Add books", systemImage: "plus") { pick() }
        }
        .alert(naming?.id == 0 ? "New collection" : "Rename collection", isPresented: Binding(get: { naming != nil }, set: { if !$0 { naming = nil } })) {
            TextField("Name", text: $name)
            Button("Save") { let n = name.trimmingCharacters(in: .whitespaces), s = naming; if !n.isEmpty { lib.edit { if let s, s.id != 0 { try $0.renameShelf(s.id, n) } else { _ = try $0.addShelf(n) } }; lib.sync(after: 2) } }
            Button("Cancel", role: .cancel) {}
        }
        .alert("Versowren", isPresented: Binding(get: { lib.message != nil }, set: { if !$0 { lib.message = nil } })) { Button("OK") {} } message: { Text(lib.message ?? "") }
        .sheet(item: $info) { BookInfo(book: $0) }
    }
    @ViewBuilder private var status: some View {
        let c = lib.cloudStatus
        if let b = lib.busy { HStack { ProgressView().controlSize(.small); Text(b).font(.caption) } }
        else if c.on { Label(c.busy ? "Syncing…" : c.error ?? c.last.map { "Synced \($0.formatted(date: .omitted, time: .shortened))" } ?? "Sync is on", systemImage: c.error == nil ? "checkmark.icloud" : "exclamationmark.icloud").font(.caption).foregroundStyle(c.error == nil ? AnyShapeStyle(.secondary) : AnyShapeStyle(.red)) }
    }
    private var grid: some View {
        ScrollView {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 140, maximum: 180), spacing: 22, alignment: .top)], spacing: 26) {
                ForEach(shown) { b in
                    Button { reading = b.id } label: { Cover(book: b) }.buttonStyle(.plain).contextMenu { menu(b) }
                }
            }.padding(24)
        }
    }
    @ViewBuilder private func menu(_ b: Book) -> some View {
        Button("Open") { reading = b.id }
        Button("Open in new window") { openWindow(id: "book", value: b.id) }
        Button(b.favorite ? "Remove from favourites" : "Add to favourites") { set(b, ["favorite": !b.favorite]) }
        Menu("Mark as") { ForEach([(Status.none, "Unread"), (Status.toRead, "To read"), (Status.reading, "Reading"), (Status.done, "Finished")], id: \.0) { k, n in Toggle(n, isOn: Binding(get: { b.status == k }, set: { _ in set(b, ["status": k]) })) } }
        Menu("Collections") { ForEach(lib.shelves) { s in Toggle(s.name, isOn: Binding(get: { lib.links[b.id]?.contains(s.id) == true }, set: { on in lib.edit { try $0.put(b.id, on: s.id, on) }; lib.sync(after: 2) })) }; if lib.shelves.isEmpty { Text("Create one in the sidebar first") } }
        Button("Details…") { info = b }
        Divider()
        Button("Show in Finder") { NSWorkspace.shared.activateFileViewerSelecting([URL(filePath: b.path)]) }
        Button("Remove from library", role: .destructive) { lib.remove(b) }
    }
    private func set(_ b: Book, _ v: KeyValuePairs<String, Any>) { lib.edit { try $0.set(b.id, v) }; lib.sync(after: 2) }
}

private struct Cover: View {
    let book: Book
    private static let shades: [UInt32] = [0x14625C, 0x7A4A24, 0x3C4A78, 0x7B3448, 0x4D5E2C, 0x1D5478]
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Group {
                if book.cover, let i = NSImage(contentsOf: Library.shared.cover(book)) { Image(nsImage: i).resizable().aspectRatio(contentMode: .fill) }
                else { ZStack(alignment: .topLeading) { Color(hex: Self.shades[Int(book.id) % 6]); VStack(alignment: .leading) { Text(book.title).font(.headline).fontDesign(.serif).lineLimit(5); Spacer(); Text(book.format.uppercased()).font(.caption.bold()).opacity(0.7) }.foregroundStyle(.white).padding(12) } }
            }
            .frame(minWidth: 0, maxWidth: .infinity).aspectRatio(0.68, contentMode: .fit).clipShape(.rect(cornerRadius: 8))
            .overlay(alignment: .bottomLeading) { if book.progress > 0 { GeometryReader { g in Rectangle().fill(.orange).frame(width: g.size.width * book.progress, height: 4).frame(maxHeight: .infinity, alignment: .bottom) }.clipShape(.rect(cornerRadius: 8)) } }
            .overlay(alignment: .topTrailing) { if book.favorite { Image(systemName: "heart.fill").foregroundStyle(.white).padding(6).background(.black.opacity(0.4), in: .circle).padding(6) } }
            .shadow(color: .black.opacity(0.18), radius: 5, y: 2)
            Text(book.title).font(.callout.weight(.medium)).lineLimit(2)
            if !book.author.isEmpty { Text(book.author).font(.caption).foregroundStyle(.secondary).lineLimit(1) }
        }.contentShape(.rect)
    }
}

private struct BookInfo: View {
    @State var book: Book
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        Form {
            TextField("Title", text: $book.title); TextField("Author", text: $book.author); TextField("Series", text: $book.series)
            Picker("Rating", selection: $book.rating) { Text("None").tag(0); ForEach(1..<6) { Text(String(repeating: "★", count: $0)).tag($0) } }
            TextField("Review", text: $book.review, axis: .vertical).lineLimit(3...8)
            LabeledContent("File", value: book.path)
            HStack { Spacer(); Button("Cancel") { dismiss() }.keyboardShortcut(.cancelAction); Button("Save") { Library.shared.edit { try $0.set(book.id, ["title": book.title, "author": book.author, "series": book.series, "rating": book.rating, "review": book.review]) }; Library.shared.sync(after: 2); dismiss() }.keyboardShortcut(.defaultAction).disabled(book.title.isEmpty) }
        }.formStyle(.grouped).frame(width: 480, height: 420)
    }
}

private struct QuotesView: View {
    let query: String, open: (Int64) -> Void
    private let lib = Library.shared
    @State private var editing: Mark?
    var body: some View {
        let _ = lib.version
        let marks = lib.db.quotes().filter { query.isEmpty || ($0.text + " " + $0.note).localizedStandardContains(query) }, titles = Dictionary(uniqueKeysWithValues: lib.books.map { ($0.id, $0.title) })
        Group {
            if marks.isEmpty { ContentUnavailableView("No quotes yet", systemImage: "quote.opening", description: Text("Text you highlight in any book is collected here.")) }
            else { List(marks) { m in MarkRow(mark: m, title: titles[m.book] ?? "").contentShape(.rect).onTapGesture(count: 2) { open(m.book) }.contextMenu { Button("Copy") { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(m.text, forType: .string) }; Button("Edit note…") { editing = m }; Button("Delete", role: .destructive) { lib.edit { try $0.removeMark(m.id) }; lib.sync(after: 2) } } } }
        }
        .toolbar { Button("Export quotes", systemImage: "square.and.arrow.up") { let p = NSSavePanel(); p.nameFieldStringValue = "Versowren quotes.md"; if p.runModal() == .OK, let u = p.url { do { try lib.exportQuotes(marks).write(to: u, atomically: true, encoding: .utf8) } catch { lib.message = error.localizedDescription } } }.disabled(marks.isEmpty) }
        .sheet(item: $editing) { m in MarkEditor(mark: m) { n, c in lib.edit { try $0.editMark(m.id, note: n, color: c) }; lib.sync(after: 2) } remove: { lib.edit { try $0.removeMark(m.id) }; lib.sync(after: 2) } }
    }
}

struct SettingsView: View {
    private let lib = Library.shared
    @ObservedObject private var s = Settings.shared
    @State private var address = ""
    @State private var password = ""
    @State private var pairing = ""
    @State private var shownPairing = ""
    @State private var error: String?
    @State private var busy = false
    @State private var leaving = false
    private static let languages = ["ar", "zh-Hans", "zh-Hant", "nl", "en", "fr", "de", "hi", "id", "it", "ja", "ko", "pl", "pt", "ru", "es", "th", "tr", "uk", "vi"]

    var body: some View {
        TabView {
            Form {
                if lib.cloudStatus.on {
                    let c = lib.cloudStatus
                    LabeledContent("Status", value: c.busy ? "Syncing…" : c.error ?? c.last.map { "Last synced \($0.formatted())" } ?? "On")
                    HStack { Button("Sync now") { lib.sync() }.disabled(c.busy); Button("Add a device…") { Task { shownPairing = await lib.cloud.pairing } }; Button("Turn off…") { leaving = true } }
                    if !shownPairing.isEmpty {
                        Text("Paste this text into Versowren on the other device. Keep it private: it unlocks everything you sync, and it cannot be recovered if every device loses it.").font(.callout)
                        Text(shownPairing).font(.body.monospaced()).textSelection(.enabled)
                        Button("Copy") { let i = NSPasteboardItem(); i.setString(shownPairing, forType: .string); i.setString("", forType: .init("org.nspasteboard.ConcealedType")); NSPasteboard.general.clearContents(); NSPasteboard.general.writeObjects([i]) }
                    }
                } else {
                    Section { Text("Keeps your place, quotes, notes and collections the same on your phone and Mac. Everything is encrypted before it leaves the device. Book files are not sent.") }
                    Section("Connect to another device") { TextField("Pairing text", text: $pairing, prompt: Text("From “Add a device” on the other device")); Button("Connect") { attempt { try await lib.cloud.join(pairing) } }.disabled(busy || pairing.isEmpty) }
                    Section("Or start here") { TextField("Server address", text: $address); SecureField("Sign-up password", text: $password); Button("Turn on") { attempt { try await lib.cloud.create(address: address, password: password); shownPairing = await lib.cloud.pairing } }.disabled(busy || address.isEmpty) }
                }
                if let error { Text(error).foregroundStyle(.red) }
            }.formStyle(.grouped).tabItem { Label("Sync", systemImage: "arrow.triangle.2.circlepath") }
            Form {
                Section("Folders looked through at start") {
                    ForEach(s.folderList, id: \.self) { f in HStack { Text(f).truncationMode(.middle).lineLimit(1); Spacer(); Button("Remove") { s.folderList.removeAll { $0 == f } } } }
                    if s.folderList.isEmpty { Text("Add a folder with File › Add Books, or drop it on the library.").foregroundStyle(.secondary) }
                }
                Section("Dictionary") {
                    Picker("Translate selected words into", selection: $s.translateTo) { Text("Off").tag(""); ForEach(Self.languages, id: \.self) { Text(Locale.current.localizedString(forIdentifier: $0) ?? $0).tag($0) } }
                    Text("Translation uses Apple's on-device languages. English meanings come from Open English WordNet 2026 (CC BY 4.0), based on Princeton WordNet.").font(.caption).foregroundStyle(.secondary)
                }
            }.formStyle(.grouped).tabItem { Label("Library", systemImage: "books.vertical") }
        }
        .frame(width: 560, height: 460)
        .confirmationDialog("Turn off sync?", isPresented: $leaving) {
            Button("Turn off on this Mac") { attempt { try await lib.cloud.off(erase: false) } }
            Button("Also erase the server copy", role: .destructive) { attempt { try await lib.cloud.off(erase: true) } }
        } message: { Text("Your books, notes and progress stay on this Mac. Erasing the server copy stops sync on your other devices too.") }
    }
    private func attempt(_ f: @escaping () async throws -> Void) {
        busy = true; error = nil; shownPairing = ""
        Task { do { try await f(); pairing = ""; password = ""; lib.sync() } catch { self.error = error is Failure ? error.localizedDescription : "The server could not be reached. Check the address." }; busy = false }
    }
}

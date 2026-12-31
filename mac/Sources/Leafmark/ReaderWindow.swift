import SwiftUI
import Translation

private struct Host: NSViewRepresentable { let view: NSView; func makeNSView(context: Context) -> NSView { view }; func updateNSView(_ v: NSView, context: Context) {} }

struct ReaderWindow: View {
    let id: Int64
    /// Returns to the library; nil when the book has a window of its own.
    var back: (() -> Void)?
    @State private var reader: Reader?
    @State private var error: String?
    @State private var locked = false
    @State private var password = ""
    @State private var keys: Any?
    @State private var side = false
    @State private var tab = "contents"
    @State private var display = false
    @State private var voice = false
    @ObservedObject private var settings = Settings.shared
    @Environment(\.dismissWindow) private var dismiss

    var body: some View {
        let t = currentTheme()
        Group {
            if let r = reader { page(r, t) }
            else if let error { ContentUnavailableView { Label("This book cannot be opened", systemImage: "exclamationmark.triangle") } description: { Text(error) } actions: { if let back { Button("Back to the library", action: back) } } }
            else if locked { form }
            else { ProgressView().controlSize(.large) }
        }
        .frame(minWidth: 420, idealWidth: 960, maxWidth: .infinity, minHeight: 420, idealHeight: 820, maxHeight: .infinity)
        .background(Color(hex: t.bg))
        // The buttons belong to the window rather than to the page, so they are there from the start and stay while a book opens.
        .navigationTitle(reader?.book.title ?? "")
        .navigationSubtitle(reader.map { $0 is PagesReader ? $0.footer : $0.place } ?? "")
        .toolbar { buttons }
        .task(id: id) { await open(nil) }
        // A closed window keeps its state, so the book is let go here and opened again if the window comes back.
        .onDisappear { reader?.close(); reader = nil; if let keys { NSEvent.removeMonitor(keys) }; keys = nil }
        .onReceive(NotificationCenter.default.publisher(for: .synced)) { _ in reader?.synced() }
        .onReceive(NotificationCenter.default.publisher(for: .words)) { _ in reader?.wordsChanged() }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didResignKeyNotification)) { _ in reader?.save() }
        .onReceive(settings.objectWillChange) { _ in DispatchQueue.main.async { reader?.restyle() } }
        // The window's own colours follow the page, whatever the Mac's appearance is.
        .preferredColorScheme(t.dark ? .dark : .light)
        .onReceive(DistributedNotificationCenter.default().publisher(for: .init("AppleInterfaceThemeChangedNotification"))) { _ in DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { settings.objectWillChange.send() } }
    }
    @ToolbarContentBuilder private var buttons: some ToolbarContent {
        let r = reader, marked = r?.bookmarkHere() != nil
        ToolbarItemGroup(placement: .navigation) { if let back { Button("Library", systemImage: "chevron.left", action: back).keyboardShortcut("[").help("Back to the library (⌘[)") }; Button("Back to previous place", systemImage: "arrow.uturn.backward") { r?.back() }.disabled(r?.canGoBack != true) }
        ToolbarItemGroup(placement: .primaryAction) {
            Group {
                Button(marked ? "Remove bookmark" : "Bookmark this page", systemImage: marked ? "bookmark.fill" : "bookmark") { r?.toggleBookmark() }.keyboardShortcut("d")
                Button("Read aloud", systemImage: "headphones") { if let r { r.speaker.active ? r.speaker.stop() : r.speaker.start() } }
                Button("Page display", systemImage: "textformat.size") { display.toggle() }.popover(isPresented: $display) { DisplayPanel(paged: r?.book.isPaged == true) }
                Button("Search in book", systemImage: "magnifyingglass") { tab = "search"; side = true }.keyboardShortcut("f")
                Button("Contents and notes", systemImage: "sidebar.right") { side.toggle() }.keyboardShortcut("t")
            }.disabled(r == nil)
        }
    }
    private var form: some View {
        VStack(spacing: 12) { Text("This PDF needs a password").font(.title2); SecureField("Password", text: $password).frame(width: 260).onSubmit { Task { await open(password) } }; Button("Open") { Task { await open(password) } }.keyboardShortcut(.defaultAction) }
    }
    private func open(_ pass: String?) async {
        guard reader == nil else { return }
        do {
            guard let b = Library.shared.db.book(id) else { throw Failure("This book is no longer in the library.") }
            guard Library.shared.canOpen(b) else { throw Failure("Its file is missing or cannot be read. Add the same file again to continue where you stopped:\n\(b.path)") }
            let r: Reader
            // Preparing a book can take a while, and a sync may bring a newer place meanwhile.
            if b.isPaged { r = try await PagesReader.open(b, password: pass) } else { let (d, c) = try await Library.shared.open(b); r = WebReader(Library.shared.db.book(id) ?? b, dir: d, content: c) }
            guard !Task.isCancelled else { r.close(); return }
            #if SELFTEST
            SelfTest.reader = r
            #endif
            locked = false; reader = r; r.synced(); r.save(); Library.shared.sync()
            keys = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { e in key(e, r) ? nil : e }
        } catch is PagesReader.Locked { locked = true } catch { self.error = error.localizedDescription }
    }
    private func key(_ e: NSEvent, _ r: Reader) -> Bool {
        guard e.window != nil, e.window === r.view.window, !(e.window?.firstResponder is NSText), e.modifierFlags.isDisjoint(with: [.command, .control, .option]) else { return false }
        switch e.keyCode {
        case 124, 121: r.turn(1)
        case 123, 116: r.turn(-1)
        case 125 where settings.mode == "paged": r.turn(1)
        case 126 where settings.mode == "paged": r.turn(-1)
        case 49: r.turn(e.modifierFlags.contains(.shift) ? -1 : 1)
        case 53: guard r.picked != nil || r.note != nil else { return false }; r.clearSelection(); r.note = nil
        default: return false
        }
        return true
    }

    private func page(_ r: Reader, _ t: PageTheme) -> some View {
        VStack(spacing: 0) {
            ZStack(alignment: .bottom) {
                Host(view: r.view)
                if !(r is PagesReader) { Text(r.footer).font(.caption).foregroundStyle(Color(hex: t.fg).opacity(0.6)).padding(.bottom, 12).allowsHitTesting(false) }
                if let s = r.picked {
                    SelectionCard(reader: r, picked: s).frame(maxWidth: 460).padding(20)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: s.top > 0.45 ? .top : .bottom)
                }
                if let n = r.note {
                    VStack(alignment: .leading, spacing: 10) {
                        ScrollView { Text(n.text).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading) }.frame(maxHeight: 220).fixedSize(horizontal: false, vertical: true)
                        HStack { if !n.link.isEmpty, let w = r as? WebReader { Button("Go to note") { w.followNote() } }; Spacer(); Button("Close") { r.note = nil }.keyboardShortcut(.cancelAction) }
                    }.padding(16).frame(maxWidth: 520).background(.regularMaterial, in: .rect(cornerRadius: 14)).padding(24)
                }
                if let x = r.toast { Text(x).padding(.horizontal, 14).padding(.vertical, 8).background(.regularMaterial, in: .capsule).padding(.bottom, 44).transition(.opacity) }
            }
            if r.speaker.active { SpeechBar(speaker: r.speaker, more: $voice) }
        }
        .inspector(isPresented: $side) { SidePanel(reader: r, tab: $tab).inspectorColumnWidth(min: 240, ideal: 300, max: 420) }
        .sheet(item: Binding(get: { r.editing }, set: { r.editing = $0 })) { m in MarkEditor(mark: m) { note, color in r.change { try $0.editMark(m.id, note: note, color: color) } } remove: { r.change { try $0.removeMark(m.id) } } }
    }
}

/// Shows the meaning of a selected word at once, above the highlight colours.
private struct SelectionCard: View {
    let reader: Reader, picked: Picked
    @State private var translate = false
    private var text: String { picked.text.trimmingCharacters(in: .whitespacesAndNewlines) }
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            if text.count <= 60 && text.split(whereSeparator: \.isWhitespace).count <= 4 { Meaning(text: text, book: reader.book).id(text); Divider() }
            else if !Settings.shared.translateTo.isEmpty { ScrollView { Translated(text: text, from: reader.book.language) }.frame(maxHeight: 180).fixedSize(horizontal: false, vertical: true); Divider() }
            HStack {
                ForEach(0..<5) { i in Button { reader.quote(i) } label: { Circle().fill(Color(hex: markColors[i])).frame(width: 24, height: 24).overlay { if i == 4 { Text("U").font(.caption.bold()).foregroundStyle(.white) } } }.buttonStyle(.plain).help(i == 4 ? "Underline" : "Highlight").accessibilityLabel(i == 4 ? "Underline" : "Highlight in colour \(i + 1)") }
                Spacer()
                Button("Note") { reader.editing = reader.quote(0) }
                Button("Copy") { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(text, forType: .string); reader.clearSelection() }
                Menu("More") {
                    Button("Translate…") { translate = true }
                    Button("Open in Dictionary") { if let q = text.addingPercentEncoding(withAllowedCharacters: .urlHostAllowed), let u = URL(string: "dict://\(q)") { NSWorkspace.shared.open(u) } }
                    Button("Search the web") { var c = URLComponents(string: "https://duckduckgo.com/")!; c.queryItems = [URLQueryItem(name: "q", value: text)]; NSWorkspace.shared.open(c.url!) }
                    ShareLink("Share…", item: "“\(text)”\n— \(reader.book.title)")
                }.fixedSize()
            }
        }
        .padding(14).background(Color(nsColor: .windowBackgroundColor), in: .rect(cornerRadius: 14)).shadow(color: .black.opacity(0.2), radius: 10, y: 3)
        .translationPresentation(isPresented: $translate, text: text)
    }
}

private struct Meaning: View {
    let language: String, book: Int64
    @State private var word: String
    @State private var list: [WordEntry]?
    @State private var more = false
    init(text: String, book: Book) { language = book.language; self.book = book.id; _word = State(initialValue: text) }
    private var english: Bool { isEnglish(language) }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 6) {
                if let list {
                    if list.isEmpty { Text(word).font(.title2.weight(.semibold)).fontDesign(.serif); if english { Text("Not in the built-in dictionary.").font(.callout).foregroundStyle(.secondary) } }
                    ForEach(Array((more ? list : Array(list.prefix(2))).enumerated()), id: \.offset) { n, e in
                        HStack(alignment: .firstTextBaseline) { Text(e.word).font(.title2.weight(.semibold)).fontDesign(.serif); if !e.ipa.isEmpty { Text("/\(e.ipa)/").foregroundStyle(.secondary) } }
                        if n == 0 { Translated(text: e.word, from: language) }
                        ForEach(Array((more ? e.senses : Array(e.senses.prefix(list.count > 1 ? 1 : 2))).enumerated()), id: \.offset) { i, s in
                            Text("\(Text(i > 0 && e.senses[i - 1].pos == s.pos ? "" : s.pos + "  ").italic().foregroundStyle(.tint))\(s.text)\(Text(s.example.isEmpty ? "" : "  “\(s.example)”").italic().foregroundStyle(.secondary))").fixedSize(horizontal: false, vertical: true)
                            if more && !s.synonyms.isEmpty { HStack { ForEach(s.synonyms.prefix(5), id: \.self) { y in Button(y) { word = y; more = false }.buttonStyle(.link) } } }
                        }
                    }
                    if list.isEmpty { Translated(text: word, from: language) }
                    if !more && (list.count > 1 || list.contains { $0.senses.count > 2 || $0.senses.contains { !$0.synonyms.isEmpty } }) { Button("More meanings and synonyms") { more = true }.buttonStyle(.link) }
                }
            }.frame(maxWidth: .infinity, alignment: .leading)
        }
        .frame(maxHeight: more ? 340 : 200).fixedSize(horizontal: false, vertical: true)
        .task(id: word) { let w = word, look = english; list = look ? await Task.detached { Engine.define(w) }.value : []
            // Only a meaning that stayed open for a moment counts, not a word passed over while selecting more.
            try? await Task.sleep(for: .seconds(1))
            if !Task.isCancelled, let e = list?.first { Library.shared.learn(w, e, in: book) }
        }
    }
}

/// Apple's own on-device translation, shown when a language is chosen in Settings.
private struct Translated: View {
    let text: String, from: String
    @ObservedObject private var settings = Settings.shared
    @State private var out = ""
    @State private var config: TranslationSession.Configuration?
    var body: some View {
        Group { if !settings.translateTo.isEmpty { Text(out.isEmpty ? "…" : out).font(.title3).foregroundStyle(.orange).textSelection(.enabled) } }
            .onAppear { if !settings.translateTo.isEmpty { config = .init(source: Locale.Language(identifier: from.isEmpty ? "en" : from), target: Locale.Language(identifier: settings.translateTo)) } }
            .translationTask(config) { s in do { out = try await s.translate(text).targetText } catch { out = "No translation available" } }
            .onChange(of: text) { out = ""; config?.invalidate() }
    }
}

private struct SpeechBar: View {
    let speaker: Speaker
    @Binding var more: Bool
    var body: some View {
        HStack(spacing: 10) {
            button("Previous sentence", "backward.fill", 22) { speaker.skip(-1) }
            button(speaker.playing ? "Pause" : "Play", speaker.playing ? "pause.fill" : "play.fill", 30) { speaker.toggle() }
            button("Next sentence", "forward.fill", 22) { speaker.skip(1) }
            button("Voice and sleep timer", "slider.horizontal.3", 18) { more.toggle() }.popover(isPresented: $more) { VoicePanel(speaker: speaker) }
            button("Stop reading aloud", "xmark", 18) { speaker.stop() }
        }.labelStyle(.iconOnly).buttonStyle(.plain).frame(maxWidth: .infinity).frame(height: 60).background(.bar)
    }
    /// The whole area around the picture can be clicked, not only its lines.
    private func button(_ title: String, _ image: String, _ size: CGFloat, _ action: @escaping () -> Void) -> some View {
        Button(action: action) { Label(title, systemImage: image).font(.system(size: size)).frame(width: 64, height: 52).contentShape(.rect) }.help(title)
    }
}

private struct VoicePanel: View {
    let speaker: Speaker
    @ObservedObject private var s = Settings.shared
    @State private var voices: [AVVoice] = []
    struct AVVoice: Identifiable { let id: String, name: String }
    var body: some View {
        Form {
            Slider(value: $s.rate, in: 0.3...0.7) { Text("Speed") } onEditingChanged: { if !$0 { speaker.retune() } }
            Picker("Voice", selection: $s.voice) { Text("System voice").tag(""); ForEach(voices) { Text($0.name).tag($0.id) } }.onChange(of: s.voice) { speaker.retune() }
            LabeledContent("Sleep timer") { HStack { TextField("", value: $s.sleepMinutes, format: .number).labelsHidden().frame(width: 50); Text("minutes"); Button("Start") { speaker.sleepIn(max(1, min(1440, s.sleepMinutes))) } } }
            if let t = speaker.stopAt { HStack { Text("Stops at \(t.formatted(date: .omitted, time: .shortened))"); Button("Cancel") { speaker.sleepIn(0) } } }
        }.formStyle(.grouped).frame(width: 380, height: 250).onAppear { voices = AVFoundationVoices.all().map { AVVoice(id: $0.identifier, name: "\($0.name) (\($0.language))") } }
    }
}

private struct SidePanel: View {
    let reader: Reader
    @Binding var tab: String
    var body: some View {
        VStack(spacing: 0) {
            Picker("", selection: $tab) { Text("Contents").tag("contents"); Text("Notes").tag("notes"); Text("Search").tag("search") }.pickerStyle(.segmented).labelsHidden().padding(10)
            switch tab {
            case "contents":
                let now = reader.tocIndex()
                if reader.toc.isEmpty { ContentUnavailableView("No contents", systemImage: "list.bullet", description: Text("This book has no table of contents.")) }
                else { ScrollViewReader { p in List(Array(reader.toc.enumerated()), id: \.offset) { i, t in Button { reader.goToc(t) } label: { Text(t.title).fontWeight(i == now ? .semibold : .regular).foregroundStyle(i == now ? AnyShapeStyle(.tint) : AnyShapeStyle(.primary)).padding(.leading, CGFloat(t.depth) * 14).frame(maxWidth: .infinity, alignment: .leading).contentShape(.rect) }.buttonStyle(.plain) }.onAppear { if let now { p.scrollTo(now, anchor: .center) } } } }
            case "notes":
                if reader.marks.isEmpty { ContentUnavailableView("No notes yet", systemImage: "highlighter", description: Text("Select text to highlight it, or press ⌘D to bookmark a page.")) }
                else { List(reader.marks) { m in MarkRow(mark: m).contentShape(.rect).onTapGesture { reader.jump { reader.go(m.chapter, m.start) } }.contextMenu { Button("Edit note…") { reader.editing = m }; Button("Delete", role: .destructive) { reader.change { try $0.removeMark(m.id) } } } } }
            default:
                TextField("Search in book", text: Binding(get: { reader.query }, set: { reader.query = $0 })).textFieldStyle(.roundedBorder).padding(.horizontal, 10).onSubmit { reader.search() }
                if reader.searching { ProgressView().padding() }
                List(Array(reader.hits.enumerated()), id: \.offset) { _, h in Button { reader.goHit(h) } label: { Text("\(h.before)\(Text(h.text).bold().foregroundStyle(.tint))\(h.after)").lineLimit(3).frame(maxWidth: .infinity, alignment: .leading).contentShape(.rect) }.buttonStyle(.plain) }
                if !reader.hits.isEmpty { Text("\(reader.hits.count) found").font(.caption).foregroundStyle(.secondary).padding(6) }
            }
        }.frame(maxHeight: .infinity, alignment: .top)
    }
}

struct MarkRow: View {
    let mark: Mark
    var title = ""
    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            if mark.kind == 0 { Image(systemName: "bookmark.fill").foregroundStyle(.tint).frame(width: 14) } else { RoundedRectangle(cornerRadius: 2).fill(Color(hex: markColors[max(0, min(4, mark.color))])).frame(width: 4).padding(.horizontal, 5) }
            VStack(alignment: .leading, spacing: 4) { Text(mark.text).lineLimit(6).fontDesign(.serif); if !mark.note.isEmpty { Text(mark.note).foregroundStyle(.tint) }; if !title.isEmpty { Text(title).font(.caption).foregroundStyle(.secondary) } }
        }.padding(.vertical, 4)
    }
}

struct MarkEditor: View {
    let mark: Mark, save: (String, Int) -> Void, remove: () -> Void
    @State private var note: String
    @State private var color: Int
    @Environment(\.dismiss) private var dismiss
    init(mark: Mark, save: @escaping (String, Int) -> Void, remove: @escaping () -> Void) { self.mark = mark; self.save = save; self.remove = remove; _note = State(initialValue: mark.note); _color = State(initialValue: mark.color) }
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(mark.text).lineLimit(6).fontDesign(.serif)
            if mark.kind == 1 { HStack { ForEach(0..<5) { i in Button { color = i } label: { Circle().fill(Color(hex: markColors[i])).frame(width: 24, height: 24).padding(3).overlay { if i == color { Circle().stroke(.tint, lineWidth: 2) } } }.buttonStyle(.plain).accessibilityLabel("Colour \(i + 1)") } } }
            TextField("Note", text: $note, axis: .vertical).lineLimit(4...10).textFieldStyle(.roundedBorder)
            HStack { Button("Delete", role: .destructive) { remove(); dismiss() }; Spacer(); Button("Cancel") { dismiss() }.keyboardShortcut(.cancelAction); Button("Save") { save(note.trimmingCharacters(in: .whitespacesAndNewlines), color); dismiss() }.keyboardShortcut(.defaultAction) }
        }.padding(20).frame(width: 420)
    }
}

private struct DisplayPanel: View {
    let paged: Bool
    @ObservedObject private var s = Settings.shared
    var body: some View {
        Form {
            HStack { ForEach(pageThemes, id: \.id) { t in Button { s.theme = t.id } label: { VStack { Text("Aa").foregroundStyle(Color(hex: t.fg)).frame(width: 40, height: 40).background(Color(hex: t.bg), in: .circle).overlay { Circle().stroke(s.theme == t.id ? AnyShapeStyle(.tint) : AnyShapeStyle(.separator), lineWidth: s.theme == t.id ? 3 : 1) }; Text(t.name).font(.caption2) } }.buttonStyle(.plain) } }
            Toggle("Switch to Night when the Mac is dark", isOn: $s.followNight)
            Picker("Layout", selection: $s.mode) { Text("Pages").tag("paged"); Text("Scroll").tag("scroll") }.pickerStyle(.segmented)
            Toggle("Two pages side by side when there is room", isOn: $s.twoColumns).disabled(s.mode != "paged")
            Toggle("Underline words I have looked up", isOn: $s.underlineWords).onChange(of: s.underlineWords) { NotificationCenter.default.post(name: .words, object: nil) }
            if !paged {
                Slider(value: $s.fontSize, in: 12...40, step: 1) { Text("Text size") }
                Slider(value: $s.lineHeight, in: 1.1...2.2) { Text("Line spacing") }
                Slider(value: $s.margin, in: 16...160) { Text("Margins") }
                Picker("Font", selection: $s.font) { Text("Georgia").tag("serif"); Text("New York").tag("newyork"); Text("San Francisco").tag("sans"); Text("Rounded").tag("rounded"); Text("Monospace").tag("mono"); Divider(); ForEach(NSFontManager.shared.availableFontFamilies, id: \.self) { Text($0).tag($0) } }
                Picker("Alignment", selection: $s.align) { Text("Justified").tag("justify"); Text("Left").tag("start") }
                Toggle("Hyphenation", isOn: $s.hyphens)
                Toggle("Use the publisher's own style", isOn: $s.publisher)
                Toggle("Animate page turns", isOn: $s.animate)
            }
        }.formStyle(.grouped).frame(width: 400, height: paged ? 290 : 580)
    }
}

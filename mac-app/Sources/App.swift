import Combine
import SwiftUI
import PDFKit
import UniformTypeIdentifiers

/// One open book.
final class BookTab: Identifiable {
    let id = UUID()
    let url: URL
    let relPath: String?
    let document: PDFDocument
    var page: Int
    var title: String { url.deletingPathExtension().lastPathComponent }
    init(url: URL, relPath: String?, document: PDFDocument, page: Int) { self.url = url; self.relPath = relPath; self.document = document; self.page = page }
}

/// The open books (as tabs), the one shown, and the recent ones. The shown book is the one
/// linked with the tablet: switching tabs switches the notes there too.
final class AppModel: ObservableObject {
    @Published private(set) var tabs: [BookTab] = []
    @Published private(set) var activeID: UUID?
    var active: BookTab? { tabs.first { $0.id == activeID } }
    var document: PDFDocument? { active?.document }
    var url: URL? { active?.url }
    var relPath: String? { active?.relPath }
    var docID: UUID? { activeID }
    @Published var recents: [String] = UserDefaults.standard.stringArray(forKey: "recents") ?? []
    @Published var twoUp = UserDefaults.standard.bool(forKey: "twoUp") { didSet { UserDefaults.standard.set(twoUp, forKey: "twoUp") } }
    var startPage: Int { active?.page ?? 0 }
    let link = TabletLink()
    let reader = ReaderController()
    let search = SearchModel()
    let local = LocalHighlights()
    /// The colour ⇧⌘H highlights with (the last one picked).
    @Published var hlColor = UserDefaults.standard.integer(forKey: "hlColor") { didSet { UserDefaults.standard.set(hlColor, forKey: "hlColor") } }
    @Published var sidebar = UserDefaults.standard.object(forKey: "sidebar") as? Bool ?? true { didSet { UserDefaults.standard.set(sidebar, forKey: "sidebar") } }
    @Published var searchShown = false
    /// In full screen: the pages fill the screen (the sidebar steps aside, the toolbar shows at the top edge).
    @Published private(set) var fullScreen = false
    private var sidebarBefore = true

    func toggleFullScreen() { (NSApp.keyWindow ?? NSApp.windows.first { $0.isVisible })?.toggleFullScreen(nil) }

    var title: String { url?.deletingPathExtension().lastPathComponent ?? "Science Notes" }

    init() {
        reader.onPage = { [weak self] p in
            guard let self else { return }
            self.active?.page = p
            if self.relPath != nil, self.relPath == self.link.wantPath { self.link.page(p) }
            if let r = self.relPath { UserDefaults.standard.set(p, forKey: "page:" + r) }
        }
        // The tablet turns the Mac to a page of the linked book (showing its tab first).
        link.onGoto = { [weak self] p in
            guard let self, let lp = self.link.linkedPath else { return }
            if self.relPath == lp { self.reader.go(p); return }
            guard let i = self.tabs.firstIndex(where: { $0.relPath == lp }) else { return }
            self.tabs[i].page = p
            self.select(self.tabs[i])
        }
        // Highlights made while the notes weren't linked go to the tablet, which keeps the book's ink.
        link.onLinked = { [weak self] path in
            guard let self else { return }
            for (p, l) in self.local.take(path) { self.link.addInk(p, l.map(\.json)) }
        }
        search.reader = reader
        NotificationCenter.default.addObserver(forName: NSWindow.didEnterFullScreenNotification, object: nil, queue: .main) { [weak self] _ in
            guard let self else { return }
            self.fullScreen = true; self.sidebarBefore = self.sidebar; self.sidebar = false
        }
        // Esc leaves full screen (unless you're typing, e.g. in the search field).
        NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] e in
            guard let self, e.keyCode == 53, self.fullScreen, !(NSApp.keyWindow?.firstResponder is NSText) else { return e }
            self.toggleFullScreen(); return nil
        }
        NotificationCenter.default.addObserver(forName: NSWindow.didExitFullScreenNotification, object: nil, queue: .main) { [weak self] _ in
            guard let self else { return }
            self.fullScreen = false; self.sidebar = self.sidebarBefore
        }
        link.start()
        // ⌥⇧⌘4 anywhere: box part of the screen and send it to the page open on the tablet.
        MainActor.assumeIsolated {
            ScreenGrab.shared.link = link
            ScreenGrab.shared.registerShortcut()
        }
        // For testing: SCINOTES_TEST_BOX=<in.png>:<out.png> draws the box overlay; SCINOTES_TEST_SHOT=<png> sends a picture once linked.
        if let spec = ProcessInfo.processInfo.environment["SCINOTES_TEST_BOX"] {
            DispatchQueue.main.async { MainActor.assumeIsolated { ScreenGrab.testBox(spec) }; exit(0) }
        }
        if let f = ProcessInfo.processInfo.environment["SCINOTES_TEST_SHOT"], let d = FileManager.default.contents(atPath: f) {
            func trySend(_ n: Int) {
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) { [weak self] in
                    guard let self else { return }
                    if self.link.deviceName == nil, n < 20 { trySend(n + 1); return }
                    self.link.sendShot(d) { ok, msg in FileHandle.standardError.write("shot: \(ok) \(msg)\n".data(using: .utf8)!) }
                }
            }
            trySend(0)
        }
        // For testing: SCINOTES_SNAPSHOT=<file.png> saves a picture of the page after a few seconds.
        if let out = ProcessInfo.processInfo.environment["SCINOTES_SNAPSHOT"] {
            func snap(_ at: Double, _ file: String) {
                DispatchQueue.main.asyncAfter(deadline: .now() + at) { [weak self] in
                    guard let v = self?.reader.view, let page = v.currentPage, let doc = v.document else { return }
                    FileHandle.standardError.write("snapshot \(file): page \(doc.index(for: page))\n".data(using: .utf8)!)
                    let img = page.thumbnail(of: NSSize(width: 900, height: 1200), for: .cropBox)
                    if let t = img.tiffRepresentation, let rep = NSBitmapImageRep(data: t) {
                        try? rep.representation(using: .png, properties: [:])?.write(to: URL(fileURLWithPath: file))
                    }
                }
            }
            snap(6, out); snap(12, out.replacingOccurrences(of: ".png", with: "-later.png"))
        }
        // For testing: SCINOTES_TEST_TABS=<pdf> opens it in a second tab, turns its pages, goes back and
        // forth between the tabs, and only then opens its notes on the tablet.
        if let second = ProcessInfo.processInfo.environment["SCINOTES_TEST_TABS"] {
            let log = { (s: String) in FileHandle.standardError.write("tabs: \(s)\n".data(using: .utf8)!) }
            DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in
                guard let self else { return }
                log("linked \(self.link.linkedPath ?? "-")"); self.open(URL(fileURLWithPath: second)); log("opened 2nd tab, active \(self.relPath ?? "-")")
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 4) { [weak self] in self?.reader.next(); log("page turned on 2nd") }
            DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in guard let self else { return }; self.cycle(1); log("back to 1st"); self.cycle(1); log("2nd again, linkedHere \(self.linkedHere)") }
            DispatchQueue.main.asyncAfter(deadline: .now() + 7) { [weak self] in guard let self, let t = self.active else { return }; log("click tablet icon"); self.linkNotes(t) }
            DispatchQueue.main.asyncAfter(deadline: .now() + 9) { [weak self] in guard let self else { return }; log("linked \(self.link.linkedPath ?? "-") linkedHere \(self.linkedHere)") }
        }
        // For testing: SCINOTES_TEST_FS=1 goes full screen and reports what fills the screen.
        if ProcessInfo.processInfo.environment["SCINOTES_TEST_FS"] != nil {
            DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in NSApp.activate(ignoringOtherApps: true); self?.reader.view?.window?.toggleFullScreen(nil) }
            DispatchQueue.main.asyncAfter(deadline: .now() + 7) { [weak self] in
                guard let self, let v = self.reader.view, let w = v.window else { return }
                let r = v.convert(v.bounds, to: nil)
                FileHandle.standardError.write("fs: \(self.fullScreen) screen \(w.screen?.frame ?? .zero) window \(w.frame) pdf \(r) tabs \(self.tabBar?.view.window.map { _ in "in titlebar" } ?? "none") hidden \(self.tabBar?.isHidden ?? true)\n".data(using: .utf8)!)
            }
        }
        // For testing: SCINOTES_TEST_SEARCH=<words> searches, picks the first match and sends it with "Note this".
        if let q = ProcessInfo.processInfo.environment["SCINOTES_TEST_SEARCH"] {
            DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in self?.search.query = q; self?.search.run() }
            DispatchQueue.main.asyncAfter(deadline: .now() + 6) { [weak self] in
                guard let self else { return }
                self.search.select(0)
                let pass = self.reader.selectedPassage()
                FileHandle.standardError.write("search: \(self.search.results.count) found, first on p.\((self.search.results.first?.page ?? -1) + 1): \(self.search.results.first?.snippet.prefix(60) ?? "")\npassage: \(String(describing: pass))\nlinked: \(self.link.isLinked)\n".data(using: .utf8)!)
                // SCINOTES_TEST_HL=1: highlight the match instead, then remove it again a few seconds later.
                if ProcessInfo.processInfo.environment["SCINOTES_TEST_HL"] != nil {
                    self.highlight(1)
                    if ProcessInfo.processInfo.environment["SCINOTES_TEST_HL"] == "keep" { self.reader.view?.highlightedSelections = nil; self.search.reset(self.document); return }
                    DispatchQueue.main.asyncAfter(deadline: .now() + 4) { [weak self] in
                        guard let self else { return }
                        for (pg, l) in self.reader.shownInk { for st in l where st.highlighter && st.id != nil {
                            let m = st.points[st.points.count / 2]
                            let r = self.removeHighlight(at: pg, m)
                            FileHandle.standardError.write("remove \(st.id!) on p\(pg): \(r != nil)\n".data(using: .utf8)!)
                            r?()
                        } }
                    }
                } else { self.noteThis() }
            }
        }
    }

    /// Opens a book in a new tab (or shows its tab if it's already open).
    func open(_ u: URL, select show: Bool = true) {
        let path = u.standardizedFileURL.path
        if let t = tabs.first(where: { $0.url.standardizedFileURL.path == path }) { if show { select(t) }; return }
        guard let doc = PDFDocument(url: u) else { link.message = "Couldn't open \(u.lastPathComponent)"; return }
        let rel = Vault.relative(u)
        let t = BookTab(url: u, relPath: rel, document: doc, page: rel.map { UserDefaults.standard.integer(forKey: "page:" + $0) } ?? 0)
        tabs.append(t)
        if let r = rel {
            recents = ([r] + recents.filter { $0 != r }).prefix(12).map { $0 }
            UserDefaults.standard.set(recents, forKey: "recents")
        }
        if show {
            select(t)
            // The first vault book opened links by itself; after that only the tab's tablet icon switches the notes.
            if link.wantPath == nil, rel != nil { linkNotes(t) }
        } else { saveTabs() }
    }

    /// Shows a tab. The tablet keeps the notes it has: switching them is [linkNotes].
    func select(_ t: BookTab) {
        guard t.id != activeID else { return }
        activeID = t.id
        search.reset(t.document)
        saveTabs()
    }

    /// Opens this tab's book notes on the tablet (and shows the tab).
    func linkNotes(_ t: BookTab) {
        guard let rel = t.relPath else { return }
        select(t)
        let page = tabs.first { $0.id == t.id }?.page ?? t.page
        if link.wantPath == rel { link.relink() } else { link.open(path: rel, page: page) }
        UserDefaults.standard.set(t.url.path, forKey: "linkedTab")
    }

    /// Whether this tab's notes are the ones chosen for the tablet.
    func isTabletTab(_ t: BookTab) -> Bool { t.relPath != nil && t.relPath == link.wantPath }

    func closeTab(_ t: BookTab) {
        guard let i = tabs.firstIndex(where: { $0.id == t.id }) else { return }
        tabs.remove(at: i)
        if isTabletTab(t) { link.closeBook(); UserDefaults.standard.removeObject(forKey: "linkedTab") }
        guard t.id == activeID else { saveTabs(); return }
        activeID = nil
        if tabs.isEmpty { search.reset(nil); saveTabs() } else { select(tabs[min(i, tabs.count - 1)]) }
    }

    func close() { if let t = active { closeTab(t) } }

    func cycle(_ d: Int) {
        guard tabs.count > 1, let i = tabs.firstIndex(where: { $0.id == activeID }) else { return }
        select(tabs[(i + d + tabs.count) % tabs.count])
    }

    /// The open tabs are remembered for the next launch.
    private func saveTabs() {
        UserDefaults.standard.set(tabs.map { $0.url.path }, forKey: "openTabs")
        UserDefaults.standard.set(active?.url.path, forKey: "activeTab")
    }

    func restoreTabs() {
        guard tabs.isEmpty else { return }
        let paths = UserDefaults.standard.stringArray(forKey: "openTabs") ?? []
        let act = UserDefaults.standard.string(forKey: "activeTab")
        for p in paths where FileManager.default.fileExists(atPath: p) { open(URL(fileURLWithPath: p), select: false) }
        // The notes that were on the tablet last time come back there.
        let lk = UserDefaults.standard.string(forKey: "linkedTab")
        let front = tabs.first(where: { $0.url.path == act }) ?? tabs.last
        // (With none saved, the tab in front links, as the first book opened does.)
        if let t = tabs.first(where: { $0.url.path == lk }) ?? front { linkNotes(t) }
        if let t = front { select(t) }
    }

    /// Where highlights for the open book are kept while not linked.
    var localKey: String? { relPath ?? url?.path }
    var linkedHere: Bool { link.isLinked && link.linkedPath != nil && link.linkedPath == relPath }

    /// Highlights the selected text (colour [i] of [HL.colors]).
    func highlight(_ i: Int) {
        guard HL.colors.indices.contains(i), let key = localKey else { return }
        hlColor = i
        let byPage = reader.selectionAsHighlights(color: HL.colors[i].1)
        guard !byPage.isEmpty else { return }
        for (p, l) in byPage {
            if linkedHere { link.addInk(p, l.map(\.json)) } else { local.add(key, p, l) }
        }
        reader.clearSelection()
    }

    /// What removes the highlight under a point (page, book units), if there is one there.
    func removeHighlight(at page: Int, _ q: CGPoint) -> (() -> Void)? {
        guard let st = reader.highlight(at: page, q), let id = st.id, let key = localKey else { return nil }
        if id.hasPrefix("local:") {
            guard let n = Int(id.dropFirst(6)) else { return nil }
            return { [weak self] in self?.local.remove(key, page, n) }
        }
        guard linkedHere else { return nil }
        return { [weak self] in self?.link.removeInk(page, id: id) }
    }

    func applyMarks() { reader.apply(link, tablet: linkedHere, local: localKey.map { local.strokes($0) } ?? [:], localVersion: local.version) }

    private var tabBar: NSTitlebarAccessoryViewController?
    private var tabsWatch: AnyCancellable?

    /// The tab strip lives in the window's title bar, under the toolbar, so in full screen it's
    /// hidden with the toolbar and slides down with it when the pointer reaches the top.
    func installTabStrip(in w: NSWindow) {
        guard tabBar == nil else { return }
        let host = NSHostingView(rootView: TabStrip().environmentObject(self).environmentObject(link))
        host.frame = NSRect(x: 0, y: 0, width: 800, height: 30)
        let acc = NSTitlebarAccessoryViewController()
        acc.view = host
        acc.layoutAttribute = .bottom
        acc.isHidden = tabs.isEmpty
        w.addTitlebarAccessoryViewController(acc)
        tabBar = acc
        tabsWatch = $tabs.sink { [weak acc] t in acc?.isHidden = t.isEmpty }
    }

    /// Sends the selected passage to the tablet, where a note on it starts.
    func noteThis() {
        guard linkedHere, let (p, rect) = reader.selectedPassage() else { return }
        link.passage(p, rect)
        reader.clearSelection()
    }

    func choose() {
        let p = NSOpenPanel()
        p.allowedContentTypes = [.pdf]
        p.directoryURL = Vault.root
        p.message = "Open PDFs from your vault to read them here (each in a tab) with their notes on the tablet"
        p.allowsMultipleSelection = true
        if p.runModal() == .OK { p.urls.forEach { open($0) } }
    }

    func chooseVault() {
        let p = NSOpenPanel()
        p.canChooseDirectories = true; p.canChooseFiles = false
        p.directoryURL = Vault.root
        p.message = "Choose your Obsidian vault (the folder Syncthing shares with the tablet)"
        if p.runModal() == .OK, let u = p.url { Vault.root = u; link.message = nil }
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate {
    static var model: AppModel?
    var pending: [URL] = []
    func application(_ app: NSApplication, open urls: [URL]) {
        let pdfs = urls.filter { $0.pathExtension.lowercased() == "pdf" }
        if let m = Self.model { pdfs.forEach { m.open($0) } } else { pending += pdfs }
    }
}

@main
struct ScienceNotesApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) var delegate
    @StateObject private var model = AppModel()

    var body: some Scene {
        Window("Science Notes", id: "main") {
            ContentView()
                .environmentObject(model)
                .environmentObject(model.link)
                .environmentObject(model.reader)
                .environmentObject(model.search)
                .onAppear {
                    AppDelegate.model = model
                    model.restoreTabs()
                    delegate.pending.forEach { model.open($0) }
                    // For testing: --open <file>
                    let a = CommandLine.arguments
                    if let i = a.firstIndex(of: "--open"), i + 1 < a.count { model.open(URL(fileURLWithPath: a[i + 1])) }
                }
        }
        .defaultSize(width: 1100, height: 820)
        .commands {
            CommandGroup(replacing: .newItem) {
                Button("Open…") { model.choose() }.keyboardShortcut("o")
                Button("New Tab…") { model.choose() }.keyboardShortcut("t")
                Button("Close Tab") { model.close() }.keyboardShortcut("w", modifiers: [.command, .shift]).disabled(model.document == nil)
                Divider()
                Button("Next Tab") { model.cycle(1) }.keyboardShortcut(.tab, modifiers: [.control]).disabled(model.tabs.count < 2)
                Button("Previous Tab") { model.cycle(-1) }.keyboardShortcut(.tab, modifiers: [.control, .shift]).disabled(model.tabs.count < 2)
            }
            CommandMenu("Go") {
                Button("Next Page") { model.reader.next() }.keyboardShortcut(.rightArrow, modifiers: [])
                Button("Previous Page") { model.reader.prev() }.keyboardShortcut(.leftArrow, modifiers: [])
                Divider()
                Button("Zoom In") { model.reader.zoomIn() }.keyboardShortcut("+").disabled(model.document == nil)
                Button("Zoom Out") { model.reader.zoomOut() }.keyboardShortcut("-").disabled(model.document == nil)
                Button("Fit Page Width") { model.reader.fit() }.keyboardShortcut("0").disabled(model.document == nil)
                Divider()
                Toggle("Two Pages", isOn: $model.twoUp).keyboardShortcut("2", modifiers: [.command])
                Toggle("Sidebar", isOn: $model.sidebar).keyboardShortcut("s", modifiers: [.command, .option])
                Button(model.fullScreen ? "Exit Full Screen" : "Full Screen") { model.toggleFullScreen() }.keyboardShortcut("f", modifiers: [.command, .control])
            }
            CommandMenu("Book") {
                Button("Find in Book…") { model.searchShown = true }.keyboardShortcut("f").disabled(model.document == nil)
                Button("Next Match") { model.search.next() }.keyboardShortcut("g").disabled(model.search.results.isEmpty)
                Button("Previous Match") { model.search.prev() }.keyboardShortcut("g", modifiers: [.command, .shift]).disabled(model.search.results.isEmpty)
                Divider()
                Button("Highlight") { model.highlight(model.hlColor) }.keyboardShortcut("h", modifiers: [.command, .shift]).disabled(model.document == nil)
                Menu("Highlight in Colour") {
                    ForEach(Array(HL.colors.enumerated()), id: \.offset) { i, c in Button(c.0) { model.highlight(i) } }
                }.disabled(model.document == nil)
                Divider()
                Button("Note This on Tablet") { model.noteThis() }.keyboardShortcut("n", modifiers: [.command, .shift])
                Button("Open Notes on Tablet") { if let t = model.active { model.linkNotes(t) } }
                    .keyboardShortcut("o", modifiers: [.command, .shift]).disabled(model.relPath == nil)
                Button("Reconnect to Tablet") { model.link.relink() }.keyboardShortcut("r", modifiers: [.command, .shift])
                Divider()
                Button("Send Part of the Screen to Notes…") { ScreenGrab.shared.start() }.keyboardShortcut("4", modifiers: [.command, .option, .shift])
            }
            CommandGroup(after: .appSettings) {
                Button("Choose Vault…") { model.chooseVault() }
            }
        }
    }
}

struct ContentView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var link: TabletLink
    @EnvironmentObject var reader: ReaderController
    @EnvironmentObject var search: SearchModel

    var body: some View {
        VStack(spacing: 0) {
            if let doc = model.document {
                HStack(spacing: 0) {
                    if model.sidebar {
                        SidebarView(search: model.search, reader: reader, document: doc).frame(width: 220)
                        Divider()
                    }
                    ReaderView(document: doc, controller: reader, twoUp: model.twoUp, startPage: model.startPage,
                               onBadge: { if model.linkedHere { link.notes($0) } }, onNoteThis: { model.noteThis() }, canNoteThis: { model.linkedHere },
                               onHighlight: { model.highlight($0) }, highlightAt: { model.removeHighlight(at: $0, $1) })
                        .id(model.docID)
                        .onReceive(link.$version) { _ in DispatchQueue.main.async { model.applyMarks() } }
                        .onReceive(link.$linkedPath) { _ in DispatchQueue.main.async { model.applyMarks() } }
                        .onReceive(model.local.$version) { _ in DispatchQueue.main.async { model.applyMarks() } }
                        .onChange(of: model.docID) { _, _ in DispatchQueue.main.async { model.applyMarks() } }
                }
                .searchable(text: $search.query, isPresented: $model.searchShown, placement: .toolbar, prompt: "Search in book")
                .onChange(of: search.query) { _, q in
                    search.queryChanged()
                    if q.trimmingCharacters(in: .whitespaces).count >= 2 { model.sidebar = true }
                }
                .onSubmit(of: .search) { search.next() }
            } else {
                StartView()
            }
            if let m = link.message {
                HStack {
                    Image(systemName: "info.circle")
                    Text(m).lineLimit(3)
                    Spacer()
                    Button("OK") { link.message = nil }.buttonStyle(.borderless)
                }
                .padding(10).background(.bar)
            }
        }
        .navigationTitle(model.title)
        .background(WindowHook { model.installTabStrip(in: $0) })
        // Full screen is just the pages: the toolbar and the tabs slide down when the pointer reaches the top.
        .windowToolbarFullScreenVisibility(.onHover)
        .toolbar {
            ToolbarItemGroup(placement: .navigation) {
                if model.document != nil {
                    Button { model.sidebar.toggle() } label: { Label("Sidebar", systemImage: "sidebar.left") }.help("Pages and search results (⌥⌘S)")
                }
                Button { model.choose() } label: { Label("Open", systemImage: "folder") }.help("Open a PDF from the vault (⌘O)")
            }
            ToolbarItemGroup(placement: .principal) {
                if let doc = model.document {
                    Button { reader.prev() } label: { Image(systemName: "chevron.left") }.help("Previous page (←)")
                    Text("p. \(reader.page + 1) of \(doc.pageCount)").monospacedDigit().frame(minWidth: 90)
                    Button { reader.next() } label: { Image(systemName: "chevron.right") }.help("Next page (→)")
                }
            }
            ToolbarItemGroup(placement: .primaryAction) {
                if model.document != nil {
                    Menu {
                        ForEach(Array(HL.colors.enumerated()), id: \.offset) { i, c in
                            Button { model.highlight(i) } label: { Label(c.0, systemImage: "circle.fill") }
                        }
                    } label: {
                        Label("Highlight", systemImage: "highlighter")
                    } primaryAction: { model.highlight(model.hlColor) }
                    .foregroundStyle(Color(nsColor: HL.nsColor(HL.colors[model.hlColor % HL.colors.count].1)))
                    .disabled(!reader.hasSelection)
                    .help("Highlight the selected text (⇧⌘H); the arrow picks a colour. Right-click a highlight to remove it.")
                }
                if model.document != nil && model.linkedHere {
                    Button { model.noteThis() } label: { Label("Note this", systemImage: "square.and.pencil") }
                        .disabled(!reader.hasSelection)
                        .help("Select text, then start a note on it on the tablet (⇧⌘N)")
                }
                if model.document != nil {
                    Button { model.toggleFullScreen() } label: {
                        Label("Full screen", systemImage: model.fullScreen ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right")
                    }.help(model.fullScreen ? "Exit full screen (⌃⌘F or Esc)" : "Full screen (⌃⌘F)")
                    Toggle(isOn: $model.twoUp) { Label("Two pages", systemImage: "book") }.help("Two pages side by side (⌘2)")
                }
                if let t = model.active, t.relPath != nil, link.wantPath != t.relPath {
                    Button { model.linkNotes(t) } label: { Label("Open notes on tablet", systemImage: "ipad.and.arrow.forward") }
                        .labelStyle(.titleAndIcon)
                        .help("Switch the tablet to this book's notes (⇧⌘O)")
                }
                if link.canRelink && link.wantPath == model.relPath {
                    Button { link.relink() } label: { Label("Reconnect", systemImage: "arrow.clockwise.circle") }
                        .labelStyle(.titleAndIcon)
                        .help("Link this book's notes on the tablet again (⇧⌘R)")
                }
                Button { ScreenGrab.shared.start() } label: { Label("Send screen to notes", systemImage: "camera.viewfinder") }
                    .help("Box part of the screen and send it to the page open on the tablet (⌥⇧⌘4, from any app)")
                StatusPill()
            }
        }
    }
}

/// Whether the tablet is found, and whether this book's notes are open there.
struct StatusPill: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var link: TabletLink

    var body: some View {
        let (color, text, tip) = describe()
        HStack(spacing: 6) {
            Circle().fill(color).frame(width: 8, height: 8)
            Text(text).font(.callout).lineLimit(1)
        }
        .padding(.horizontal, 10).padding(.vertical, 3)
        .background(Capsule().fill(.quaternary))
        .help(tip)
    }

    private func describe() -> (Color, String, String) {
        switch link.status {
        case .searching: return (.orange, "Looking for the tablet", "Open Science Notes on the tablet, on the same Wi‑Fi.")
        case .noKey: return (.orange, "Waiting for the link key", "Science Notes on the tablet writes .scinotes/link.key into the vault; Syncthing brings it here.")
        case .connecting: return (.yellow, "Connecting…", "")
        case .connected(let d):
            if model.document == nil { return (.green, d, "Open a PDF from the vault to read it here with its notes on the tablet.") }
            if model.relPath == nil { return (.gray, "Not in the vault", "Only PDFs in \(Vault.root.path) can be linked with notes on the tablet.") }
            if link.linkedPath == model.relPath { return (.green, "Notes on \(d)", "Writing on the tablet is pinned to the page open here.") }
            if link.wantPath != model.relPath {
                let other = link.linkedPath.map { "the notes of \(Vault.titleOf($0))" } ?? "no notes"
                return (.gray, "Notes not here", "The tablet shows \(other). Click the tablet icon on this tab (⇧⌘O) to open this book's notes there.")
            }
            if link.canRelink { return (.green, d, "The notes aren't open on the tablet. Click Reconnect.") }
            return (.yellow, "Opening on \(d)…", "The tablet is opening the notes for this book (adding the book the first time).")
        }
    }
}

struct StartView: View {
    @EnvironmentObject var model: AppModel

    var body: some View {
        VStack(spacing: 18) {
            Image(systemName: "atom").font(.system(size: 52)).foregroundStyle(Color(red: 0.22, green: 1, blue: 0.08))
            Text("Science Notes").font(.largeTitle.bold())
            Text("Read a PDF here; write its notes on the tablet.").foregroundStyle(.secondary)
            Button("Open a PDF from \(Vault.root.lastPathComponent)…") { model.choose() }.controlSize(.large).keyboardShortcut(.defaultAction)
            if !model.recents.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    Text("Recent").font(.headline)
                    ForEach(model.recents, id: \.self) { r in
                        Button { model.open(Vault.url(r)) } label: {
                            HStack {
                                Image(systemName: "book.closed")
                                Text((r as NSString).lastPathComponent.replacingOccurrences(of: ".pdf", with: ""))
                                Text((r as NSString).deletingLastPathComponent).foregroundStyle(.secondary)
                            }
                        }.buttonStyle(.link)
                    }
                }
                .frame(maxWidth: 520, alignment: .leading)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// Hands over the window the view is in.
struct WindowHook: NSViewRepresentable {
    let found: (NSWindow) -> Void
    final class V: NSView {
        var found: ((NSWindow) -> Void)?
        override func viewDidMoveToWindow() { if let w = window { found?(w) } }
    }
    func makeNSView(context: Context) -> V { let v = V(); v.found = found; return v }
    func updateNSView(_ v: V, context: Context) {}
}

/// A tab's tablet icon: lit when its notes are on the tablet; click it to open them there.
struct TabletIcon: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var link: TabletLink
    let tab: BookTab

    var body: some View {
        if tab.relPath == nil {
            Image(systemName: "book.closed").font(.caption).foregroundStyle(.secondary).help("Not in the vault, so it has no notes on the tablet")
        } else {
            let linked = tab.relPath == link.linkedPath, chosen = model.isTabletTab(tab)
            Button { model.linkNotes(tab) } label: {
                Image(systemName: linked ? "ipad.and.iphone" : chosen ? "ipad" : "ipad.and.arrow.forward")
                    .font(.caption)
                    .foregroundStyle(linked ? Color.accentColor : chosen ? Color.orange : Color.secondary)
            }
            .buttonStyle(.borderless)
            .help(linked ? "These notes are open on the tablet" : chosen ? "Waiting for the tablet: click to reconnect" : "Open this book's notes on the tablet (⇧⌘O)")
        }
    }
}

/// The open books, one tab each, under the toolbar.
struct TabStrip: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var link: TabletLink

    var body: some View {
        HStack(spacing: 1) {
            ForEach(model.tabs) { t in
                let on = t.id == model.activeID
                HStack(spacing: 6) {
                    TabletIcon(tab: t)
                    Text(t.title).lineLimit(1).truncationMode(.middle).font(.callout)
                    Button { model.closeTab(t) } label: { Image(systemName: "xmark").font(.caption2.bold()) }
                        .buttonStyle(.borderless).help("Close tab (⇧⌘W)")
                }
                .padding(.horizontal, 10).frame(maxWidth: 240, minHeight: 28)
                .background(on ? Color(nsColor: .controlBackgroundColor) : Color.clear)
                .overlay(alignment: .bottom) { if on { Rectangle().fill(Color.accentColor).frame(height: 2) } }
                .contentShape(Rectangle())
                .onTapGesture { model.select(t) }
                .help(t.relPath ?? t.url.path)
            }
            Button { model.choose() } label: { Image(systemName: "plus") }
                .buttonStyle(.borderless).padding(.horizontal, 10).help("Open another book in a new tab (⌘T)")
            Spacer(minLength: 0)
        }
        .frame(height: 30)
        .background(.bar)
        .overlay(alignment: .bottom) { Divider() }
    }
}

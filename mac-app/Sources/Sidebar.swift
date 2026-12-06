import SwiftUI
import PDFKit

/// Page thumbnails, linked to the PDF view.
struct ThumbnailsView: NSViewRepresentable {
    @ObservedObject var controller: ReaderController

    func makeNSView(context: Context) -> PDFThumbnailView {
        let t = PDFThumbnailView()
        t.thumbnailSize = CGSize(width: 120, height: 160)
        t.backgroundColor = NSColor(white: 0.16, alpha: 1)
        t.pdfView = controller.view
        return t
    }

    func updateNSView(_ t: PDFThumbnailView, context: Context) {
        _ = controller.attached
        if t.pdfView !== controller.view { t.pdfView = controller.view }
    }
}

/// One place the search found.
struct Match: Identifiable {
    let id: Int
    let page: Int
    let snippet: String
    let selection: PDFSelection
}

/// Search in the book's text, page by page in the background, results as they come.
final class SearchModel: NSObject, ObservableObject, PDFDocumentDelegate {
    @Published var query = ""
    @Published private(set) var results: [Match] = []
    @Published private(set) var searching = false
    @Published var current = -1
    weak var document: PDFDocument?
    weak var reader: ReaderController?
    private var pending: DispatchWorkItem?

    /// Starts a search a moment after typing stops.
    func queryChanged() {
        pending?.cancel()
        let w = DispatchWorkItem { [weak self] in self?.run() }
        pending = w
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3, execute: w)
    }

    func run() {
        guard let doc = document else { return }
        if doc.isFinding { doc.cancelFindString() }
        results = []; current = -1
        reader?.view?.highlightedSelections = nil
        let q = query.trimmingCharacters(in: .whitespaces)
        guard q.count >= 2 else { searching = false; return }
        doc.delegate = self
        searching = true
        doc.beginFindString(q, withOptions: [.caseInsensitive, .diacriticInsensitive])
    }

    func reset(_ doc: PDFDocument?) {
        if let d = document, d.isFinding { d.cancelFindString() }
        document = doc; query = ""; results = []; current = -1; searching = false
    }

    func didMatchString(_ instance: PDFSelection) {
        guard let doc = document, let page = instance.pages.first, results.count < 2000 else { return }
        let ctx = instance.copy() as! PDFSelection
        ctx.extend(atStart: 40); ctx.extend(atEnd: 60)
        let text = (ctx.string ?? instance.string ?? "").replacingOccurrences(of: "\n", with: " ")
        let m = Match(id: results.count, page: doc.index(for: page), snippet: text, selection: instance)
        DispatchQueue.main.async { self.results.append(m); self.showHighlights() }
    }

    func documentDidEndDocumentFind(_ notification: Notification) {
        DispatchQueue.main.async { self.searching = false; self.showHighlights() }
    }

    private func showHighlights() {
        reader?.view?.highlightedSelections = results.prefix(500).map { s in
            let c = s.selection.copy() as! PDFSelection; c.color = NSColor.systemYellow.withAlphaComponent(0.5); return c
        }
    }

    func select(_ i: Int) {
        guard results.indices.contains(i), let v = reader?.view else { return }
        current = i
        let s = results[i].selection
        v.setCurrentSelection(s, animate: true)
        v.go(to: s)
    }

    func next() { if !results.isEmpty { select((current + 1) % results.count) } }
    func prev() { if !results.isEmpty { select((current - 1 + results.count) % results.count) } }
}

/// The left column: search results while searching, page thumbnails otherwise.
struct SidebarView: View {
    @ObservedObject var search: SearchModel
    @ObservedObject var reader: ReaderController
    let document: PDFDocument
    @AppStorage("sidebarTab") private var tab = 0

    var body: some View {
        if search.query.trimmingCharacters(in: .whitespaces).count >= 2 {
            VStack(alignment: .leading, spacing: 0) {
                HStack {
                    Text(search.searching ? "Searching… \(search.results.count)" : "\(search.results.count) found")
                        .font(.caption).foregroundStyle(.secondary)
                    Spacer()
                    if search.searching { ProgressView().controlSize(.small) }
                }
                .padding(8)
                Divider()
                ScrollViewReader { proxy in
                    List(search.results) { m in
                        VStack(alignment: .leading, spacing: 2) {
                            Text("p. \(m.page + 1)").font(.caption.bold()).foregroundStyle(.secondary)
                            Text(m.snippet).font(.callout).lineLimit(3)
                        }
                        .padding(.vertical, 2)
                        .contentShape(Rectangle())
                        .listRowBackground(m.id == search.current ? Color.accentColor.opacity(0.25) : Color.clear)
                        .onTapGesture { search.select(m.id) }
                        .id(m.id)
                    }
                    .onChange(of: search.current) { _, c in if c >= 0 { proxy.scrollTo(c) } }
                }
            }
        } else {
            VStack(spacing: 0) {
                Picker("", selection: $tab) { Text("Pages").tag(0); Text("Contents").tag(1) }
                    .pickerStyle(.segmented).labelsHidden().padding(6)
                Divider()
                if tab == 1 { ContentsView(document: document, reader: reader) } else { ThumbnailsView(controller: reader) }
            }
        }
    }
}

/// The book's table of contents (its PDF outline).
struct ContentsView: View {
    let document: PDFDocument
    let reader: ReaderController

    struct Item: Identifiable {
        let id = UUID()
        let title: String
        let page: Int?
        let children: [Item]?
    }

    private func items(_ o: PDFOutline) -> [Item] {
        (0..<o.numberOfChildren).compactMap { o.child(at: $0) }.map { c in
            let kids = items(c)
            let page = c.destination?.page.map { document.index(for: $0) }
            return Item(title: c.label ?? "", page: page, children: kids.isEmpty ? nil : kids)
        }
    }

    /// Read once per book (the outline doesn't change).
    private static var cache: [ObjectIdentifier: [Item]] = [:]
    private var list: [Item] {
        let k = ObjectIdentifier(document)
        if let l = Self.cache[k] { return l }
        let l = document.outlineRoot.map(items) ?? []
        Self.cache[k] = l
        return l
    }

    var body: some View {
        let list = self.list
        if list.isEmpty {
            Text("This book has no contents list.").font(.callout).foregroundStyle(.secondary).padding().frame(maxHeight: .infinity)
        } else {
            List(list, children: \.children) { it in
                HStack {
                    Text(it.title).lineLimit(2)
                    Spacer()
                    if let p = it.page { Text("\(p + 1)").font(.caption).foregroundStyle(.secondary).monospacedDigit() }
                }
                .contentShape(Rectangle())
                .onTapGesture { if let p = it.page { reader.go(p) } }
            }
        }
    }
}

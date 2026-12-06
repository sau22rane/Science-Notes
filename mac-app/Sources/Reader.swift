import SwiftUI
import PDFKit
import CoreImage

/// The PDF view, with clicks on the notes badges sent to the tablet.
final class BookPDFView: PDFView {
    var onBadge: ((Int) -> Void)?
    var badgeRects: [Int: CGRect] = [:]

    override func mouseDown(with e: NSEvent) {
        let p = convert(e.locationInWindow, from: nil)
        if let doc = document, let page = page(for: p, nearest: false) {
            let i = doc.index(for: page)
            if let r = badgeRects[i], r.insetBy(dx: -4, dy: -4).contains(convert(p, to: page)) { onBadge?(i); return }
        }
        super.mouseDown(with: e)
    }

    var onNoteThis: (() -> Void)?
    var canNoteThis: () -> Bool = { false }
    var onHighlight: ((Int) -> Void)?
    /// What removes the highlight under a point (page, book units), if there is one.
    var highlightAt: ((Int, CGPoint) -> (() -> Void)?)?
    private var removeAction: (() -> Void)?

    override func menu(for event: NSEvent) -> NSMenu? {
        let m = super.menu(for: event) ?? NSMenu()
        var top: [NSMenuItem] = []
        if currentSelection?.string?.isEmpty == false {
            let hl = NSMenuItem(title: "Highlight", action: nil, keyEquivalent: "")
            let sub = NSMenu()
            for (i, c) in HL.colors.enumerated() {
                let it = NSMenuItem(title: c.0, action: #selector(highlightAction(_:)), keyEquivalent: "")
                it.tag = i; it.target = self
                let sw = NSImage(size: NSSize(width: 12, height: 12), flipped: false) { r in HL.nsColor(c.1).setFill(); NSBezierPath(ovalIn: r).fill(); return true }
                it.image = sw
                sub.addItem(it)
            }
            hl.submenu = sub
            top.append(hl)
            if canNoteThis() {
                let item = NSMenuItem(title: "Note This on Tablet", action: #selector(noteThisAction), keyEquivalent: "")
                item.target = self; top.append(item)
            }
        }
        let p = convert(event.locationInWindow, from: nil)
        if let doc = document, let page = page(for: p, nearest: false) {
            let b = page.bounds(for: .cropBox), q = convert(p, to: page), s = 1000 / b.width
            if let remove = highlightAt?(doc.index(for: page), CGPoint(x: (q.x - b.minX) * s, y: (b.maxY - q.y) * s)) {
                removeAction = remove
                let item = NSMenuItem(title: "Remove Highlight", action: #selector(removeHighlightAction), keyEquivalent: "")
                item.target = self; top.append(item)
            }
        }
        for (i, it) in top.enumerated() { m.insertItem(it, at: i) }
        if !top.isEmpty { m.insertItem(.separator(), at: top.count) }
        return m
    }
    @objc private func noteThisAction() { onNoteThis?() }
    @objc private func highlightAction(_ s: NSMenuItem) { onHighlight?(s.tag) }
    @objc private func removeHighlightAction() { removeAction?(); removeAction = nil }
}

/// Drives the PDF view: pages, layout, and what the tablet wrote (drawn as annotations that are
/// never saved, so the PDF file stays as it is).
final class ReaderController: ObservableObject {
    let overlays = HighlightOverlays()
    @Published private(set) var page = 0
    /// Text is selected (for "Note this").
    @Published private(set) var hasSelection = false
    /// Bumped when a new PDF view is attached (the thumbnails follow it).
    @Published private(set) var attached = 0
    weak var view: BookPDFView?
    var onPage: ((Int) -> Void)?
    /// The annotations we drew, per document and page (each tab keeps its document).
    private var ours: [ObjectIdentifier: [Int: [PDFAnnotation]]] = [:]
    /// What each page's marks were drawn from, and where its badge is.
    private var sigs: [ObjectIdentifier: [Int: Int]] = [:]
    private var badgeAt: [ObjectIdentifier: [Int: CGRect]] = [:]
    private var applied = ""

    func attach(_ v: BookPDFView) {
        view = v
        applied = ""
        attached += 1
        NotificationCenter.default.addObserver(forName: .PDFViewSelectionChanged, object: v, queue: .main) { [weak self, weak v] _ in
            self?.hasSelection = v?.currentSelection?.string?.isEmpty == false
        }
        NotificationCenter.default.addObserver(forName: .PDFViewPageChanged, object: v, queue: .main) { [weak self] _ in
            guard let self, let v = self.view, let doc = v.document, let cur = v.currentPage else { return }
            let i = doc.index(for: cur)
            if i != self.page { self.page = i; self.onPage?(i) }
        }
    }

    func go(_ i: Int) {
        guard let v = view, let doc = v.document, let p = doc.page(at: max(0, min(doc.pageCount - 1, i))) else { return }
        v.go(to: p)
    }
    func next() { view?.goToNextPage(nil) }
    func zoomIn() { view?.zoomIn(nil) }
    func zoomOut() { view?.zoomOut(nil) }
    func fit() { view?.autoScales = true }

    /// The selected text as highlighter bars, one per line, by page (book units).
    func selectionAsHighlights(color: UInt32) -> [Int: [LocalStroke]] {
        guard let v = view, let doc = v.document, let sel = v.currentSelection else { return [:] }
        var out: [Int: [LocalStroke]] = [:]
        for line in sel.selectionsByLine() {
            for page in line.pages {
                let r = line.bounds(for: page)
                guard r.width > 0.5, r.height > 0.5 else { continue }
                let b = page.bounds(for: .cropBox), s = 1000 / b.width
                let y = (b.maxY - r.midY) * s
                // A point every few units along the bar, so an eraser that only looks at points still catches it anywhere.
                let x0 = (r.minX - b.minX) * s, x1 = (r.maxX - b.minX) * s
                let n = max(1, Int(((x1 - x0) / 8).rounded(.up)))
                let pts: [Double] = (0...n).flatMap { k -> [Double] in [Double(x0 + (x1 - x0) * CGFloat(k) / CGFloat(n)), Double(y)] }
                let st = LocalStroke(c: Int64(Int32(bitPattern: color)), w: max(4, r.height * s), p: pts)
                out[doc.index(for: page), default: []].append(st)
            }
        }
        return out
    }

    /// The selected passage: its page and its box (left, top, right, bottom as page fractions, top down).
    func selectedPassage() -> (Int, [Double])? {
        guard let v = view, let doc = v.document, let sel = v.currentSelection, let page = sel.pages.first else { return nil }
        let r = sel.bounds(for: page)
        guard r.width > 1, r.height > 1 else { return nil }
        let b = page.bounds(for: .cropBox)
        func cl(_ x: Double) -> Double { min(1, max(0, x)) }
        let pad = 2.0
        let rect = [cl((r.minX - pad - b.minX) / b.width), cl((b.maxY - r.maxY - pad) / b.height),
                    cl((r.maxX + pad - b.minX) / b.width), cl((b.maxY - r.minY + pad) / b.height)]
        return (doc.index(for: page), rect)
    }

    /// The ink on screen (for finding the highlight under a click).
    private(set) var shownInk: [Int: [InkStroke]] = [:]

    /// The highlight under a point (book units) on a page.
    func highlight(at page: Int, _ q: CGPoint) -> InkStroke? {
        (shownInk[page] ?? []).last { st in
            guard st.highlighter, st.id != nil, !st.points.isEmpty else { return false }
            let xs = st.points.map(\.x), ys = st.points.map(\.y), h = st.width / 2
            return q.x >= xs.min()! - 4 && q.x <= xs.max()! + 4 && q.y >= ys.min()! - h && q.y <= ys.max()! + h
        }
    }

    func clearSelection() { view?.clearSelection(); hasSelection = false }
    func prev() { view?.goToPreviousPage(nil) }

    func layout(twoUp: Bool) {
        guard let v = view else { return }
        let mode: PDFDisplayMode = twoUp ? .twoUp : .singlePage
        if v.displayMode != mode { v.displayMode = mode; v.displaysAsBook = true; v.autoScales = true }
    }

    /// Redraws the tablet's ink, noted passages and badges, and highlights kept on the Mac ([local]).
    /// [tablet]: whether this book's notes are the ones on the tablet (its ink and badges are drawn only then).
    func apply(_ link: TabletLink, tablet: Bool, local: [Int: [InkStroke]], localVersion: Int) {
        guard let v = view, let doc = v.document else { return }
        let key = "\(tablet)-\(link.version)-\(localVersion)-\(ObjectIdentifier(doc).hashValue)"
        guard key != applied else { return }
        applied = key
        let did = ObjectIdentifier(doc)
        var ink = tablet ? link.ink : [:]
        let rects = tablet ? link.rects : [:], badges = tablet ? link.badges : [:]
        for (i, l) in local { ink[i, default: []] += l }
        shownInk = ink
        let pages = Set(ink.keys).union(rects.keys).union(badges.keys)
        // Only pages whose marks changed are redrawn (a stroke on the tablet changes one page).
        var sig: [Int: Int] = [:]
        for i in pages {
            var h = Hasher()
            for st in ink[i] ?? [] {
                h.combine(st.id); h.combine(st.highlighter); h.combine(st.width); h.combine(st.points.count)
                h.combine(st.color.hashValue)
                if let f = st.points.first, let l = st.points.last { h.combine(f.x); h.combine(f.y); h.combine(l.x); h.combine(l.y) }
            }
            h.combine(rects[i] ?? []); h.combine(badges[i] ?? 0)
            sig[i] = h.finalize()
        }
        let old = sigs[did] ?? [:]
        for (i, list) in ours[did] ?? [:] where sig[i] != old[i] {
            if let p = doc.page(at: i) {
                list.forEach { p.removeAnnotation($0) }
                overlays.set(p, [])
            }
            ours[did]?[i] = nil; badgeAt[did]?[i] = nil
        }
        sigs[did] = sig
        if ours[did] == nil { ours[did] = [:] }
        if badgeAt[did] == nil { badgeAt[did] = [:] }
        for i in pages where sig[i] != old[i] {
            guard i >= 0, i < doc.pageCount, let page = doc.page(at: i) else { continue }
            let b = page.bounds(for: .cropBox)
            let s = b.width / 1000
            var added: [PDFAnnotation] = []
            func pt(_ q: CGPoint) -> CGPoint { CGPoint(x: q.x * s, y: b.height - q.y * s) } // relative to the annotation (= page box)
            for q in rects[i] ?? [] where q.count == 4 {
                let r = CGRect(x: b.minX + q[0] * b.width, y: b.maxY - q[3] * b.height, width: (q[2] - q[0]) * b.width, height: (q[3] - q[1]) * b.height)
                let a = PDFAnnotation(bounds: r, forType: .square, withProperties: nil)
                let yellow = NSColor(srgbRed: 1, green: 0.84, blue: 0.31, alpha: 0.33)
                a.color = yellow // the outline too, so no dark frame shows
                a.interiorColor = yellow
                let border = PDFBorder(); border.lineWidth = 0; a.border = border
                added.append(a)
            }
            // Highlights under, writing over (as on the tablet).
            // Highlights go on the page's overlay, blended under the print (see HighlightOverlays).
            overlays.set(page, (ink[i] ?? []).filter(\.highlighter))
            for st in ink[i] ?? [] where !st.highlighter {
                let a = PDFAnnotation(bounds: b, forType: .ink, withProperties: nil)
                let path = NSBezierPath()
                path.lineCapStyle = st.highlighter ? .butt : .round
                path.lineJoinStyle = .round
                path.move(to: pt(st.points[0]))
                if st.points.count == 1 { path.line(to: pt(CGPoint(x: st.points[0].x + 0.1, y: st.points[0].y))) }
                st.points.dropFirst().forEach { path.line(to: pt($0)) }
                a.add(path)
                a.color = st.highlighter ? st.color.withAlphaComponent(0.75) : st.color
                let border = PDFBorder(); border.lineWidth = max(0.4, st.width * s * (st.highlighter ? 1 : 0.9)); a.border = border
                added.append(a)
            }
            if let n = badges[i], n > 0 {
                let r = CGRect(x: b.maxX - 54, y: b.maxY - 26, width: 46, height: 18)
                let a = BadgeAnnotation(bounds: r, count: n)
                added.append(a)
                badgeAt[did]?[i] = r
            }
            added.forEach { page.addAnnotation($0) }
            ours[did]?[i] = added
        }
        v.badgeRects = badgeAt[did] ?? [:]
    }
}

struct ReaderView: NSViewRepresentable {
    let document: PDFDocument
    let controller: ReaderController
    let twoUp: Bool
    let startPage: Int
    var onBadge: (Int) -> Void
    var onNoteThis: () -> Void = {}
    var canNoteThis: () -> Bool = { false }
    var onHighlight: (Int) -> Void = { _ in }
    var highlightAt: (Int, CGPoint) -> (() -> Void)? = { _, _ in nil }

    func makeNSView(context: Context) -> BookPDFView {
        let v = BookPDFView()
        v.pageOverlayViewProvider = controller.overlays // (before the document, as PDFKit asks)
        v.document = document
        v.displayMode = twoUp ? .twoUp : .singlePage
        v.displaysAsBook = true
        v.displaysPageBreaks = true
        v.autoScales = true
        v.backgroundColor = NSColor(white: 0.13, alpha: 1)
        v.onBadge = onBadge
        v.onNoteThis = onNoteThis; v.canNoteThis = canNoteThis
        v.onHighlight = onHighlight; v.highlightAt = highlightAt
        controller.attach(v)
        if startPage > 0, let p = document.page(at: min(startPage, document.pageCount - 1)) {
            DispatchQueue.main.async { v.go(to: p) }
        }
        return v
    }

    func updateNSView(_ v: BookPDFView, context: Context) {
        v.onBadge = onBadge
        v.onNoteThis = onNoteThis; v.canNoteThis = canNoteThis
        v.onHighlight = onHighlight; v.highlightAt = highlightAt
        controller.layout(twoUp: twoUp)
    }
}

/// The notes badge, drawn as shapes and text (not a bitmap) so it stays sharp at any zoom.
final class BadgeAnnotation: PDFAnnotation {
    let count: Int
    init(bounds: CGRect, count: Int) {
        self.count = count
        super.init(bounds: bounds, forType: .stamp, withProperties: nil)
        isReadOnly = true
    }
    required init?(coder: NSCoder) { count = 0; super.init(coder: coder) }

    override func draw(with box: PDFDisplayBox, in ctx: CGContext) {
        let r = bounds
        ctx.saveGState()
        ctx.setShouldAntialias(true)
        ctx.addPath(CGPath(roundedRect: r, cornerWidth: r.height / 2, cornerHeight: r.height / 2, transform: nil))
        ctx.setFillColor(CGColor(srgbRed: 0.24, green: 0.44, blue: 0.88, alpha: 0.95))
        ctx.fillPath()

        // Pencil: a slanted body with a pointed tip, then the count.
        let text = NSAttributedString(string: "\(count)", attributes: [
            .font: NSFont.systemFont(ofSize: r.height * 0.62, weight: .bold),
            .foregroundColor: NSColor.white])
        let line = CTLineCreateWithAttributedString(text)
        let tw = CTLineGetTypographicBounds(line, nil, nil, nil)
        let icon = r.height * 0.62, gap = r.height * 0.22
        let x0 = r.midX - (icon + gap + tw) / 2, cy = r.midY
        ctx.saveGState()
        ctx.translateBy(x: x0 + icon / 2, y: cy)
        ctx.rotate(by: .pi / 4)
        let L = icon * 1.25, W = icon * 0.3
        let body = CGMutablePath()
        body.move(to: CGPoint(x: -L / 2 + W * 0.9, y: -W / 2))
        body.addLine(to: CGPoint(x: L / 2, y: -W / 2))
        body.addLine(to: CGPoint(x: L / 2, y: W / 2))
        body.addLine(to: CGPoint(x: -L / 2 + W * 0.9, y: W / 2))
        body.addLine(to: CGPoint(x: -L / 2, y: 0))
        body.closeSubpath()
        ctx.addPath(body)
        ctx.setFillColor(.white)
        ctx.fillPath()
        ctx.restoreGState()

        ctx.textMatrix = .identity
        let fh = r.height * 0.62
        ctx.textPosition = CGPoint(x: x0 + icon + gap, y: cy - fh * 0.36)
        CTLineDraw(line, ctx)
        ctx.restoreGState()
    }
}

/// Highlights, drawn on a see-through view PDFKit lays over each page and blended onto the page
/// like a marker (multiply): the colour shows on the paper and black print stays black.
/// (A PDF annotation would be drawn on its own layer above the text and wash it out.)
final class HighlightOverlays: NSObject, PDFPageOverlayViewProvider {
    private var marks: [ObjectIdentifier: [InkStroke]] = [:]
    private var shown: [ObjectIdentifier: HighlightView] = [:]

    func set(_ page: PDFPage, _ list: [InkStroke]) {
        let k = ObjectIdentifier(page)
        marks[k] = list.isEmpty ? nil : list
        if let v = shown[k] { v.marks = list; v.needsDisplay = true }
    }

    func pdfView(_ view: PDFView, overlayViewFor page: PDFPage) -> NSView? {
        let v = HighlightView()
        v.marks = marks[ObjectIdentifier(page)] ?? []
        shown[ObjectIdentifier(page)] = v
        return v
    }

    func pdfView(_ pdfView: PDFView, willEndDisplayingOverlayView overlayView: NSView, for page: PDFPage) {
        if shown[ObjectIdentifier(page)] === overlayView { shown[ObjectIdentifier(page)] = nil }
    }
}

final class HighlightView: NSView {
    var marks: [InkStroke] = []

    override init(frame: NSRect) {
        super.init(frame: frame)
        wantsLayer = true
        layer?.compositingFilter = CIFilter(name: "CIMultiplyBlendMode")
    }
    required init?(coder: NSCoder) { fatalError() }

    override func hitTest(_ point: NSPoint) -> NSView? { nil } // clicks and selection go to the page
    override var isOpaque: Bool { false }

    override func draw(_ dirty: NSRect) {
        guard !marks.isEmpty, let ctx = NSGraphicsContext.current?.cgContext else { return }
        let s = bounds.width / 1000 // book units are 1000 across the page
        ctx.setLineCap(.butt); ctx.setLineJoin(.round)
        for st in marks where !st.points.isEmpty {
            let pts = st.points.map { CGPoint(x: $0.x * s, y: bounds.height - $0.y * s) }
            ctx.beginPath()
            ctx.move(to: pts[0])
            if pts.count == 1 { ctx.addLine(to: CGPoint(x: pts[0].x + 0.1, y: pts[0].y)) }
            pts.dropFirst().forEach { ctx.addLine(to: $0) }
            ctx.setStrokeColor(st.color.withAlphaComponent(0.85).cgColor)
            ctx.setLineWidth(max(0.4, st.width * s))
            ctx.strokePath()
        }
    }
}

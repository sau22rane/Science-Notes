import Foundation
import Network
import CryptoKit
import AppKit

/// A stroke written on the tablet, in book units (1000 across the page, y down).
struct InkStroke {
    /// The tablet's id for the stroke ("local:n" for highlights kept on the Mac).
    var id: String? = nil
    let highlighter: Bool
    let color: NSColor
    let width: Double
    let points: [CGPoint]
}

/// The link to Science Notes on the tablet: found on the Wi‑Fi by Bonjour, proven with the vault's key,
/// then one line of JSON per message each way.
final class TabletLink: ObservableObject {
    enum Status: Equatable {
        case searching, noKey, connecting, connected(String)
    }
    @Published private(set) var status: Status = .searching
    /// The vault path whose notes are open on the tablet now.
    @Published private(set) var linkedPath: String?
    @Published var message: String?
    @Published private(set) var badges: [Int: Int] = [:]
    @Published private(set) var rects: [Int: [[Double]]] = [:]
    @Published private(set) var ink: [Int: [InkStroke]] = [:]
    /// Bumped whenever ink, highlights or badges change.
    @Published private(set) var version = 0
    /// The tablet asked to show a page.
    var onGoto: ((Int) -> Void)?
    /// A book's notes opened on the tablet (its vault path).
    var onLinked: ((String) -> Void)?

    private var browser: NWBrowser?
    private var conn: NWConnection?
    private var buffer = Data()
    private var ready = false
    /// The book whose notes you chose for the tablet (linked, or waiting for the tablet).
    @Published private(set) var wantPath: String?
    private var wantPage = 0
    /// You opened a book and it isn't linked yet: open its notes as soon as the tablet is there.
    private var userAsked = false
    /// When a linked book lost the tablet (a short gap relinks by itself; a long one waits for you).
    private var lostAt: Date?
    private var ping: Timer?
    private var retry: Timer?

    var deviceName: String? { if case .connected(let d) = status { return d } else { return nil } }

    func start() {
        // For testing: SCINOTES_HOST=127.0.0.1:8766 connects straight there instead of searching.
        if let h = ProcessInfo.processInfo.environment["SCINOTES_HOST"], let i = h.lastIndex(of: ":"),
           let port = NWEndpoint.Port(String(h[h.index(after: i)...])) {
            let ep = NWEndpoint.hostPort(host: NWEndpoint.Host(String(h[..<i])), port: port)
            direct = ep; connect(ep); return
        }
        browse()
    }
    private var direct: NWEndpoint?

    private func browse() {
        browser?.cancel()
        let b = NWBrowser(for: .bonjour(type: "_scinotes._tcp", domain: nil), using: .tcp)
        b.browseResultsChangedHandler = { [weak self] results, _ in self?.found(results) }
        b.stateUpdateHandler = { [weak self] st in
            if case .failed = st { self?.later(5) { self?.browse() } }
        }
        b.start(queue: .main)
        browser = b
    }

    private func found(_ results: Set<NWBrowser.Result>) {
        guard conn == nil, let r = results.first else { return }
        connect(r.endpoint)
    }

    /// Failed tries in a row: the wait before the next one grows (3 s up to a minute) while the tablet is away.
    private var failures = 0
    private var backoff: TimeInterval { min(60, 3 * pow(2, Double(min(failures, 5)))) }

    private func later(_ s: TimeInterval, _ f: @escaping () -> Void) {
        retry?.invalidate()
        retry = Timer.scheduledTimer(withTimeInterval: s, repeats: false) { _ in f() }
    }

    private func connect(_ ep: NWEndpoint) {
        status = .connecting
        let c = NWConnection(to: ep, using: .tcp)
        c.stateUpdateHandler = { [weak self, weak c] st in
            guard let self, let c, c === self.conn else { return }
            switch st {
            case .ready: self.receive(c)
            case .failed, .cancelled: self.drop()
            default: break
            }
        }
        conn = c
        buffer = Data()
        c.start(queue: .main)
    }

    private func drop() {
        conn?.cancel(); conn = nil
        ready = false; ping?.invalidate()
        if status != .noKey { status = .searching }
        if linkedPath != nil { lostAt = Date() }
        linkedPath = nil
        // Try the tablet again (it may come back when Science Notes is opened there), less often the longer it's away.
        let wait = backoff
        failures += 1
        later(wait) { [weak self] in
            guard let self, self.conn == nil else { return }
            if let d = self.direct { self.connect(d); return }
            // A fresh search: the last one's results may be stale.
            self.browse()
        }
    }

    private func receive(_ c: NWConnection) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 1 << 16) { [weak self, weak c] data, _, done, err in
            guard let self, let c, c === self.conn else { return }
            if let data { self.buffer.append(data); self.lines() }
            if done || err != nil { self.drop() } else { self.receive(c) }
        }
    }

    private func lines() {
        while let nl = buffer.firstIndex(of: 0x0A) {
            let line = buffer[buffer.startIndex..<nl]
            buffer = Data(buffer[buffer.index(after: nl)...])
            if let o = try? JSONSerialization.jsonObject(with: line) as? [String: Any] { handle(o) }
        }
    }

    private func send(_ o: [String: Any]) {
        guard let c = conn, var d = try? JSONSerialization.data(withJSONObject: o) else { return }
        d.append(0x0A)
        c.send(content: d, completion: .contentProcessed { _ in })
    }

    private func handle(_ m: [String: Any]) {
        switch m["t"] as? String {
        case "hello":
            guard let nonce = m["nonce"] as? String else { return }
            guard let key = Vault.key() else {
                status = .noKey
                message = "Waiting for the link key: open Science Notes on the tablet (with the vault chosen in its settings) and let Syncthing sync."
                conn?.cancel(); conn = nil
                later(10) { [weak self] in self?.status = .searching; self?.drop() }
                return
            }
            let mac = HMAC<SHA256>.authenticationCode(for: Data(nonce.utf8), using: SymmetricKey(data: key))
            send(["t": "auth", "proof": Data(mac).hex, "name": Host.current().localizedName ?? "the Mac"])
        case "ready":
            ready = true
            failures = 0
            // Found: stop searching the network until the link drops.
            browser?.cancel(); browser = nil
            status = .connected(m["device"] as? String ?? "tablet")
            if message?.hasPrefix("Waiting for the link key") == true { message = nil }
            ping?.invalidate()
            ping = Timer.scheduledTimer(withTimeInterval: 20, repeats: true) { [weak self] _ in self?.send(["t": "ping"]) }
            // Relink by itself only if you just asked, or the link dropped a moment ago: the tablet
            // shouldn't jump to these notes later while you work on something else there.
            if let p = wantPath, userAsked || (lostAt.map { Date().timeIntervalSince($0) < 120 } ?? false) {
                send(["t": "open", "path": p, "page": wantPage])
            }
            lostAt = nil
        case "error":
            message = m["msg"] as? String
            userAsked = false
        case "opened":
            linkedPath = m["path"] as? String
            userAsked = false
            if let p = linkedPath { onLinked?(p) }
            message = nil
        case "closed":
            linkedPath = nil
            message = "The tablet stopped showing these notes. Click Reconnect to link them again."
        case "shot-done":
            if let id = m["id"] as? String, let done = shotWaiting.removeValue(forKey: id) {
                done(m["ok"] as? Bool ?? false, m["msg"] as? String ?? "")
            }
        case "goto":
            if let p = m["p"] as? Int { onGoto?(p) }
        case "ink":
            if let pages = m["pages"] as? [String: Any] {
                for (k, v) in pages {
                    guard let i = Int(k), let list = v as? [[String: Any]] else { continue }
                    ink[i] = list.compactMap(Self.stroke)
                }
                version += 1
            }
        case "pins":
            badges = [:]; rects = [:]
            (m["badges"] as? [String: Any])?.forEach { k, v in if let i = Int(k), let n = v as? Int { badges[i] = n } }
            (m["rects"] as? [String: Any])?.forEach { k, v in
                if let i = Int(k), let l = v as? [[Double]] { rects[i] = l }
            }
            version += 1
        default: break
        }
    }

    private static func stroke(_ o: [String: Any]) -> InkStroke? {
        guard let p = o["p"] as? [Double], p.count >= 2 else { return nil }
        let n = (o["c"] as? NSNumber)?.int64Value ?? 0
        let argb = UInt32(truncatingIfNeeded: n)
        let c = NSColor(srgbRed: CGFloat((argb >> 16) & 0xFF) / 255, green: CGFloat((argb >> 8) & 0xFF) / 255,
                        blue: CGFloat(argb & 0xFF) / 255, alpha: 1)
        let pts = stride(from: 0, to: p.count - 1, by: 2).map { CGPoint(x: p[$0], y: p[$0 + 1]) }
        return InkStroke(id: o["id"] as? String, highlighter: o["h"] as? Bool ?? false, color: c, width: o["w"] as? Double ?? 2.5, points: pts)
    }

    // MARK: what the reader does

    /// A book was opened (its path in the vault, or nil if it's outside the vault).
    func open(path: String?, page: Int) {
        // Switching to another book just opens it (the tablet swaps the notes); only a book
        // outside the vault closes the notes there.
        if path == nil, linkedPath != nil, ready { send(["t": "close"]) }
        wantPath = path; wantPage = page; userAsked = path != nil
        linkedPath = nil; ink = [:]; badges = [:]; rects = [:]; version += 1
        message = nil
        if let path, ready { send(["t": "open", "path": path, "page": page]) }
    }

    /// Links this book's notes on the tablet again: reopens them if the tablet is there, or looks
    /// for the tablet right away and opens them as soon as it answers.
    func relink() {
        guard let p = wantPath else { return }
        userAsked = true; message = nil
        if ready { send(["t": "open", "path": p, "page": wantPage]); return }
        retry?.invalidate()
        conn?.cancel(); conn = nil; ready = false
        failures = 0
        if let d = direct { connect(d); return }
        if let r = browser?.browseResults.first { connect(r.endpoint) } else { browse() }
    }

    /// A vault book is open here but its notes aren't linked on the tablet.
    var canRelink: Bool { wantPath != nil && linkedPath == nil && !(userAsked && conn != nil) }

    func page(_ p: Int) {
        wantPage = p
        if ready, linkedPath != nil { send(["t": "page", "p": p]) }
    }

    /// "Note this": the passage is highlighted and a note on it starts on the tablet.
    func passage(_ p: Int, _ rect: [Double]) {
        if ready, linkedPath != nil { send(["t": "passage", "p": p, "rect": rect]) }
    }

    var isLinked: Bool { ready && linkedPath != nil }

    /// Highlights made here, kept by the tablet with the book's ink (they come back in "ink").
    func addInk(_ p: Int, _ strokes: [[String: Any]]) {
        if isLinked { send(["t": "ink+", "p": p, "strokes": strokes]) }
    }

    func removeInk(_ p: Int, id: String) {
        if isLinked { send(["t": "unink", "p": p, "id": id]) }
    }

    /// Screen grabs sent to the tablet, waiting for its answer.
    private var shotWaiting: [String: (Bool, String) -> Void] = [:]

    /// A picture boxed on the screen goes onto the page open on the tablet (any note, linked to a book or not).
    func sendShot(_ png: Data, done: @escaping (Bool, String) -> Void) {
        guard ready else {
            done(false, "The tablet isn't connected. Open Science Notes on the tablet (same Wi‑Fi), then send it again.")
            return
        }
        let id = UUID().uuidString
        shotWaiting[id] = done
        send(["t": "shot", "id": id, "png": png.base64EncodedString()])
        DispatchQueue.main.asyncAfter(deadline: .now() + 20) { [weak self] in
            self?.shotWaiting.removeValue(forKey: id)?(false, "The tablet didn't answer. Is Science Notes open there?")
        }
    }

    func notes(_ p: Int) { if ready, linkedPath != nil { send(["t": "notes", "p": p]) } }

    func closeBook() {
        if ready, linkedPath != nil { send(["t": "close"]) }
        wantPath = nil; linkedPath = nil; userAsked = false
    }
}

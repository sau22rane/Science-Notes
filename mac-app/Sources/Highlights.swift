import Foundation
import AppKit

/// Highlight colours (the tablet's highlighter colours).
enum HL {
    static let colors: [(String, UInt32)] = [("Yellow", 0xFFFFD54F), ("Green", 0xFF81C784), ("Blue", 0xFF64B5F6), ("Pink", 0xFFF06292), ("Orange", 0xFFFFB74D)]
    static func nsColor(_ argb: UInt32) -> NSColor {
        NSColor(srgbRed: CGFloat((argb >> 16) & 0xFF) / 255, green: CGFloat((argb >> 8) & 0xFF) / 255, blue: CGFloat(argb & 0xFF) / 255, alpha: 1)
    }
}

/// A highlight made on the Mac, in book units (1000 across the page, y down), as the tablet keeps them.
struct LocalStroke: Codable {
    var c: Int64
    var w: Double
    var p: [Double]
    var json: [String: Any] { ["h": true, "c": c, "w": w, "p": p] }
}

/// Highlights made while the tablet isn't linked (or on PDFs outside the vault). They're sent to
/// the tablet, which keeps all of a book's ink, as soon as the book is linked.
final class LocalHighlights: ObservableObject {
    @Published private(set) var version = 0
    private var data: [String: [String: [LocalStroke]]] = [:] // book → page → strokes
    private let file: URL = {
        let d = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent(Bundle.main.bundleIdentifier ?? "Science Notes", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d.appendingPathComponent("highlights.json")
    }()

    init() {
        if let d = try? Data(contentsOf: file), let v = try? JSONDecoder().decode([String: [String: [LocalStroke]]].self, from: d) { data = v }
    }

    private func save() {
        version += 1
        if let d = try? JSONEncoder().encode(data) { try? d.write(to: file, options: .atomic) }
    }

    func strokes(_ key: String) -> [Int: [InkStroke]] {
        var out: [Int: [InkStroke]] = [:]
        for (k, list) in data[key] ?? [:] {
            guard let i = Int(k) else { continue }
            out[i] = list.enumerated().map { n, s in
                InkStroke(id: "local:\(n)", highlighter: true, color: HL.nsColor(UInt32(truncatingIfNeeded: s.c)), width: s.w,
                          points: stride(from: 0, to: s.p.count - 1, by: 2).map { CGPoint(x: s.p[$0], y: s.p[$0 + 1]) })
            }
        }
        return out
    }

    func add(_ key: String, _ page: Int, _ list: [LocalStroke]) {
        data[key, default: [:]][String(page), default: []] += list
        save()
    }

    func remove(_ key: String, _ page: Int, _ index: Int) {
        guard var l = data[key]?[String(page)], l.indices.contains(index) else { return }
        l.remove(at: index)
        data[key]?[String(page)] = l.isEmpty ? nil : l
        if data[key]?.isEmpty == true { data[key] = nil }
        save()
    }

    /// Hands over a book's highlights (to send to the tablet) and forgets them here.
    func take(_ key: String) -> [Int: [LocalStroke]] {
        guard let d = data.removeValue(forKey: key) else { return [:] }
        save()
        return Dictionary(uniqueKeysWithValues: d.compactMap { k, v in Int(k).map { ($0, v) } })
    }
}

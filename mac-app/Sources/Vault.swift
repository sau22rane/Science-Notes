import Foundation

/// The Obsidian vault (Vault by default), which Syncthing keeps in step with the tablet.
enum Vault {
    static let keyPath = ".scinotes/link.key"

    static var root: URL {
        get {
            if let p = UserDefaults.standard.string(forKey: "vault") { return URL(fileURLWithPath: p, isDirectory: true) }
            return FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Vault", isDirectory: true)
        }
        set { UserDefaults.standard.set(newValue.path, forKey: "vault") }
    }

    /// Where a file sits in the vault ("QM/Books/Foot.pdf"), or nil if it's outside it.
    static func relative(_ url: URL) -> String? {
        let base = root.standardizedFileURL.resolvingSymlinksInPath().path
        let path = url.standardizedFileURL.resolvingSymlinksInPath().path
        guard path.hasPrefix(base + "/") else { return nil }
        return String(path.dropFirst(base.count + 1))
    }

    static func url(_ rel: String) -> URL { root.appendingPathComponent(rel) }
    /// A book's title from its vault path.
    static func titleOf(_ rel: String) -> String { ((rel as NSString).lastPathComponent as NSString).deletingPathExtension }

    /// The key the tablet wrote into the vault; the Mac proves with it that it shares the vault.
    static func key() -> Data? {
        guard let s = try? String(contentsOf: url(keyPath), encoding: .utf8) else { return nil }
        return Data(hex: s.trimmingCharacters(in: .whitespacesAndNewlines))
    }
}

extension Data {
    init?(hex: String) {
        guard hex.count % 2 == 0, hex.count >= 32 else { return nil }
        var d = Data(capacity: hex.count / 2)
        var i = hex.startIndex
        while i < hex.endIndex {
            let j = hex.index(i, offsetBy: 2)
            guard let b = UInt8(hex[i..<j], radix: 16) else { return nil }
            d.append(b); i = j
        }
        self = d
    }
    var hex: String { map { String(format: "%02x", $0) }.joined() }
}

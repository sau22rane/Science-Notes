import AppKit
import Carbon.HIToolbox
import ScreenCaptureKit

/// Box part of the screen and send it to the page open on the tablet: ⌥⇧⌘4 anywhere (or the
/// toolbar's camera button) freezes the screen under the pointer; drag a box, then Send to Notes
/// (Return), Copy (⌘C) or Cancel (Esc). Drag again to redo the box.
@MainActor
final class ScreenGrab {
    static let shared = ScreenGrab()
    weak var link: TabletLink?
    private var panel: NSPanel?
    private var hud: NSPanel?

    // MARK: shortcut

    private var hotKey: EventHotKeyRef?

    /// ⌥⇧⌘4 starts a grab from any app (a Carbon hot key: needs no accessibility permission).
    func registerShortcut() {
        guard hotKey == nil else { return }
        var spec = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
        InstallEventHandler(GetApplicationEventTarget(), { _, _, _ in
            DispatchQueue.main.async { ScreenGrab.shared.start() }
            return noErr
        }, 1, &spec, nil, nil)
        let id = EventHotKeyID(signature: OSType(0x534E_4752), id: 1) // "SNGR"
        RegisterEventHotKey(UInt32(kVK_ANSI_4), UInt32(cmdKey | optionKey | shiftKey), id, GetApplicationEventTarget(), 0, &hotKey)
    }

    // MARK: grab

    func start() {
        guard panel == nil else { return }
        if !CGPreflightScreenCaptureAccess() {
            CGRequestScreenCaptureAccess()
            show("Allow Science Notes in System Settings → Privacy & Security → Screen & System Audio Recording, then try again.", ok: false, near: nil, for: 6)
            return
        }
        let mouse = NSEvent.mouseLocation
        guard let screen = NSScreen.screens.first(where: { NSMouseInRect(mouse, $0.frame, false) }) ?? NSScreen.main,
              let num = screen.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber else { return }
        let displayID = CGDirectDisplayID(num.uint32Value)
        Task { @MainActor in
            do {
                let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
                guard let d = content.displays.first(where: { $0.displayID == displayID }) else { return }
                let cfg = SCStreamConfiguration()
                cfg.width = Int(screen.frame.width * screen.backingScaleFactor)
                cfg.height = Int(screen.frame.height * screen.backingScaleFactor)
                cfg.showsCursor = false
                let img = try await SCScreenshotManager.captureImage(contentFilter: SCContentFilter(display: d, excludingWindows: []), configuration: cfg)
                self.present(img, on: screen)
            } catch {
                self.show("Couldn't capture the screen: \(error.localizedDescription)", ok: false, near: nil, for: 5)
            }
        }
    }

    private func present(_ img: CGImage, on screen: NSScreen) {
        let p = KeyPanel(contentRect: screen.frame, styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: false)
        p.level = .screenSaver
        p.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary]
        p.isOpaque = true; p.hasShadow = false
        p.setFrame(screen.frame, display: false)
        let v = BoxView(image: img, frame: NSRect(origin: .zero, size: screen.frame.size))
        v.onSend = { [weak self] png, r in self?.send(png, from: r) }
        v.onCopy = { [weak self] png, r in
            NSPasteboard.general.clearContents(); NSPasteboard.general.setData(png, forType: .png)
            self?.close(); self?.show("Copied", ok: true, near: r, for: 1.2)
        }
        v.onCancel = { [weak self] in self?.close() }
        p.contentView = v
        panel = p
        NSApp.activate(ignoringOtherApps: true)
        p.makeKeyAndOrderFront(nil)
        p.makeFirstResponder(v)
        NSCursor.crosshair.push()
    }

    private func close() {
        guard let p = panel else { return }
        NSCursor.pop()
        p.orderOut(nil); panel = nil
    }

    private func send(_ png: Data, from rect: NSRect) {
        close()
        guard let link else { return }
        show("Sending…", ok: true, near: rect, for: 15)
        link.sendShot(png) { [weak self] ok, msg in self?.show(msg, ok: ok, near: rect, for: ok ? 1.5 : 5) }
    }

    // MARK: result

    /// A small note on the screen (where the box was), gone after a moment.
    private func show(_ text: String, ok: Bool, near rect: NSRect?, for seconds: TimeInterval) {
        hud?.orderOut(nil)
        let label = NSTextField(wrappingLabelWithString: (ok ? "" : "⚠︎ ") + text)
        label.font = .systemFont(ofSize: 13, weight: .medium); label.textColor = .white
        label.preferredMaxLayoutWidth = 340
        let size = label.fittingSize
        let box = NSRect(x: 0, y: 0, width: size.width + 28, height: size.height + 18)
        let screen = NSScreen.screens.first(where: { NSMouseInRect(NSEvent.mouseLocation, $0.frame, false) }) ?? NSScreen.main!
        let r = rect ?? NSRect(x: screen.frame.midX, y: screen.frame.midY, width: 0, height: 0)
        var origin = NSPoint(x: r.midX - box.width / 2, y: r.minY - box.height - 10)
        if origin.y < screen.visibleFrame.minY { origin.y = r.maxY + 10 }
        origin.x = min(max(origin.x, screen.visibleFrame.minX + 8), screen.visibleFrame.maxX - box.width - 8)
        origin.y = min(max(origin.y, screen.visibleFrame.minY + 8), screen.visibleFrame.maxY - box.height - 8)
        let p = NSPanel(contentRect: NSRect(origin: origin, size: box.size), styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: false)
        p.level = .screenSaver; p.isOpaque = false; p.backgroundColor = .clear; p.hasShadow = true
        p.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        p.ignoresMouseEvents = true
        let bg = NSVisualEffectView(frame: NSRect(origin: .zero, size: box.size))
        bg.material = .hudWindow; bg.state = .active; bg.wantsLayer = true; bg.layer?.cornerRadius = 10
        bg.appearance = NSAppearance(named: .vibrantDark)
        label.frame = NSRect(x: 14, y: 9, width: size.width, height: size.height)
        bg.addSubview(label)
        p.contentView = bg
        p.orderFrontRegardless()
        hud = p
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds) { [weak self, weak p] in
            guard let p, self?.hud === p else { return }
            p.orderOut(nil); self?.hud = nil
        }
    }
}

// MARK: testing

extension ScreenGrab {
    /// SCINOTES_TEST_BOX=<in.png>:<out.png> draws the box overlay over a picture (a box and its bar shown) into out.png.
    static func testBox(_ spec: String) {
        let parts = spec.split(separator: ":").map(String.init)
        guard parts.count == 2, let src = NSImage(contentsOfFile: parts[0]),
              let cg = src.cgImage(forProposedRect: nil, context: nil, hints: nil) else { return }
        let size = NSSize(width: 1440, height: 900)
        let v = BoxView(image: cg, frame: NSRect(origin: .zero, size: size))
        v.testSet(box: NSRect(x: 380, y: 300, width: 620, height: 360))
        guard let rep = v.bitmapImageRepForCachingDisplay(in: v.bounds) else { return }
        v.cacheDisplay(in: v.bounds, to: rep)
        try? rep.representation(using: .png, properties: [:])?.write(to: URL(fileURLWithPath: parts[1]))
        if let d = v.testPNG() { try? d.write(to: URL(fileURLWithPath: parts[1] + ".crop.png")) }
        FileHandle.standardError.write("box drawn to \(parts[1])\n".data(using: .utf8)!)
    }
}

/// A borderless panel that still takes the keyboard (Return, Esc, ⌘C).
private final class KeyPanel: NSPanel {
    override var canBecomeKey: Bool { true }
}

/// The frozen screen, dimmed, with the box you drag shown clear and a bar of actions under it.
final class BoxView: NSView {
    let image: CGImage
    var onSend: ((Data, NSRect) -> Void)?
    var onCopy: ((Data, NSRect) -> Void)?
    var onCancel: (() -> Void)?
    private var start: NSPoint?
    private var box: NSRect?
    private let bar = NSStackView()

    init(image: CGImage, frame: NSRect) {
        self.image = image
        super.init(frame: frame)
        bar.orientation = .horizontal; bar.spacing = 6
        bar.edgeInsets = NSEdgeInsets(top: 6, left: 8, bottom: 6, right: 8)
        bar.wantsLayer = true
        bar.layer?.backgroundColor = NSColor.windowBackgroundColor.withAlphaComponent(0.96).cgColor
        bar.layer?.cornerRadius = 9
        bar.layer?.borderColor = NSColor.separatorColor.cgColor; bar.layer?.borderWidth = 1
        let send = NSButton(title: "Send to Notes", target: self, action: #selector(sendIt))
        send.keyEquivalent = "\r"; send.bezelColor = .controlAccentColor
        send.image = NSImage(systemSymbolName: "ipad.and.arrow.forward", accessibilityDescription: nil); send.imagePosition = .imageLeading
        let copy = NSButton(title: "Copy", target: self, action: #selector(copyIt))
        let cancel = NSButton(title: "Cancel", target: self, action: #selector(cancelIt))
        [send, copy, cancel].forEach { $0.bezelStyle = .rounded; bar.addArrangedSubview($0) }
        bar.isHidden = true
        addSubview(bar)
    }
    required init?(coder: NSCoder) { fatalError() }

    override var acceptsFirstResponder: Bool { true }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }

    override func draw(_ dirty: NSRect) {
        guard let c = NSGraphicsContext.current?.cgContext else { return }
        c.draw(image, in: bounds)
        c.setFillColor(NSColor.black.withAlphaComponent(0.38).cgColor)
        if let b = box {
            c.addRect(bounds); c.addRect(b); c.fillPath(using: .evenOdd)
            c.setStrokeColor(NSColor.white.cgColor); c.setLineWidth(1.5); c.stroke(b.insetBy(dx: -0.75, dy: -0.75))
            let size = "\(Int(b.width)) × \(Int(b.height))" as NSString
            let attrs: [NSAttributedString.Key: Any] = [.font: NSFont.monospacedDigitSystemFont(ofSize: 11, weight: .medium), .foregroundColor: NSColor.white]
            let s = size.size(withAttributes: attrs)
            var p = NSPoint(x: b.minX, y: b.maxY + 6)
            if p.y + s.height > bounds.maxY { p.y = b.maxY - s.height - 6; p.x = b.minX + 6 }
            let pill = NSRect(x: p.x - 5, y: p.y - 2, width: s.width + 10, height: s.height + 4)
            NSColor.black.withAlphaComponent(0.6).setFill(); NSBezierPath(roundedRect: pill, xRadius: 5, yRadius: 5).fill()
            size.draw(at: p, withAttributes: attrs)
        } else {
            c.fill(bounds)
            let hint = "Drag a box around what to send to your notes   ·   Esc to cancel" as NSString
            let attrs: [NSAttributedString.Key: Any] = [.font: NSFont.systemFont(ofSize: 15, weight: .medium), .foregroundColor: NSColor.white]
            let s = hint.size(withAttributes: attrs)
            let r = NSRect(x: bounds.midX - s.width / 2 - 16, y: bounds.maxY - 90, width: s.width + 32, height: s.height + 16)
            NSColor.black.withAlphaComponent(0.6).setFill(); NSBezierPath(roundedRect: r, xRadius: 10, yRadius: 10).fill()
            hint.draw(at: NSPoint(x: r.minX + 16, y: r.minY + 8), withAttributes: attrs)
        }
    }

    override func mouseDown(with e: NSEvent) {
        start = convert(e.locationInWindow, from: nil); box = nil; bar.isHidden = true; needsDisplay = true
    }

    override func mouseDragged(with e: NSEvent) {
        guard let s = start else { return }
        let p = convert(e.locationInWindow, from: nil)
        box = NSRect(x: min(s.x, p.x), y: min(s.y, p.y), width: abs(p.x - s.x), height: abs(p.y - s.y)).intersection(bounds)
        needsDisplay = true
    }

    override func mouseUp(with e: NSEvent) {
        start = nil
        guard let b = box, b.width >= 4, b.height >= 4 else { box = nil; needsDisplay = true; return }
        placeBar(under: b)
    }

    private func placeBar(under b: NSRect) {
        bar.isHidden = false
        let size = bar.fittingSize
        var o = NSPoint(x: b.maxX - size.width, y: b.minY - size.height - 8)
        if o.y < 8 { o.y = b.maxY + 8 }            // no room below: above
        if o.y + size.height > bounds.maxY - 8 { o.y = b.minY + 8; o.x = b.maxX - size.width - 8 } // no room either: inside
        o.x = min(max(o.x, 8), bounds.maxX - size.width - 8)
        bar.frame = NSRect(origin: o, size: size)
    }

    override func keyDown(with e: NSEvent) {
        if e.keyCode == UInt16(kVK_Escape) { onCancel?(); return }
        if e.modifierFlags.contains(.command), e.charactersIgnoringModifiers == "c" { copyIt(); return }
        if e.keyCode == UInt16(kVK_Return) || e.keyCode == UInt16(kVK_ANSI_KeypadEnter) { sendIt(); return }
        super.keyDown(with: e)
    }

    /// The box as PNG, at the screen's full resolution (at most 2400 px on the long side).
    private func png() -> Data? {
        guard let b = box, b.width >= 4, b.height >= 4 else { return nil }
        let k = CGFloat(image.width) / bounds.width
        // CGImage rows run from the top; the view's y runs from the bottom.
        let px = CGRect(x: b.minX * k, y: (bounds.height - b.maxY) * k, width: b.width * k, height: b.height * k).integral
        guard var crop = image.cropping(to: px) else { return nil }
        let long = max(crop.width, crop.height)
        if long > 2400 {
            let f = 2400 / CGFloat(long)
            let w = Int(CGFloat(crop.width) * f), h = Int(CGFloat(crop.height) * f)
            if let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                                   space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) {
                ctx.interpolationQuality = .high
                ctx.draw(crop, in: CGRect(x: 0, y: 0, width: w, height: h))
                if let scaled = ctx.makeImage() { crop = scaled }
            }
        }
        return NSBitmapImageRep(cgImage: crop).representation(using: .png, properties: [:])
    }

    private func screenRect(_ b: NSRect) -> NSRect { window.map { $0.convertToScreen(convert(b, to: nil)) } ?? b }

    func testSet(box b: NSRect) { box = b; placeBar(under: b); layoutSubtreeIfNeeded() }
    func testPNG() -> Data? { png() }

    @objc private func sendIt() { if let d = png(), let b = box { onSend?(d, screenRect(b)) } }
    @objc private func copyIt() { if let d = png(), let b = box { onCopy?(d, screenRect(b)) } }
    @objc private func cancelIt() { onCancel?() }
}

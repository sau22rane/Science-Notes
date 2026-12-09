import AppKit
// Draws the Science Notes icon (green terminal, ruled page, atom, pen) at 1024 px.
let S: CGFloat = 1024
let img = NSImage(size: NSSize(width: S, height: S))
img.lockFocus()
let ctx = NSGraphicsContext.current!.cgContext
let inset: CGFloat = 100, R: CGFloat = 185
let box = CGRect(x: inset, y: inset, width: S - 2*inset, height: S - 2*inset)
let clip = NSBezierPath(roundedRect: box, xRadius: R, yRadius: R)
NSGraphicsContext.saveGraphicsState(); clip.addClip()
let g = NSGradient(colors: [NSColor(srgbRed: 0.055, green: 0.23, blue: 0.11, alpha: 1), NSColor(srgbRed: 0.024, green: 0.094, blue: 0.043, alpha: 1), NSColor(srgbRed: 0.008, green: 0.027, blue: 0.012, alpha: 1)])!
g.draw(in: clip, relativeCenterPosition: NSPoint(x: 0, y: 0.1))
NSColor(srgbRed: 0.22, green: 1, blue: 0.08, alpha: 0.15).setFill()
var y = box.minY; while y < box.maxY { NSBezierPath(rect: CGRect(x: box.minX, y: y, width: box.width, height: 4)).fill(); y += 14 }
// prompt
NSColor(srgbRed: 0.22, green: 1, blue: 0.08, alpha: 0.8).setStroke()
let pr = NSBezierPath(); pr.lineWidth = 16; pr.lineCapStyle = .round; pr.lineJoinStyle = .round
pr.move(to: NSPoint(x: 180, y: 290)); pr.line(to: NSPoint(x: 235, y: 245)); pr.line(to: NSPoint(x: 180, y: 200)); pr.stroke()
NSColor(srgbRed: 0.22, green: 1, blue: 0.08, alpha: 0.8).setFill(); NSBezierPath(rect: CGRect(x: 255, y: 195, width: 60, height: 18)).fill()
NSGraphicsContext.restoreGraphicsState()
// page
let page = CGRect(x: 330, y: 230, width: 400, height: 540)
NSColor.white.setFill(); NSBezierPath(roundedRect: page, xRadius: 26, yRadius: 26).fill()
NSColor(srgbRed: 0.7, green: 0.8, blue: 0.9, alpha: 1).setFill()
for i in 0..<7 { NSBezierPath(rect: CGRect(x: page.minX + 40, y: page.minY + 70 + CGFloat(i)*62, width: page.width - 80, height: 4)).fill() }
// atom
let c = NSPoint(x: page.midX, y: page.midY)
NSColor(srgbRed: 0.043, green: 0.30, blue: 0.15, alpha: 1).setStroke()
for a in [0.0, 60.0, 120.0] {
  ctx.saveGState(); ctx.translateBy(x: c.x, y: c.y); ctx.rotate(by: a * .pi / 180)
  let o = NSBezierPath(ovalIn: CGRect(x: -165, y: -60, width: 330, height: 120)); o.lineWidth = 18; o.stroke()
  ctx.restoreGState()
}
NSColor(srgbRed: 0.043, green: 0.30, blue: 0.15, alpha: 1).setFill(); NSBezierPath(ovalIn: CGRect(x: c.x-46, y: c.y-46, width: 92, height: 92)).fill()
NSColor(srgbRed: 0.22, green: 1, blue: 0.08, alpha: 1).setFill(); NSBezierPath(ovalIn: CGRect(x: c.x-34, y: c.y-34, width: 68, height: 68)).fill()
// pen
ctx.saveGState(); ctx.translateBy(x: 760, y: 330); ctx.rotate(by: -0.75)
NSColor(srgbRed: 1, green: 0.8, blue: 0.2, alpha: 1).setFill(); NSBezierPath(roundedRect: CGRect(x: -26, y: 0, width: 52, height: 300), xRadius: 12, yRadius: 12).fill()
let tip = NSBezierPath(); tip.move(to: NSPoint(x: -26, y: 0)); tip.line(to: NSPoint(x: 26, y: 0)); tip.line(to: NSPoint(x: 0, y: -60)); tip.close()
NSColor(srgbRed: 0.95, green: 0.85, blue: 0.7, alpha: 1).setFill(); tip.fill()
ctx.restoreGState()
img.unlockFocus()
let rep = NSBitmapImageRep(data: img.tiffRepresentation!)!
try! rep.representation(using: .png, properties: [:])!.write(to: URL(fileURLWithPath: CommandLine.arguments[1]))

// Draws the Mac icon from the same shapes as the Android one. Usage: swift tools/mac-icon.swift <out.iconset>
import AppKit
let out = CommandLine.arguments[1]
try! FileManager.default.createDirectory(atPath: out, withIntermediateDirectories: true)
func color(_ v: Int) -> NSColor { NSColor(srgbRed: CGFloat(v >> 16 & 255) / 255, green: CGFloat(v >> 8 & 255) / 255, blue: CGFloat(v & 255) / 255, alpha: 1) }
func draw(_ px: Int) -> Data {
    let r = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: px, bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: r)
    let k = CGFloat(px) / 1024
    let t = NSAffineTransform(); t.scale(by: k); t.concat()
    color(0x143C3A).setFill(); NSBezierPath(roundedRect: NSRect(x: 100, y: 100, width: 824, height: 824), xRadius: 186, yRadius: 186).fill()
    // 108-unit artwork, y down, centred and enlarged.
    let a = NSAffineTransform(); a.translateX(by: 512, yBy: 512); a.scaleX(by: 11.5, yBy: -11.5); a.translateX(by: -55, yBy: -55); a.concat()
    func p(_ x: CGFloat, _ y: CGFloat) -> NSPoint { NSPoint(x: x, y: y) }
    let b = NSBezierPath(); b.move(to: p(34, 32)); b.line(to: p(62, 32)); b.curve(to: p(76, 46), controlPoint1: p(71, 32), controlPoint2: p(76, 38)); b.line(to: p(76, 78)); b.line(to: p(48, 78)); b.curve(to: p(34, 64), controlPoint1: p(39, 78), controlPoint2: p(34, 72)); b.close(); color(0xFFF6E7).setFill(); b.fill()
    let m = NSBezierPath(); for (i, q) in [p(56, 32), p(68, 32), p(68, 59), p(62, 54), p(56, 59)].enumerated() { i == 0 ? m.move(to: q) : m.line(to: q) }; m.close(); color(0xF2A541).setFill(); m.fill()
    let l = NSBezierPath(); l.move(to: p(42, 68)); l.curve(to: p(47, 42), controlPoint1: p(46, 58), controlPoint2: p(48, 52)); l.move(to: p(44, 62)); l.line(to: p(52, 58)); l.move(to: p(46, 53)); l.line(to: p(52, 50)); l.lineWidth = 3; l.lineCapStyle = .round; color(0x143C3A).setStroke(); l.stroke()
    return r.representation(using: .png, properties: [:])!
}
for s in [16, 32, 128, 256, 512] { try! draw(s).write(to: URL(filePath: "\(out)/icon_\(s)x\(s).png")); try! draw(s * 2).write(to: URL(filePath: "\(out)/icon_\(s)x\(s)@2x.png")) }

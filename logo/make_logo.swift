// Renders the KikoHop logo (icon + TV banner) as PNGs with CoreGraphics.
// Usage: swift make_logo.swift <outdir>
import AppKit
import CoreText

let out = CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "."

// Gold palette
let goldLight = CGColor(red: 0.98, green: 0.91, blue: 0.66, alpha: 1)
let goldMid   = CGColor(red: 0.83, green: 0.69, blue: 0.33, alpha: 1)
let goldDeep  = CGColor(red: 0.55, green: 0.40, blue: 0.13, alpha: 1)
let goldGrad = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                          colors: [goldLight, goldMid, goldDeep, goldMid, goldLight] as CFArray,
                          locations: [0, 0.35, 0.6, 0.82, 1])!

func makeContext(_ w: Int, _ h: Int) -> CGContext {
    let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                        space: CGColorSpaceCreateDeviceRGB(),
                        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
    ctx.setAllowsAntialiasing(true)
    ctx.setShouldAntialias(true)
    ctx.interpolationQuality = .high
    return ctx
}

func save(_ ctx: CGContext, _ name: String) {
    let img = ctx.makeImage()!
    let rep = NSBitmapImageRep(cgImage: img)
    try! rep.representation(using: .png, properties: [:])!.write(to: URL(fileURLWithPath: "\(out)/\(name)"))
    print("wrote \(out)/\(name)")
}

/// Deep black background with a soft warm vignette.
func background(_ ctx: CGContext, _ w: CGFloat, _ h: CGFloat) {
    ctx.setFillColor(CGColor(red: 0.035, green: 0.035, blue: 0.04, alpha: 1))
    ctx.fill(CGRect(x: 0, y: 0, width: w, height: h))
    let glow = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                          colors: [CGColor(red: 0.20, green: 0.15, blue: 0.07, alpha: 0.55),
                                   CGColor(red: 0.035, green: 0.035, blue: 0.04, alpha: 0)] as CFArray,
                          locations: [0, 1])!
    ctx.drawRadialGradient(glow, startCenter: CGPoint(x: w / 2, y: h * 0.55), startRadius: 0,
                           endCenter: CGPoint(x: w / 2, y: h * 0.55), endRadius: max(w, h) * 0.7, options: [])
}

/// Fills `path` with the metallic gold gradient (diagonal).
func fillGold(_ ctx: CGContext, _ path: CGPath, _ rect: CGRect) {
    ctx.saveGState()
    ctx.addPath(path)
    ctx.clip()
    ctx.drawLinearGradient(goldGrad, start: CGPoint(x: rect.minX, y: rect.maxY),
                           end: CGPoint(x: rect.maxX, y: rect.minY), options: [])
    ctx.restoreGState()
}

/// Path of a string in the given font, positioned with its baseline at `origin`.
func textPath(_ s: String, font: String, size: CGFloat, kern: CGFloat = 0) -> CGPath {
    let f = CTFontCreateWithName(font as CFString, size, nil)
    let attr = NSAttributedString(string: s, attributes: [.font: f, .kern: kern])
    let line = CTLineCreateWithAttributedString(attr)
    let path = CGMutablePath()
    for run in (CTLineGetGlyphRuns(line) as! [CTRun]) {
        let runFont = (CTRunGetAttributes(run) as Dictionary)[kCTFontAttributeName] as! CTFont
        let n = CTRunGetGlyphCount(run)
        var glyphs = [CGGlyph](repeating: 0, count: n)
        var pos = [CGPoint](repeating: .zero, count: n)
        CTRunGetGlyphs(run, CFRange(location: 0, length: n), &glyphs)
        CTRunGetPositions(run, CFRange(location: 0, length: n), &pos)
        for i in 0..<n {
            if let g = CTFontCreatePathForGlyph(runFont, glyphs[i], nil) {
                path.addPath(g, transform: CGAffineTransform(translationX: pos[i].x, y: pos[i].y))
            }
        }
    }
    return path
}

func centered(_ p: CGPath, in rect: CGRect) -> CGPath {
    let b = p.boundingBoxOfPath
    var t = CGAffineTransform(translationX: rect.midX - b.midX, y: rect.midY - b.midY)
    return p.copy(using: &t)!
}

/// Monogram: Didot "KH" with an ornamental frame, centred in `rect`.
func monogram(_ ctx: CGContext, in rect: CGRect) {
    let s = min(rect.width, rect.height)
    let c = CGPoint(x: rect.midX, y: rect.midY)
    // Double frame (rounded square rotated 45° = diamond would be loud; use circle + inner ring).
    let outer = CGPath(ellipseIn: CGRect(x: c.x - s * 0.46, y: c.y - s * 0.46, width: s * 0.92, height: s * 0.92), transform: nil)
    let outerRing = outer.copy(strokingWithWidth: s * 0.022, lineCap: .round, lineJoin: .round, miterLimit: 4)
    let inner = CGPath(ellipseIn: CGRect(x: c.x - s * 0.415, y: c.y - s * 0.415, width: s * 0.83, height: s * 0.83), transform: nil)
    let innerRing = inner.copy(strokingWithWidth: s * 0.006, lineCap: .round, lineJoin: .round, miterLimit: 4)
    // Soft shadow under the gold
    ctx.saveGState()
    ctx.setShadow(offset: CGSize(width: 0, height: -s * 0.012), blur: s * 0.04,
                  color: CGColor(red: 0, green: 0, blue: 0, alpha: 0.8))
    fillGold(ctx, outerRing, rect)
    fillGold(ctx, innerRing, rect)
    // Letters
    let kh = centered(textPath("KH", font: "Didot-Bold", size: s * 0.44, kern: -s * 0.018),
                      in: CGRect(x: c.x - s * 0.3, y: c.y - s * 0.22 + s * 0.02, width: s * 0.6, height: s * 0.44))
    fillGold(ctx, kh, rect)
    // Small diamond ornaments top and bottom
    for dy in [s * 0.36, -s * 0.36] {
        let d = CGMutablePath()
        let r = s * 0.022
        d.move(to: CGPoint(x: c.x, y: c.y + dy + r)); d.addLine(to: CGPoint(x: c.x + r, y: c.y + dy))
        d.addLine(to: CGPoint(x: c.x, y: c.y + dy - r)); d.addLine(to: CGPoint(x: c.x - r, y: c.y + dy)); d.closeSubpath()
        fillGold(ctx, d, rect)
    }
    ctx.restoreGState()
}

// ---- Icon 512x512 ----
do {
    let n = 512
    let ctx = makeContext(n, n)
    background(ctx, CGFloat(n), CGFloat(n))
    monogram(ctx, in: CGRect(x: 0, y: 0, width: n, height: n))
    save(ctx, "kikohop_icon.png")
}

// ---- TV banner 640x360 (320x180dp @xhdpi) ----
do {
    let w = 640, h = 360
    let ctx = makeContext(w, h)
    background(ctx, CGFloat(w), CGFloat(h))
    monogram(ctx, in: CGRect(x: 22, y: 62, width: 236, height: 236))
    let word = textPath("KikoHop", font: "Didot", size: 70, kern: 1)
    let wb = word.boundingBoxOfPath
    var t = CGAffineTransform(translationX: 282 - wb.minX, y: 180 - wb.minY)
    let wordPlaced = word.copy(using: &t)!
    ctx.saveGState()
    ctx.setShadow(offset: CGSize(width: 0, height: -3), blur: 10, color: CGColor(red: 0, green: 0, blue: 0, alpha: 0.8))
    fillGold(ctx, wordPlaced, CGRect(x: 282, y: 150, width: 300, height: 110))
    // Hairline + tagline
    let line = CGPath(rect: CGRect(x: 284, y: 162, width: 290, height: 1.6), transform: nil)
    fillGold(ctx, line, CGRect(x: 282, y: 150, width: 300, height: 20))
    ctx.restoreGState()
    let tag = textPath("YOUTUBE  ·  SMARTTUBE", font: "AvenirNext-Medium", size: 16, kern: 3.6)
    let tb = tag.boundingBoxOfPath
    var t2 = CGAffineTransform(translationX: 285 - tb.minX, y: 128 - tb.minY)
    ctx.setFillColor(CGColor(red: 0.78, green: 0.72, blue: 0.58, alpha: 0.9))
    ctx.addPath(tag.copy(using: &t2)!)
    ctx.fillPath()
    save(ctx, "kikohop_banner.png")
}

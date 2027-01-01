import AVFoundation
import PlayerEngineKit
import CoreGraphics
import CoreText
import UIKit

/// Visual style applied to text/rich-text subtitles rendered by `AetherSubtitleOverlayView`
/// and `AetherPiPSubtitleRenderer`.
struct AetherSubtitleStyle: Equatable {
    var textColor: UIColor = .white
    var backgroundColor: UIColor = .clear
    var outlineColor: UIColor = .black
    var outlineSize: CGFloat = 2.0
    var bold: Bool = false
    /// Raw mpv-scaled font size (18...96, roughly 3x sp from Compose).
    var fontSize: CGFloat = 54.0
    /// Vertical position 0...150 (100 = bottom edge, lower = higher up).
    var subPos: Int = 92
    var stripSdh: Bool = false
    /// When true, Compose's `StyledSubtitleOverlay` draws text cues while this view renders bitmap (`CGImage`) cues.
    var styledOverlay: Bool = false
    /// Soft blur halo level around subtitle glyphs (0 = crisp drop shadow).
    var outlineBlur: Int = 0
    /// When true on ASS/SSA tracks, force user style overrides instead of honoring script tags.
    var customizeAss: Bool = false
    /// Font scale multiplier for ASS/SSA tracks when `customizeAss` is false.
    var assScale: Double = 1.0
    /// True when the active subtitle track codec is ASS/SSA.
    var isAssTrack: Bool = false

    var usesAuthorAssStyle: Bool {
        isAssTrack && !customizeAss
    }

    var effectiveAssScale: CGFloat {
        let clamped = assScale.isFinite ? max(0.5, min(3.0, assScale)) : 1.0
        return CGFloat(clamped)
    }

    static func parseColor(_ hex: String, fallback: UIColor) -> UIColor {
        let trimmed = hex.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("#") else { return fallback }
        let digits = String(trimmed.dropFirst())
        guard let value = UInt32(digits, radix: 16) else { return fallback }
        if digits.count == 8 {
            // #AARRGGBB from PlayerEngine.ios.kt `toMpvColorString()`
            let a = CGFloat((value >> 24) & 0xFF) / 255.0
            let r = CGFloat((value >> 16) & 0xFF) / 255.0
            let g = CGFloat((value >> 8) & 0xFF) / 255.0
            let b = CGFloat(value & 0xFF) / 255.0
            return UIColor(red: r, green: g, blue: b, alpha: a)
        } else if digits.count == 6 {
            let r = CGFloat((value >> 16) & 0xFF) / 255.0
            let g = CGFloat((value >> 8) & 0xFF) / 255.0
            let b = CGFloat(value & 0xFF) / 255.0
            return UIColor(red: r, green: g, blue: b, alpha: 1.0)
        }
        return fallback
    }
}

/// Active caption output split into clean plain text (for `sub-text` property) and
/// ASS-tagged text (for Compose `StyledSubtitleOverlay`).
struct SubtitleUpdateText {
    let plainText: String
    let assText: String
}

/// Thread-safe value snapshot of `AetherSubtitleStyle` for CoreText PiP rendering.
private struct SubtitleStyleSnapshot: Equatable, Sendable {
    struct RGBA: Equatable, Sendable {
        let r: CGFloat
        let g: CGFloat
        let b: CGFloat
        let a: CGFloat

        init(_ color: UIColor) {
            var red: CGFloat = 1
            var green: CGFloat = 1
            var blue: CGFloat = 1
            var alpha: CGFloat = 1
            if color.getRed(&red, green: &green, blue: &blue, alpha: &alpha) {
                r = red; g = green; b = blue; a = alpha
            } else if let components = color.cgColor.components, components.count >= 2 {
                r = components[0]; g = components[0]; b = components[0]; a = components[1]
            } else {
                r = 1; g = 1; b = 1; a = 1
            }
        }

        var cgColor: CGColor {
            CGColor(srgbRed: r, green: g, blue: b, alpha: a)
        }
    }

    let textColor: RGBA
    let backgroundColor: RGBA
    let outlineColor: RGBA
    let outlineSize: CGFloat
    let bold: Bool
    let fontSize: CGFloat
    let subPos: Int
    let stripSdh: Bool
    let outlineBlur: Int
    let customizeAss: Bool
    let assScale: CGFloat
    let isAssTrack: Bool

    var usesAuthorAssStyle: Bool {
        isAssTrack && !customizeAss
    }

    init(_ style: AetherSubtitleStyle) {
        textColor = RGBA(style.textColor)
        backgroundColor = RGBA(style.backgroundColor)
        outlineColor = RGBA(style.outlineColor)
        outlineSize = style.outlineSize
        bold = style.bold
        fontSize = style.fontSize
        subPos = style.subPos
        stripSdh = style.stripSdh
        outlineBlur = style.outlineBlur
        customizeAss = style.customizeAss
        assScale = style.effectiveAssScale
        isAssTrack = style.isAssTrack
    }
}

private enum SubtitleTextSanitizer {
    private static let sdhBracketRegex = try? NSRegularExpression(pattern: "\\[[^\\]]*\\]", options: [])
    private static let sdhParenRegex = try? NSRegularExpression(pattern: "\\([^\\)]*\\)", options: [])

    static func sanitize(_ text: String, stripSdh: Bool) -> String {
        let candidate = stripSdh ? stripSdhMarkers(text) : text
        return candidate.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func stripSdhMarkers(_ text: String) -> String {
        var result = text
        for regex in [sdhBracketRegex, sdhParenRegex].compactMap({ $0 }) {
            let range = NSRange(result.startIndex..<result.endIndex, in: result)
            result = regex.stringByReplacingMatches(in: result, options: [], range: range, withTemplate: "")
        }
        return result
            .replacingOccurrences(of: "  ", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func normalizedAlignment(for placement: SubtitleTextPlacement?) -> Int {
        guard let alignment = placement?.alignment, (1...9).contains(alignment) else { return 2 }
        return alignment
    }

    static func validNormalizedPosition(for placement: SubtitleTextPlacement?) -> CGPoint? {
        guard let pos = placement?.position,
              pos.x.isFinite, pos.y.isFinite,
              (-0.2...1.2).contains(pos.x),
              (-0.2...1.2).contains(pos.y) else {
            return nil
        }
        return pos
    }

    static func textAlignment(for numpad: Int) -> NSTextAlignment {
        switch numpad {
        case 1, 4, 7: return .left
        case 3, 6, 9: return .right
        default: return .center
        }
    }

    static func effectiveBottomRatio(styleSubPos: Int, usesAuthorAssStyle: Bool, assScale: CGFloat) -> CGFloat {
        let pos = (usesAuthorAssStyle && abs(assScale - 1.0) > 0.001) ? 100 : styleSubPos
        return max(0.04, min(0.45, CGFloat(100 - pos) / 100.0 + 0.05))
    }

    static func activeCues(in cues: [SubtitleCue], at lookupTime: Double) -> [SubtitleCue] {
        cues.filter { cue in
            guard cue.startTime.isFinite, cue.endTime.isFinite else { return false }
            if cue.endTime <= cue.startTime {
                return lookupTime >= cue.startTime && lookupTime <= cue.startTime + 6.0
            }
            return lookupTime >= cue.startTime && lookupTime < cue.endTime
        }
    }
}

/// Renders AetherEngine `SubtitleCue` text, rich-text, and bitmap (`CGImage`) cues
/// over `AetherPlayerView`. AetherEngine intentionally ships no built-in subtitle UI.
@MainActor
final class AetherSubtitleOverlayView: UIView {

    private var style = AetherSubtitleStyle()
    private var activeCues: [SubtitleCue] = []
    private var videoSize: CGSize = .zero
    private var videoGravity: AVLayerVideoGravity = .resizeAspect

    private var bitmapViews: [UIImageView] = []
    private var slotContainers: [Int: SubtitleTextBoxView] = [:]
    private var positionedContainers: [SubtitleTextBoxView] = []
    private var activePositionedEntries: [(view: SubtitleTextBoxView, position: CGPoint, alignment: Int)] = []

    override init(frame: CGRect) {
        super.init(frame: frame)
        commonInit()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        commonInit()
    }

    private func commonInit() {
        backgroundColor = .clear
        isOpaque = false
        isUserInteractionEnabled = false
        clipsToBounds = true

        for numpad in 1...9 {
            let container = SubtitleTextBoxView()
            container.label.textAlignment = SubtitleTextSanitizer.textAlignment(for: numpad)
            container.isHidden = true
            addSubview(container)
            slotContainers[numpad] = container
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        layoutCues()
    }

    func applyStyle(_ newStyle: AetherSubtitleStyle) {
        guard newStyle != style else { return }
        style = newStyle
        renderActiveCues()
    }

    /// Updates visible cues for `currentTime` (source PTS) adjusted by `delaySeconds`.
    /// Returns both stripped plain text (for `sub-text`) and ASS-tagged text (for `StyledSubtitleOverlay`).
    @discardableResult
    func update(
        cues: [SubtitleCue],
        currentTime: Double,
        delaySeconds: Double,
        videoSize: CGSize,
        videoGravity: AVLayerVideoGravity
    ) -> SubtitleUpdateText {
        self.videoSize = videoSize
        self.videoGravity = videoGravity

        let lookupTime = currentTime - delaySeconds
        let matching = SubtitleTextSanitizer.activeCues(in: cues, at: lookupTime)

        let changed = matching != activeCues
        activeCues = matching
        if changed {
            renderActiveCues()
        } else if !matching.isEmpty {
            layoutCues()
        }

        return SubtitleUpdateText(
            plainText: combinedPlainText(from: matching),
            assText: combinedAssText(from: matching)
        )
    }

    func clear() {
        guard !activeCues.isEmpty else { return }
        activeCues = []
        renderActiveCues()
    }

    // MARK: - Rendering

    private func renderActiveCues() {
        var bitmapCues: [SubtitleImage] = []
        var slottedStrings: [Int: [NSAttributedString]] = [:]
        var positionedItems: [(attributed: NSAttributedString, position: CGPoint, alignment: Int)] = []

        for cue in activeCues {
            let numpad = SubtitleTextSanitizer.normalizedAlignment(for: cue.placement)
            let paragraphAlignment = SubtitleTextSanitizer.textAlignment(for: numpad)
            let explicitPos = SubtitleTextSanitizer.validNormalizedPosition(for: cue.placement)

            switch cue.body {
            case .image(let subtitleImage):
                bitmapCues.append(subtitleImage)

            case .text(let rawText):
                guard !style.styledOverlay else { continue }
                let cleaned = SubtitleTextSanitizer.sanitize(rawText, stripSdh: style.stripSdh)
                guard !cleaned.isEmpty else { continue }
                let attr = makeAttributedString(text: cleaned, alignment: paragraphAlignment)
                if let explicitPos {
                    positionedItems.append((attr, explicitPos, numpad))
                } else {
                    slottedStrings[numpad, default: []].append(attr)
                }

            case .richText(let runs):
                guard !style.styledOverlay else { continue }
                let attr = makeAttributedString(runs: runs, alignment: paragraphAlignment)
                guard attr.length > 0 else { continue }
                if let explicitPos {
                    positionedItems.append((attr, explicitPos, numpad))
                } else {
                    slottedStrings[numpad, default: []].append(attr)
                }
            }
        }

        syncBitmapViews(with: bitmapCues)

        for numpad in 1...9 {
            guard let container = slotContainers[numpad] else { continue }
            let parts = slottedStrings[numpad] ?? []
            container.label.textAlignment = SubtitleTextSanitizer.textAlignment(for: numpad)
            applyText(parts, to: container)
        }

        syncPositionedViews(with: positionedItems)
        layoutCues()
    }

    private func syncBitmapViews(with images: [SubtitleImage]) {
        let anchorView = slotContainers[1]
        while bitmapViews.count < images.count {
            let imageView = UIImageView()
            imageView.backgroundColor = .clear
            imageView.contentMode = .scaleToFill
            imageView.isUserInteractionEnabled = false
            if let anchorView {
                insertSubview(imageView, belowSubview: anchorView)
            } else {
                addSubview(imageView)
            }
            bitmapViews.append(imageView)
        }
        for (index, imageView) in bitmapViews.enumerated() {
            if index < images.count {
                imageView.image = UIImage(cgImage: images[index].cgImage)
                imageView.isHidden = false
            } else {
                imageView.image = nil
                imageView.isHidden = true
            }
        }
    }

    private func syncPositionedViews(with items: [(attributed: NSAttributedString, position: CGPoint, alignment: Int)]) {
        while positionedContainers.count < items.count {
            let container = SubtitleTextBoxView()
            container.isHidden = true
            addSubview(container)
            positionedContainers.append(container)
        }
        activePositionedEntries.removeAll(keepingCapacity: true)
        for (index, container) in positionedContainers.enumerated() {
            if index < items.count {
                let item = items[index]
                container.label.textAlignment = SubtitleTextSanitizer.textAlignment(for: item.alignment)
                applyText([item.attributed], to: container)
                activePositionedEntries.append((container, item.position, item.alignment))
            } else {
                container.isHidden = true
                container.label.attributedText = nil
            }
        }
    }

    private func applyText(_ parts: [NSAttributedString], to container: SubtitleTextBoxView) {
        guard !parts.isEmpty else {
            container.isHidden = true
            container.label.attributedText = nil
            return
        }
        let joined = NSMutableAttributedString()
        for (idx, part) in parts.enumerated() {
            if idx > 0 {
                joined.append(NSAttributedString(string: "\n"))
            }
            joined.append(part)
        }
        container.label.attributedText = joined
        let bgColor: UIColor = style.usesAuthorAssStyle ? .clear : style.backgroundColor
        container.backgroundColor = bgColor
        container.layer.cornerRadius = bgColor.cgColor.alpha > 0.01 ? 6.0 : 0.0
        container.isHidden = false
    }

    private func layoutCues() {
        guard bounds.width > 1, bounds.height > 1 else { return }

        let videoRect = presentedVideoRect()
        let bitmapImages: [SubtitleImage] = activeCues.compactMap { cue in
            if case .image(let img) = cue.body { return img }
            return nil
        }

        for (index, subtitleImage) in bitmapImages.enumerated() where index < bitmapViews.count {
            bitmapViews[index].frame = bitmapFrame(for: subtitleImage, in: videoRect)
        }

        let horizontalInset = max(16.0, bounds.width * 0.06)
        let maxTextWidth = max(40.0, bounds.width - horizontalInset * 2.0)

        let bottomRatio = SubtitleTextSanitizer.effectiveBottomRatio(
            styleSubPos: style.subPos,
            usesAuthorAssStyle: style.usesAuthorAssStyle,
            assScale: style.effectiveAssScale
        )
        let bottomInset = max(18.0, bounds.height * bottomRatio)
        let topInset = max(18.0, bounds.height * 0.06)

        for numpad in 1...9 {
            guard let container = slotContainers[numpad], !container.isHidden else { continue }
            layoutTextBox(container, maxWidth: maxTextWidth) { size in
                let x: CGFloat
                switch numpad {
                case 1, 4, 7:
                    x = horizontalInset
                case 3, 6, 9:
                    x = bounds.width - horizontalInset - size.width
                default:
                    x = (bounds.width - size.width) * 0.5
                }
                let y: CGFloat
                switch numpad {
                case 7, 8, 9:
                    y = topInset
                case 4, 5, 6:
                    y = (bounds.height - size.height) * 0.5
                default:
                    y = max(topInset, bounds.height - bottomInset - size.height)
                }
                return CGRect(x: x, y: y, width: size.width, height: size.height)
            }
        }

        for entry in activePositionedEntries {
            layoutTextBox(entry.view, maxWidth: maxTextWidth) { size in
                let anchorX = videoRect.minX + entry.position.x * videoRect.width
                let anchorY = videoRect.minY + entry.position.y * videoRect.height
                let rawX: CGFloat
                switch entry.alignment {
                case 1, 4, 7: rawX = anchorX
                case 3, 6, 9: rawX = anchorX - size.width
                default: rawX = anchorX - size.width * 0.5
                }
                let rawY: CGFloat
                switch entry.alignment {
                case 7, 8, 9: rawY = anchorY
                case 4, 5, 6: rawY = anchorY - size.height * 0.5
                default: rawY = anchorY - size.height
                }
                let clampedX = max(0.0, min(max(0.0, bounds.width - size.width), rawX))
                let clampedY = max(0.0, min(max(0.0, bounds.height - size.height), rawY))
                return CGRect(x: clampedX, y: clampedY, width: size.width, height: size.height)
            }
        }
    }

    private func layoutTextBox(
        _ container: SubtitleTextBoxView,
        maxWidth: CGFloat,
        frameForSize: (CGSize) -> CGRect
    ) {
        guard !container.isHidden else { return }
        let hasBackground = !style.usesAuthorAssStyle && style.backgroundColor.cgColor.alpha > 0.01
        let padX: CGFloat = hasBackground ? 12.0 : 4.0
        let padY: CGFloat = hasBackground ? 6.0 : 2.0
        container.contentInsets = UIEdgeInsets(top: padY, left: padX, bottom: padY, right: padX)
        let innerMaxWidth = max(20.0, maxWidth - padX * 2.0)
        let labelSize = container.label.sizeThatFits(CGSize(width: innerMaxWidth, height: bounds.height * 0.45))
        let boxSize = CGSize(
            width: min(maxWidth, ceil(labelSize.width) + padX * 2.0),
            height: min(bounds.height * 0.45, ceil(labelSize.height) + padY * 2.0)
        )
        container.frame = frameForSize(boxSize)
    }

    // MARK: - Geometry

    private func presentedVideoRect() -> CGRect {
        guard videoSize.width > 0, videoSize.height > 0, bounds.width > 0, bounds.height > 0 else {
            return bounds
        }
        if videoGravity == .resize {
            return bounds
        }
        let scaleX = bounds.width / videoSize.width
        let scaleY = bounds.height / videoSize.height
        let scale = videoGravity == .resizeAspectFill ? max(scaleX, scaleY) : min(scaleX, scaleY)
        let width = videoSize.width * scale
        let height = videoSize.height * scale
        return CGRect(
            x: bounds.midX - width * 0.5,
            y: bounds.midY - height * 0.5,
            width: width,
            height: height
        )
    }

    private func bitmapFrame(for image: SubtitleImage, in videoRect: CGRect) -> CGRect {
        let canvasRect: CGRect
        if image.canvasSize.width > 0, image.canvasSize.height > 0,
           videoSize.width > 0, videoSize.height > 0 {
            let codedCanvasHeight = videoSize.width * (image.canvasSize.height / image.canvasSize.width)
            let scaleY = videoRect.height / videoSize.height
            let displayCanvasHeight = codedCanvasHeight * scaleY
            canvasRect = CGRect(
                x: videoRect.minX,
                y: videoRect.midY - displayCanvasHeight * 0.5,
                width: videoRect.width,
                height: displayCanvasHeight
            )
        } else {
            canvasRect = videoRect
        }

        let norm = image.position
        return CGRect(
            x: canvasRect.minX + norm.origin.x * canvasRect.width,
            y: canvasRect.minY + norm.origin.y * canvasRect.height,
            width: max(1.0, norm.size.width * canvasRect.width),
            height: max(1.0, norm.size.height * canvasRect.height)
        )
    }

    // MARK: - Text formatting

    private func viewportScale() -> CGFloat {
        let viewportHeight = max(bounds.height, 320.0)
        return max(0.85, min(1.35, viewportHeight / 430.0))
    }

    private func resolvedPointSize(runFontSize: Int? = nil) -> CGFloat {
        let scale = viewportScale()
        if style.usesAuthorAssStyle {
            let assScale = style.effectiveAssScale
            if let runFontSize, runFontSize > 0 {
                let base = max(12.0, min(52.0, CGFloat(runFontSize) * 0.55))
                return round(base * scale * assScale)
            }
            let base = max(14.0, min(46.0, style.fontSize / 2.6))
            return round(base * scale * assScale)
        }
        let base = max(14.0, min(46.0, style.fontSize / 2.6))
        return round(base * scale)
    }

    private func makeFont(fontName: String?, bold: Bool, italic: Bool, size: CGFloat) -> UIFont {
        var traits: UIFontDescriptor.SymbolicTraits = []
        if bold { traits.insert(.traitBold) }
        if italic { traits.insert(.traitItalic) }

        if let fontName = fontName?.trimmingCharacters(in: .whitespacesAndNewlines),
           !fontName.isEmpty,
           let custom = UIFont(name: fontName, size: size) {
            if !traits.isEmpty, let descriptor = custom.fontDescriptor.withSymbolicTraits(traits) {
                return UIFont(descriptor: descriptor, size: size)
            }
            return custom
        }

        let base = UIFont.systemFont(ofSize: size, weight: bold ? .bold : .semibold)
        if !traits.isEmpty, let descriptor = base.fontDescriptor.withSymbolicTraits(traits) {
            return UIFont(descriptor: descriptor, size: size)
        }
        return base
    }

    private func baseTextAttributes(
        color: UIColor,
        fontName: String?,
        pointSize: CGFloat,
        bold: Bool,
        italic: Bool,
        underlined: Bool,
        struckThrough: Bool,
        alignment: NSTextAlignment
    ) -> [NSAttributedString.Key: Any] {
        let paragraph = NSMutableParagraphStyle()
        paragraph.alignment = alignment
        paragraph.lineBreakMode = .byWordWrapping
        paragraph.lineSpacing = 2.0

        var attrs: [NSAttributedString.Key: Any] = [
            .font: makeFont(fontName: fontName, bold: bold, italic: italic, size: pointSize),
            .foregroundColor: color,
            .paragraphStyle: paragraph,
        ]

        let effectiveOutline = style.usesAuthorAssStyle ? max(1.5, style.outlineSize) : style.outlineSize
        if effectiveOutline > 0.01 {
            // Negative strokeWidth draws both fill and outline stroke in CoreText/UIKit.
            attrs[.strokeColor] = style.outlineColor
            attrs[.strokeWidth] = -max(1.5, min(8.0, effectiveOutline * 2.2))
        }

        let shadow = NSShadow()
        if style.outlineBlur > 0 {
            shadow.shadowColor = style.outlineColor.withAlphaComponent(0.95)
            shadow.shadowOffset = .zero
            shadow.shadowBlurRadius = CGFloat(min(20, style.outlineBlur)) * 1.6
        } else {
            shadow.shadowColor = UIColor.black.withAlphaComponent(0.85)
            shadow.shadowOffset = CGSize(width: 0, height: 1.5)
            shadow.shadowBlurRadius = 3.0
        }
        attrs[.shadow] = shadow

        if underlined {
            attrs[.underlineStyle] = NSUnderlineStyle.single.rawValue
        }
        if struckThrough {
            attrs[.strikethroughStyle] = NSUnderlineStyle.single.rawValue
        }
        return attrs
    }

    private func makeAttributedString(text: String, alignment: NSTextAlignment) -> NSAttributedString {
        NSAttributedString(
            string: text,
            attributes: baseTextAttributes(
                color: style.usesAuthorAssStyle ? .white : style.textColor,
                fontName: nil,
                pointSize: resolvedPointSize(),
                bold: style.usesAuthorAssStyle ? false : style.bold,
                italic: false,
                underlined: false,
                struckThrough: false,
                alignment: alignment
            )
        )
    }

    private func makeAttributedString(runs: [SubtitleTextRun], alignment: NSTextAlignment) -> NSAttributedString {
        let output = NSMutableAttributedString()
        let authorStyle = style.usesAuthorAssStyle
        for run in runs {
            let text = style.stripSdh ? SubtitleTextSanitizer.stripSdhMarkers(run.text) : run.text
            guard !text.isEmpty else { continue }
            let color: UIColor
            if let c = run.color {
                color = UIColor(
                    red: CGFloat(c.r) / 255.0,
                    green: CGFloat(c.g) / 255.0,
                    blue: CGFloat(c.b) / 255.0,
                    alpha: authorStyle ? 1.0 : style.textColor.cgColor.alpha
                )
            } else {
                color = authorStyle ? .white : style.textColor
            }
            let attrs = baseTextAttributes(
                color: color,
                fontName: authorStyle ? run.fontName : nil,
                pointSize: resolvedPointSize(runFontSize: authorStyle ? run.fontSize : nil),
                bold: authorStyle ? run.isBold : (style.bold || run.isBold),
                italic: run.isItalic,
                underlined: run.isUnderlined,
                struckThrough: run.isStruckThrough,
                alignment: alignment
            )
            output.append(NSAttributedString(string: text, attributes: attrs))
        }
        return output
    }

    private func combinedPlainText(from cues: [SubtitleCue]) -> String {
        var lines: [String] = []
        for cue in cues {
            switch cue.body {
            case .text(let raw):
                let cleaned = SubtitleTextSanitizer.sanitize(raw, stripSdh: style.stripSdh)
                if !cleaned.isEmpty { lines.append(cleaned) }
            case .richText(let runs):
                let joined = runs
                    .map { style.stripSdh ? SubtitleTextSanitizer.stripSdhMarkers($0.text) : $0.text }
                    .joined()
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                if !joined.isEmpty { lines.append(joined) }
            case .image:
                break
            }
        }
        return lines.joined(separator: "\n")
    }

    private func combinedAssText(from cues: [SubtitleCue]) -> String {
        var lines: [String] = []
        for cue in cues {
            switch cue.body {
            case .text(let raw):
                let cleaned = SubtitleTextSanitizer.sanitize(raw, stripSdh: style.stripSdh)
                if !cleaned.isEmpty {
                    lines.append(alignmentPrefix(for: cue.placement) + cleaned)
                }
            case .richText(let runs):
                var buffer = ""
                for run in runs {
                    let piece = style.stripSdh ? SubtitleTextSanitizer.stripSdhMarkers(run.text) : run.text
                    guard !piece.isEmpty else { continue }
                    if run.isItalic { buffer += "{\\i1}" }
                    if run.isBold { buffer += "{\\b1}" }
                    if run.isUnderlined { buffer += "{\\u1}" }
                    if let c = run.color {
                        buffer += String(format: "{\\c&H%02X%02X%02X&}", c.b, c.g, c.r)
                    }
                    buffer += piece
                    if run.color != nil { buffer += "{\\c}" }
                    if run.isUnderlined { buffer += "{\\u0}" }
                    if run.isBold { buffer += "{\\b0}" }
                    if run.isItalic { buffer += "{\\i0}" }
                }
                let trimmed = buffer.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmed.isEmpty {
                    lines.append(alignmentPrefix(for: cue.placement) + trimmed)
                }
            case .image:
                break
            }
        }
        return lines.joined(separator: "\n")
    }

    private func alignmentPrefix(for placement: SubtitleTextPlacement?) -> String {
        guard let alignment = placement?.alignment, (1...9).contains(alignment), alignment != 2 else {
            return ""
        }
        return "{\\an\(alignment)}"
    }
}

// MARK: - Thread-safe CoreText / CoreGraphics PiP subtitle renderer

/// Invoked synchronously on AetherEngine's video render thread during PiP via
/// `engine.subtitleFrameOverlayProvider`. Never touches `@MainActor` or UIKit views.
final class AetherPiPSubtitleRenderer: @unchecked Sendable {
    private let lock = NSLock()
    private var cues: [SubtitleCue] = []
    private var style = SubtitleStyleSnapshot(AetherSubtitleStyle())
    private var delaySeconds: Double = 0.0
    private var lastCacheKey: String?

    func updateState(cues: [SubtitleCue], style: AetherSubtitleStyle, delaySeconds: Double) {
        let snapshot = SubtitleStyleSnapshot(style)
        lock.lock()
        self.cues = cues
        self.style = snapshot
        self.delaySeconds = delaySeconds
        self.lastCacheKey = nil
        lock.unlock()
    }

    func clear() {
        lock.lock()
        cues = []
        lastCacheKey = nil
        lock.unlock()
    }

    func renderOverlay(
        ptsSeconds: Double,
        frameSize: CGSize,
        hasCachedOverlay: Bool
    ) -> SubtitleFrameOverlayResult {
        let width = Int(frameSize.width.rounded())
        let height = Int(frameSize.height.rounded())
        guard width > 0, height > 0 else { return .none }

        lock.lock()
        let currentCues = cues
        let currentStyle = style
        let currentDelay = delaySeconds
        let previousKey = lastCacheKey
        lock.unlock()

        let active = SubtitleTextSanitizer.activeCues(in: currentCues, at: ptsSeconds - currentDelay)
        guard !active.isEmpty else {
            lock.lock()
            lastCacheKey = nil
            lock.unlock()
            return .none
        }

        let cacheKey = "\(width)x\(height)|" + active.map { "\($0.id)" }.joined(separator: ",")
            + "|\(currentStyle.fontSize)|\(currentStyle.subPos)|\(currentStyle.outlineBlur)|\(currentStyle.customizeAss)|\(currentStyle.assScale)|\(currentStyle.isAssTrack)"
        if hasCachedOverlay && previousKey == cacheKey {
            return .unchanged
        }

        guard let rendered = drawOverlay(
            cues: active,
            style: currentStyle,
            width: width,
            height: height
        ) else {
            return .none
        }

        lock.lock()
        lastCacheKey = cacheKey
        lock.unlock()
        return .image(rendered)
    }

    private func drawOverlay(
        cues: [SubtitleCue],
        style: SubtitleStyleSnapshot,
        width: Int,
        height: Int
    ) -> CGImage? {
        let w = CGFloat(width)
        let h = CGFloat(height)
        guard let ctx = CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else {
            return nil
        }
        ctx.clear(CGRect(x: 0, y: 0, width: w, height: h))
        ctx.setShouldAntialias(true)
        ctx.setAllowsAntialiasing(true)
        ctx.textMatrix = .identity

        var slotted: [Int: [NSAttributedString]] = [:]
        var positioned: [(attr: NSAttributedString, pos: CGPoint, alignment: Int)] = []

        for cue in cues {
            let numpad = SubtitleTextSanitizer.normalizedAlignment(for: cue.placement)
            let alignment = SubtitleTextSanitizer.textAlignment(for: numpad)
            let explicitPos = SubtitleTextSanitizer.validNormalizedPosition(for: cue.placement)

            switch cue.body {
            case .image(let img):
                // CGContext origin is bottom-left (y upward), while SubtitleImage.position has y from top.
                let norm = img.position
                let rect = CGRect(
                    x: norm.origin.x * w,
                    y: h - (norm.origin.y + norm.size.height) * h,
                    width: max(1.0, norm.size.width * w),
                    height: max(1.0, norm.size.height * h)
                )
                ctx.draw(img.cgImage, in: rect)

            case .text(let raw):
                let cleaned = SubtitleTextSanitizer.sanitize(raw, stripSdh: style.stripSdh)
                guard !cleaned.isEmpty else { continue }
                let attr = makeAttributedString(text: cleaned, style: style, frameHeight: h, alignment: alignment)
                if let explicitPos {
                    positioned.append((attr, explicitPos, numpad))
                } else {
                    slotted[numpad, default: []].append(attr)
                }

            case .richText(let runs):
                let attr = makeAttributedString(runs: runs, style: style, frameHeight: h, alignment: alignment)
                guard attr.length > 0 else { continue }
                if let explicitPos {
                    positioned.append((attr, explicitPos, numpad))
                } else {
                    slotted[numpad, default: []].append(attr)
                }
            }
        }

        let horizontalInset = max(16.0, w * 0.06)
        let maxTextWidth = max(40.0, w - horizontalInset * 2.0)
        let bottomRatio = SubtitleTextSanitizer.effectiveBottomRatio(
            styleSubPos: style.subPos,
            usesAuthorAssStyle: style.usesAuthorAssStyle,
            assScale: style.assScale
        )
        let bottomInset = max(18.0, h * bottomRatio)
        let topInset = max(18.0, h * 0.06)
        let frameScale = max(0.7, h / 430.0)

        for numpad in 1...9 {
            guard let parts = slotted[numpad], !parts.isEmpty else { continue }
            let joined = joinAttributed(parts)
            drawTextBlock(joined, in: ctx, style: style, maxWidth: maxTextWidth, frameHeight: h, frameScale: frameScale) { boxSize in
                let x: CGFloat
                switch numpad {
                case 1, 4, 7: x = horizontalInset
                case 3, 6, 9: x = w - horizontalInset - boxSize.width
                default: x = (w - boxSize.width) * 0.5
                }
                // CGContext y points upward: bottom = low y, top = high y.
                let y: CGFloat
                switch numpad {
                case 7, 8, 9: y = max(bottomInset, h - topInset - boxSize.height)
                case 4, 5, 6: y = (h - boxSize.height) * 0.5
                default: y = min(h - topInset - boxSize.height, bottomInset)
                }
                return CGRect(x: x, y: max(0, y), width: boxSize.width, height: boxSize.height)
            }
        }

        for item in positioned {
            drawTextBlock(item.attr, in: ctx, style: style, maxWidth: maxTextWidth, frameHeight: h, frameScale: frameScale) { boxSize in
                let anchorX = item.pos.x * w
                let anchorY = h - item.pos.y * h
                let rawX: CGFloat
                switch item.alignment {
                case 1, 4, 7: rawX = anchorX
                case 3, 6, 9: rawX = anchorX - boxSize.width
                default: rawX = anchorX - boxSize.width * 0.5
                }
                let rawY: CGFloat
                switch item.alignment {
                case 7, 8, 9: rawY = anchorY - boxSize.height
                case 4, 5, 6: rawY = anchorY - boxSize.height * 0.5
                default: rawY = anchorY
                }
                let maxX: CGFloat = max(0, w - boxSize.width)
                let maxY: CGFloat = max(0, h - boxSize.height)
                let clampedX: CGFloat = max(0, min(maxX, rawX))
                let clampedY: CGFloat = max(0, min(maxY, rawY))
                return CGRect(x: clampedX, y: clampedY, width: boxSize.width, height: boxSize.height)
            }
        }

        return ctx.makeImage()
    }

    private func joinAttributed(_ parts: [NSAttributedString]) -> NSAttributedString {
        if parts.count == 1 { return parts[0] }
        let out = NSMutableAttributedString()
        for (idx, part) in parts.enumerated() {
            if idx > 0 { out.append(NSAttributedString(string: "\n")) }
            out.append(part)
        }
        return out
    }

    private func drawTextBlock(
        _ attributed: NSAttributedString,
        in ctx: CGContext,
        style: SubtitleStyleSnapshot,
        maxWidth: CGFloat,
        frameHeight: CGFloat,
        frameScale: CGFloat,
        frameForSize: (CGSize) -> CGRect
    ) {
        let hasBackground = !style.usesAuthorAssStyle && style.backgroundColor.a > 0.01
        let padX: CGFloat = (hasBackground ? 12.0 : 4.0) * frameScale
        let padY: CGFloat = (hasBackground ? 6.0 : 2.0) * frameScale
        let innerMaxWidth = max(20.0, maxWidth - padX * 2.0)

        let framesetter = CTFramesetterCreateWithAttributedString(attributed)
        let suggested = CTFramesetterSuggestFrameSizeWithConstraints(
            framesetter,
            CFRange(location: 0, length: attributed.length),
            nil,
            CGSize(width: innerMaxWidth, height: frameHeight * 0.45),
            nil
        )
        let boxSize = CGSize(
            width: min(maxWidth, ceil(suggested.width) + padX * 2.0),
            height: min(frameHeight * 0.45, ceil(suggested.height) + padY * 2.0)
        )
        let boxRect = frameForSize(boxSize)

        if hasBackground {
            ctx.saveGState()
            let path = CGPath(roundedRect: boxRect, cornerWidth: 6.0 * frameScale, cornerHeight: 6.0 * frameScale, transform: nil)
            ctx.setFillColor(style.backgroundColor.cgColor)
            ctx.addPath(path)
            ctx.fillPath()
            ctx.restoreGState()
        }

        let textRect = boxRect.insetBy(dx: padX, dy: padY)
        let framePath = CGPath(rect: textRect, transform: nil)
        let frame = CTFramesetterCreateFrame(framesetter, CFRange(location: 0, length: attributed.length), framePath, nil)

        ctx.saveGState()
        if style.outlineBlur > 0 {
            let blurColor = CGColor(
                srgbRed: style.outlineColor.r,
                green: style.outlineColor.g,
                blue: style.outlineColor.b,
                alpha: 0.95
            )
            ctx.setShadow(offset: .zero, blur: CGFloat(min(20, style.outlineBlur)) * 1.6 * frameScale, color: blurColor)
        } else {
            let shadowColor = CGColor(srgbRed: 0, green: 0, blue: 0, alpha: 0.85)
            ctx.setShadow(offset: CGSize(width: 0, height: -1.5 * frameScale), blur: 3.0 * frameScale, color: shadowColor)
        }
        CTFrameDraw(frame, ctx)
        ctx.restoreGState()
    }

    private func resolvedPointSize(style: SubtitleStyleSnapshot, frameHeight: CGFloat, runFontSize: Int? = nil) -> CGFloat {
        let scale = max(0.85, frameHeight / 430.0)
        if style.usesAuthorAssStyle {
            if let runFontSize, runFontSize > 0 {
                let base = max(12.0, min(52.0, CGFloat(runFontSize) * 0.55))
                return round(base * scale * style.assScale)
            }
            let base = max(14.0, min(46.0, style.fontSize / 2.6))
            return round(base * scale * style.assScale)
        }
        let base = max(14.0, min(46.0, style.fontSize / 2.6))
        return round(base * scale)
    }

    private func makeCTFont(fontName: String?, bold: Bool, italic: Bool, size: CGFloat) -> CTFont {
        var traits: CTFontSymbolicTraits = []
        if bold { traits.insert(.boldTrait) }
        if italic { traits.insert(.italicTrait) }

        if let fontName = fontName?.trimmingCharacters(in: .whitespacesAndNewlines), !fontName.isEmpty {
            let custom = CTFontCreateWithName(fontName as CFString, size, nil)
            if !traits.isEmpty, let withTraits = CTFontCreateCopyWithSymbolicTraits(custom, size, nil, traits, traits) {
                return withTraits
            }
            return custom
        }

        let base = CTFontCreateUIFontForLanguage(.system, size, nil) ?? CTFontCreateWithName("HelveticaNeue" as CFString, size, nil)
        if !traits.isEmpty, let withTraits = CTFontCreateCopyWithSymbolicTraits(base, size, nil, traits, traits) {
            return withTraits
        }
        return base
    }

    private func coreTextAttributes(
        style: SubtitleStyleSnapshot,
        color: CGColor,
        fontName: String?,
        pointSize: CGFloat,
        bold: Bool,
        italic: Bool,
        underlined: Bool,
        alignment: NSTextAlignment
    ) -> [NSAttributedString.Key: Any] {
        var ctAlignment: CTTextAlignment = .center
        switch alignment {
        case .left: ctAlignment = .left
        case .right: ctAlignment = .right
        default: ctAlignment = .center
        }
        var lineSpacing: CGFloat = max(2.0, pointSize * 0.1)
        let paragraph = withUnsafeBytes(of: &ctAlignment) { alignBytes in
            withUnsafeBytes(of: &lineSpacing) { spaceBytes in
                let settings = [
                    CTParagraphStyleSetting(spec: .alignment, valueSize: MemoryLayout<CTTextAlignment>.size, value: alignBytes.baseAddress!),
                    CTParagraphStyleSetting(spec: .lineSpacingAdjustment, valueSize: MemoryLayout<CGFloat>.size, value: spaceBytes.baseAddress!),
                ]
                return CTParagraphStyleCreate(settings, settings.count)
            }
        }

        var attrs: [NSAttributedString.Key: Any] = [
            NSAttributedString.Key(kCTFontAttributeName as String): makeCTFont(fontName: fontName, bold: bold, italic: italic, size: pointSize),
            NSAttributedString.Key(kCTForegroundColorAttributeName as String): color,
            NSAttributedString.Key(kCTParagraphStyleAttributeName as String): paragraph,
        ]
        let effectiveOutline = style.usesAuthorAssStyle ? max(1.5, style.outlineSize) : style.outlineSize
        if effectiveOutline > 0.01 {
            attrs[NSAttributedString.Key(kCTStrokeColorAttributeName as String)] = style.outlineColor.cgColor
            attrs[NSAttributedString.Key(kCTStrokeWidthAttributeName as String)] = -max(1.5, min(8.0, effectiveOutline * 2.2))
        }
        if underlined {
            attrs[NSAttributedString.Key(kCTUnderlineStyleAttributeName as String)] = CTUnderlineStyle.single.rawValue
        }
        return attrs
    }

    private func makeAttributedString(
        text: String,
        style: SubtitleStyleSnapshot,
        frameHeight: CGFloat,
        alignment: NSTextAlignment
    ) -> NSAttributedString {
        let color = style.usesAuthorAssStyle ? CGColor(srgbRed: 1, green: 1, blue: 1, alpha: 1) : style.textColor.cgColor
        return NSAttributedString(
            string: text,
            attributes: coreTextAttributes(
                style: style,
                color: color,
                fontName: nil,
                pointSize: resolvedPointSize(style: style, frameHeight: frameHeight),
                bold: style.usesAuthorAssStyle ? false : style.bold,
                italic: false,
                underlined: false,
                alignment: alignment
            )
        )
    }

    private func makeAttributedString(
        runs: [SubtitleTextRun],
        style: SubtitleStyleSnapshot,
        frameHeight: CGFloat,
        alignment: NSTextAlignment
    ) -> NSAttributedString {
        let out = NSMutableAttributedString()
        let authorStyle = style.usesAuthorAssStyle
        for run in runs {
            let text = style.stripSdh ? SubtitleTextSanitizer.stripSdhMarkers(run.text) : run.text
            guard !text.isEmpty else { continue }
            let color: CGColor
            if let c = run.color {
                color = CGColor(
                    srgbRed: CGFloat(c.r) / 255.0,
                    green: CGFloat(c.g) / 255.0,
                    blue: CGFloat(c.b) / 255.0,
                    alpha: authorStyle ? 1.0 : style.textColor.a
                )
            } else {
                color = authorStyle ? CGColor(srgbRed: 1, green: 1, blue: 1, alpha: 1) : style.textColor.cgColor
            }
            let attrs = coreTextAttributes(
                style: style,
                color: color,
                fontName: authorStyle ? run.fontName : nil,
                pointSize: resolvedPointSize(style: style, frameHeight: frameHeight, runFontSize: authorStyle ? run.fontSize : nil),
                bold: authorStyle ? run.isBold : (style.bold || run.isBold),
                italic: run.isItalic,
                underlined: run.isUnderlined,
                alignment: alignment
            )
            out.append(NSAttributedString(string: text, attributes: attrs))
        }
        return out
    }
}

@MainActor
private final class SubtitleTextBoxView: UIView {
    let label = UILabel()
    var contentInsets: UIEdgeInsets = .zero {
        didSet { setNeedsLayout() }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        clipsToBounds = true
        label.numberOfLines = 0
        label.textAlignment = .center
        label.backgroundColor = .clear
        label.isUserInteractionEnabled = false
        addSubview(label)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        label.frame = bounds.inset(by: contentInsets)
    }
}

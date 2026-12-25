// Small pieces the viewfinder and the review share: chips, labelled
// sliders, the process and filter rows, the paper strip, the plate's
// lamp bars, the histogram.
import MimizanCore
import SwiftUI
import UIKit

extension Color {
    static let settingInk = Color(red: 239 / 255, green: 64 / 255, blue: 53 / 255)
}

struct Chip: View {
    let label: String
    let selected: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(label)
                .font(.footnote.weight(.medium))
                .foregroundStyle(selected ? .white : Color(white: 0.65))
                .padding(.horizontal, 8)
                .frame(minWidth: 44, minHeight: 44)
                .overlay(alignment: .bottom) {
                    if selected {
                        Rectangle().fill(Color.settingInk).frame(width: 16, height: 2).padding(.bottom, 6)
                    }
                }
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

struct LabeledSlider: View {
    let label: String
    @Binding var value: Double
    var range: ClosedRange<Double> = 0...1

    var body: some View {
        HStack(spacing: 8) {
            Text(label)
                .font(.caption.monospaced())
                .frame(width: 96, alignment: .leading)
            Slider(value: $value, in: range)
                .tint(.white)
                .accessibilityLabel(label)
        }
    }
}

/// A shot, out of `modes`: JPEG, Developer, or Raw under a paper finder;
/// Developer or Raw where the finder is the camera's picture.
struct ShotRow: View {
    let mode: ShotMode
    let modes: [ShotMode]
    let onMode: (ShotMode) -> Void

    var body: some View {
        HStack(spacing: 6) {
            Text("A shot")
            Spacer(minLength: 8)
            ForEach(modes, id: \.self) { m in
                Chip(label: m.label, selected: mode == m) { onMode(m) }
            }
        }
    }
}

/// Separation or AMaZE: how a new frame is made. Separation is the standing one.
struct DemosaicRow: View {
    let mode: Demosaic
    let onMode: (Demosaic) -> Void

    var body: some View {
        HStack(spacing: 6) {
            Text("Reading")
            Spacer(minLength: 8)
            ForEach(Demosaic.all, id: \.self) { m in
                Chip(label: m.label, selected: mode == m) { onMode(m) }
            }
        }
    }
}

/// Peak's mode out of `modes`: Off and Auto for the standing Peak in the
/// settings, Custom too in the developer, where its two sliders follow.
struct PeakRow: View {
    let mode: PeakMode
    let modes: [PeakMode]
    let onMode: (PeakMode) -> Void

    var body: some View {
        HStack(spacing: 6) {
            Text("Peak")
            Spacer(minLength: 8)
            ForEach(modes, id: \.self) { m in
                Chip(label: m.label, selected: mode == m) { onMode(m) }
            }
        }
    }
}

/// The process and the filter are separate targets. The camera's own
/// preview (including Quick shutter) only shows the process.
struct ProcessChoice: View {
    let plate: Bool
    let filter: String?
    let expanded: Bool
    let onProcess: (Process) -> Void
    let onFilters: () -> Void

    var body: some View {
        HStack(spacing: 0) {
            Button { onProcess(plate ? .mono : .plate) } label: {
                HStack(spacing: 7) {
                    Circle().fill(Color.settingInk).frame(width: 5, height: 5)
                    Text(plate ? "COLOR" : "MONO").tracking(1.1)
                }
                .font(.system(size: 13, weight: .semibold))
                .padding(.horizontal, 7)
                .frame(height: 48)
                .contentShape(Rectangle())
            }
            .accessibilityLabel(plate ? "Color" : "Mono")
            .accessibilityHint(plate ? "Switch to Mono" : "Switch to Color")
            .fixedSize()
            if let filter {
                Text("/").foregroundStyle(.gray).accessibilityHidden(true)
                Button(action: onFilters) {
                    HStack(spacing: 5) {
                        Text(filter).lineLimit(1).minimumScaleFactor(0.7)
                        Image(systemName: expanded ? "chevron.up" : "chevron.down")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(Color(white: 0.7))
                    }
                    .padding(.horizontal, 7)
                    .frame(minWidth: 44, minHeight: 48)
                    .contentShape(Rectangle())
                }
                .accessibilityLabel(plate ? "Filters and lamps" : "Filters")
                .accessibilityValue("\(filter), \(expanded ? "expanded" : "collapsed")")
            }
        }
        .font(.system(size: 14, weight: .medium))
        .foregroundStyle(.white)
        .buttonStyle(.plain)
    }
}

/// Keep the double-tap memories here, outside the conditional rows, so
/// closing the panel or switching process never discards a lamp setting.
struct FilterPanel: View {
    let expanded: Bool
    let plate: Bool
    let filter: Filter
    let plateFilters: PlateFilters
    let hasMatrix: Bool
    let lamps: Lamps
    let onFilter: (Filter) -> Void
    let onPlateFilters: (PlateFilters) -> Void
    let onLamps: (Double, Double) -> Void
    @State private var rememberedRed: Double?
    @State private var rememberedBlue: Double?

    var body: some View {
        if expanded {
            VStack(spacing: FilterStrip.gap) {
                if plate {
                    FilterStrip.plate(selected: plateFilters, hasMatrix: hasMatrix, onSelect: onPlateFilters)
                    LampStrip(red: lamps.red, blue: lamps.blue, onBoth: onLamps,
                              rememberedRed: $rememberedRed, rememberedBlue: $rememberedBlue)
                } else {
                    FilterStrip.mono(selected: filter, onSelect: onFilter)
                }
            }
            .padding(.bottom, FilterStrip.gap)
        }
    }
}

/// Where the fields of a filter row stand, in points from the row's
/// left edge. Twin of the Android `FilterFields` and of the desktop's
/// strip.
enum FilterFields {
    /// `words.count + 1` edges from 0 to `width`. Equal fields while the
    /// widest word has its room (`pad` round it) in one; else every field
    /// its own word, the room left over shared out evenly. A row too
    /// narrow for its words takes the same share off every one.
    static func edges(width: CGFloat, words: [CGFloat], pad: CGFloat) -> [CGFloat] {
        let n = max(words.count, 1)
        let widest = words.max() ?? 0
        let sum = words.reduce(0, +)
        let equal = (widest + pad) * CGFloat(n) <= width
        var edges: [CGFloat] = [0]
        for k in 0..<n {
            let word = k < words.count ? words[k] : 0
            let field: CGFloat
            if equal {
                field = width / CGFloat(n)
            } else if sum <= width {
                field = word + (width - sum) / CGFloat(n)
            } else {
                field = word * width / sum
            }
            edges.append(edges[k] + field)
        }
        edges[n] = width
        return edges
    }

    /// The field under `x`; a finger drawn past an end stays in the last field.
    static func index(_ edges: [CGFloat], at x: CGFloat) -> Int {
        let n = edges.count - 1
        var i = 0
        while i < n - 1 && x >= edges[i + 1] { i += 1 }
        return i
    }
}

/// The taking filters as a row over the paper strip, one type size
/// whichever process stands: in Mono the seven glasses (Pan and the six
/// Wratten numbers), in Color the ways to the plate. The width is shared
/// in equal fields while the widest word has its room in one; else every
/// field is as wide as its word, the room left over shared out evenly
/// (`FilterFields`). The chosen one is written in its own colour — the
/// glass in front of the lens, read without reading — with a line under
/// it that slides over on a change; the others grey. A tap chooses, a
/// finger drawn along the row scrubs through them with the picture
/// following. A field that cannot be used as it stands (Camera without
/// the lens's matrix yet) is dimmed, and still answers: the fallback
/// shows what it is. `selected` is nil where the choice stands in
/// another row: then no word is lit and there is no line.
struct FilterStrip: View {
    let labels: [String]
    let inks: [Color]
    let selected: Int?
    var dimmed: Set<Int> = []
    let onSelect: (Int) -> Void

    static func mono(selected: Filter, onSelect: @escaping (Filter) -> Void) -> FilterStrip {
        FilterStrip(
            labels: Filter.all.map(Format.filterShort), inks: Filter.all.map(FilterStrip.ink),
            selected: Filter.all.firstIndex(of: selected) ?? 0,
            onSelect: { onSelect(Filter.all[$0]) }
        )
    }

    /// The ways to the plate as two rows, one choice between them: over,
    /// the three sets of taking filters; under, the five looks. A look
    /// stands on the camera's matrix as Camera does, so without one all
    /// six are dimmed and give the channels.
    static func plate(selected: PlateFilters, hasMatrix: Bool, onSelect: @escaping (PlateFilters) -> Void) -> some View {
        VStack(spacing: FilterStrip.rowGap) {
            ForEach([PlateFilters.sets, PlateFilters.looks], id: \.self) { row in
                FilterStrip(
                    labels: row.map(Format.plateFilters), inks: row.map { _ in .white },
                    selected: row.firstIndex(of: selected),
                    dimmed: hasMatrix ? [] : Set(row.indices.filter { row[$0].needsMatrix }),
                    onSelect: { onSelect(row[$0]) }
                )
            }
        }
    }

    /// The room between the filter row and the paper strip under it.
    /// Both answer a finger drawn along them, and neither is as tall as
    /// a fingertip: with less room a drag meant for the strip, begun a
    /// little high, scrubbed through the filters. Twin of the Android
    /// `FilterStripGap`.
    static let gap: CGFloat = 20

    /// The room between the two rows of the plate: they are one choice,
    /// so they stand close, with enough between them that a tap meets
    /// its row. Twin of the Android `FilterRowGap`.
    static let rowGap: CGFloat = 6

    /// The room a word has round it in a field, both sides together.
    static let fieldPad: CGFloat = 8

    /// A label's width as the row writes it: the caption size as the
    /// reader has set it, semibold.
    static func wordWidth(_ label: String) -> CGFloat {
        let size = UIFont.preferredFont(forTextStyle: .caption1).pointSize
        let font = UIFont.systemFont(ofSize: size, weight: .semibold)
        return ceil((label as NSString).size(withAttributes: [.font: font]).width)
    }

    /// The glass's own colour, as it looks held up to the light.
    static func ink(_ f: Filter) -> Color {
        switch f {
        case .none: return .white
        case .yellow8: return Color(red: 1.0, green: 0.85, blue: 0.2)
        case .yellowGreen11: return Color(red: 0.75, green: 0.9, blue: 0.25)
        case .orange16: return Color(red: 1.0, green: 0.6, blue: 0.2)
        case .red25: return Color(red: 1.0, green: 0.32, blue: 0.26)
        case .green58: return Color(red: 0.3, green: 0.85, blue: 0.4)
        case .blue47: return Color(red: 0.4, green: 0.58, blue: 1.0)
        }
    }

    var body: some View {
        GeometryReader { g in
            let edges = FilterFields.edges(width: g.size.width, words: labels.map(FilterStrip.wordWidth), pad: FilterStrip.fieldPad)
            ZStack(alignment: .bottomLeading) {
                HStack(spacing: 0) {
                    ForEach(labels.indices, id: \.self) { i in
                        Text(labels[i])
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                            .minimumScaleFactor(0.7)
                            .foregroundStyle(i == selected ? inks[i] : Color.gray.opacity(dimmed.contains(i) ? 0.4 : 0.8))
                            .frame(width: edges[i + 1] - edges[i], height: g.size.height)
                            .contentShape(Rectangle())
                            .onTapGesture { onSelect(i) }
                    }
                }
                if let selected, labels.indices.contains(selected) {
                    let w = edges[selected + 1] - edges[selected]
                    Rectangle()
                        .fill(inks[min(selected, inks.count - 1)])
                        .frame(width: w * 0.6, height: 2)
                        .offset(x: edges[selected] + w * 0.2)
                        .animation(.easeOut(duration: 0.15), value: selected)
                }
            }
            .highPriorityGesture(
                DragGesture(minimumDistance: 8)
                    .onChanged { v in
                        let i = FilterFields.index(edges, at: v.location.x)
                        if i != selected { onSelect(i) }
                    }
            )
        }
        .frame(height: 26)
    }
}

/// The paper as one strip. It is drawn from the core's own paper table
/// (`paperLut` for the standing soft and hard exposures) over the scene,
/// a zone to the stop, from five stops under the grey card to the clip
/// two and a half above it, where the negative ends (`linearAt`): the
/// strip is the print of a grey wedge, every slice a grey of its own,
/// and what it shows is what the paper does to the picture. The ticks
/// are the zones; the card stands at the mark, two thirds along. One
/// finger drags the exposure: both exposures move by the same stops
/// (`shiftGrade`), the ramp slides under the mark, the
/// width of the strip is three stops. Two fingers spread the grade: the
/// ramp widens (softer) or closes (harder) round the print's mid-grey,
/// which stays where it is, as when one speed-matched filter is changed
/// for another (`Prefs.graded`, the core's step, two stops of hard light
/// over soft to the doubling). The grade stops at 00 and at 5; a pair
/// from before that lies beyond an end stays there and comes back on a
/// step inwards. Both gestures together are allowed. A double tap
/// is the base print; a second double tap on a strip already there
/// brings the pair back. Behind it are the same two numbers as ever,
/// soft and hard, and the print is the same. White at the base print,
/// red away from it. With a `plate` the slices are the greys the
/// colour picture shows: the paper as the plate's file holds it
/// (`plateLut`, a plate in sRGB on the sRGB curve).
struct PaperStrip: View {
    let soft: Double
    let hard: Double
    /// The plate's primaries while the plate is on; nil is the monochrome negative.
    var plate: PlateSpace? = nil
    let onBoth: (Double, Double) -> Void
    /// The pair as a drag began; the grade as a spread began, in
    /// twelfths. Each gesture its own, since both may run at once and
    /// end apart.
    @State private var origin: (Double, Double)?
    @State private var pinchBase: Int?
    @State private var remembered: (Double, Double)?

    /// Linear value of the grey card: the core's `zone::GRAY_CARD`.
    static let greyCard: Double = 0.18
    /// Stops of the scene the strip shows under the grey card.
    static let below: Double = 5
    /// Stops of the scene over the grey card: up to the clip, linear 1, where the negative ends.
    static let above: Double = -log2(greyCard)
    private static let samples = 192

    /// Where a grey `stops` from the grey card stands, as a part of the
    /// strip's width. The card itself is at `fracOf(0)`, the mark.
    static func fracOf(_ stops: Double) -> Double { (stops + below) / (below + above) }

    /// Linear grey at `frac` of the strip's width: `below` stops under
    /// the grey card at the left edge, the clip at the right. Twin of
    /// the Android `GradeMath.stripLinearAt`.
    static func linearAt(_ frac: Double) -> Double {
        min(max(greyCard * pow(2, frac * (below + above) - below), 0), 1)
    }

    /// The whole stops from the grey card that lie inside the strip, the edges left out: the ticks.
    static var ticks: [Double] { Array(stride(from: 1 - below.rounded(.up), to: above, by: 1)) }

    var body: some View {
        let off = abs(soft) >= 1.0 / 24 || abs(hard) >= 1.0 / 24
        let lut = PaperStrip.table(soft: soft, hard: hard, plate: plate)
        GeometryReader { g in
            let width = max(g.size.width, 1)
            Canvas { ctx, size in
                // The ramp: each slice the paper's value for the linear grey
                // of its stop.
                let n = PaperStrip.samples
                let w = size.width / CGFloat(n)
                for i in 0..<n {
                    let linear = PaperStrip.linearAt((Double(i) + 0.5) / Double(n))
                    let v = Double(PaperStrip.value(lut, at: linear))
                    ctx.fill(Path(CGRect(x: CGFloat(i) * w, y: 0, width: w + 0.5, height: size.height)), with: .color(Color(white: v)))
                }
                // The zones, whole stops from the grey card, as ticks from the top edge.
                for stops in PaperStrip.ticks {
                    let x = size.width * CGFloat(PaperStrip.fracOf(stops))
                    ctx.fill(Path(CGRect(x: x - 0.5, y: 0, width: 1, height: size.height * 0.3)), with: .color(.gray.opacity(0.6)))
                }
                // The mark: the grey card's place, never moving.
                let mx = size.width * CGFloat(PaperStrip.fracOf(0))
                var mark = Path()
                mark.move(to: CGPoint(x: mx - 5, y: size.height))
                mark.addLine(to: CGPoint(x: mx + 5, y: size.height))
                mark.addLine(to: CGPoint(x: mx, y: size.height - 7))
                mark.closeSubpath()
                ctx.fill(mark, with: .color(off ? .settingInk : .white))
            }
            .clipShape(RoundedRectangle(cornerRadius: 2))
            .overlay(RoundedRectangle(cornerRadius: 2).strokeBorder(Color.white.opacity(0.35), lineWidth: 1))
            .contentShape(Rectangle())
            .onTapGesture(count: 2) {
                if off {
                    remembered = (soft, hard)
                    onBoth(0, 0)
                } else if let r = remembered {
                    onBoth(r.0, r.1)
                }
            }
            .highPriorityGesture(
                DragGesture(minimumDistance: 4)
                    .onChanged { v in
                        let base = origin ?? (soft, hard)
                        if origin == nil { origin = base }
                        let delta = -Double(v.translation.width) / Double(width) * Prefs.stopLimit
                        let pair = Prefs.shiftGrade(soft: base.0, hard: base.1, by: delta)
                        onBoth(pair.0, pair.1)
                    }
                    .onEnded { _ in origin = nil }
                    .simultaneously(with:
                        MagnificationGesture()
                            .onChanged { scale in
                                let now = Prefs.gradeTwelfths(soft: soft, hard: hard)
                                let base = pinchBase ?? now
                                if pinchBase == nil { pinchBase = base }
                                // Spreading the ramp is the softer paper. The
                                // grade the spread asks for counts from the
                                // grade it began with; the step to it is taken
                                // from the current pair, so a drag at the same
                                // time keeps its say.
                                let notches = base + Prefs.spreadNotches(Double(scale)) - now
                                guard notches != 0 else { return }
                                let g = Prefs.graded(soft: soft, hard: hard, by: notches)
                                // At an end of the grades the step is the pair itself.
                                if g.soft != soft || g.hard != hard { onBoth(g.soft, g.hard) }
                            }
                            .onEnded { _ in pinchBase = nil }
                    )
            )
        }
        .frame(height: 36)
    }

    /// The paper over linear grey for this pair, from the core; a straight
    /// line only if the core refuses (it does not, inside ±`stopLimit`).
    private static func table(soft: Double, hard: Double, plate: PlateSpace?) -> [Float] {
        let lut: [Float]?
        if let plate {
            lut = try? plateLut(soft: soft, hard: hard, n: 256, lamp: 0, space: plate)
        } else {
            lut = try? paperLut(soft: soft, hard: hard, n: 256)
        }
        return lut ?? (0...256).map { Float($0) / 256 }
    }

    /// The table read at `linear`, between entries.
    private static func value(_ lut: [Float], at linear: Double) -> Float {
        guard lut.count > 1 else { return Float(linear) }
        let x = linear * Double(lut.count - 1)
        let i = min(Int(x), lut.count - 2)
        let f = Float(x - Double(i))
        return lut[i] * (1 - f) + lut[i + 1] * f
    }
}

/// The plate's two lamps as one row above the paper strip, the red one
/// in the left half and the blue one in the right, with room between
/// them so a thumb meant for one does not start on the other. Each is a
/// dark bar that says nothing, as on the desktop: the mark at the middle
/// is zero, the handle stands on the stops the lamp is at (the bar is
/// ±`Prefs.lampLimit` wide), the letter at the left edge, in the lamp's
/// colour, says which lamp. What the lamp does to the colour is in the
/// picture.
///
/// A finger moves the lamp from where it stands: a tap moves nothing,
/// and a drag counts once it has left the dead zone, from the edge of
/// that zone. The finger's way is the paper strip's — the width of the
/// whole row is `Prefs.stopLimit` stops, whatever the half is wide — so
/// the handle follows more slowly than the finger and a twelfth of a
/// stop is a clear move, not a tremble. The lamp stops on twelfths. A
/// double tap is zero; a second one on a lamp already there brings it
/// back. White at zero, red away from it, like the paper strip. Twin
/// of the Android `LampStrip`.
struct LampStrip: View {
    let red: Double
    let blue: Double
    let onBoth: (Double, Double) -> Void
    @Binding var rememberedRed: Double?
    @Binding var rememberedBlue: Double?

    /// The room between the red and the blue bar.
    static let gap: CGFloat = 20

    var body: some View {
        GeometryReader { g in
            let stopPx = max(g.size.width, 1) / CGFloat(Prefs.stopLimit)
            HStack(spacing: LampStrip.gap) {
                LampBar(mark: "R", ink: FilterStrip.ink(.red25), value: red, stopPx: stopPx, remembered: $rememberedRed) { onBoth($0, blue) }
                LampBar(mark: "B", ink: FilterStrip.ink(.blue47), value: blue, stopPx: stopPx, remembered: $rememberedBlue) { onBoth(red, $0) }
            }
        }
        .frame(height: LampBar.height)
    }
}

/// One lamp: `value` stops, a finger's way of `stopPx` points to the stop.
private struct LampBar: View {
    let mark: String
    let ink: Color
    let value: Double
    let stopPx: CGFloat
    @Binding var remembered: Double?
    let onChange: (Double) -> Void
    /// The lamp as a drag began, and the side the finger left the dead zone on.
    @State private var origin: (value: Double, side: Double)?

    static let height: CGFloat = 32
    /// The dead zone: a finger that has moved less has not begun a drag.
    static let slop: CGFloat = 10

    var body: some View {
        let on = Prefs.lampOn(value)
        Canvas { ctx, size in
            // Zero: the mark at the middle, never moving.
            let mx = size.width / 2
            var zero = Path()
            zero.move(to: CGPoint(x: mx - 5, y: size.height))
            zero.addLine(to: CGPoint(x: mx + 5, y: size.height))
            zero.addLine(to: CGPoint(x: mx, y: size.height - 7))
            zero.closeSubpath()
            ctx.fill(zero, with: .color(.white))
            // The handle: where the lamp stands.
            let frac = min(max((value / Prefs.lampLimit + 1) / 2, 0), 1)
            let hx = size.width * CGFloat(frac)
            ctx.fill(Path(CGRect(x: hx - 1, y: 0, width: 2, height: size.height)), with: .color(on ? Color.settingInk : Color.white))
        }
        .background(Color(white: 0.1))
        .overlay(alignment: .leading) {
            Text(mark)
                .font(.caption.weight(.semibold))
                .foregroundStyle(ink)
                .padding(.leading, 8)
        }
        .clipShape(RoundedRectangle(cornerRadius: 2))
        .overlay(RoundedRectangle(cornerRadius: 2).strokeBorder(Color.white.opacity(0.35), lineWidth: 1))
        .frame(maxWidth: .infinity)
        .frame(height: LampBar.height)
        .contentShape(Rectangle())
        .onTapGesture(count: 2) {
            let tap = Prefs.lampDoubleTap(rest: value, remembered: remembered)
            remembered = tap.remembered
            if tap.now != value { onChange(tap.now) }
        }
        .highPriorityGesture(
            DragGesture(minimumDistance: LampBar.slop)
                .onChanged { v in
                    // From the lamp as the drag began, by the finger's way
                    // past the dead zone. The zone is along the bar: a
                    // finger drawn up or down has not left it, however
                    // far it went.
                    let dx = Double(v.translation.width)
                    if origin == nil {
                        guard abs(dx) > Double(LampBar.slop) else { return }
                        origin = (value: value, side: dx < 0 ? -1.0 : 1.0)
                    }
                    guard let base = origin else { return }
                    let stops = Prefs.lampDragStops(dx: dx, side: base.side, slop: Double(LampBar.slop), stopPx: Double(stopPx))
                    let to = Prefs.shiftLamp(base.value, by: stops)
                    if to != value { onChange(to) }
                }
                .onEnded { _ in origin = nil }
        )
    }
}

struct ShutterButton: View {
    let enabled: Bool
    let action: () -> Void

    var body: some View {
        Circle()
            .fill(enabled ? Color.white : Color(white: 0.3))
            .padding(6)
            .background(Color.black, in: Circle())
            .overlay(Circle().strokeBorder(enabled ? Color.white : Color.gray, lineWidth: 2))
            .frame(width: 76, height: 76)
            .contentShape(Circle())
            // One recognition on contact, no second action on release.
            .onLongPressGesture(minimumDuration: 0, perform: action)
            .accessibilityLabel("Shutter")
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { action() }
            .disabled(!enabled)
    }
}

/// The luminance's histogram as bars; for a plate, `rgb` (three runs of
/// equal length, R then G then B) drawn as outlines over it.
struct HistogramView: View {
    let bins: [Float]
    var rgb: [Float] = []

    var body: some View {
        Canvas { ctx, size in
            guard !bins.isEmpty else { return }
            let w = size.width / CGFloat(bins.count)
            let alpha = rgb.isEmpty ? 0.85 : 0.45
            var bars = Path()
            for (i, v) in bins.enumerated() {
                let h = CGFloat(min(max(v, 0), 1)) * size.height
                bars.addRect(CGRect(x: CGFloat(i) * w, y: size.height - h, width: w, height: h))
            }
            ctx.fill(bars, with: .color(.white.opacity(alpha)))
            if rgb.count >= 3, rgb.count % 3 == 0 {
                let n = rgb.count / 3
                let step = size.width / CGFloat(n)
                let colours: [Color] = [Color(red: 1, green: 0.38, blue: 0.38), Color(red: 0.38, green: 1, blue: 0.38), Color(red: 0.44, green: 0.56, blue: 1)]
                for c in 0..<3 {
                    var p = Path()
                    for i in 0..<n {
                        let x = CGFloat(i) * step + step / 2
                        let y = size.height - CGFloat(min(max(rgb[c * n + i], 0), 1)) * size.height
                        if i == 0 { p.move(to: CGPoint(x: x, y: y)) } else { p.addLine(to: CGPoint(x: x, y: y)) }
                    }
                    ctx.stroke(p, with: .color(colours[c]), lineWidth: 1.5)
                }
            }
        }
        .padding(2)
        .background(Color.black.opacity(0.4), in: RoundedRectangle(cornerRadius: 4))
    }
}

/// A short notice at the bottom that goes away on its own.
struct Toast: ViewModifier {
    @Binding var message: String?
    var tint = Color(red: 0.25, green: 0.12, blue: 0.12)

    func body(content: Content) -> some View {
        content.overlay(alignment: .bottom) {
            if let m = message {
                Text(m)
                    .foregroundStyle(.white)
                    .padding(12)
                    .background(tint.opacity(0.85), in: RoundedRectangle(cornerRadius: 8))
                    .padding(.bottom, 120)
                    .task(id: m) {
                        try? await Task.sleep(for: .seconds(4))
                        if message == m { message = nil }
                    }
                    .transition(.opacity)
            }
        }
    }
}

extension View {
    func toast(_ message: Binding<String?>, tint: Color = Color(red: 0.25, green: 0.12, blue: 0.12)) -> some View {
        modifier(Toast(message: message, tint: tint))
    }
}

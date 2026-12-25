// The few settings that survive a restart. Same keys and defaults as the
// Android app's `Prefs.kt`.
import Foundation
import MimizanCore
import Observation

/// The darkroom's two processes: the monochrome negative, or the
/// three-colour plate (Prokudin-Gorsky's principle: three mixes of the
/// same separation, printed through the same paper into one RGB file).
enum Process: String {
    case mono = "MONO"
    case plate = "PLATE"
}

/// What a shot does. JPEG writes the picture and stays. Developer opens it. Raw keeps the frame.
enum ShotMode: String, CaseIterable {
    case jpeg = "JPEG"
    case developer = "DEVELOPER"
    case raw = "RAW"

    var label: String {
        switch self {
        case .jpeg: return "JPEG"
        case .developer: return "Developer"
        case .raw: return "Raw"
        }
    }
}

/// Peak on a print: off, the measurement of this negative, or a hand pair.
enum PeakMode: String, CaseIterable, Codable {
    case off = "OFF"
    case auto = "AUTO"
    case custom = "CUSTOM"

    var label: String {
        switch self {
        case .off: return "Off"
        case .auto: return "Auto"
        case .custom: return "Custom"
        }
    }

    /// The modes a standing Peak can be: a hand pair belongs to one negative, so Custom is the developer's alone.
    static let standing: [PeakMode] = [.off, .auto]
}

/// The paper's two exposures, in stops from the base print. Same file
/// shape as the Android `Grade`.
struct Grade: Equatable, Sendable {
    var soft: Double
    var hard: Double

    static let base = Grade(soft: 0, hard: 0)
}

/// Peak on a print. Off applies nothing. Auto is the measurement of the
/// negative it is applied to. Custom is `radius` and `amount` by hand;
/// the two are carried for the other modes too, so a return to Custom
/// finds the pair again. Same file shape as the Android `Peak`.
struct Peak: Equatable, Sendable {
    var mode: PeakMode
    var radius: Double
    var amount: Double

    /// The standing Peak of `mode`, with the pair a Custom print starts from when nothing was measured.
    static func standing(_ mode: PeakMode) -> Peak {
        Peak(mode: mode, radius: Prefs.peakLimits.radiusDefault, amount: 0)
    }

    /// Radius and amount the print uses. Auto without a measurement applies nothing.
    func applied(_ measured: PeakMeasured?) -> (radius: Double, amount: Double) {
        switch mode {
        case .off: return (radius, 0)
        case .auto: return (measured?.radius ?? radius, measured?.amount ?? 0)
        case .custom: return (radius, amount)
        }
    }
}

extension Peak: Codable {
    /// A missing or unknown field falls back to Auto, the default radius, no amount; the pair is clamped.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        mode = (try? c.decode(PeakMode.self, forKey: .mode)) ?? .auto
        radius = Prefs.clampPeakRadius((try? c.decode(Double.self, forKey: .radius)) ?? Prefs.peakLimits.radiusDefault)
        amount = Prefs.clampPeakAmount((try? c.decode(Double.self, forKey: .amount)) ?? 0)
    }
}

/// The projector's two lamps on a plate: stops of exposure added to the
/// red and the blue positive before the paper, green the reference (the
/// core's `Developed.setLamps`, the desktop's two lamp bars). Twelfths
/// of a stop inside the core's ±`lampLimit`. The monochrome negative
/// does not read them. Same file shape as the Android `Lamps`.
struct Lamps: Equatable, Sendable {
    var red: Double
    var blue: Double

    static let zero = Lamps(red: 0, blue: 0)
}

extension Lamps: Codable {
    /// A missing or damaged field is a lamp at zero; each is snapped and inside the limit.
    init(from decoder: Decoder) throws {
        guard let c = try? decoder.container(keyedBy: CodingKeys.self) else {
            self = .zero
            return
        }
        red = Prefs.snapLamp((try? c.decode(Double.self, forKey: .red)) ?? 0)
        blue = Prefs.snapLamp((try? c.decode(Double.self, forKey: .blue)) ?? 0)
    }
}

/// What one frame is printed with: the grade, Peak and the plate's two
/// lamps, the recipe beside the RAW. A new frame takes the standing ones
/// of the moment; the developer moves this frame's alone. Written to
/// `<name>.grade` by `RawCache` together with the frame's process and filter.
struct Print: Equatable, Sendable {
    var grade: Grade
    var peak: Peak
    var lamps: Lamps = .zero
}

@MainActor
@Observable
final class Prefs {
    private let store = UserDefaults.standard

    /// The standing grade: what the automatic JPEG prints and where a new
    /// frame starts. A frame's own grade, moved in the developer, lives
    /// with the frame (`RawCache`), not here.
    var grade: Grade { Grade(soft: soft, hard: hard) }
    /// Soft-pass time in stops from the base exposure.
    private(set) var soft: Double
    /// Hard-pass time in stops from the base exposure.
    private(set) var hard: Double
    /// The standing Peak, Off or Auto: what a new frame starts with and
    /// the automatic JPEG applies. Auto measures each negative. A hand
    /// pair is set in the developer and lives with the frame. Auto on a
    /// fresh install.
    private(set) var peakMode: PeakMode
    /// The standing lamps of the plate, red and blue, in stops: what the
    /// paper finder shows in Color, what the automatic JPEG of a plate is
    /// printed with, and where a new frame starts. A frame's own pair,
    /// moved in the developer, lives with the frame. Both at zero on a
    /// fresh install.
    var lamps: Lamps { Lamps(red: lampRed, blue: lampBlue) }
    private(set) var lampRed: Double
    private(set) var lampBlue: Double
    /// What a frame taken now is printed with: the standing grade, the standing Peak and the standing lamps.
    var standingPrint: Print { Print(grade: grade, peak: .standing(peakMode), lamps: lamps) }
    /// The darkroom's process; the next shot opens in it.
    private(set) var process: Process
    /// The monochrome taking filter in front of the lens: the finder shows
    /// it, the next shot is mixed with it, the developer may change it.
    private(set) var filter: Filter
    /// The plate's taking filters.
    private(set) var plateFilters: PlateFilters
    /// The plate's projection primaries, the colour space of the file.
    /// sRGB on the phone: Photos shows it as it is.
    private(set) var plateSpace: PlateSpace
    /// How a new frame is made, and a frame developed again from the roll.
    /// Separation on a fresh install: the default bands. AMaZE can be
    /// chosen; it is faster, and the paper is the same.
    private(set) var demosaic: Demosaic
    /// What the shutter does. Developer on a fresh install: the finder is
    /// the camera's picture, so a shot opens to be graded.
    private(set) var shotMode: ShotMode
    /// Keep the photo preset open instead of switching out of Apple Log at the shutter.
    private(set) var quickShutter: Bool
    /// Overexposure marks on the finder. On for a fresh install: the marks
    /// are the one sign of lost highlights before the shot.
    private(set) var zebra: Bool
    /// The rule of thirds on the finder. Off for a fresh install.
    private(set) var grid: Bool
    /// The finder's histogram. Off for a fresh install.
    private(set) var histogram: Bool
    /// The paper finder's axis against the negative's, as measured on the
    /// frames taken so far, lens by lens (Apple Log cameras only).
    private(set) var finderMatch: FinderMatches

    init() {
        soft = Prefs.clampStops(store.double(forKey: Keys.soft))
        hard = Prefs.clampStops(store.double(forKey: Keys.hard))
        lampRed = Prefs.snapLamp(store.double(forKey: Keys.lampRed))
        lampBlue = Prefs.snapLamp(store.double(forKey: Keys.lampBlue))
        if let raw = store.string(forKey: Keys.peakMode), let mode = PeakMode(rawValue: raw), PeakMode.standing.contains(mode) {
            peakMode = mode
        } else if store.string(forKey: Keys.peakMode) == nil, store.object(forKey: Keys.peak) != nil {
            // A bool from before the three states: on was the measurement, off was none.
            peakMode = store.bool(forKey: Keys.peak) ? .auto : .off
        } else {
            // A fresh install, or a standing Custom from before 0.15.1: the hand pair belongs to a frame now.
            peakMode = .auto
        }
        process = Process(rawValue: store.string(forKey: Keys.process) ?? "") ?? .mono
        filter = Filter.fromName(store.string(forKey: Keys.filter)) ?? .none
        plateFilters = PlateFilters.fromName(store.string(forKey: Keys.plateFilters)) ?? .camera
        plateSpace = PlateSpace.fromName(store.string(forKey: Keys.plateSpace)) ?? .srgb
        demosaic = Demosaic.fromName(store.string(forKey: Keys.demosaic)) ?? .separation
        if let raw = store.string(forKey: Keys.shotMode), let mode = ShotMode(rawValue: raw) {
            shotMode = mode
        } else if store.object(forKey: Keys.stayOnFinder) != nil {
            // The old switch: on was JPEG, off was Developer.
            shotMode = store.bool(forKey: Keys.stayOnFinder) ? .jpeg : .developer
        } else {
            shotMode = .developer
        }
        quickShutter = store.bool(forKey: Keys.quickShutter)
        zebra = store.object(forKey: Keys.zebra) == nil ? true : store.bool(forKey: Keys.zebra)
        grid = store.bool(forKey: Keys.grid)
        histogram = store.bool(forKey: Keys.histogram)
        var byLens: [String: FinderMatch] = [:]
        if let table = store.dictionary(forKey: Keys.finderMatchByLens) {
            for (lens, v) in table {
                if let samples = v as? [Double] { byLens[lens] = FinderMatch(samples: samples) }
            }
        } else if let legacy = store.array(forKey: Keys.finderMatch) as? [Double], !legacy.isEmpty {
            // One table for every lens before 0.17.19: those frames were
            // the main camera's for the most part; it keeps them.
            byLens[Prefs.legacyMatchLens] = FinderMatch(samples: legacy)
        }
        finderMatch = FinderMatches(byLens: byLens)
    }

    /// The lens the one table of before 0.17.19 is handed to.
    static let legacyMatchLens = "Main"

    /// One more frame measured on `lens`: the finder follows from the next tone on.
    func addFinderMatch(_ stops: Double, lens: String) {
        guard stops.isFinite else { return }
        finderMatch.add(stops, lens: lens)
        storeFinderMatch()
    }

    /// Back to the published curve's own white, as on a fresh install.
    func resetFinderMatch() {
        finderMatch = FinderMatches()
        storeFinderMatch()
        store.removeObject(forKey: Keys.finderMatch)
    }

    private func storeFinderMatch() {
        var table: [String: [Double]] = [:]
        for lens in finderMatch.lenses { table[lens] = finderMatch.byLens[lens]?.samples ?? [] }
        store.set(table, forKey: Keys.finderMatchByLens)
    }

    /// The sensor's XYZ → camera matrix as the last DNG of this lens
    /// carried it, remembered so the first finder frame has it.
    func xyzToCam(lens: String) -> [Double]? {
        store.array(forKey: Keys.xyzToCam + lens) as? [Double]
    }

    /// Counts the matrices that changed, so the finder's tone can follow
    /// a lens's first DNG without watching the roll.
    private(set) var matrixVersion = 0

    func setXyzToCam(_ m: [Double], lens: String) {
        guard xyzToCam(lens: lens) != m else { return }
        store.set(m, forKey: Keys.xyzToCam + lens)
        matrixVersion += 1
    }

    /// The standing pair, each as it stands and inside the limit.
    func setGrade(soft s: Double, hard h: Double) {
        let g = Prefs.clampGrade(soft: s, hard: h)
        soft = g.soft
        hard = g.hard
        store.set(soft, forKey: Keys.soft)
        store.set(hard, forKey: Keys.hard)
    }

    /// The standing lamps, each snapped and inside the limit.
    func setLamps(red r: Double, blue b: Double) {
        lampRed = Prefs.snapLamp(r)
        lampBlue = Prefs.snapLamp(b)
        store.set(lampRed, forKey: Keys.lampRed)
        store.set(lampBlue, forKey: Keys.lampBlue)
    }

    /// The standing Peak, Off or Auto.
    func setPeakMode(_ mode: PeakMode) {
        // A hand pair belongs to one negative: Custom is never standing.
        guard PeakMode.standing.contains(mode) else { return }
        peakMode = mode
        store.set(mode.rawValue, forKey: Keys.peakMode)
        // Migration from the bool key is done; drop the leftover.
        store.removeObject(forKey: Keys.peak)
    }

    /// A hand pair inside the core's ranges.
    nonisolated static func customPeak(radius: Double, amount: Double) -> Peak {
        Peak(mode: .custom, radius: clampPeakRadius(radius), amount: clampPeakAmount(amount))
    }

    func setProcess(_ p: Process) {
        process = p
        store.set(p.rawValue, forKey: Keys.process)
    }

    func setFilter(_ f: Filter) {
        filter = f
        store.set(f.name, forKey: Keys.filter)
    }

    func setPlateFilters(_ f: PlateFilters) {
        plateFilters = f
        store.set(f.name, forKey: Keys.plateFilters)
    }

    func setPlateSpace(_ s: PlateSpace) {
        plateSpace = s
        store.set(s.name, forKey: Keys.plateSpace)
    }

    func setDemosaic(_ d: Demosaic) {
        demosaic = d
        store.set(d.name, forKey: Keys.demosaic)
    }

    func setShotMode(_ mode: ShotMode) {
        shotMode = mode
        store.set(mode.rawValue, forKey: Keys.shotMode)
    }

    func setQuickShutter(_ on: Bool) {
        quickShutter = on
        store.set(on, forKey: Keys.quickShutter)
    }

    func setZebra(_ on: Bool) {
        zebra = on
        store.set(on, forKey: Keys.zebra)
    }

    func setGrid(_ on: Bool) {
        grid = on
        store.set(on, forKey: Keys.grid)
    }

    func setHistogram(_ on: Bool) {
        histogram = on
        store.set(on, forKey: Keys.histogram)
    }

    /// Whether the one-time note after the first JPEG shot (the frame
    /// stays on the roll and can be printed again) has been shown.
    var rollHintShown: Bool { store.bool(forKey: Keys.rollHint) }

    func markRollHintShown() { store.set(true, forKey: Keys.rollHint) }

    /// `delta` stops more time on both exposures, snapped to a twelfth:
    /// the core's drag, the one the desktop's strip takes. The gap
    /// stays. The exposure, what both have beyond the speed-matched pair
    /// of the grade, stops at ±`stopLimit`; one filter's time may stand
    /// beyond it, inside `timeReach`. Before, each time was held inside
    /// ±`stopLimit` here. At grade 00 the hard time stands three and a
    /// half stops under the base, so the first move of a finger took the
    /// print half a stop along.
    nonisolated static func shiftGrade(soft: Double, hard: Double, by delta: Double) -> (Double, Double) {
        let p = paperShifted(soft: soft, hard: hard, delta: delta)
        return (p.soft, p.hard)
    }

    /// A lamp is on when it is off zero by at least half a twelfth of a stop.
    nonisolated static func lampOn(_ v: Double) -> Bool { abs(v) >= 1.0 / 24 }

    /// A lamp on the twelfth grid inside ±`lampLimit`; a non-finite value is zero.
    nonisolated static func snapLamp(_ v: Double) -> Double {
        min(max((finiteOrZero(v) * 12).rounded() / 12, -lampLimit), lampLimit)
    }

    /// The lamp `delta` stops on from `v`, snapped and inside ±`lampLimit`.
    nonisolated static func shiftLamp(_ v: Double, by delta: Double) -> Double {
        snapLamp(finiteOrZero(v) + finiteOrZero(delta))
    }

    /// Stops a finger drawn `dx` points along a lamp bar stands for, at
    /// `stopPx` points to the stop, once it has left the dead zone of
    /// `slop` points on the side it left it (`side`, +1 or -1): the move
    /// counts from the edge of the dead zone, so the lamp starts from
    /// where it stood and not a slop further. Twin of the Android
    /// `GradeMath.lampDragStops`.
    nonisolated static func lampDragStops(dx: Double, side: Double, slop: Double, stopPx: Double) -> Double {
        stopPx > 0 ? (dx - side * slop) / stopPx : 0
    }

    /// What a double tap does to a lamp at `rest`: the lamp now, and what
    /// is remembered. A lamp that is on goes to zero and is remembered;
    /// one at zero comes back to what was remembered, or stays when
    /// nothing was. The desktop lamp bar's double click.
    nonisolated static func lampDoubleTap(rest: Double, remembered: Double?) -> (now: Double, remembered: Double?) {
        if lampOn(rest) { return (now: 0, remembered: rest) }
        return (now: remembered ?? 0, remembered: remembered)
    }

    /// A grade, each exposure as it stands and inside ±`timeReach`.
    nonisolated static func clampGrade(soft: Double, hard: Double) -> Grade {
        Grade(soft: clampStops(soft), hard: clampStops(hard))
    }

    /// The grade as the core counts it: hard light over soft, in twelfths
    /// of a stop. Zero is the paper's grade 2.
    nonisolated static func gradeTwelfths(soft: Double, hard: Double) -> Int {
        Int(((clampStops(hard) - clampStops(soft)) * 12).rounded())
    }

    /// Notches of grade a spread of two fingers by `scale` stands for, a
    /// twelfth of a stop of hard light over soft each: spreading the ramp
    /// is the softer paper, closing it the harder, one stop to the
    /// doubling (half the earlier two-stop gain, so a full grade swing
    /// may need two spreads). A scale that is no number is no spread.
    /// Twin of the Android `GradeMath.spreadNotches`.
    nonisolated static func spreadNotches(_ scale: Double) -> Int {
        let s = scale.isFinite ? min(max(scale, 0.05), 20) : 1
        return Int((-12 * log2(s)).rounded())
    }

    /// The pair `notches` twelfths of a stop harder, or softer below
    /// zero, with the print's mid-grey left where it is: the core's
    /// grade step, the one the desktop's wheel takes. The grade stops at
    /// 00 and at 5. One filter's time may pass ±`stopLimit`; it stays
    /// inside `timeReach`.
    nonisolated static func graded(soft: Double, hard: Double, by notches: Int) -> Grade {
        let p = paperGraded(soft: soft, hard: hard, notches: Int32(clamping: notches))
        return Grade(soft: p.soft, hard: p.hard)
    }

    // MARK: limits, asked of the core once

    /// How far either paper exposure may move, in stops: the core's `paper::STOP_LIMIT`.
    nonisolated static let stopLimit: Double = paperStopLimit()
    /// How far one filter's time may stand when the grade and the exposure
    /// both run to the end: the core's `paper::time_reach`. Wider than
    /// `stopLimit`, so a grade the core wrote is not cut back to the slider.
    nonisolated static let timeReach: Double = paperTimeReach()
    /// How far either lamp may move, in stops: the core's `print::LAMP_LIMIT`.
    nonisolated static let lampLimit: Double = MimizanCore.lampLimit()
    /// The range of the peak fields: the core's `recipe::PEAK_*`.
    nonisolated static let peakLimits: PeakLimits = MimizanCore.peakLimits()

    /// A paper exposure as it stands, inside ±`timeReach`; a non-finite
    /// value is zero. The grade is on twelfths, the two exposures are
    /// not: the core's step puts them where the speed match of the grade
    /// lies, between the twelfths (`graded`). Snapped to twelfths, as
    /// they were before, the print went lighter and darker from one
    /// notch of grade to the next. Twin of the Android `GradeMath.clampStops`.
    nonisolated static func clampStops(_ v: Double) -> Double {
        min(max(finiteOrZero(v), -timeReach), timeReach)
    }

    /// A peak radius inside the core's range; a non-finite value is the default.
    nonisolated static func clampPeakRadius(_ v: Double) -> Double {
        let r = v.isFinite ? v : peakLimits.radiusDefault
        return min(max(r, peakLimits.radiusMin), peakLimits.radiusMax)
    }

    /// A peak amount inside the core's range; a non-finite value is zero.
    nonisolated static func clampPeakAmount(_ v: Double) -> Double {
        min(max(finiteOrZero(v), 0), peakLimits.amountMax)
    }

    nonisolated private static func finiteOrZero(_ v: Double) -> Double { v.isFinite ? v : 0 }

    private enum Keys {
        static let soft = "paper_soft"
        static let hard = "paper_hard"
        static let lampRed = "lamp_red"
        static let lampBlue = "lamp_blue"
        static let peak = "peak_on"
        static let peakMode = "peak_mode"
        static let process = "process"
        static let filter = "filter"
        static let plateFilters = "plate_filters"
        static let plateSpace = "plate_space"
        static let demosaic = "demosaic"
        static let stayOnFinder = "stay_on_finder"
        static let shotMode = "shot_mode"
        static let quickShutter = "quick_shutter"
        static let zebra = "finder_zebra"
        static let grid = "finder_grid"
        static let histogram = "finder_histogram"
        static let rollHint = "hint_roll_shown"
        static let finderMatch = "finder_match_stops"
        static let finderMatchByLens = "finder_match_stops_by_lens"
        static let xyzToCam = "xyz_to_cam_"
    }
}

// Stable names for the stored enums (the Android app's enum names).
extension PlateFilters {
    var name: String {
        switch self {
        case .camera: return "CAMERA"
        case .wratten: return "WRATTEN"
        case .channels: return "CHANNELS"
        case .standard: return "STANDARD"
        case .vivid: return "VIVID"
        case .documentary: return "DOCUMENTARY"
        case .album: return "ALBUM"
        case .bleach: return "BLEACH"
        }
    }

    static func fromName(_ s: String?) -> PlateFilters? {
        switch s {
        case "CAMERA": return .camera
        case "WRATTEN": return .wratten
        case "CHANNELS": return .channels
        case "STANDARD": return .standard
        case "VIVID": return .vivid
        case "DOCUMENTARY": return .documentary
        case "ALBUM": return .album
        case "BLEACH": return .bleach
        default: return nil
        }
    }

    /// The three sets of taking filters, the upper row in Color.
    static let sets: [PlateFilters] = [.camera, .wratten, .channels]
    /// The five looks, the row under them.
    static let looks: [PlateFilters] = [.standard, .vivid, .documentary, .album, .bleach]

    /// Camera and the looks are built on the camera's colour matrix;
    /// without one the core gives the channels instead.
    var needsMatrix: Bool { self != .wratten && self != .channels }
}

extension PlateSpace {
    var name: String {
        switch self {
        case .srgb: return "SRGB"
        case .adobeRgb: return "ADOBE_RGB"
        }
    }

    static func fromName(_ s: String?) -> PlateSpace? {
        switch s {
        case "SRGB": return .srgb
        case "ADOBE_RGB": return .adobeRgb
        default: return nil
        }
    }

    static let all: [PlateSpace] = [.srgb, .adobeRgb]
}

extension Demosaic {
    static let all: [Demosaic] = [.separation, .amaze]

    var label: String {
        switch self {
        case .separation: return "Separation"
        case .amaze: return "AMaZE"
        }
    }

    /// The name the Android recipe writes, so a frame moved across keeps its reading.
    var name: String {
        switch self {
        case .separation: return "SEPARATION"
        case .amaze: return "AMAZE"
        }
    }

    static func fromName(_ s: String?) -> Demosaic? {
        all.first { $0.name == s }
    }
}

extension Filter {
    static let all: [Filter] = [.none, .yellow8, .yellowGreen11, .orange16, .red25, .green58, .blue47]

    var name: String {
        switch self {
        case .none: return "NONE"
        case .yellow8: return "YELLOW8"
        case .yellowGreen11: return "YELLOW_GREEN11"
        case .orange16: return "ORANGE16"
        case .red25: return "RED25"
        case .green58: return "GREEN58"
        case .blue47: return "BLUE47"
        }
    }

    static func fromName(_ s: String?) -> Filter? {
        all.first { $0.name == s }
    }
}

extension BayerPattern {
    var name: String {
        switch self {
        case .rggb: return "RGGB"
        case .grbg: return "GRBG"
        case .gbrg: return "GBRG"
        case .bggr: return "BGGR"
        }
    }

    static func fromName(_ s: String?) -> BayerPattern? {
        switch s {
        case "RGGB": return .rggb
        case "GRBG": return .grbg
        case "GBRG": return .gbrg
        case "BGGR": return .bggr
        default: return nil
        }
    }
}

import CoreGraphics
import Foundation
import MimizanCore

/// How a frame is developed: the process and its filters, changeable in
/// review, and which reading of the mosaic the development starts from.
/// The balance is the camera's (the core's default).
struct DevelopSettings: Equatable {
    var filter: Filter = .none
    /// Save a finished JPEG when this development was started by a JPEG shot.
    /// A frame opened from the roll develops for the screen and waits for Export.
    var autoJpeg: Bool = false
    var process: Process = .mono
    /// The plate's taking filters (only read in the plate process).
    var plateFilters: PlateFilters = .camera
    /// The plate's primaries, the colour space of the file.
    var plateSpace: PlateSpace = .srgb
    /// Separation, or AMaZE, before the same mix. A new frame and a frame developed again take the standing one. Separation on a fresh settings value.
    var demosaic: Demosaic = .separation

    var isPlate: Bool { process == .plate }
}

enum ShotStatus: Equatable {
    case saving
    /// Frame in the cache (earlier run), negative not in memory.
    case cached
    case queued
    case developing
    case ready(DevelopInfo)
    case failed(String)

    var isBusy: Bool {
        switch self {
        case .saving, .queued, .developing: return true
        default: return false
        }
    }
}

struct Shot: Identifiable, Equatable {
    var name: String
    var meta: ShotMeta
    var settings: DevelopSettings
    /// This print: its grade, Peak and lamps. A new frame takes the standing ones
    /// of the moment; the developer moves this one alone, and the next
    /// frame does not follow. Kept in the cache beside the frame.
    var print: Print
    var status: ShotStatus
    /// The automatic JPEG, once written.
    var jpegURL: URL?
    var thumbnail: CGImage?
    /// The paper finder's measurement at the shutter, until the first
    /// development has matched it against the negative. Not persisted.
    var finder: FinderSample?

    var id: String { name }

    static func == (a: Shot, b: Shot) -> Bool {
        a.name == b.name && a.meta == b.meta && a.settings == b.settings && a.print == b.print && a.status == b.status
            && a.jpegURL == b.jpegURL && a.thumbnail === b.thumbnail && a.finder == b.finder
    }
}

extension Weights {
    static let native = Weights(r: 0.25, g: 0.5, b: 0.25)

    var simd: SIMD3<Float> { SIMD3(Float(r), Float(g), Float(b)) }
}

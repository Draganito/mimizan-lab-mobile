// Process-wide state of the roll: what was shot, what is developed and the
// one `Developed` negative that is kept in memory (the rest can be
// developed again from the cache). The raw frame lives only in the app;
// Files and Photos receive finished pictures. Mirrors `Darkroom.kt`.
import CoreGraphics
import Foundation
import MimizanCore
import Observation
import os
import UIKit

private let log = Logger(subsystem: "ch.bojovic.mimizanlab", category: "darkroom")

/// A developed frame plus the identity it belongs to, and Peak's radius
/// and amount as measured on it (nil when the measurement failed).
final class Negative: @unchecked Sendable {
    let name: String
    let developed: Developed
    let info: DevelopInfo
    let settings: DevelopSettings
    let peak: PeakMeasured?

    init(name: String, developed: Developed, info: DevelopInfo, settings: DevelopSettings, peak: PeakMeasured?) {
        self.name = name
        self.developed = developed
        self.info = info
        self.settings = settings
        self.peak = peak
    }
}

@MainActor
@Observable
final class Darkroom {
    static let shared = Darkroom()

    let cache = RawCache()
    let exporter = Exporter()
    let cameraFiles = CameraFiles()
    let prefs = Prefs()
    let entitlements = Entitlements()

    /// Newest first.
    private(set) var shots: [Shot] = []
    /// Size of the raw cache on disk.
    private(set) var cacheBytes: Int64 = 0
    /// The developed negative held in memory (at most one).
    private(set) var current: Negative?
    /// What the worker is doing, for the capture screen.
    private(set) var developing: String?
    /// Keep the last diagnostic available even if Settings was dismissed during the run.
    private(set) var benchmarking: String?
    private(set) var benchmarkReport: String?

    private var queue: [String] = []
    private var reviewAfterSave: Set<String> = []
    private var running = false
    /// The development runs here: a thread of its own, not Swift's
    /// cooperative pool, which a call of several seconds would block.
    private let worker = Gate(label: "ch.bojovic.mimizanlab.develop")
    /// Writing and reading the frame just taken, one at a time: the
    /// cache's orphan sweep then never sees a second frame half written.
    private let intake = Gate(label: "ch.bojovic.mimizanlab.intake")

    private init() {
        initLogging()
        // Frames from an earlier run are still in the cache: list them so
        // they can be developed again.
        let cache = cache
        let standing = prefs.standingPrint
        Task {
            let (restored, bytes) = await intake.run { () -> ([Shot], Int64) in
                let restored: [Shot] = cache.names().compactMap { name in
                    cache.loadMeta(name).map {
                        let recipe = cache.loadRecipe(name, standingPeak: standing.peak)
                        return Shot(
                            name: name, meta: $0, settings: recipe?.settings ?? DevelopSettings(),
                            print: recipe?.print ?? standing,
                            status: .cached, thumbnail: cache.loadThumb(name)
                        )
                    }
                }
                return (restored, cache.sizeBytes())
            }
            if !restored.isEmpty {
                // A live shot beats its restored copy. ISO 8601 metadata
                // has whole seconds; compare _10 and _2 numerically.
                var seen = Set(self.shots.map(\.name))
                self.shots += restored.filter { seen.insert($0.name).inserted }
                self.shots.sort {
                    if $0.meta.capturedAt != $1.meta.capturedAt { return $0.meta.capturedAt > $1.meta.capturedAt }
                    return $0.name.compare($1.name, options: .numeric) == .orderedDescending
                }
            }
            self.cacheBytes = bytes
        }
    }

    // MARK: intake

    /// Called from the camera: persists the DNG, reads what it is, then
    /// queues the development. The name is ready at once, before the file
    /// is written. `print` is where the frame starts: the standing pair
    /// under a paper finder, the base print where the finder is the
    /// camera's picture. `finder` is the paper finder's measurement of the
    /// moment, matched against the negative once it is developed.
    @discardableResult
    func submit(dng: Data, lens: String, capturedAt: Date, settings: DevelopSettings, print: Print, developNow: Bool = true, finder: FinderSample? = nil) -> String {
        // Two frames within one second get `_2`, `_3`, as on Android, so the
        // roll never lists one name twice.
        var name = Darkroom.nameFor(capturedAt)
        let taken = Set(shots.map(\.name))
        var n = 2
        let base = name
        while taken.contains(name) || cache.has(name) {
            name = "\(base)_\(n)"
            n += 1
        }
        let provisional = ShotMeta(info: FrameInfo.empty, lens: lens, capturedAt: capturedAt, imported: false)
        shots.insert(Shot(name: name, meta: provisional, settings: settings, print: print, status: .saving, finder: finder), at: 0)
        let cache = cache
        Task {
            let saved: Result<ShotMeta, Error> = await intake.run {
                Result<ShotMeta, Error> {
                    try cache.putRaw(name, dng: dng)
                    let info = try frameInfo(path: cache.rawFile(name).path)
                    let meta = ShotMeta(info: info, lens: lens, capturedAt: capturedAt, imported: false)
                    try cache.commit(name, meta: meta, print: print, settings: settings)
                    return meta
                }
            }
            let requested = self.reviewAfterSave.remove(name) != nil
            switch saved {
            case let .success(meta):
                self.updateShot(name) { $0.meta = meta }
                if let m = meta.xyzToCam { self.prefs.setXyzToCam(m, lens: lens) }
                self.syncWithCache()
                if developNow || requested {
                    self.enqueue(name, settings)
                } else {
                    self.updateShot(name) { $0.status = .cached }
                }
            case let .failure(error):
                log.error("save \(name): \(error.localizedDescription)")
                self.updateShot(name) { $0.status = .failed(error.localizedDescription) }
            }
        }
        return name
    }

    /// The thumbnail opens the picture even after a restart or a Raw
    /// shot. Use its own recipe, without exporting another JPEG.
    func prepareReview(_ name: String) {
        guard let shot = shots.first(where: { $0.name == name }), current?.name != name else { return }
        switch shot.status {
        case .saving:
            reviewAfterSave.insert(name)
        case .cached, .ready:
            var settings = shot.settings
            settings.autoJpeg = false
            settings.demosaic = prefs.demosaic
            enqueue(name, settings)
        case .queued, .developing, .failed:
            break
        }
    }

    /// Forget a frame: the DNG and its metadata leave the cache, the
    /// negative leaves memory if it is this one. Exported pictures stay.
    func delete(_ name: String) {
        queue.removeAll { $0 == name }
        cache.remove(name)
        if current?.name == name { current = nil }
        shots.removeAll { $0.name == name }
        refreshCacheSize()
    }

    /// Empty the roll: every cached frame goes, the exports are untouched.
    func deleteAll() {
        queue.removeAll()
        cache.removeAll()
        current = nil
        shots.removeAll()
        refreshCacheSize()
    }

    /// Drop list entries whose frame the cache has trimmed away.
    private func syncWithCache() {
        let names = Set(cache.names())
        shots.removeAll { !(names.contains($0.name) || $0.status == .saving) }
        refreshCacheSize()
    }

    private func refreshCacheSize() {
        cacheBytes = cache.sizeBytes()
    }

    /// `s` in the process the darkroom stands in now (a second development follows the switch made in review).
    func withStandingProcess(_ s: DevelopSettings) -> DevelopSettings {
        var out = s
        out.process = prefs.process
        out.filter = prefs.filter
        out.plateFilters = prefs.plateFilters
        out.plateSpace = prefs.plateSpace
        out.demosaic = prefs.demosaic
        return out
    }

    /// Develop (again) from the cache, e.g. with other settings.
    func redevelop(_ name: String, settings: DevelopSettings) {
        enqueue(name, settings)
    }

    /// The developer moved this frame's print: the roll's entry and the
    /// file beside the frame follow. The standing grade and Peak are not touched.
    func setPrint(_ name: String, _ print: Print) {
        updateShot(name) { $0.print = print }
        saveRecipe(name)
    }

    /// The developer re-mixed this frame in another process or filter:
    /// the roll's entry says so, and a development from the cache later
    /// starts from it.
    func setSettings(_ name: String, process: Process, filter: Filter, plateFilters: PlateFilters, plateSpace: PlateSpace) {
        updateShot(name) {
            $0.settings.process = process
            $0.settings.filter = filter
            $0.settings.plateFilters = plateFilters
            $0.settings.plateSpace = plateSpace
        }
        saveRecipe(name)
    }

    private func saveRecipe(_ name: String) {
        guard let shot = shots.first(where: { $0.name == name }) else { return }
        do {
            try cache.saveRecipe(name, print: shot.print, settings: shot.settings)
        } catch {
            log.warning("recipe file \(name): \(error.localizedDescription)")
        }
    }

    /// The roll's thumbnail of a frame whose grade moved in the developer.
    func setThumbnail(_ name: String, _ image: CGImage) {
        updateShot(name) { $0.thumbnail = image }
        cache.saveThumb(name, image)
    }

    private func enqueue(_ name: String, _ settings: DevelopSettings) {
        if !queue.contains(name) { queue.append(name) }
        updateShot(name) {
            $0.settings = settings
            $0.status = .queued
        }
        pump()
    }

    // MARK: the worker

    /// Reserve the same worker as a development, without replacing the
    /// negative, editing the shot or sending anything to the exporter.
    func benchmarkSeparation(_ name: String) async {
        guard MimizanCore.separationBenchmarkEnabled(), !running,
              let shot = shots.first, shot.name == name, !shot.status.isBusy else { return }
        let params = developParams(for: shot.meta, shot.settings)
        let raw = cache.rawFile(name)
        running = true
        benchmarking = name
        benchmarkReport = nil
        defer {
            benchmarking = nil
            running = false
            pump() // A shot may have arrived while the benchmark ran.
        }
        benchmarkReport = await worker.run {
            let header = "\(raw.lastPathComponent)\n\(FinderMatchLog.deviceModel) · iOS \(FinderMatchLog.osVersion)"
            guard FileManager.default.isReadableFile(atPath: raw.path) else {
                return "\(header)\n\nThe RAW file is missing or unreadable."
            }
            let before = Darkroom.benchmarkConditions()
            let result: String
            do {
                result = try MimizanCore.benchmarkSeparationFile(path: raw.path, params: params)
            } catch {
                result = "Benchmark failed: \(error.localizedDescription)"
            }
            let after = Darkroom.benchmarkConditions()
            return "\(header)\nBefore: \(before)\nAfter: \(after)\n\n\(Format.prettyJson(result))"
        }
    }

    nonisolated private static func benchmarkConditions() -> String {
        let thermal: String
        switch ProcessInfo.processInfo.thermalState {
        case .nominal: thermal = "nominal"
        case .fair: thermal = "fair"
        case .serious: thermal = "serious"
        case .critical: thermal = "critical"
        @unknown default: thermal = "unknown"
        }
        let available = os_proc_available_memory()
        let memory = available == 0 ? "memory unavailable" : "\(Format.bytes(Int64(available))) available to app"
        return "thermal \(thermal) · \(memory)"
    }

    /// One development at a time: the separation needs several hundred
    /// megabytes at 12 MP and a second one beside it is what gets an app
    /// killed. The system gets a few seconds past backgrounding to finish.
    private func pump() {
        guard !running, let name = queue.first else { return }
        queue.removeFirst()
        guard let shot = shots.first(where: { $0.name == name }) else { pump(); return }
        running = true
        developing = name
        updateShot(name) { $0.status = .developing }
        let bg = BackgroundTask(name: "develop \(name)")
        let params = developParams(for: shot.meta, shot.settings)
        let print = shot.print
        let path = cache.rawFile(name).path
        let settings = shot.settings
        let hadJpeg = shot.jpegURL != nil
        let exporter = exporter
        let finder = shot.finder
        let binned = !entitlements.fullResolution
        // A second development of the same frame does not add a second JPEG.
        let wantJpeg = settings.autoJpeg && !hadJpeg
        Task {
            let outcome = await worker.run {
                Darkroom.develop(
                    name: name, path: path, params: params, settings: settings, print: print,
                    matchFinder: finder != nil
                )
            }
            switch outcome {
            case let .success(result):
                if self.shots.contains(where: { $0.name == name }) {
                    self.current = result.negative
                    if let thumb = result.thumbnail { self.cache.saveThumb(name, thumb) }
                    self.updateShot(name) {
                        $0.status = .ready(result.negative.info)
                        $0.thumbnail = result.thumbnail
                        $0.finder = nil
                    }
                    if let finder, let negative = result.negativeMedian { self.recordMatch(name, finder: finder, negativeMedian: negative) }
                    // The frame is ready and can be opened. Its JPEG is
                    // written behind it, before the next frame is developed.
                    if wantJpeg {
                        let negative = result.negative
                        let jpeg = await self.worker.run {
                            Darkroom.automaticJpeg(
                                negative, name: name, settings: settings, print: print, exporter: exporter, binned: binned
                            )
                        }
                        // A frame deleted meanwhile keeps the file, as before, and is not sent to Photos.
                        if let url = jpeg, self.shots.contains(where: { $0.name == name }) {
                            self.updateShot(name) { $0.jpegURL = url }
                            Task { _ = await exporter.addToPhotos(url) }
                        }
                    }
                } else {
                    // Deleted while it developed: the negative is dropped here
                    // (the handle frees the core's memory when its last reference
                    // goes), and no thumbnail is written for a frame that is gone.
                    log.info("developed \(name) after its deletion; dropped")
                }
            case let .failure(error):
                self.updateShot(name) { $0.status = .failed(error.localizedDescription) }
            }
            self.running = false
            self.developing = nil
            bg.end()
            self.pump()
        }
    }

    private struct DevelopResult {
        var negative: Negative
        var thumbnail: CGImage?
        /// The median of the negative's linear mix, when the finder's is to be matched.
        var negativeMedian: Double?
    }

    /// The paper finder's frame against its negative: one more measurement
    /// for the finder, one line in the file and the log.
    private func recordMatch(_ name: String, finder: FinderSample, negativeMedian: Double) {
        guard finder.median > 0, negativeMedian > 0 else { return }
        let stops = log2(negativeMedian / finder.median)
        let meta = shots.first { $0.name == name }?.meta
        // A frame without a lens in its metadata counts for the main camera.
        let lens = (meta?.lens).flatMap { $0.isEmpty ? nil : $0 } ?? Prefs.legacyMatchLens
        prefs.addFinderMatch(stops, lens: lens)
        let record = FinderMatchRecord(
            at: ISO8601DateFormatter().string(from: Date()), frame: name, device: FinderMatchLog.deviceModel,
            ios: FinderMatchLog.osVersion, lens: lens, iso: meta?.iso,
            exposureNs: meta?.exposureNs, format: finder.format, finderMedian: finder.median,
            negativeMedian: negativeMedian, stops: stops, applied: finder.applied, match: prefs.finderMatch.stops(lens: lens)
        )
        Task { await intake.run { FinderMatchLog.append(record) } }
    }

    /// Off the main actor: the development, the plate if asked, the
    /// thumbnail and Peak's measurement; the negative's median when the
    /// finder's is waiting for it. `print` is the frame's grade and lamps.
    nonisolated private static func develop(
        name: String, path: String, params: DevelopParams, settings: DevelopSettings, print: Print,
        matchFinder: Bool
    ) -> Result<DevelopResult, Error> {
        do {
            let t0 = Date()
            let developed = try developFile(path: path, params: params)
            var negativeMedian: Double?
            if matchFinder {
                do {
                    negativeMedian = try developed.mixMedian()
                } catch {
                    log.warning("mix median \(name): \(error.localizedDescription)")
                }
            }
            // This frame's lamps, whatever the process: the plate reads
            // them, and a switch to Color in the developer finds them.
            try developed.setLamps(red: print.lamps.red, blue: print.lamps.blue)
            if settings.isPlate {
                // The plate is a re-mix of the separation just made.
                let w = try developed.setPlate(filters: settings.plateFilters, space: settings.plateSpace)
                log.info("plate \(Format.plateFilters(w.filters)): R \(Format.weights(w.red)) G \(Format.weights(w.green)) B \(Format.weights(w.blue))")
            }
            let info = developed.info()
            log.info("developed \(name) in \(Int(Date().timeIntervalSince(t0) * 1000)) ms: total \(info.timing.totalMs) ms")
            let grade = print.grade
            // The core picks the thumbnail's pixels from the preview and
            // puts only those through the paper.
            let thumb: CGImage?
            if info.plate != nil {
                thumb = Images.thumbnail(try developed.thumbnailRgb(soft: grade.soft, hard: grade.hard, longEdge: 256))
            } else {
                thumb = Images.thumbnail(try developed.thumbnail(soft: grade.soft, hard: grade.hard, longEdge: 256))
            }
            // Peak's radius and amount for this negative, as the desktop
            // measures them on opening a picture. Measured even with the
            // checkbox off: review can turn it on without a second pass.
            let peak: PeakMeasured?
            do {
                let m = try developed.measurePeak(soft: grade.soft, hard: grade.hard)
                log.info("peak \(name): radius \(m.radius) px, amount \(m.amount), found \(m.found)")
                peak = m
            } catch {
                log.warning("peak \(name): \(error.localizedDescription)")
                peak = nil
            }
            let negative = Negative(name: name, developed: developed, info: info, settings: settings, peak: peak)
            return .success(DevelopResult(negative: negative, thumbnail: thumb, negativeMedian: negativeMedian))
        } catch {
            log.error("develop \(name): \(error.localizedDescription)")
            return .failure(error)
        }
    }

    /// Off the main actor: the automatic JPEG of a frame that is
    /// developed (`binned` without the full-resolution purchase). A
    /// Custom Peak keeps its own pair, Auto takes the measurement made
    /// with the development. Nil, and a line in the log, when the file
    /// could not be written: the development stays ready.
    nonisolated private static func automaticJpeg(
        _ negative: Negative, name: String, settings: DevelopSettings, print: Print, exporter: Exporter, binned: Bool
    ) -> URL? {
        let grade = print.grade
        let peakPair = print.peak.applied(negative.peak)
        do {
            return try exportJpeg(
                negative.developed, name: name, suffix: suffix(for: settings, info: negative.info), soft: grade.soft,
                hard: grade.hard, peakRadius: peakPair.radius, peakAmount: peakPair.amount, binned: binned,
                exporter: exporter
            )
        } catch {
            log.error("automatic JPEG \(name): \(error.localizedDescription)")
            return nil
        }
    }

    // MARK: parameters

    /// Camera file by make, model and the sensor's CFA, plus the settings.
    func developParams(for meta: ShotMeta, _ s: DevelopSettings) -> DevelopParams {
        developParams(make: meta.make, model: meta.model, pattern: meta.bayerPattern, s)
    }

    /// The same, before any frame exists.
    func developParams(make: String, model: String, pattern: BayerPattern, _ s: DevelopSettings) -> DevelopParams {
        var p = defaultDevelopParams()
        p.filter = s.filter
        p.cameraFileJson = cameraFiles.forModel(make: make, model: model, pattern: pattern)
        p.demosaic = s.demosaic
        return p
    }

    // MARK: exports (call off the main actor)

    /// The JPEG into Files (and Photos), Peak's high-pass applied when
    /// `peakAmount` > 0; at full size, or `binned` to half the edge (the
    /// free print). In the plate process the file is RGB with the plate's
    /// profile.
    nonisolated static func exportJpeg(
        _ d: Developed, name: String, suffix: String, soft: Double, hard: Double, peakRadius: Double, peakAmount: Double,
        binned: Bool, exporter: Exporter
    ) throws -> URL {
        try exporter.place(fileName: "\(name)\(suffix).jpg") { p in
            _ = try d.exportJpeg(path: p, soft: soft, hard: hard, peakRadius: peakRadius, peakAmount: peakAmount, binned: binned)
        }
    }

    /// The same picture as a 16-bit TIFF (RGB for a plate).
    nonisolated static func exportTiff(
        _ d: Developed, name: String, suffix: String, soft: Double, hard: Double, peakRadius: Double, peakAmount: Double,
        exporter: Exporter
    ) throws -> URL {
        try exporter.place(fileName: "\(name)\(suffix).tif") { p in
            _ = try d.exportTiff16(path: p, soft: soft, hard: hard, peakRadius: peakRadius, peakAmount: peakAmount)
        }
    }

    /// Linear negative + saturation mask, the desktop interchange format.
    /// In the plate process the stacked three-frame plate
    /// (`<name>.plate.tif`), which `mimizan print` prints in colour.
    nonisolated static func exportNegative(_ d: Developed, name: String, exporter: Exporter) throws -> [URL] {
        let stem = d.info().plate != nil ? "\(name).plate" : "\(name).negative"
        let fileName = "\(stem).tif"
        let main = try exporter.place(fileName: fileName) { p in
            _ = try d.exportNegative(path: p)
        }
        var out = [main]
        // The core wrote `<stem>.mask.tif` beside the scratch file; it goes
        // beside the final file under the final name, so a `(2)` pair stays a pair.
        if let mask = exporter.placeSidecar(scratchOf: fileName, beside: main) { out.append(mask) }
        return out
    }

    // MARK: names

    private func updateShot(_ name: String, _ f: (inout Shot) -> Void) {
        guard let i = shots.firstIndex(where: { $0.name == name }) else { return }
        f(&shots[i])
    }

    nonisolated static func nameFor(_ date: Date) -> String { "MLM_" + Format.stamp.string(from: date) }

    nonisolated static func suffix(for filter: Filter) -> String {
        switch filter {
        case .none: return ""
        case .yellow8: return "_Y8"
        case .yellowGreen11: return "_YG11"
        case .orange16: return "_O16"
        case .red25: return "_R25"
        case .green58: return "_G58"
        case .blue47: return "_B47"
        }
    }

    /// The plate in the file name, by the set the frame resolved to.
    nonisolated static func suffix(for plate: PlateState) -> String {
        switch plate.weights.filters {
        case .camera: return "_plate"
        case .wratten: return "_plate_wratten"
        case .channels: return "_plate_channels"
        case .standard: return "_plate_standard"
        case .vivid: return "_plate_vivid"
        case .documentary: return "_plate_documentary"
        case .album: return "_plate_album"
        case .bleach: return "_plate_bleach"
        }
    }

    /// The file-name suffix of a development as it stands: the plate it is in, else its filter.
    nonisolated static func suffix(for settings: DevelopSettings, info: DevelopInfo) -> String {
        info.plate.map { suffix(for: $0) } ?? suffix(for: settings.filter)
    }
}

/// A serial queue for the core's calls: one `Developed` is used from one
/// `Gate`, so its calls never overlap, and the work runs on a thread of
/// the queue's own rather than on Swift's cooperative pool, which a call
/// of several seconds would otherwise block.
final class Gate: @unchecked Sendable {
    private let queue: DispatchQueue

    init(label: String = "ch.bojovic.mimizanlab.gate") {
        queue = DispatchQueue(label: label, qos: .userInitiated)
    }

    func run<T>(_ body: @escaping () -> T) async -> T {
        await withCheckedContinuation { (cont: CheckedContinuation<T, Never>) in
            queue.async { cont.resume(returning: body()) }
        }
    }
}

/// One `beginBackgroundTask`, ended exactly once: by `end()` when the work
/// is done, or by the expiry handler, which must end it or the system
/// terminates the app. The development itself cannot be cut short; ended
/// on expiry, the app is suspended instead and the development finishes
/// when it comes back.
@MainActor
final class BackgroundTask {
    private var id: UIBackgroundTaskIdentifier = .invalid

    init(name: String) {
        id = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self] in
            MainActor.assumeIsolated { self?.end() }
        }
    }

    func end() {
        guard id != .invalid else { return }
        UIApplication.shared.endBackgroundTask(id)
        id = .invalid
    }
}

extension FrameInfo {
    /// A placeholder until the file has been read.
    static let empty = FrameInfo(
        make: "", model: "", width: 0, height: 0, pattern: .rggb, orientation: 1, wbGains: nil, xyzToCam: nil,
        exposure: ExposureInfo(iso: nil, exposureNs: nil, fNumber: nil, focalMm: nil, lens: nil), captured: nil
    )
}

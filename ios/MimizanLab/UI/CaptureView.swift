// The viewfinder screen. On an Apple Log camera the picture is the paper,
// with the paper strip under it for exposure and grade (as on Android);
// elsewhere it is the camera's own preview, desaturated in
// monochrome, untouched in colour. The controls sit outside the picture.
import MimizanCore
import SwiftUI

struct CaptureView: View {
    @Bindable var vm: CaptureViewModel
    let onOpenShot: (String) -> Void
    let onOpenRoll: () -> Void

    @Environment(\.scenePhase) private var scenePhase
    @State private var showSettings = false
    private enum Panel { case filters, aids }
    @State private var panel: Panel?

    var body: some View {
        let state = vm.state
        VStack(spacing: 0) {
            exposureBar

            // The finder fills the height the line, the grade and the
            // shutter leave, as wide as the picture's own aspect allows.
            GeometryReader { geo in
                let aspect = state.frameAspect
                let h = min(geo.size.height, geo.size.width / aspect)
                let w = h * aspect
                ZStack {
                    finder(size: CGSize(width: w, height: h))
                }
                .frame(width: w, height: h)
                .clipped()
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                // The iPad's interface turns a moment after the device does;
                // the new size is the sign that it has.
                .onChange(of: geo.size) { _, _ in vm.refreshOrientation() }
            }

            finderControls
            shutterBar
        }
        .background(Color.black.ignoresSafeArea())
        .foregroundStyle(.white)
        .toast($vm.message)
        .sheet(isPresented: $showSettings) { SettingsSheet(vm: vm) }
        .onAppear { vm.resume() }
        .onDisappear { vm.stop() }
        .onChange(of: state.paperFinder) { _, available in
            if !available && panel == .filters { panel = nil }
        }
        .onChange(of: vm.pendingReview) { _, name in
            if let name {
                onOpenShot(name)
                vm.clearPendingReview()
            }
        }
        .onChange(of: scenePhase) { _, phase in
            switch phase {
            case .active: vm.resume()
            case .background: vm.stop()
            default: break
            }
        }
    }

    private var exposureBar: some View {
        let state = vm.state
        let manual = vm.exposure.manual
        return HStack(spacing: 0) {
            Button { showSettings = true } label: {
                Image(systemName: "gearshape")
                    .frame(width: 52, height: 50).contentShape(Rectangle())
            }
            .accessibilityLabel("Settings")
            Button {
                panel = nil
                if manual { vm.setAuto() } else { vm.enterManual() }
            } label: {
                Text(Format.exposureLine(iso: state.iso, seconds: state.exposureSeconds, manual: manual))
                    .font(.system(size: 14, weight: .medium, design: .monospaced))
                    .lineLimit(1).minimumScaleFactor(0.7)
                    .frame(maxWidth: .infinity, minHeight: 50)
                    .contentShape(Rectangle())
            }
            .accessibilityHint(manual ? "Switch to automatic exposure" : "Set ISO and shutter speed manually")
            .disabled(vm.lens?.hasManualExposure != true)
            Button(action: vm.cycleFlash) {
                Image(systemName: state.flash == .off ? "bolt.slash" : state.flash == .auto ? "bolt.badge.automatic" : "bolt.fill")
                    .foregroundStyle(state.flash == .off ? Color(white: 0.65) : .white)
                    .frame(width: 52, height: 50).contentShape(Rectangle())
            }
            .accessibilityLabel("Flash")
            .accessibilityValue(state.flash == .off ? "Off" : state.flash == .auto ? "Auto" : "On")
            .disabled(vm.lens?.hasFlash != true)
            .opacity(vm.lens?.hasFlash == true ? 1 : 0)
        }
        .buttonStyle(.plain)
        .font(.system(size: 19))
        .padding(.horizontal, 12)
    }

    private var finderControls: some View {
        let dev = vm.develop
        let paper = vm.state.paperFinder
        let filter = dev.isPlate ? Format.plateFilters(dev.plateFilters) : Format.filterShort(dev.filter)
        return VStack(spacing: 0) {
            HStack(spacing: 0) {
                Button(action: vm.nextLens) {
                    Text(vm.lens.map { "\($0.equivalentMm) mm" } ?? "—")
                        .font(.system(size: 13, weight: .medium).monospacedDigit())
                        .frame(width: 56, height: 48).contentShape(Rectangle())
                }
                .accessibilityHint("Switch to the next lens")
                .disabled(vm.lenses.count < 2 || vm.shooting)
                Spacer(minLength: 0)
                ProcessChoice(plate: dev.isPlate, filter: paper ? filter : nil,
                              expanded: panel == .filters, onProcess: vm.setProcess) {
                    panel = panel == .filters ? nil : .filters
                }
                Spacer(minLength: 0)
                Button {
                    panel = panel == .aids ? nil : .aids
                } label: {
                    Image(systemName: "viewfinder")
                        .font(.system(size: 19))
                        .frame(width: 56, height: 48).contentShape(Rectangle())
                }
                .accessibilityLabel("Viewfinder aids")
                .accessibilityValue(panel == .aids ? "Expanded" : "Collapsed")
            }
            .buttonStyle(.plain)

            // Other panels temporarily replace the sliders, never the manual exposure.
            if panel == .aids {
                HStack(spacing: 0) {
                    Chip(label: "Grid", selected: vm.viewfinder.grid, action: vm.toggleGrid)
                    Spacer()
                    Chip(label: "Histogram", selected: vm.viewfinder.showHistogram, action: vm.toggleHistogram)
                    Spacer()
                    Chip(label: "Zebra", selected: vm.viewfinder.zebra, action: vm.toggleZebra)
                }
                .padding(.bottom, 6)
            } else if panel == nil, vm.exposure.manual, let isoRange = vm.isoRange, let exposureRange = vm.exposureRange {
                manualSliders(isoRange: isoRange, exposureRange: exposureRange)
            }
            if paper {
                FilterPanel(expanded: panel == .filters, plate: dev.isPlate, filter: dev.filter,
                            plateFilters: dev.plateFilters, hasMatrix: panel == .filters && dev.isPlate && vm.hasMatrix,
                            lamps: vm.prefs.lamps, onFilter: vm.setFilter, onPlateFilters: vm.setPlateFilters, onLamps: vm.setLamps)
                PaperStrip(soft: vm.prefs.soft, hard: vm.prefs.hard, plate: dev.isPlate ? dev.plateSpace : nil, onBoth: vm.setGrade)
                    .padding(.bottom, 6)
            }
        }
        .padding(.horizontal, 12)
    }

    private var shutterBar: some View {
        let shots = vm.darkroom.shots
        let last = vm.shooting ? nil : shots.first
        return HStack {
            Button(action: vm.openLast) {
                ZStack {
                    Color(white: 0.125)
                    if let t = last?.thumbnail {
                        Image(decorative: t, scale: 1).resizable().aspectRatio(contentMode: .fill)
                    }
                    if vm.shooting || last?.status.isBusy == true {
                        ProgressView().tint(.white)
                    } else if let last, case .failed = last.status {
                        Text("!").bold().foregroundStyle(Color.settingInk)
                    }
                }
                .frame(width: 52, height: 52)
                .clipShape(RoundedRectangle(cornerRadius: 3))
                .overlay(RoundedRectangle(cornerRadius: 3).strokeBorder(.white.opacity(0.25), lineWidth: 1))
            }
            .accessibilityLabel("Last shot")
            .disabled(!vm.shooting && last == nil)
            Spacer()
            ShutterButton(enabled: vm.canShoot, action: vm.capture)
            Spacer()
            Button(action: onOpenRoll) {
                VStack(spacing: 5) {
                    Image(systemName: "square.grid.2x2").font(.system(size: 21, weight: .light))
                    Text("\(shots.count)").font(.caption.monospacedDigit())
                }
                .frame(width: 52, height: 52).contentShape(Rectangle())
            }
            .accessibilityLabel("Roll")
            .accessibilityValue("\(shots.count) frames")
            .disabled(vm.shooting)
        }
        .buttonStyle(.plain)
        .padding(.horizontal, 24)
        .padding(.vertical, 12)
    }

    @ViewBuilder
    private func finder(size: CGSize) -> some View {
        let state = vm.state
        if let renderer = vm.renderer {
            FinderView(renderer: renderer)
                .contentShape(Rectangle())
                .gesture(
                    SpatialTapGesture().onEnded { e in
                        vm.focusAt(CGPoint(x: e.location.x / size.width, y: e.location.y / size.height))
                    }
                )
                .simultaneousGesture(LongPressGesture(minimumDuration: 0.5).onEnded { _ in vm.clearFocus() })
        } else {
            Text("No Metal device").foregroundStyle(.red)
        }
        if state.lens == nil, state.error == nil, !vm.permissionDenied {
            ProgressView().tint(.white)
        }
        if vm.viewfinder.grid {
            Path { p in
                for x in [size.width / 3, size.width * 2 / 3] {
                    p.move(to: CGPoint(x: x, y: 0)); p.addLine(to: CGPoint(x: x, y: size.height))
                }
                for y in [size.height / 3, size.height * 2 / 3] {
                    p.move(to: CGPoint(x: 0, y: y)); p.addLine(to: CGPoint(x: size.width, y: y))
                }
            }
            .stroke(Color.white.opacity(0.45), lineWidth: 1)
            .allowsHitTesting(false)
        }
        if vm.viewfinder.showHistogram {
            HistogramView(bins: state.histogram)
                .frame(width: 120, height: 56)
                .padding(8)
                .onTapGesture { vm.toggleHistogram() }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
        }
        if let point = state.focusPoint {
            FocusMark(point: point, size: size, adjusting: state.adjustingFocus)
                .allowsHitTesting(false)
        }
        if state.capturing {
            Color.black.opacity(0.5).allowsHitTesting(false)
        }
        if vm.permissionDenied {
            VStack(spacing: 8) {
                Text("Camera access is off.").foregroundStyle(.red)
                Button("Open Settings") {
                    if let u = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(u) }
                }
            }
        } else if let e = state.error {
            Text(e).foregroundStyle(.red).multilineTextAlignment(.center).padding()
        }
    }

    /// ISO and time by hand, over the range of the format the still is taken in.
    private func manualSliders(isoRange: ClosedRange<Double>, exposureRange: ClosedRange<Double>) -> some View {
        let exposure = vm.exposure
        let iso = exposure.iso ?? isoRange.lowerBound
        let t = exposure.seconds ?? exposureRange.lowerBound
        return VStack(spacing: 2) {
            LabeledSlider(
                label: "ISO \(Int(iso))",
                value: Binding(
                    get: { Format.isoToSlider(iso, lo: isoRange.lowerBound, hi: isoRange.upperBound) },
                    set: { vm.setManual(iso: Format.sliderToIso($0, lo: isoRange.lowerBound, hi: isoRange.upperBound), seconds: t) }
                )
            )
            LabeledSlider(
                label: Format.shutter(seconds: t),
                value: Binding(
                    get: { Format.secondsToSlider(t, lo: exposureRange.lowerBound, hi: exposureRange.upperBound) },
                    set: { vm.setManual(iso: iso, seconds: Format.sliderToSeconds($0, lo: exposureRange.lowerBound, hi: exposureRange.upperBound)) }
                )
            )
            if vm.lens?.hasFlash == true && vm.state.flash == .auto {
                Text("Auto flash is off in manual exposure.").font(.caption).foregroundStyle(.gray)
            }
        }
        .padding(.bottom, 12)
    }
}

/// The bracket remains until the user clears the pin; only the hint fades.
private struct FocusMark: View {
    let point: CGPoint
    let size: CGSize
    let adjusting: Bool
    @State private var showHint = false

    var body: some View {
        let x = point.x * size.width
        let y = point.y * size.height
        ZStack {
            Path { path in
                let radius: CGFloat = adjusting ? 32 : 26
                for dx in [-radius, radius] {
                    for dy in [-radius, radius] {
                        path.move(to: CGPoint(x: x + dx * 0.65, y: y + dy))
                        path.addLine(to: CGPoint(x: x + dx, y: y + dy))
                        path.addLine(to: CGPoint(x: x + dx, y: y + dy * 0.65))
                    }
                }
            }
            .stroke(.white, lineWidth: 1.5)
            Text("Focus · Meter   Hold to clear")
                .font(.system(size: 11, weight: .medium))
                .position(x: min(max(x, 78), size.width - 78), y: y + 54 > size.height ? y - 44 : y + 44)
                .opacity(showHint ? 1 : 0)
                .task(id: point) {
                    showHint = true
                    do { try await Task.sleep(for: .milliseconds(1500)) } catch { return }
                    withAnimation(.easeOut(duration: 0.2)) { showHint = false }
                }
        }
        .shadow(color: .black.opacity(0.85), radius: 1.5, y: 1)
    }
}

/// A licence text of a third-party library, shipped in the bundle as
/// `<resource>.txt` and shown as it is written.
private struct LicenseText: View {
    let title: String
    let resource: String

    private var text: String {
        guard let url = Bundle.main.url(forResource: resource, withExtension: "txt"),
              let text = try? String(contentsOf: url, encoding: .utf8) else {
            return "The text is missing from this build. It is at https://www.gnu.org/licenses/old-licenses/lgpl-2.1.txt"
        }
        return text
    }

    var body: some View {
        ScrollView {
            Text(verbatim: text)
                .font(.caption2)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(16)
        }
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
    }
}

private struct SeparationBenchmark: View {
    let darkroom: Darkroom

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text("Compare CPU FP64, CPU FP32 and GPU FP32 Dubois separation on the latest RAW. No pictures are changed or exported.")
                    .font(.footnote).foregroundStyle(Color(white: 0.7))
                if let name = darkroom.benchmarking {
                    ProgressView("Benchmarking \(name).dng…")
                } else if let shot = darkroom.shots.first {
                    Text(verbatim: "\(shot.name).dng").font(.subheadline.monospaced())
                    if darkroom.developing != nil || shot.status.isBusy {
                        ProgressView("Waiting for the darkroom to finish…")
                    } else {
                        Button("Run benchmark") {
                            Task { await darkroom.benchmarkSeparation(shot.name) }
                        }
                        .buttonStyle(.bordered)
                    }
                } else {
                    Text("Take a picture first. There is no RAW on the roll.")
                }
                if let report = darkroom.benchmarkReport {
                    Divider()
                    ShareLink(item: report) { Label("Share report", systemImage: "square.and.arrow.up") }
                    Text(verbatim: report).font(.caption.monospaced()).textSelection(.enabled)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(24)
        }
        .navigationTitle("Separation benchmark")
        .navigationBarTitleDisplayMode(.inline)
    }
}

struct SettingsSheet: View {
    @Bindable var vm: CaptureViewModel
    @Environment(\.dismiss) private var dismiss
    @State private var confirmDeleteAll = false

    /// The match as the Settings tell it: the current lens's stops and
    /// where they come from (its own frames, the other lenses' pool, the
    /// curve's own white), then every measured lens in one line.
    static func matchLine(_ match: FinderMatches, lens: String?) -> String {
        let stops = Format.stops(match.stops(lens: lens))
        let own = match.count(lens: lens)
        let head: String
        if match.count == 0 {
            head = "Exposure match: \(stops) stops, the curve's own white; the first frames measure it."
        } else if own == 0 {
            head = "Exposure match: \(stops) stops from the other lenses' \(match.count) frame\(match.count == 1 ? "" : "s"); this lens's first frames measure its own."
        } else {
            head = "Exposure match: \(stops) stops from \(own) frame\(own == 1 ? "" : "s") on this lens."
        }
        let perLens = match.lenses.map { "\($0) \(Format.stops(match.stops(lens: $0))) (\(match.count(lens: $0)))" }
        let tail = perLens.count > 1 ? " Lenses: \(perLens.joined(separator: ", ")). " : (perLens.isEmpty ? "" : " ")
        return head + tail + (match.count > 0 ? "Each frame is a line in finder-match.json, below." : "")
    }

    private var developmentHelp: some View {
        let paper = vm.state.paperFinder
        return DisclosureGroup("Development and gestures") {
            VStack(alignment: .leading, spacing: 10) {
                Text("Separation reads luminance and colour separately. AMaZE is faster. Changing the reading affects new frames and frames you develop again.")
                Text(paper
                    ? "JPEG saves a print and stays in the finder. Developer opens each shot. Raw keeps the frame on the roll for later."
                    : "Developer opens each shot. Raw keeps the frame on the roll for later.")
                Text(paper
                    ? "The paper and lamps under the finder set the starting print for new frames and automatic JPEGs. Changes in the developer stay with that picture."
                    : "Adjust the paper and lamps in the developer. Each frame starts at the base print with both lamps at zero.")
                Text("Drag the paper strip left for a darker print or right for a lighter one. Spread two fingers for a softer grade or pinch for a harder one. Double-tap to reset, then double-tap again to restore.")
                Text("Tap Mono or Color to switch process. Tap the filter name to reveal the filters and, in Color, the red and blue lamps. Drag a lamp to adjust it or double-tap to reset or restore.")
                Text("Peak sharpens the 1:1 view and exports, not the finder. Auto measures each negative. Tap Peak in the developer to set a custom radius and amount for that picture.")
            }
            .font(.footnote)
            .foregroundStyle(Color(white: 0.7))
            .padding(.vertical, 8)
        }
    }

    private var finderDiagnostics: some View {
        DisclosureGroup("Camera diagnostics") {
            VStack(alignment: .leading, spacing: 10) {
                if vm.state.paperFinder {
                    let match = vm.prefs.finderMatch
                    HStack {
                        Text("Paper finder · \(vm.state.finderFormat)")
                        Spacer()
                        Button("Reset") { vm.prefs.resetFinderMatch() }
                            .disabled(match.count == 0)
                            .accessibilityLabel("Reset exposure match")
                    }
                    Text(SettingsSheet.matchLine(match, lens: vm.lens?.label))
                } else if !vm.prefs.quickShutter {
                    Text("The paper finder needs Apple Log and a Bayer RAW still from the same camera: an iPhone 15 Pro or a later Pro.")
                }
                Text(vm.state.finderNote.isEmpty ? "Opening the camera…" : vm.state.finderNote)
                Text(vm.state.formatsFile.isEmpty ? "formats.json not written yet." : vm.state.formatsFile)
                ShareLink(item: FormatDump.url) { Label("formats.json", systemImage: "square.and.arrow.up") }
                    .disabled(!FormatDump.exists)
                ShareLink(item: FinderMatchLog.url) { Label("finder-match.json", systemImage: "square.and.arrow.up") }
                    .disabled(!FinderMatchLog.exists)
            }
            .font(.footnote)
            .foregroundStyle(Color(white: 0.7))
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.vertical, 8)
        }
    }

    var body: some View {
        let shots = vm.darkroom.shots
        let paperFinder = vm.state.paperFinder
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 8) {
                    Text("Development").font(.headline)
                    DemosaicRow(mode: vm.prefs.demosaic, onMode: vm.setDemosaic)
                    if paperFinder {
                        PeakRow(mode: vm.prefs.peakMode, modes: PeakMode.standing, onMode: vm.setPeakMode)
                    }
                    ShotRow(mode: vm.shotMode, modes: vm.shotModes, onMode: vm.setShotMode)
                    HStack(spacing: 6) {
                        Text("Color space")
                        Spacer(minLength: 8)
                        ForEach(PlateSpace.all, id: \.self) { sp in
                            Chip(label: Format.plateSpace(sp), selected: vm.prefs.plateSpace == sp) { vm.setPlateSpace(sp) }
                        }
                    }
                    developmentHelp

                    Text("Viewfinder").font(.headline).padding(.top, 16)
                    if vm.state.swapsForStill || vm.prefs.quickShutter {
                        Toggle("Quick shutter", isOn: Binding(get: { vm.prefs.quickShutter }, set: vm.setQuickShutter))
                            .tint(Color(white: 0.55))
                            .disabled(vm.shooting)
                        Text("Keeps Bayer RAW ready to shoot. Turn off for the paper finder and automatic JPEG.")
                            .font(.caption).foregroundStyle(.gray)
                    }
                    finderDiagnostics
                    if MimizanCore.separationBenchmarkEnabled() {
                        NavigationLink("Separation benchmark") {
                            SeparationBenchmark(darkroom: vm.darkroom)
                        }
                    }

                    Text("Full resolution").font(.headline).padding(.top, 16)
                    UnlockSection(entitlements: vm.darkroom.entitlements)

                    Text("Storage").font(.headline).padding(.top, 16)
                    HStack {
                        VStack(alignment: .leading) {
                            Text("Raw frames in Files › Mimizan Lab: \(shots.count) · \(Format.bytes(vm.darkroom.cacheBytes))")
                            Text("Pictures in Files and Photos are not touched.").font(.caption).foregroundStyle(.gray)
                        }
                        Spacer()
                        // Not while a frame is being written: its files would land after the sweep.
                        Button("Delete all") { confirmDeleteAll = true }.disabled(shots.isEmpty || shots.contains { $0.status == .saving })
                    }

                    Text("engine \(version()) · core \(coreVersion()) · \(workerThreads()) threads")
                        .font(.caption).foregroundStyle(.gray).padding(.top, 16)
                    Text("Copyright (C) 2026 Dragan Bojovic. All rights reserved.")
                        .font(.caption).foregroundStyle(.gray)

                    // The libraries of others this app links, each under its
                    // own licence. The line above is the app's own and says
                    // nothing about them; these say nothing about the app.
                    DisclosureGroup("Third-party software") {
                        VStack(alignment: .leading, spacing: 10) {
                            Text("This app uses [rawler](https://github.com/dnglab/dnglab), a RAW decoding library by Daniel Vogelbacher and Pedro Côrte-Real. rawler and its use are covered by the GNU Lesser General Public License, version 2.1; its source is at the link.")
                                .font(.caption).foregroundStyle(.gray)
                            NavigationLink("GNU Lesser General Public License 2.1") {
                                LicenseText(title: "LGPL 2.1", resource: "LGPL-2.1")
                            }
                            .font(.subheadline)
                            Text("The bindings between Swift and the core are generated by [UniFFI](https://github.com/mozilla/uniffi-rs) from Mozilla, under the [Mozilla Public License 2.0](https://www.mozilla.org/MPL/2.0/); its source is at the link.")
                                .font(.caption).foregroundStyle(.gray)
                        }
                        .padding(.vertical, 8)
                    }
                    .padding(.top, 16)
                }
                .padding(.horizontal, 24)
                .padding(.vertical, 8)
            }
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .toast(Bindable(vm.darkroom.entitlements).message)
            .alert("Delete all \(shots.count) frames?", isPresented: $confirmDeleteAll) {
                Button("Delete all", role: .destructive) { vm.darkroom.deleteAll() }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("Deletes every DNG in Files › Mimizan Lab (\(Format.bytes(vm.darkroom.cacheBytes))). Exported pictures stay.")
            }
        }
        .tint(.white)
    }
}

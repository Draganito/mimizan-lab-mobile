// The viewfinder screen. On an Apple Log camera the picture is the paper,
// with the paper strip under it for exposure and grade (as on Android);
// elsewhere it is the camera's own preview, desaturated in
// monochrome, untouched in colour. One line names the process and the
// exposure, the shutter sits below. The print is made afterwards, in the
// developer.
import MimizanCore
import SwiftUI

struct CaptureView: View {
    @Bindable var vm: CaptureViewModel
    let onOpenShot: (String) -> Void
    let onOpenRoll: () -> Void

    @Environment(\.scenePhase) private var scenePhase
    @State private var showSettings = false

    var body: some View {
        let state = vm.state
        let lens = vm.lens
        let develop = vm.develop
        let shots = vm.darkroom.shots
        let exposure = vm.exposure
        VStack(spacing: 0) {
            // The line above the finder: process, exposure, flash, A/M.
            HStack(spacing: 16) {
                Button(develop.isPlate ? "Color" : "Mono") {
                    vm.setProcess(develop.isPlate ? .mono : .plate)
                }
                .font(.subheadline.weight(.semibold))
                Spacer()
                Text(Format.exposureLine(iso: state.iso, seconds: state.exposureSeconds, manual: exposure.manual))
                    .font(.subheadline.monospaced())
                    .foregroundStyle(exposure.manual ? Color.settingInk : .white)
                if lens?.hasFlash == true {
                    Button(action: vm.cycleFlash) {
                        Image(systemName: state.flash == .off ? "bolt.slash" : state.flash == .auto ? "bolt.badge.automatic" : "bolt.fill")
                            .foregroundStyle(state.flash == .off ? .gray : .white)
                    }
                }
                Button(exposure.manual ? "M" : "A") {
                    if exposure.manual { vm.setAuto() } else { vm.enterManual() }
                }
                .font(.subheadline.bold())
                .foregroundStyle(exposure.manual ? Color.settingInk : .white)
                .disabled(lens?.hasManualExposure != true)
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 8)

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
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                // The iPad's interface turns a moment after the device does;
                // the new size is the sign that it has.
                .onChange(of: geo.size) { _, _ in vm.refreshOrientation() }
            }

            // The standing paper under the finder, the pair that the
            // paper finder, the automatic JPEG and a new frame start from,
            // as one strip: a drag is the exposure, a spread the grade.
            // Only where the finder is the paper and answers the gesture;
            // elsewhere the paper is set in the developer, on the picture.
            if state.paperFinder {
                PaperStrip(soft: vm.prefs.soft, hard: vm.prefs.hard, plate: develop.isPlate ? develop.plateSpace : nil, onBoth: vm.setGrade)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                // In Color the plate's two lamps, under the paper as on the
                // desktop: red in the left half, blue in the right. The
                // finder is the paper under them, so a move shows the colour.
                if develop.isPlate {
                    LampStrip(red: vm.prefs.lampRed, blue: vm.prefs.lampBlue, onBoth: vm.setLamps)
                        .padding(.horizontal, 12)
                        .padding(.top, FilterStrip.gap - 6)
                        .padding(.bottom, 6)
                }
            }

            // The hand's two sliders, only in M. In A the automatics expose
            // and the paper is corrected in the developer, where the stops
            // are real.
            if exposure.manual, let l = lens, let isoRange = vm.isoRange, let exposureRange = vm.exposureRange {
                manualSliders(l, isoRange: isoRange, exposureRange: exposureRange)
            }

            HStack {
                let last = vm.shooting ? nil : shots.first
                Button(action: vm.openLast) {
                    ZStack {
                        RoundedRectangle(cornerRadius: 6).fill(Color(white: 0.125))
                        if let t = last?.thumbnail {
                            Image(decorative: t, scale: 1).resizable().aspectRatio(contentMode: .fill)
                                .clipShape(RoundedRectangle(cornerRadius: 6))
                        }
                        if vm.shooting {
                            ProgressView().tint(.white)
                        } else if let last {
                            switch last.status {
                            case .saving, .queued, .developing: ProgressView().tint(.white)
                            case .failed: Text("!").bold().foregroundStyle(.red)
                            default: EmptyView()
                            }
                        }
                    }
                    .frame(width: 56, height: 56)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Last shot")
                .disabled(!vm.shooting && last == nil)
                Spacer()
                ShutterButton(enabled: vm.canShoot, action: vm.capture)
                Spacer()
                Button(action: onOpenRoll) {
                    Text("\(shots.count)\nroll").multilineTextAlignment(.center).frame(width: 56)
                }
                .disabled(vm.shooting)
            }
            .padding(.horizontal, 24)
            .padding(.vertical, 12)
        }
        .background(Color.black.ignoresSafeArea())
        .foregroundStyle(.white)
        .toast($vm.message)
        .sheet(isPresented: $showSettings) { SettingsSheet(vm: vm) }
        .onAppear { vm.resume() }
        .onDisappear { vm.stop() }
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
        if let f = state.focusPoint {
            // The tap also meters here. Say so, and how to let go.
            VStack(spacing: 2) {
                RoundedRectangle(cornerRadius: 4)
                    .stroke(state.adjustingFocus ? Color.white : Color(red: 0.73, green: 1, blue: 0.4), lineWidth: 1.5)
                    .frame(width: 72, height: 72)
                Text("focus · meter\nhold to clear")
                    .font(.caption2)
                    .multilineTextAlignment(.center)
                    .foregroundStyle(.white.opacity(0.8))
            }
            .position(x: f.x * size.width, y: f.y * size.height + 16)
            .allowsHitTesting(false)
        }
        // The finder's own controls sit along its lower edge, the picture
        // above them clear: bottom left the lens, the histogram over it;
        // bottom right the gear, a gap, and the three aids.
        HStack(alignment: .bottom) {
            VStack(alignment: .leading, spacing: 0) {
                if vm.viewfinder.showHistogram {
                    HistogramView(bins: state.histogram)
                        .frame(width: 120, height: 56)
                        .padding(8)
                        .onTapGesture { vm.toggleHistogram() }
                }
                Button { vm.nextLens() } label: {
                    Text(lensLabel)
                        .font(.caption)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                }
                .disabled(vm.lenses.count < 2 || vm.shooting)
            }
            .padding(pad ? 12 : 6)
            Spacer()
            VStack(spacing: pad ? 8 : 4) {
                aid("gearshape", on: true) { showSettings = true }
                    .padding(.bottom, pad ? 16 : 8)
                aid("grid", on: vm.viewfinder.grid) { vm.toggleGrid() }
                aid("chart.bar.xaxis", on: vm.viewfinder.showHistogram) { vm.toggleHistogram() }
                aid("circle.lefthalf.filled", on: vm.viewfinder.zebra) { vm.toggleZebra() }
            }
            .padding(pad ? 12 : 6)
        }
        .frame(maxHeight: .infinity, alignment: .bottom)
        .foregroundStyle(.white)
        .shadow(color: .black.opacity(0.55), radius: 2, y: 1)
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

    private var lensLabel: String {
        vm.lens.map { "\($0.label)  \($0.equivalentMm) mm" } ?? ""
    }

    /// iPad targets are twice the phone's. A 32 pt symbol is too small to hit on the mini.
    private var pad: Bool { UIDevice.current.userInterfaceIdiom == .pad }

    private func aid(_ symbol: String, on: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(pad ? .title2 : .caption)
                .frame(width: pad ? 64 : 32, height: pad ? 64 : 32)
                .contentShape(Rectangle())
                .foregroundStyle(on ? .white : .white.opacity(0.45))
        }
        .buttonStyle(.plain)
    }

    /// ISO and time by hand, over the range of the format the still is taken in.
    private func manualSliders(_ l: LensInfo, isoRange: ClosedRange<Double>, exposureRange: ClosedRange<Double>) -> some View {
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
            Text(l.hasFlash
                ? "Manual: the finder shows this exposure. Auto flash does not fire; On fires once. A is the automatics."
                : "Manual: the finder shows this exposure. A is the automatics.")
                .font(.caption).foregroundStyle(.gray)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 4)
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

    var body: some View {
        let shots = vm.darkroom.shots
        let paperFinder = vm.state.paperFinder
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 8) {
                    Text("Development").font(.headline)
                    DemosaicRow(mode: vm.prefs.demosaic, onMode: vm.setDemosaic)
                    Text("How a new frame is made, and a frame developed again from the roll. Separation is the start: luminance and colour are read apart, with the default bands. AMaZE can be switched on, and it is faster. The grade, the filters and the paper stay either way. A picture already developed stays until it is developed again.")
                        .font(.caption).foregroundStyle(.gray)
                    Text(paperFinder
                        ? "The standing paper is under the finder. The slider is the grade: hard light against soft, in stops; zero is the paper's grade 2, left is softer, right harder. The strip is the exposure: left prints darker, right lighter; double-tap it for the base print. The viewfinder, the automatic JPEG and a new frame start there. In the developer the grade is the picture's own and stays with it. In Color the two bars under the strip are the red and the blue lamp of the print: a drag gives that colour more light or less, a double tap is zero. They stand like the paper, and in the developer they are the picture's own."
                        : "On this device the finder is the camera's picture, so the paper is set in the developer, on each picture, where it shows at once: the slider is the grade, the strip the exposure, a double tap the base print. In Color the two bars under the strip are the red and the blue lamp of the print: a drag gives that colour more light or less, a double tap is zero. A new frame starts at the base print with both lamps at zero.")
                        .font(.caption).foregroundStyle(.gray)
                    // The standing Peak only matters where a print leaves without
                    // the developer: the automatic JPEG. Elsewhere every frame
                    // starts at Auto and the developer sets Off or Custom on it.
                    if paperFinder {
                        PeakRow(mode: vm.prefs.peakMode, modes: PeakMode.standing, onMode: vm.setPeakMode)
                        Text("The standing Peak: the automatic JPEG, and where a new frame starts. Auto measures each negative. A hand pair is set in the developer and stays with that picture. The viewfinder does not show Peak.")
                            .font(.caption).foregroundStyle(.gray)
                    }
                    ShotRow(mode: vm.shotMode, modes: vm.shotModes, onMode: vm.setShotMode)
                    Text(paperFinder
                        ? "JPEG writes the picture and stays here. Developer opens it. Raw keeps the frame for later, and the picture waits for Export."
                        : "Developer opens the picture. Raw keeps the frame for later, and the picture waits for Export.")
                        .font(.caption).foregroundStyle(.gray)
                    Text("Color space").font(.subheadline).padding(.top, 8)
                    HStack(spacing: 6) {
                        ForEach(PlateSpace.all, id: \.self) { sp in
                            Chip(label: Format.plateSpace(sp), selected: vm.prefs.plateSpace == sp) { vm.setPlateSpace(sp) }
                        }
                    }

                    Text("Viewfinder").font(.headline).padding(.top, 16)
                    if vm.state.swapsForStill || vm.prefs.quickShutter {
                        Toggle("Quick shutter", isOn: Binding(get: { vm.prefs.quickShutter }, set: vm.setQuickShutter))
                            .disabled(vm.shooting)
                        Text("Keeps Bayer RAW ready without switching formats at the shutter. The finder shows the camera’s picture. Use Raw to stay in the finder or Developer to open each frame. Turn off for the paper finder and automatic JPEG.")
                            .font(.caption).foregroundStyle(.gray)
                    }
                    if paperFinder {
                        let match = vm.prefs.finderMatch
                        let here = vm.lens?.label
                        HStack {
                            VStack(alignment: .leading) {
                                Text("The paper, from the \(vm.state.finderFormat) stream.")
                                Text(SettingsSheet.matchLine(match, lens: here))
                                    .font(.caption).foregroundStyle(.gray)
                            }
                            Spacer()
                            Button("Reset") { vm.prefs.resetFinderMatch() }.disabled(match.count == 0)
                        }
                    } else if !vm.prefs.quickShutter {
                        Text("The camera's picture. The paper needs Apple Log and a Bayer RAW still from the same camera: an iPhone 15 Pro or a later Pro.")
                            .font(.caption).foregroundStyle(.gray)
                    }
                    // The step that decided it, in the words a tester can
                    // photograph, and the two files to send, shared from
                    // here so nobody has to find them in Files.
                    Text(vm.state.finderNote.isEmpty ? "Opening the camera…" : vm.state.finderNote)
                        .font(.caption).foregroundStyle(.gray)
                    Text(vm.state.formatsFile.isEmpty ? "formats.json not written yet." : vm.state.formatsFile)
                        .font(.caption).foregroundStyle(.gray)
                    HStack(spacing: 16) {
                        ShareLink(item: FormatDump.url) { Label("formats.json", systemImage: "square.and.arrow.up") }
                            .disabled(!FormatDump.exists)
                        ShareLink(item: FinderMatchLog.url) { Label("finder-match.json", systemImage: "square.and.arrow.up") }
                            .disabled(!FinderMatchLog.exists)
                    }
                    .font(.subheadline)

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
                    Text("Third-party software").font(.headline).padding(.top, 16)
                    Text("This app uses [rawler](https://github.com/dnglab/dnglab), a RAW decoding library by Daniel Vogelbacher and Pedro Côrte-Real. rawler and its use are covered by the GNU Lesser General Public License, version 2.1; its source is at the link.")
                        .font(.caption).foregroundStyle(.gray)
                    NavigationLink("GNU Lesser General Public License 2.1") {
                        LicenseText(title: "LGPL 2.1", resource: "LGPL-2.1")
                    }
                    .font(.subheadline)
                    Text("The bindings between Swift and the core are generated by [UniFFI](https://github.com/mozilla/uniffi-rs) from Mozilla, under the [Mozilla Public License 2.0](https://www.mozilla.org/MPL/2.0/); its source is at the link.")
                        .font(.caption).foregroundStyle(.gray)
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
    }
}

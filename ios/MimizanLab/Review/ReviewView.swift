// Review: the print fits above the same controls as the paper finder.
import MimizanCore
import SwiftUI

struct ReviewView: View {
    let name: String
    @State private var vm = ReviewViewModel()
    @State private var showInfo = false
    @AppStorage("review_histogram") private var showHistogram = false
    private enum Panel { case filters, peak }
    @State private var panel: Panel?

    var body: some View {
        let shot = vm.shot
        let prefs = vm.darkroom.prefs
        // The negative in memory was developed with the other reading. The
        // old picture stays off the screen; Develop again is the whole of it.
        let readingApart = vm.darkroom.current?.name == name && vm.darkroom.current?.settings.demosaic != prefs.demosaic
        VStack(spacing: 0) {
            ZStack {
                if readingApart {
                    ReadingPrompt(status: shot?.status) { vm.develop() }
                } else if let pv = vm.preview, let info = vm.info {
                    ZoomableNegative(
                        preview: pv, fullWidth: Int(info.uprightWidth), fullHeight: Int(info.uprightHeight), detail: vm.detail,
                        onVisibleRegion: { x, y, w, h in vm.requestDetail(x: x, y: y, w: w, h: h) },
                        onZoomedOut: { vm.clearDetail() }
                    )
                } else if vm.needsDevelop {
                    DevelopPrompt(status: shot?.status) { vm.develop() }
                } else {
                    ProgressView().tint(.white)
                }
                if vm.busy || vm.exporting != nil {
                    VStack { ProgressView().progressViewStyle(.linear).tint(.white); Spacer() }
                }
                if showHistogram && !readingApart && !vm.histogram.isEmpty {
                    HistogramView(bins: vm.histogram, rgb: vm.histogramRgb)
                        .frame(width: 128, height: 48).padding(8)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                        .allowsHitTesting(false)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)

            if vm.info != nil && !readingApart {
                let grade = vm.print.grade
                let plateFilters = shot?.settings.plateFilters ?? prefs.plateFilters
                VStack(spacing: 0) {
                    panelHeader(plateFilters: plateFilters)
                    FilterPanel(expanded: panel == .filters, plate: vm.plate != nil, filter: vm.filter,
                                plateFilters: plateFilters, hasMatrix: vm.info?.hasColourMatrix ?? false,
                                lamps: vm.print.lamps, onFilter: vm.setFilter, onPlateFilters: vm.setPlateFilters, onLamps: vm.setLamps)
                    if panel == .peak { peakControls }
                    PaperStrip(soft: grade.soft, hard: grade.hard, plate: vm.plate?.space, onBoth: vm.setGrade)
                }
                .padding(.horizontal, 12)
                .padding(.bottom, 10)
            }
        }
        .background(Color.black.ignoresSafeArea())
        .foregroundStyle(.white)
        .navigationTitle(name)
        .navigationBarTitleDisplayMode(.inline)
        .toolbarColorScheme(.dark, for: .navigationBar)
        .toolbarBackground(Color.black, for: .navigationBar)
        .toolbarBackground(.visible, for: .navigationBar)
        .toolbar {
            ToolbarItem(placement: .principal) {
                VStack(spacing: 0) {
                    Text(name).font(.caption.monospaced())
                    if let m = shot?.meta {
                        Text("\(m.lens) · \(Format.iso(m.iso)) · \(Format.shutter(m.exposureNs))" + (m.fNumber.map { String(format: " · f/%.1f", $0) } ?? ""))
                            .font(.caption2).foregroundStyle(.gray)
                    }
                }
                .lineLimit(1)
                .minimumScaleFactor(0.75)
            }
            ToolbarItemGroup(placement: .topBarTrailing) {
                Button { showHistogram.toggle() } label: {
                    Image(systemName: showHistogram ? "chart.bar.fill" : "chart.bar")
                }
                .accessibilityLabel(showHistogram ? "Hide histogram" : "Show histogram")
                .disabled(readingApart || vm.histogram.isEmpty)
                Button { showInfo = true } label: { Image(systemName: "info.circle") }.disabled(vm.info == nil)
                if let u = vm.shareURL {
                    ShareLink(item: u) { Image(systemName: "square.and.arrow.up") }
                } else {
                    Image(systemName: "square.and.arrow.up").foregroundStyle(.gray)
                }
            }
        }
        .sheet(isPresented: $showInfo) {
            if let info = vm.info {
                NavigationStack {
                    ScrollView {
                        Text(Format.prettyJson(info.json)).font(.caption.monospaced()).padding(16)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .navigationTitle("Development")
                    .navigationBarTitleDisplayMode(.inline)
                }
            }
        }
        .sheet(isPresented: $vm.unlockRequested) { UnlockSheet(entitlements: vm.darkroom.entitlements) }
        .toast($vm.message, tint: Color(white: 0.16))
        .task(id: name) { vm.open(name) }
    }

    /// Export stays beside the process even when a panel is open.
    private func panelHeader(plateFilters: PlateFilters) -> some View {
        let plate = vm.plate != nil
        let filter = plate ? Format.plateFilters(plateFilters) : Format.filterShort(vm.filter)
        return HStack(spacing: 0) {
            Button {
                panel = panel == .peak ? nil : .peak
            } label: {
                Text("Peak")
                    .font(.system(size: 14, weight: .medium))
                    .frame(width: 56, height: 48)
                    .overlay(alignment: .bottom) {
                        if panel == .peak {
                            Rectangle().fill(Color.settingInk).frame(width: 16, height: 2).padding(.bottom, 6)
                        }
                    }
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityValue("\(vm.print.peak.mode.label), \(panel == .peak ? "expanded" : "collapsed")")
            Spacer(minLength: 0)
            ProcessChoice(plate: plate, filter: filter, expanded: panel == .filters, onProcess: vm.setProcess) {
                panel = panel == .filters ? nil : .filters
            }
            Spacer(minLength: 0)
            exportButton
        }
    }

    private var exportButton: some View {
        let plate = vm.plate
        let full = vm.fullResolution
        return Menu {
            let peak = vm.peakApplied.amount > 0 ? ", peak" : ""
            let rgb = plate.map { " \(Format.plateSpace($0.space))" } ?? ""
            Button("JPEG\(rgb)\(peak)\(full ? "" : ", half size")") { vm.exportJpeg() }
            // The locked exports stay in the menu: tapping one offers the purchase.
            let tiff = "TIFF 16-bit\(rgb)\(peak)"
            let negative = plate != nil ? "Negative (linear TIFF, three frames + mask)" : "Negative (linear TIFF + mask)"
            Button { vm.exportTiff() } label: { if full { Text(tiff) } else { Label(tiff, systemImage: "lock") } }
            Button { vm.exportNegative() } label: { if full { Text(negative) } else { Label(negative, systemImage: "lock") } }
            Button("DNG (already in Files)") { vm.exportDng() }
        } label: {
            Text(vm.exporting == nil ? "Export" : "Saving…")
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(.white)
                .lineLimit(1).minimumScaleFactor(0.8)
                .frame(width: 56, height: 48)
                .contentShape(Rectangle())
        }
        .menuIndicator(.hidden)
        .disabled(vm.exporting != nil)
        .opacity(vm.exporting == nil ? 1 : 0.55)
    }

    private var peakControls: some View {
        let peak = vm.print.peak
        return VStack(spacing: 4) {
            PeakRow(mode: peak.mode, modes: PeakMode.allCases, onMode: vm.setPeakMode)
            if peak.mode == .custom {
                let lim = Prefs.peakLimits
                LabeledSlider(label: String(format: "peak σ %.2f", peak.radius), value: Binding(get: { peak.radius }, set: { vm.setPeak(radius: $0, amount: peak.amount) }), range: lim.radiusMin...lim.radiusMax)
                LabeledSlider(label: String(format: "peak ×%.2f", peak.amount), value: Binding(get: { peak.amount }, set: { vm.setPeak(radius: peak.radius, amount: $0) }), range: 0...lim.amountMax)
            }
        }
        .padding(.bottom, 12)
    }
}

/// The standing reading and this negative disagree. Black ground, the
/// button, no picture and no sentence. A pass already running shows its
/// own line, the same ones as `DevelopPrompt`.
private struct ReadingPrompt: View {
    let status: ShotStatus?
    let onDevelop: () -> Void

    var body: some View {
        VStack(spacing: 12) {
            switch status {
            case .queued: ProgressView().tint(.white); Text("Queued")
            case .developing: ProgressView().tint(.white); Text("Developing…")
            case let .failed(m):
                Text(m).foregroundStyle(Color(red: 1, green: 0.5, blue: 0.5)).multilineTextAlignment(.center)
                Button("Develop again", action: onDevelop).buttonStyle(.borderedProminent)
            default:
                Button("Develop again", action: onDevelop).buttonStyle(.borderedProminent)
            }
        }
        .padding()
    }
}

private struct DevelopPrompt: View {
    let status: ShotStatus?
    let onDevelop: () -> Void

    var body: some View {
        VStack(spacing: 12) {
            switch status {
            case .saving: ProgressView().tint(.white); Text("Saving frame…")
            case .queued: ProgressView().tint(.white); Text("Queued")
            case .developing: ProgressView().tint(.white); Text("Developing…")
            case let .failed(m):
                Text(m).foregroundStyle(Color(red: 1, green: 0.5, blue: 0.5)).multilineTextAlignment(.center)
                Button("Develop", action: onDevelop).buttonStyle(.borderedProminent)
            case .cached:
                Text("Frame in cache, not developed in this session.").foregroundStyle(.gray)
                Button("Develop", action: onDevelop).buttonStyle(.borderedProminent)
            default:
                Text("The negative is no longer in memory.").foregroundStyle(.gray)
                Button("Develop again", action: onDevelop).buttonStyle(.borderedProminent)
            }
        }
        .padding()
    }
}

/// Pinch/drag viewer. The preview (<= 2048 px) is the base layer; beyond
/// its resolution the visible window is requested at 1:1 and drawn on top.
struct ZoomableNegative: View {
    let preview: CGImage
    let fullWidth: Int
    let fullHeight: Int
    let detail: Detail?
    let onVisibleRegion: (Int, Int, Int, Int) -> Void
    let onZoomedOut: () -> Void

    @State private var scale: CGFloat = 1
    @State private var offset: CGPoint = .zero
    /// Scale and offset at the moment the pinch began. The live values must
    /// not be the baseline, or a later drag starts from where the pinch began.
    @State private var gestureScale: CGFloat = 1
    @State private var magnifyOrigin: CGPoint = .zero
    @State private var pinching = false
    /// Offset when this drag began, and how much translation the pinch already used.
    @State private var dragOrigin: CGPoint?
    @State private var dragBias: CGSize = .zero

    var body: some View {
        GeometryReader { geo in
            let view = geo.size
            let fit = min(view.width / CGFloat(fullWidth), view.height / CGFloat(fullHeight))
            let fitW = CGFloat(fullWidth) * fit, fitH = CGFloat(fullHeight) * fit
            let base = CGPoint(x: (view.width - fitW) / 2, y: (view.height - fitH) / 2)
            let maxScale = max(1, 2 / fit) // up to 200 % of the sensor pixels
            let s = scale
            let o = offset
            Canvas { ctx, _ in
                ctx.translateBy(x: o.x, y: o.y)
                ctx.scaleBy(x: s, y: s)
                ctx.draw(Image(decorative: preview, scale: 1), in: CGRect(x: base.x, y: base.y, width: fitW, height: fitH))
                if let d = detail {
                    let dx = base.x + CGFloat(d.x) * fit, dy = base.y + CGFloat(d.y) * fit
                    ctx.draw(Image(decorative: d.image, scale: 1), in: CGRect(x: dx, y: dy, width: CGFloat(d.image.width) * fit, height: CGFloat(d.image.height) * fit))
                }
            }
            .clipped()
            .contentShape(Rectangle())
            .gesture(
                MagnifyGesture()
                    .onChanged { g in
                        if !pinching {
                            pinching = true
                            gestureScale = scale
                            magnifyOrigin = offset
                            dragOrigin = nil
                        }
                        let new = min(max(gestureScale * g.magnification, 1), maxScale)
                        let k = gestureScale > 0 ? new / gestureScale : 1
                        let c = g.startLocation
                        let o0 = magnifyOrigin
                        offset = clamp(CGPoint(x: c.x - k * (c.x - o0.x), y: c.y - k * (c.y - o0.y)), new, view: view, fitW: fitW, fitH: fitH, base: base)
                        scale = new
                    }
                    .onEnded { _ in
                        pinching = false
                        gestureScale = scale
                    }
                    .simultaneously(with:
                        DragGesture()
                            .onChanged { g in
                                // A pinch also moves the fingers. That translation belongs
                                // to the pinch; the next one-finger drag starts from here.
                                if pinching {
                                    dragBias = g.translation
                                    dragOrigin = nil
                                    return
                                }
                                if dragOrigin == nil { dragOrigin = offset }
                                let o = dragOrigin ?? offset
                                offset = clamp(
                                    CGPoint(x: o.x + g.translation.width - dragBias.width, y: o.y + g.translation.height - dragBias.height),
                                    scale, view: view, fitW: fitW, fitH: fitH, base: base
                                )
                            }
                            .onEnded { _ in
                                dragOrigin = nil
                                dragBias = .zero
                            }
                    )
            )
            .onTapGesture(count: 2) { p in
                if scale > 1.01 {
                    scale = 1; offset = .zero
                } else {
                    let s2 = min(maxScale, max(2, 1 / fit)) // 1:1 on screen, or 2x
                    scale = s2
                    offset = clamp(CGPoint(x: p.x - s2 * p.x, y: p.y - s2 * p.y), s2, view: view, fitW: fitW, fitH: fitH, base: base)
                }
                gestureScale = scale
                pinching = false
                dragOrigin = nil
                dragBias = .zero
            }
            .onChange(of: ZoomKey(scale: scale, offset: offset, view: view)) { old, _ in
                // Opening a panel resizes the print. Keep the same detail
                // centred, especially when checking Peak at 1:1.
                if old.view != view, scale > 1, fit > 0 {
                    let oldFit = min(old.view.width / CGFloat(fullWidth), old.view.height / CGFloat(fullHeight))
                    let zoom = min(maxScale, max(1, old.scale * oldFit / fit))
                    let origin = CGPoint(
                        x: old.offset.x + (view.width * (1 - zoom) - old.view.width * (1 - old.scale)) / 2,
                        y: old.offset.y + (view.height * (1 - zoom) - old.view.height * (1 - old.scale)) / 2
                    )
                    let next = clamp(origin, zoom, view: view, fitW: fitW, fitH: fitH, base: base)
                    if next != offset || zoom != scale {
                        offset = next
                        scale = zoom
                        return // Report the updated ZoomKey on the next pass.
                    }
                }
                report(view: view, fit: fit, base: base)
            }
            .onAppear { gestureScale = 1; pinching = false; dragOrigin = nil; dragBias = .zero }
        }
    }

    private struct ZoomKey: Equatable { var scale: CGFloat; var offset: CGPoint; var view: CGSize }

    // screen = offset + s * content; the picture occupies content [base, base + fit size].
    private func clamp(_ o: CGPoint, _ s: CGFloat, view: CGSize, fitW: CGFloat, fitH: CGFloat, base: CGPoint) -> CGPoint {
        let w = fitW * s, h = fitH * s
        let x = w <= view.width ? (view.width - w) / 2 - base.x * s : min(max(o.x, view.width - w - base.x * s), -base.x * s)
        let y = h <= view.height ? (view.height - h) / 2 - base.y * s : min(max(o.y, view.height - h - base.y * s), -base.y * s)
        return CGPoint(x: x, y: y)
    }

    /// Screen px per full-res pixel; above the preview's own density the 1:1 window is asked for.
    private func report(view: CGSize, fit: CGFloat, base: CGPoint) {
        guard view.width > 0 else { return }
        let pxPerFull = fit * scale
        let previewPxPerFull = CGFloat(preview.width) / CGFloat(fullWidth)
        if pxPerFull <= previewPxPerFull * 1.05 {
            onZoomedOut()
            return
        }
        let originX = base.x * scale + offset.x
        let originY = base.y * scale + offset.y
        let x0 = min(max(Int((0 - originX) / pxPerFull), 0), fullWidth - 1)
        let y0 = min(max(Int((0 - originY) / pxPerFull), 0), fullHeight - 1)
        let x1 = min(max(Int(((view.width - originX) / pxPerFull).rounded()), x0 + 1), fullWidth)
        let y1 = min(max(Int(((view.height - originY) / pxPerFull).rounded()), y0 + 1), fullHeight)
        onVisibleRegion(x0, y0, x1 - x0, y1 - y0)
    }
}

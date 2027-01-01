import SwiftUI
import UIKit

struct CaptureView: View {
    @ObservedObject var model: NLinkAppModel
    @State private var zoomBase = 1.0

    private var frameImage: UIImage? {
        guard let data = model.liveView.latestFrame?.jpeg else { return nil }
        return UIImage(data: data)
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                if !model.isConnected {
                    NLinkEmptyState(
                        systemImage: "camera.metering.unknown",
                        title: "先连接相机",
                        detail: "实时取景、触摸对焦和遥控拍摄都需要先完成 PTP/IP 连接。"
                    )
                } else {
                    viewfinder
                    previewStatus
                    captureControls
                    focusControls
                    analysisPanels
                }
            }
            .padding(20)
        }
        .background(NLinkPalette.mist.ignoresSafeArea())
        .navigationTitle("拍摄")
        .onAppear {
            updateAnalysis()
        }
        .onDisappear {
            Task { await model.liveView.stopLiveView() }
        }
        .onChange(of: model.settings.histogramEnabled) { _ in updateAnalysis() }
        .onChange(of: model.settings.waveformEnabled) { _ in updateAnalysis() }
    }

    private var viewfinder: some View {
        GeometryReader { geometry in
            ZStack {
                Color.black
                if let frameImage {
                    Image(uiImage: frameImage)
                        .resizable()
                        .scaledToFit()
                        .scaleEffect(model.liveView.zoomLevel)
                        .clipped()
                } else {
                    VStack(spacing: 10) {
                        Image(systemName: "camera.viewfinder")
                            .font(.system(size: 38))
                        Text(model.liveView.state == .starting ? "正在启动监看…" : "实时取景未启动")
                            .font(.subheadline.weight(.medium))
                    }
                    .foregroundStyle(.white.opacity(0.72))
                }

                if model.settings.assistGridEnabled {
                    ViewfinderGrid(style: model.liveView.gridOverlay)
                }

                if let area = model.liveView.cameraAfArea {
                    RoundedRectangle(cornerRadius: 6)
                        .stroke(NLinkPalette.online, lineWidth: 2)
                        .frame(
                            width: geometry.size.width * area.width,
                            height: geometry.size.height * area.height
                        )
                        .position(
                            x: geometry.size.width * (area.left + area.width / 2),
                            y: geometry.size.height * (area.top + area.height / 2)
                        )
                }
            }
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onEnded { value in
                        let x = min(max(value.location.x / max(geometry.size.width, 1), 0), 1)
                        let y = min(max(value.location.y / max(geometry.size.height, 1), 0), 1)
                        Task {
                            _ = await model.liveView.touchFocus(normalizedX: x, normalizedY: y)
                        }
                    }
            )
            .gesture(
                MagnificationGesture()
                    .onChanged { value in
                        model.liveView.setZoom(zoomBase * Double(value))
                    }
                    .onEnded { _ in
                        zoomBase = model.liveView.zoomLevel
                    }
            )
            .clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
        }
        .aspectRatio(3 / 2, contentMode: .fit)
        .overlay(alignment: .topLeading) {
            HStack(spacing: 8) {
                NLinkStatusPill(
                    title: model.liveView.isRunning ? "监看中" : "未开始",
                    color: model.liveView.isRunning ? NLinkPalette.online : .white.opacity(0.8)
                )
                if model.liveView.latestFrame != nil {
                    Text("\(model.liveView.latestFrame?.latencyMs ?? 0)ms")
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(.white.opacity(0.8))
                }
            }
            .padding(12)
        }
    }

    private var previewStatus: some View {
        HStack(spacing: 12) {
            Button {
                if model.liveView.isRunning {
                    Task { await model.liveView.stopLiveView() }
                } else {
                    Task { await model.liveView.startLiveView() }
                }
            } label: {
                Label(
                    model.liveView.isRunning ? "停止监看" : "开始监看",
                    systemImage: model.liveView.isRunning ? "stop.fill" : "play.fill"
                )
            }
            .buttonStyle(NLinkPrimaryButtonStyle())

            Button {
                model.liveView.cycleGrid()
            } label: {
                Image(systemName: "grid")
                    .frame(width: 52)
            }
            .buttonStyle(NLinkSecondaryButtonStyle())
        }
    }

    private var captureControls: some View {
        VStack(spacing: 12) {
            HStack(spacing: 12) {
                Button {
                    Task { _ = await model.shooting.capture() }
                } label: {
                    Label("拍照", systemImage: "camera.fill")
                }
                .buttonStyle(NLinkPrimaryButtonStyle())
                .disabled(model.shooting.state.isBusy)

                Menu {
                    ForEach([2, 5, 10], id: \.self) { seconds in
                        Button("\(seconds) 秒延时") {
                            Task { _ = await model.shooting.startTimerCapture(delaySeconds: seconds) }
                        }
                    }
                } label: {
                    Image(systemName: "timer")
                        .frame(width: 52)
                }
                .buttonStyle(NLinkSecondaryButtonStyle())
            }

            HStack(spacing: 12) {
                Menu {
                    ForEach(IntervalConfig.presets, id: \.totalShots) { preset in
                        Button(preset.title) {
                            model.shooting.startInterval(preset)
                        }
                    }
                } label: {
                    Label("间隔拍摄", systemImage: "repeat")
                }
                .buttonStyle(NLinkSecondaryButtonStyle())
                .disabled(model.shooting.state.isBusy)

                Button {
                    if model.shooting.state == .bulbExposing {
                        Task { _ = await model.shooting.stopBulb() }
                    } else {
                        model.shooting.bulbDuration = TimeInterval(model.settings.bulbDurationSeconds)
                        Task { _ = await model.shooting.startBulb() }
                    }
                } label: {
                    Label(
                        model.shooting.state == .bulbExposing ? "结束 B 门" : "B 门",
                        systemImage: model.shooting.state == .bulbExposing ? "stop.circle" : "moon.stars"
                    )
                }
                .buttonStyle(NLinkSecondaryButtonStyle())
                .disabled(model.shooting.state.isBusy && model.shooting.state != .bulbExposing)
            }

            Button {
                if model.shooting.state == .videoRecording {
                    Task { await model.shooting.stopVideoRecording() }
                } else {
                    Task { _ = await model.shooting.startVideoRecording() }
                }
            } label: {
                Label(
                    model.shooting.state == .videoRecording ? "停止录像" : "开始录像",
                    systemImage: model.shooting.state == .videoRecording ? "stop.fill" : "record.circle"
                )
            }
            .buttonStyle(NLinkSecondaryButtonStyle())
            .disabled(model.shooting.state.isBusy && model.shooting.state != .videoRecording)

            if let progress = model.shooting.intervalProgress {
                ProgressView(value: progress.percent)
                Text("间隔拍摄 \(progress.completedShots)/\(progress.totalShots)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            if model.shooting.state == .timerCountdown {
                Text("\(model.shooting.timerCountdown)")
                    .font(.system(size: 44, weight: .bold, design: .rounded))
                    .foregroundStyle(NLinkPalette.blue)
            }

            if model.shooting.state == .bulbExposing {
                Text(String(format: "曝光 %.1fs", model.shooting.bulbExposureTime))
                    .font(.headline.monospacedDigit())
                    .foregroundStyle(NLinkPalette.blue)
            }

            if let message = model.shooting.message {
                Text(message)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
        }
    }

    private var focusControls: some View {
        VStack(alignment: .leading, spacing: 12) {
            NLinkSectionHeader("手动对焦", detail: "点击画面也可触摸对焦")
            HStack(spacing: 10) {
                FocusButton(title: "近", systemImage: "minus.magnifyingglass") {
                    Task { _ = await model.liveView.manualFocusDrive(direction: -1) }
                }
                FocusButton(title: "远", systemImage: "plus.magnifyingglass") {
                    Task { _ = await model.liveView.manualFocusDrive(direction: 1) }
                }
                Button("重置缩放") {
                    model.liveView.resetZoom()
                    zoomBase = 1
                }
                .buttonStyle(NLinkSecondaryButtonStyle())
            }
        }
        .nlinkCard()
    }

    @ViewBuilder
    private var analysisPanels: some View {
        if model.settings.histogramEnabled, let bins = model.liveView.luminanceBins {
            AnalysisPanel(title: "亮度直方图") {
                HistogramShape(values: bins)
            }
        }
        if model.settings.waveformEnabled, let rows = model.liveView.waveformRows {
            AnalysisPanel(title: "波形图") {
                WaveformShape(values: rows)
            }
        }
    }

    private func updateAnalysis() {
        model.liveView.setAnalysisEnabled(
            model.settings.histogramEnabled || model.settings.waveformEnabled
        )
    }
}

private struct FocusButton: View {
    let title: String
    let systemImage: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Label(title, systemImage: systemImage)
        }
        .buttonStyle(NLinkSecondaryButtonStyle())
    }
}

private struct ViewfinderGrid: View {
    let style: GridOverlay

    var body: some View {
        GeometryReader { geometry in
            Path { path in
                if style == .thirds || style == .golden {
                    let x1 = geometry.size.width / 3
                    let x2 = geometry.size.width * 2 / 3
                    let y1 = geometry.size.height / 3
                    let y2 = geometry.size.height * 2 / 3
                    path.move(to: CGPoint(x: x1, y: 0))
                    path.addLine(to: CGPoint(x: x1, y: geometry.size.height))
                    path.move(to: CGPoint(x: x2, y: 0))
                    path.addLine(to: CGPoint(x: x2, y: geometry.size.height))
                    path.move(to: CGPoint(x: 0, y: y1))
                    path.addLine(to: CGPoint(x: geometry.size.width, y: y1))
                    path.move(to: CGPoint(x: 0, y: y2))
                    path.addLine(to: CGPoint(x: geometry.size.width, y: y2))
                }
                if style == .diagonal {
                    path.move(to: .zero)
                    path.addLine(to: CGPoint(x: geometry.size.width, y: geometry.size.height))
                    path.move(to: CGPoint(x: geometry.size.width, y: 0))
                    path.addLine(to: CGPoint(x: 0, y: geometry.size.height))
                }
            }
            .stroke(.white.opacity(0.62), lineWidth: 1)
        }
        .allowsHitTesting(false)
    }
}

private struct AnalysisPanel<Content: View>: View {
    let title: String
    let content: Content

    init(title: String, @ViewBuilder content: () -> Content) {
        self.title = title
        self.content = content()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(title)
                .font(.subheadline.weight(.semibold))
            content
                .frame(height: 90)
                .frame(maxWidth: .infinity)
                .background(Color.black.opacity(0.86), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        }
        .nlinkCard()
    }
}

private struct HistogramShape: Shape {
    let values: [Double]

    func path(in rect: CGRect) -> Path {
        guard values.count > 1 else { return Path() }
        var path = Path()
        let step = rect.width / CGFloat(values.count - 1)
        path.move(to: CGPoint(x: 0, y: rect.height))
        for (index, value) in values.enumerated() {
            path.addLine(to: CGPoint(
                x: CGFloat(index) * step,
                y: rect.height - CGFloat(value) * rect.height
            ))
        }
        path.addLine(to: CGPoint(x: rect.width, y: rect.height))
        path.closeSubpath()
        return path
    }
}

private struct WaveformShape: Shape {
    let values: [Double]

    func path(in rect: CGRect) -> Path {
        guard values.count > 1 else { return Path() }
        var path = Path()
        let step = rect.width / CGFloat(values.count - 1)
        path.move(to: CGPoint(x: 0, y: rect.height * (1 - CGFloat(values[0]))))
        for (index, value) in values.enumerated().dropFirst() {
            path.addLine(to: CGPoint(
                x: CGFloat(index) * step,
                y: rect.height * (1 - CGFloat(value))
            ))
        }
        return path
    }
}

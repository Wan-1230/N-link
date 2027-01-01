import SwiftUI

struct DeviceView: View {
    @ObservedObject var model: NLinkAppModel
    @State private var showingManualConnection = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                header
                connectionCard

                if model.connection.isConnected {
                    cameraSummary
                    exposureControls
                } else {
                    discoveryCard
                }

                if let failure = model.connection.lastFailureText {
                    failureCard(failure)
                }
            }
            .padding(20)
        }
        .background(NLinkPalette.mist.ignoresSafeArea())
        .navigationTitle("设备")
        .sheet(isPresented: $showingManualConnection) {
            ManualConnectionSheet(model: model)
        }
        .onAppear {
            model.refreshConnectedData()
        }
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("连接你的相机")
                .font(.largeTitle.weight(.bold))
            Text("在同一 Wi-Fi 或相机热点下完成发现、配对和遥控。")
                .font(.subheadline)
                .foregroundStyle(NLinkPalette.secondaryInk)
        }
    }

    private var connectionCard: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack {
                VStack(alignment: .leading, spacing: 5) {
                    Text(model.connectedModelName)
                        .font(.headline)
                    Text(model.connectedEndpointText)
                        .font(.caption)
                        .foregroundStyle(NLinkPalette.secondaryInk)
                }
                Spacer()
                NLinkStatusPill(
                    title: model.connection.isConnected ? "已连接" : "未连接",
                    color: model.connection.isConnected ? NLinkPalette.online : NLinkPalette.secondaryInk
                )
            }

            if model.connection.state.isBusy {
                ProgressView(value: nil)
                Text(model.connection.connectPhase?.text ?? "正在建立连接")
                    .font(.subheadline)
                    .foregroundStyle(NLinkPalette.secondaryInk)
            }

            HStack(spacing: 12) {
                if model.connection.isConnected {
                    Button("断开连接") {
                        model.disconnect()
                    }
                    .buttonStyle(NLinkSecondaryButtonStyle())
                } else {
                    Button {
                        model.scan()
                    } label: {
                        Label(model.discovery.isScanning ? "扫描中" : "扫描相机", systemImage: "dot.radiowaves.left.and.right")
                    }
                    .buttonStyle(NLinkPrimaryButtonStyle())
                    .disabled(model.discovery.isScanning || model.connection.state.isBusy)

                    Button {
                        showingManualConnection = true
                    } label: {
                        Image(systemName: "ellipsis")
                            .frame(width: 52)
                    }
                    .buttonStyle(NLinkSecondaryButtonStyle())
                }
            }
        }
        .nlinkCard()
    }

    private var discoveryCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            NLinkSectionHeader("连接方式")
            ConnectionStep(number: "1", title: "相机热点", detail: "手机连接相机 Wi-Fi 后，使用默认地址 192.168.1.1。", actionTitle: "连接热点") {
                model.connectCameraHotspot()
            }
            ConnectionStep(number: "2", title: "同一 Wi-Fi", detail: "手机和相机连接同一个路由器，再扫描局域网。", actionTitle: "开始扫描") {
                model.scan()
            }
            ConnectionStep(number: "3", title: "手动地址", detail: "已知相机 IPv4 地址时直接输入，默认端口为 15740。", actionTitle: "输入地址") {
                showingManualConnection = true
            }

            if model.discovery.candidates.isEmpty, !model.discovery.isScanning {
                Text(model.discovery.diagnostics.summary)
                    .font(.caption)
                    .foregroundStyle(NLinkPalette.secondaryInk)
            }

            ForEach(model.discovery.candidates) { candidate in
                Button {
                    model.connect(candidate: candidate)
                } label: {
                    HStack {
                        Image(systemName: "camera")
                            .foregroundStyle(NLinkPalette.blue)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(candidate.name)
                                .fontWeight(.semibold)
                            Text("\(candidate.ipAddress):\(candidate.port) · \(candidate.source.rawValue)")
                                .font(.caption)
                                .foregroundStyle(NLinkPalette.secondaryInk)
                        }
                        Spacer()
                        Image(systemName: "chevron.right")
                            .foregroundStyle(NLinkPalette.secondaryInk)
                    }
                }
                .buttonStyle(.plain)
            }
        }
        .nlinkCard()
    }

    private var cameraSummary: some View {
        VStack(alignment: .leading, spacing: 14) {
            NLinkSectionHeader("机身状态")
            NLinkValueRow(title: "电池", value: model.parameters.cameraInfo.batteryText, systemImage: "battery.75")
            NLinkValueRow(title: "镜头", value: model.parameters.cameraInfo.lensText, systemImage: "camera.macro")
            NLinkValueRow(title: "存储", value: model.parameters.cameraInfo.storageText, systemImage: "externaldrive")
            NLinkValueRow(title: "固件", value: model.parameters.cameraInfo.firmwareVersion.isEmpty ? "未知" : model.parameters.cameraInfo.firmwareVersion, systemImage: "cpu")
            Button("刷新机身信息") {
                model.refreshConnectedData()
            }
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(NLinkPalette.blue)
        }
        .nlinkCard()
    }

    private var exposureControls: some View {
        VStack(alignment: .leading, spacing: 14) {
            NLinkSectionHeader("拍摄参数", detail: model.parameters.paramsLocked ? "已锁定" : nil)
            CameraParameterRow(title: "曝光模式", parameter: model.parameters.exposureProgram, systemImage: "dial.medium") { value in
                Task { _ = await model.parameters.setExposureProgram(label: value) }
            }
            CameraParameterRow(title: "光圈", parameter: model.parameters.aperture, systemImage: "camera.aperture") { value in
                Task { _ = await model.parameters.setAperture(label: value) }
            }
            CameraParameterRow(title: "快门", parameter: model.parameters.shutterSpeed, systemImage: "timer") { value in
                Task { _ = await model.parameters.setShutterSpeed(label: value) }
            }
            CameraParameterRow(title: "ISO", parameter: model.parameters.iso, systemImage: "sun.max") { value in
                Task { _ = await model.parameters.setIso(label: value) }
            }
            CameraParameterRow(title: "对焦", parameter: model.parameters.focusMode, systemImage: "scope") { value in
                Task { _ = await model.parameters.setFocusMode(label: value) }
            }
        }
        .nlinkCard()
    }

    private func failureCard(_ message: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundStyle(.orange)
            Text(message)
                .font(.subheadline)
                .foregroundStyle(NLinkPalette.secondaryInk)
        }
        .nlinkCard()
    }
}

private struct ConnectionStep: View {
    let number: String
    let title: String
    let detail: String
    let actionTitle: String
    let action: () -> Void

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            Text(number)
                .font(.subheadline.weight(.bold))
                .foregroundStyle(.white)
                .frame(width: 28, height: 28)
                .background(NLinkPalette.blue, in: Circle())
            VStack(alignment: .leading, spacing: 5) {
                Text(title)
                    .font(.subheadline.weight(.semibold))
                Text(detail)
                    .font(.caption)
                    .foregroundStyle(NLinkPalette.secondaryInk)
                Button(actionTitle, action: action)
                    .font(.caption.weight(.bold))
                    .foregroundStyle(NLinkPalette.blue)
            }
        }
    }
}

private struct CameraParameterRow: View {
    let title: String
    let parameter: CameraParam
    let systemImage: String
    let action: (String) -> Void

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: systemImage)
                .foregroundStyle(NLinkPalette.blue)
                .frame(width: 24)
            Text(title)
                .foregroundStyle(NLinkPalette.secondaryInk)
            Spacer()
            if parameter.availableValues.isEmpty {
                Text(parameter.currentValue)
                    .foregroundStyle(NLinkPalette.secondaryInk)
            } else {
                Menu {
                    ForEach(parameter.availableValues, id: \.self) { value in
                        Button(value) {
                            action(value)
                        }
                    }
                } label: {
                    Text(parameter.currentValue)
                        .fontWeight(.semibold)
                        .foregroundStyle(NLinkPalette.blue)
                }
            }
        }
        .font(.subheadline)
    }
}

private struct ManualConnectionSheet: View {
    @ObservedObject var model: NLinkAppModel
    @Environment(\.dismiss) private var dismiss
    @State private var address = ""
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("相机地址") {
                    TextField("192.168.1.1 或 192.168.1.20:15740", text: $address)
                        .textInputAutocapitalization(.never)
                        .keyboardType(.numbersAndPunctuation)
                    Text("支持 IPv4 地址和可选端口，默认端口为 15740。")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                if let error {
                    Text(error)
                        .foregroundStyle(.red)
                }
                Section {
                    Button("连接") {
                        if model.connectManually(address) {
                            dismiss()
                        } else {
                            error = "地址格式不正确，请输入 IPv4 地址。"
                        }
                    }
                }
            }
            .navigationTitle("手动连接")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
            }
        }
    }
}

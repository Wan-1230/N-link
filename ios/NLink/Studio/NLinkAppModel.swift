import SwiftUI
import UIKit
import Combine

@MainActor
final class NLinkAppModel: ObservableObject {
    let settings: AppSettings
    let connection: CameraConnectionClient
    let discovery: CameraDiscovery
    let liveView: LiveViewManager
    let shooting: RemoteShootingManager
    let parameters: CameraParameterManager
    let transfer: TransferQueue
    let presetStore: PresetStore

    @Published var allFiles: [CameraFile] = []
    @Published var files: [CameraFile] = []
    @Published var selectedHandles = Set<UInt32>()
    @Published var thumbnails = [UInt32: UIImage]()
    @Published var isLoadingAlbum = false
    @Published var albumPhase = ""
    @Published var albumError: String?
    @Published var colorSchemeOverride: ColorScheme?
    private var childChangeCancellables = Set<AnyCancellable>()

    init() {
        let settings = AppSettings.shared
        let connection = CameraConnectionClient()
        let liveView = LiveViewManager(client: connection)
        let parameters = CameraParameterManager(client: connection)

        self.settings = settings
        self.connection = connection
        self.discovery = CameraDiscovery()
        self.liveView = liveView
        self.shooting = RemoteShootingManager(client: connection, liveView: liveView)
        self.parameters = parameters
        self.transfer = TransferQueue(client: connection, settings: settings)
        self.presetStore = PresetStore()
        self.colorSchemeOverride = Self.colorScheme(for: settings.appearanceMode)
        observeChildChanges()
    }

    var isConnected: Bool {
        connection.isConnected
    }

    var connectedModelName: String {
        connection.state.deviceInfo?.displayModel ?? "未连接相机"
    }

    var connectedEndpointText: String {
        connection.state.endpoint?.display ?? "等待连接"
    }

    var selectedFiles: [CameraFile] {
        files.filter { selectedHandles.contains($0.handle) }
    }

    func scan() {
        Task {
            _ = await discovery.scan()
        }
    }

    func connect(candidate: CameraCandidate) {
        connection.connect(method: .wifiSta(endpoint: candidate.endpoint), endpoint: candidate.endpoint)
        waitForConnection()
    }

    func connectCameraHotspot() {
        let endpoint = CameraEndpoint.ap()
        connection.connect(
            method: .wifiAp(host: endpoint.host, port: endpoint.port),
            endpoint: endpoint
        )
        waitForConnection()
    }

    func connectManually(_ raw: String) -> Bool {
        guard let endpoint = WifiEndpoint.parse(raw) else { return false }
        let cameraEndpoint = CameraEndpoint(
            displayName: "手动输入的尼康相机",
            host: endpoint.host,
            port: endpoint.port,
            service: "sta"
        )
        connection.connect(method: .wifiSta(endpoint: cameraEndpoint), endpoint: cameraEndpoint)
        waitForConnection()
        return true
    }

    func disconnect() {
        Task {
            await liveView.stopLiveView()
            shooting.shutdown()
            connection.disconnect()
        }
    }

    func refreshConnectedData() {
        guard connection.isConnected else { return }
        Task {
            await parameters.readAll()
        }
    }

    func loadAlbum() {
        guard let session = connection.sessionOrNil() else {
            albumError = "相机尚未连接，请先在设备页完成连接。"
            return
        }
        // 新一轮列举开始前清掉旧选择和缩略图，避免换卡或重连后复用同一 handle
        // 时把旧文件的界面状态显示到新文件上。
        selectedHandles.removeAll()
        thumbnails.removeAll()
        isLoadingAlbum = true
        albumError = nil
        albumPhase = AlbumLoadPhase.queryingHandles.rawValue
        let loader = AlbumLoader(session: session)
        Task { [weak self] in
            guard let self else { return }
            do {
                let loaded = try await loader.load(
                    holdPages: false,
                    onPhase: { phase in
                        Task { @MainActor in
                            self.albumPhase = phase.rawValue
                        }
                    },
                    onPage: { page in
                        Task { @MainActor in
                            self.setAlbumFiles(page.files)
                        }
                    }
                )
                await MainActor.run {
                    self.setAlbumFiles(loaded)
                    self.isLoadingAlbum = false
                    self.albumPhase = AlbumLoadPhase.done.rawValue
                }
            } catch {
                await MainActor.run {
                    self.isLoadingAlbum = false
                    self.albumError = (error as? CameraError)?.message ?? error.localizedDescription
                }
            }
        }
    }

    func loadThumbnail(for file: CameraFile) {
        guard thumbnails[file.handle] == nil,
              let session = connection.sessionOrNil() else { return }
        Task { [weak self] in
            guard let data = try? await session.getThumbnail(handle: file.handle),
                  let image = UIImage(data: data) else { return }
            await MainActor.run {
                self?.thumbnails[file.handle] = image
            }
        }
    }

    func enqueueSelected() {
        let lookup = Dictionary(uniqueKeysWithValues: allFiles.map { ($0.handle, $0) })
        _ = transfer.enqueue(selectedFiles, allFiles: Array(lookup.values))
    }

    func clearSelection() {
        selectedHandles.removeAll()
    }

    func setAppearance(_ mode: AppSettings.AppearanceMode) {
        settings.appearanceMode = mode
        colorSchemeOverride = Self.colorScheme(for: mode)
    }

    static func colorScheme(for mode: AppSettings.AppearanceMode) -> ColorScheme? {
        switch mode {
        case .system: return nil
        case .light: return .light
        case .dark: return .dark
        }
    }

    private func setAlbumFiles(_ loaded: [CameraFile]) {
        allFiles = loaded
        let plan = RawJpegPairing.plan(loaded)
        files = RawJpegPairing.applyMerge(
            AlbumSorter.sort(loaded, by: settings.albumSort),
            plan: plan
        )
        for file in files {
            loadThumbnail(for: file)
        }
    }

    private func waitForConnection() {
        Task { [weak self] in
            for _ in 0..<80 {
                guard let self else { return }
                if self.connection.isConnected {
                    await self.parameters.readAll()
                    return
                }
                try? await Clock.sleep(ms: 250)
            }
        }
    }

    private func observeChildChanges() {
        [settings.objectWillChange,
         connection.objectWillChange,
         discovery.objectWillChange,
         liveView.objectWillChange,
         shooting.objectWillChange,
         parameters.objectWillChange,
         transfer.objectWillChange,
         presetStore.objectWillChange]
            .forEach { publisher in
                publisher
                    .sink { [weak self] _ in self?.objectWillChange.send() }
                    .store(in: &childChangeCancellables)
            }
    }
}

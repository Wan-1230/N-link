import SwiftUI

public struct NLinkRootView: View {
    @StateObject private var model: NLinkAppModel

    public init() {
        _model = StateObject(wrappedValue: NLinkAppModel())
    }

    public var body: some View {
        TabView {
            NavigationStack {
                DeviceView(model: model)
            }
            .tabItem {
                Label("设备", systemImage: "camera.on.rectangle")
            }

            NavigationStack {
                AlbumView(model: model)
            }
            .tabItem {
                Label("相册", systemImage: "photo.on.rectangle.angled")
            }

            NavigationStack {
                CaptureView(model: model)
            }
            .tabItem {
                Label("拍摄", systemImage: "camera.aperture")
            }

            NavigationStack {
                SettingsView(model: model)
            }
            .tabItem {
                Label("设置", systemImage: "slider.horizontal.3")
            }
        }
        .tint(NLinkPalette.blue)
        .preferredColorScheme(model.colorSchemeOverride)
    }
}

import SwiftUI

struct SettingsView: View {
    @ObservedObject var model: NLinkAppModel
    @ObservedObject private var settings: AppSettings

    init(model: NLinkAppModel) {
        self.model = model
        self._settings = ObservedObject(wrappedValue: model.settings)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                appearanceCard
                transferCard
                monitoringCard
                aboutCard
            }
            .padding(20)
        }
        .background(NLinkPalette.mist.ignoresSafeArea())
        .navigationTitle("设置")
    }

    private var appearanceCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            NLinkSectionHeader("外观")
            Picker("显示模式", selection: Binding(
                get: { settings.appearanceMode },
                set: { model.setAppearance($0) }
            )) {
                ForEach(AppSettings.AppearanceMode.allCases) { mode in
                    Text(mode.title).tag(mode)
                }
            }
            .pickerStyle(.segmented)
        }
        .nlinkCard()
    }

    private var transferCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            NLinkSectionHeader("下载与分享")
            Picker("保存位置", selection: Binding(
                get: { settings.saveLocation },
                set: { settings.saveLocation = $0 }
            )) {
                ForEach(AppSettings.SaveLocation.allCases) { value in
                    Text(value.title).tag(value)
                }
            }
            Picker("RAW/JPG", selection: Binding(
                get: { settings.rawPairMode },
                set: { settings.rawPairMode = $0 }
            )) {
                ForEach(AppSettings.RawPairMode.allCases) { value in
                    Text(value.title).tag(value)
                }
            }
            Toggle("分享预览保留 GPS", isOn: Binding(
                get: { settings.shareKeepGps },
                set: { settings.shareKeepGps = $0 }
            ))
        }
        .nlinkCard()
    }

    private var monitoringCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            NLinkSectionHeader("监看辅助")
            Toggle("三分线 / 构图网格", isOn: Binding(
                get: { settings.assistGridEnabled },
                set: { settings.assistGridEnabled = $0 }
            ))
            Toggle("亮度直方图", isOn: Binding(
                get: { settings.histogramEnabled },
                set: { settings.histogramEnabled = $0 }
            ))
            Toggle("波形图", isOn: Binding(
                get: { settings.waveformEnabled },
                set: { settings.waveformEnabled = $0 }
            ))
            Toggle("水平仪", isOn: Binding(
                get: { settings.assistLevelEnabled },
                set: { settings.assistLevelEnabled = $0 }
            ))
            Toggle("安全区域", isOn: Binding(
                get: { settings.safeAreaEnabled },
                set: { settings.safeAreaEnabled = $0 }
            ))
            Toggle("斑马纹", isOn: Binding(
                get: { settings.zebraEnabled },
                set: { settings.zebraEnabled = $0 }
            ))
            Toggle("峰值对焦", isOn: Binding(
                get: { settings.peakingEnabled },
                set: { settings.peakingEnabled = $0 }
            ))
        }
        .nlinkCard()
    }

    private var aboutCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            NLinkSectionHeader("关于 N-Link")
            Image("studio_camera", bundle: .module)
                .resizable()
                .scaledToFit()
                .frame(maxHeight: 170)
                .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
            Text("N-Link iOS")
                .font(.title3.weight(.bold))
            Text("原生 SwiftUI 客户端 · iOS 16")
                .font(.subheadline)
                .foregroundStyle(.secondary)
            Divider()
            Text("摄影署名")
                .font(.subheadline.weight(.semibold))
            Text("Henry Söderlund")
                .font(.subheadline)
            Link(
                "原图来源与 CC BY 2.0 许可",
                destination: URL(string: "https://commons.wikimedia.org/wiki/File:Nikon_Z_6_II_with_Nikkor_Z_24-70mm_F4_S_-_by_Henry_S%C3%B6derlund_(50573312713).jpg")!
            )
            .font(.footnote.weight(.semibold))
        }
        .nlinkCard()
    }
}

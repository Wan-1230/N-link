import SwiftUI
import UIKit

struct AlbumView: View {
    @ObservedObject var model: NLinkAppModel
    @State private var filter: PhotoFilter = .all
    @State private var showingQueue = false
    @State private var detailFile: CameraFile?

    private var visibleFiles: [CameraFile] {
        model.files.filter { filter.accepts($0) }
    }

    var body: some View {
        VStack(spacing: 0) {
            filterBar
            if model.isLoadingAlbum {
                ProgressView(value: nil)
                    .padding(.horizontal, 20)
                Text(model.albumPhase)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .padding(.top, 8)
            }

            if visibleFiles.isEmpty, !model.isLoadingAlbum {
                NLinkEmptyState(
                    systemImage: model.isConnected ? "photo.stack" : "wifi.slash",
                    title: model.isConnected ? "还没有读取相册" : "先连接相机",
                    detail: model.isConnected
                        ? "点击右上角刷新，从相机存储卡读取文件。"
                        : "回到设备页连接相机后，再读取存储卡内容。"
                )
                Spacer()
            } else {
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 108), spacing: 12)], spacing: 12) {
                        ForEach(visibleFiles) { file in
                            PhotoTile(
                                file: file,
                                image: model.thumbnails[file.handle],
                                isSelected: model.selectedHandles.contains(file.handle)
                            )
                            .onTapGesture {
                                if model.selectedHandles.isEmpty {
                                    detailFile = file
                                } else {
                                    toggleSelection(file)
                                }
                            }
                            .onLongPressGesture {
                                toggleSelection(file)
                            }
                            .onAppear {
                                model.loadThumbnail(for: file)
                            }
                        }
                    }
                    .padding(20)
                }
            }
        }
        .background(NLinkPalette.mist.ignoresSafeArea())
        .navigationTitle("相册")
        .toolbar {
            ToolbarItem(placement: .navigationBarLeading) {
                if !model.selectedHandles.isEmpty {
                    Button("\(model.selectedHandles.count) 项") {
                        model.clearSelection()
                    }
                }
            }
            ToolbarItemGroup(placement: .navigationBarTrailing) {
                if !model.selectedHandles.isEmpty {
                    Button {
                        model.enqueueSelected()
                    } label: {
                        Image(systemName: "arrow.down.circle")
                    }
                }
                if !model.transfer.tasks.isEmpty {
                    Button {
                        showingQueue = true
                    } label: {
                        Image(systemName: "tray.full")
                    }
                }
                Button {
                    model.loadAlbum()
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
                .disabled(!model.isConnected || model.isLoadingAlbum)
            }
        }
        .sheet(item: $detailFile) { file in
            FileDetailSheet(model: model, file: file)
        }
        .sheet(isPresented: $showingQueue) {
            TransferQueueView(transfer: model.transfer)
        }
        .alert("读取相册失败", isPresented: Binding(
            get: { model.albumError != nil },
            set: { if !$0 { model.albumError = nil } }
        )) {
            Button("知道了", role: .cancel) {}
        } message: {
            Text(model.albumError ?? "")
        }
    }

    private var filterBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(PhotoFilter.chipFilters) { item in
                    Button(item.title) {
                        filter = item
                    }
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(filter == item ? .white : NLinkPalette.blue)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(filter == item ? NLinkPalette.blue : NLinkPalette.blue.opacity(0.10), in: Capsule())
                }
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 12)
        }
        .background(NLinkPalette.surface)
    }

    private func toggleSelection(_ file: CameraFile) {
        if model.selectedHandles.contains(file.handle) {
            model.selectedHandles.remove(file.handle)
        } else {
            model.selectedHandles.insert(file.handle)
        }
    }
}

private struct PhotoTile: View {
    let file: CameraFile
    let image: UIImage?
    let isSelected: Bool

    var body: some View {
        ZStack(alignment: .topTrailing) {
            Group {
                if let image {
                    Image(uiImage: image)
                        .resizable()
                        .scaledToFill()
                } else {
                    ZStack {
                        Rectangle()
                            .fill(Color.black.opacity(0.08))
                        Image(systemName: file.format == .video ? "film" : "photo")
                            .font(.title2)
                            .foregroundStyle(NLinkPalette.secondaryInk)
                    }
                }
            }
            .frame(height: 116)
            .clipped()
            .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))

            if isSelected {
                Image(systemName: "checkmark.circle.fill")
                    .font(.title3)
                    .foregroundStyle(.white, NLinkPalette.blue)
                    .padding(8)
            }
        }
        .overlay(alignment: .bottomLeading) {
            Text(file.fileName)
                .font(.caption2.weight(.medium))
                .lineLimit(1)
                .foregroundStyle(.white)
                .padding(.horizontal, 8)
                .padding(.vertical, 5)
                .background(.black.opacity(0.55), in: Capsule())
                .padding(7)
        }
    }
}

private struct FileDetailSheet: View {
    @ObservedObject var model: NLinkAppModel
    @ObservedObject var transfer: TransferQueue
    let file: CameraFile
    @Environment(\.dismiss) private var dismiss
    @State private var isExporting = false
    @State private var shareItems = [Any]()
    @State private var showingShare = false

    init(model: NLinkAppModel, file: CameraFile) {
        self.model = model
        self.transfer = model.transfer
        self.file = file
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    if let image = model.thumbnails[file.handle] {
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFit()
                            .frame(maxWidth: .infinity)
                            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
                    } else {
                        NLinkEmptyState(systemImage: "photo", title: "没有缩略图", detail: "相机没有返回这份文件的缩略图。")
                    }

                    VStack(alignment: .leading, spacing: 10) {
                        Text(file.fileName)
                            .font(.headline)
                        NLinkValueRow(title: "类型", value: file.format.displayName, systemImage: "doc")
                        NLinkValueRow(title: "大小", value: Self.fileSize(file.size), systemImage: "externaldrive")
                        NLinkValueRow(title: "状态", value: statusText, systemImage: "arrow.down.circle")
                    }
                    .nlinkCard()

                    VStack(spacing: 12) {
                        Button {
                            _ = transfer.enqueue([file], allFiles: model.allFiles)
                        } label: {
                            Label("加入下载队列", systemImage: "arrow.down.circle")
                        }
                        .buttonStyle(NLinkPrimaryButtonStyle())

                        Button {
                            exportOriginal()
                        } label: {
                            Label(isExporting ? "准备分享…" : "分享原文件", systemImage: "square.and.arrow.up")
                        }
                        .buttonStyle(NLinkSecondaryButtonStyle())
                        .disabled(isExporting || !model.isConnected && !hasOfflineLocalFile)
                    }
                }
                .padding(20)
            }
            .background(NLinkPalette.mist.ignoresSafeArea())
            .navigationTitle("文件详情")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("完成") { dismiss() }
                }
            }
            .sheet(isPresented: $showingShare) {
                ActivityView(items: shareItems)
            }
        }
    }

    private var statusText: String {
        switch transfer.progress(for: file) {
        case .notQueued: return "未下载"
        case .queued: return "排队中"
        case .downloading: return "下载中"
        case .completed: return "已保存"
        case .failed(let reason): return reason
        }
    }

    private func exportOriginal() {
        isExporting = true
        Task {
            let localPath = transfer.completedPaths[file.identityKey]
            let url = await ShareExporter.exportOriginal(
                file: file,
                localPath: localPath,
                client: model.connection
            )
            await MainActor.run {
                isExporting = false
                if let url {
                    shareItems = [url]
                    showingShare = true
                }
            }
        }
    }

    private var hasOfflineLocalFile: Bool {
        guard let path = transfer.completedPaths[file.identityKey] else { return false }
        return FileManager.default.fileExists(atPath: path)
    }

    private static func fileSize(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }
}

private struct ActivityView: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}

import SwiftUI

struct TransferQueueView: View {
    @ObservedObject var transfer: TransferQueue
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                HStack {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(transfer.summary.text.isEmpty ? "下载队列" : transfer.summary.text)
                            .font(.headline)
                        if transfer.speedBytesPerSecond > 0 {
                            Text(ByteCountFormatter.string(fromByteCount: Int64(transfer.speedBytesPerSecond), countStyle: .file) + "/s")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    Spacer()
                    if transfer.isPaused {
                        Button("继续") { transfer.resume() }
                    } else {
                        Button("暂停") { transfer.pause() }
                    }
                }
                .padding(20)

                if transfer.tasks.isEmpty {
                    NLinkEmptyState(systemImage: "tray", title: "队列为空", detail: "从相册选择文件后加入下载队列。")
                } else {
                    List {
                        ForEach(transfer.tasks) { task in
                            TransferTaskRow(task: task, progress: transfer.progress(for: task.file))
                        }
                    }
                    .listStyle(.insetGrouped)
                }
            }
            .navigationTitle("下载队列")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("完成") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    if transfer.tasks.contains(where: { $0.status.isRetryable }) {
                        Button("重试失败") { transfer.retryFailed() }
                    }
                }
            }
        }
    }
}

private struct TransferTaskRow: View {
    let task: TransferTask
    let progress: DownloadProgress

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            HStack {
                Text(task.file.fileName)
                    .lineLimit(1)
                Spacer()
                Text(task.status.title)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(task.status == .completed ? NLinkPalette.online : NLinkPalette.secondaryInk)
            }
            if case let .downloading(received, total) = progress, total > 0 {
                ProgressView(value: Double(received), total: Double(total))
                Text("\(ByteCountFormatter.string(fromByteCount: received, countStyle: .file)) / \(ByteCountFormatter.string(fromByteCount: total, countStyle: .file))")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            } else if case let .failed(reason) = progress {
                Text(reason)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }
        .padding(.vertical, 4)
    }
}

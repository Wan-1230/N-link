import SwiftUI

enum NLinkPalette {
    static let mist = Color(red: 243 / 255, green: 245 / 255, blue: 248 / 255)
    static let surface = Color.white
    static let blue = Color(red: 36 / 255, green: 91 / 255, blue: 1)
    static let online = Color(red: 31 / 255, green: 170 / 255, blue: 94 / 255)
    static let secondaryInk = Color.secondary
}

struct NLinkCard: ViewModifier {
    func body(content: Content) -> some View {
        content
            .padding(20)
            .background(NLinkPalette.surface)
            .clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
    }
}

extension View {
    func nlinkCard() -> some View {
        modifier(NLinkCard())
    }
}

struct NLinkSectionHeader: View {
    let title: String
    let detail: String?

    init(_ title: String, detail: String? = nil) {
        self.title = title
        self.detail = detail
    }

    var body: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(title)
                .font(.title3.weight(.bold))
            Spacer()
            if let detail {
                Text(detail)
                    .font(.footnote)
                    .foregroundStyle(NLinkPalette.secondaryInk)
            }
        }
    }
}

struct NLinkStatusPill: View {
    let title: String
    let color: Color

    var body: some View {
        Label(title, systemImage: "circle.fill")
            .font(.caption.weight(.semibold))
            .foregroundStyle(color)
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .background(color.opacity(0.12), in: Capsule())
    }
}

struct NLinkValueRow: View {
    let title: String
    let value: String
    let systemImage: String

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: systemImage)
                .font(.body.weight(.semibold))
                .foregroundStyle(NLinkPalette.blue)
                .frame(width: 24)
            Text(title)
                .foregroundStyle(NLinkPalette.secondaryInk)
            Spacer()
            Text(value)
                .fontWeight(.medium)
                .multilineTextAlignment(.trailing)
        }
        .font(.subheadline)
    }
}

struct NLinkPrimaryButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.body.weight(.semibold))
            .foregroundStyle(.white)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 14)
            .background(NLinkPalette.blue.opacity(configuration.isPressed ? 0.78 : 1), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }
}

struct NLinkSecondaryButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.body.weight(.semibold))
            .foregroundStyle(NLinkPalette.blue)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 14)
            .background(NLinkPalette.blue.opacity(configuration.isPressed ? 0.18 : 0.10), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }
}

struct NLinkEmptyState: View {
    let systemImage: String
    let title: String
    let detail: String

    var body: some View {
        VStack(spacing: 12) {
            Image(systemName: systemImage)
                .font(.system(size: 34, weight: .medium))
                .foregroundStyle(NLinkPalette.blue)
            Text(title)
                .font(.headline)
            Text(detail)
                .font(.subheadline)
                .foregroundStyle(NLinkPalette.secondaryInk)
                .multilineTextAlignment(.center)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 36)
    }
}

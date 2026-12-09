import ActivityKit
import SwiftUI
import UIKit
import WidgetKit

/// Realtime synced lyrics, translation / pronunciation, and Sing controls on the Lock Screen and Dynamic Island.
@available(iOS 16.2, *)
struct LyricsLiveActivityWidget: Widget {
    private static let openPlayer = LayaAppIdentity.widgetURL("open")

    var body: some WidgetConfiguration {
        ActivityConfiguration(for: ManychordLyricsAttributes.self) { context in
            LyricsLockScreenBanner(state: context.state)
                .activityBackgroundTint(Color.black.opacity(0.84))
                .activitySystemActionForegroundColor(.white)
                .widgetURL(Self.openPlayer)
        } dynamicIsland: { context in
            let state = context.state
            let accent = Self.color(from: state.accentRgb)
            let cover = Self.coverImage(state.artFile)
            return DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    HStack(spacing: 8) {
                        LyricsCoverThumb(image: cover, size: 42, corner: 10, accent: accent)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(state.title)
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(.white)
                                .lineLimit(1)
                            Text(state.artist)
                                .font(.system(size: 11, weight: .regular))
                                .foregroundStyle(.white.opacity(0.66))
                                .lineLimit(1)
                        }
                    }
                    .padding(.leading, 4)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    if #available(iOS 17.0, *) {
                        HStack(spacing: 6) {
                            Button(intent: ManychordToggleSingIntent()) {
                                Image(systemName: state.singActive ? "mic.fill" : "mic")
                                    .font(.system(size: 12, weight: .semibold))
                                    .foregroundStyle(state.singActive ? .black : .white)
                                    .frame(width: 28, height: 28)
                                    .background(state.singActive ? accent : Color.white.opacity(0.16), in: Circle())
                            }
                            .buttonStyle(.plain)

                            Button(intent: LayaWidgetIntent("toggle")) {
                                Image(systemName: state.isPlaying ? "pause.fill" : "play.fill")
                                    .font(.system(size: 13, weight: .bold))
                                    .foregroundStyle(.white)
                                    .frame(width: 30, height: 30)
                                    .background(Color.white.opacity(0.18), in: Circle())
                            }
                            .buttonStyle(.plain)

                            Button(intent: LayaWidgetIntent("next")) {
                                Image(systemName: "forward.fill")
                                    .font(.system(size: 11, weight: .semibold))
                                    .foregroundStyle(.white)
                                    .frame(width: 28, height: 28)
                                    .background(Color.white.opacity(0.14), in: Circle())
                            }
                            .buttonStyle(.plain)
                        }
                        .padding(.trailing, 2)
                    }
                }
                DynamicIslandExpandedRegion(.bottom) {
                    VStack(alignment: .leading, spacing: 5) {
                        Text(state.lyricLine)
                            .font(.system(size: 16, weight: .bold))
                            .foregroundStyle(.white)
                            .lineLimit(2)
                            .frame(maxWidth: .infinity, alignment: .leading)

                        if !state.subLine.isEmpty {
                            Text(state.subLine)
                                .font(.system(size: 13, weight: .medium))
                                .foregroundStyle(accent.opacity(0.95))
                                .lineLimit(1)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }

                        GeometryReader { geo in
                            ZStack(alignment: .leading) {
                                Capsule()
                                    .fill(Color.white.opacity(0.16))
                                    .frame(height: 3)
                                Capsule()
                                    .fill(accent)
                                    .frame(width: max(4, geo.size.width * min(max(state.progress, 0), 1)), height: 3)
                            }
                        }
                        .frame(height: 3)
                        .padding(.top, 2)
                    }
                    .padding(.horizontal, 6)
                    .padding(.top, 4)
                    .padding(.bottom, 2)
                }
            } compactLeading: {
                LyricsCoverThumb(image: cover, size: 22, corner: 6, accent: accent)
            } compactTrailing: {
                if state.lyricLine == "♪" || state.lyricLine.isEmpty {
                    Image(systemName: state.singActive ? "mic.fill" : "waveform")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(accent)
                } else {
                    Text(state.lyricLine)
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(.white)
                        .lineLimit(1)
                        .frame(maxWidth: 128, alignment: .trailing)
                }
            } minimal: {
                if let cover {
                    Image(uiImage: cover)
                        .resizable()
                        .scaledToFill()
                        .frame(width: 20, height: 20)
                        .clipShape(Circle())
                } else {
                    Image(systemName: state.singActive ? "mic.fill" : "music.note")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(accent)
                }
            }
            .keylineTint(accent)
            .widgetURL(Self.openPlayer)
        }
    }

    static func coverImage(_ fileName: String?) -> UIImage? {
        guard let url = LayaWidgetStore.fileURL(fileName) else { return nil }
        return UIImage(contentsOfFile: url.path)
    }

    static func color(from rgb: Int) -> Color {
        let r = Double((rgb >> 16) & 0xFF) / 255.0
        let g = Double((rgb >> 8) & 0xFF) / 255.0
        let b = Double(rgb & 0xFF) / 255.0
        return Color(red: r, green: g, blue: b)
    }
}

@available(iOS 16.2, *)
private struct LyricsLockScreenBanner: View {
    let state: ManychordLyricsAttributes.ContentState

    var body: some View {
        let accent = LyricsLiveActivityWidget.color(from: state.accentRgb)
        let cover = LyricsLiveActivityWidget.coverImage(state.artFile)

        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                LyricsCoverThumb(image: cover, size: 40, corner: 9, accent: accent)

                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(state.title)
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundStyle(.white)
                            .lineLimit(1)
                        if state.singActive {
                            Text("SING")
                                .font(.system(size: 9, weight: .bold))
                                .foregroundStyle(.black)
                                .padding(.horizontal, 5)
                                .padding(.vertical, 1.5)
                                .background(accent, in: Capsule())
                        }
                    }
                    Text(state.artist)
                        .font(.system(size: 11, weight: .regular))
                        .foregroundStyle(.white.opacity(0.65))
                        .lineLimit(1)
                }

                Spacer(minLength: 6)

                if #available(iOS 17.0, *) {
                    HStack(spacing: 6) {
                        Button(intent: ManychordToggleSingIntent()) {
                            Image(systemName: state.singActive ? "mic.fill" : "mic")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(state.singActive ? .black : .white)
                                .frame(width: 30, height: 30)
                                .background(state.singActive ? accent : Color.white.opacity(0.14), in: Circle())
                        }
                        .buttonStyle(.plain)

                        Button(intent: LayaWidgetIntent("toggle")) {
                            Image(systemName: state.isPlaying ? "pause.fill" : "play.fill")
                                .font(.system(size: 13, weight: .bold))
                                .foregroundStyle(.white)
                                .frame(width: 32, height: 32)
                                .background(Color.white.opacity(0.18), in: Circle())
                        }
                        .buttonStyle(.plain)

                        Button(intent: LayaWidgetIntent("next")) {
                            Image(systemName: "forward.fill")
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundStyle(.white)
                                .frame(width: 30, height: 30)
                                .background(Color.white.opacity(0.14), in: Circle())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            VStack(alignment: .leading, spacing: 4) {
                Text(state.lyricLine)
                    .font(.system(size: 17, weight: .bold))
                    .foregroundStyle(.white)
                    .lineLimit(2)
                    .fixedSize(horizontal: false, vertical: true)

                if !state.subLine.isEmpty {
                    Text(state.subLine)
                        .font(.system(size: 13.5, weight: .medium))
                        .foregroundStyle(accent.opacity(0.95))
                        .lineLimit(1)
                } else if !state.nextLine.isEmpty {
                    Text(state.nextLine)
                        .font(.system(size: 13, weight: .regular))
                        .foregroundStyle(.white.opacity(0.45))
                        .lineLimit(1)
                }
            }

            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule()
                        .fill(Color.white.opacity(0.15))
                        .frame(height: 3.5)
                    Capsule()
                        .fill(accent)
                        .frame(width: max(4, geo.size.width * min(max(state.progress, 0), 1)), height: 3.5)
                }
            }
            .frame(height: 3.5)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 14)
        .background(
            LinearGradient(
                colors: [accent.opacity(0.24), Color.black.opacity(0.9)],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
        )
    }
}

private struct LyricsCoverThumb: View {
    let image: UIImage?
    let size: CGFloat
    let corner: CGFloat
    let accent: Color

    var body: some View {
        if let image {
            Image(uiImage: image)
                .resizable()
                .scaledToFill()
                .frame(width: size, height: size)
                .clipShape(RoundedRectangle(cornerRadius: corner, style: .continuous))
        } else {
            RoundedRectangle(cornerRadius: corner, style: .continuous)
                .fill(accent.opacity(0.28))
                .frame(width: size, height: size)
                .overlay {
                    Image(systemName: "music.note")
                        .font(.system(size: size * 0.45, weight: .semibold))
                        .foregroundStyle(.white)
                }
        }
    }
}

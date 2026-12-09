import ActivityKit
import CryptoKit
import Foundation
import LayaKit
import UIKit

/// Kotlin's LyricsLiveActivityHost: drives the Lock Screen & Dynamic Island realtime synced lyrics Live Activity.
final class LyricsLiveActivityImpl: NSObject, LyricsLiveActivityHost {
    private let workQueue = DispatchQueue(label: "manychord.lyrics.liveactivity")
    private var current: Any?
    private var cachedArtUrl: String?
    private var cachedArtFile: String?
    private var cachedAccentRgb: Int = 0xFF4D6D
    private var latestState: (
        videoId: String,
        title: String,
        artist: String,
        lyricLine: String,
        subLine: String,
        nextLine: String,
        progress: Float,
        isPlaying: Bool,
        singActive: Bool
    )?

    func update(
        videoId: String,
        title: String,
        artist: String,
        artworkUrl: String?,
        lyricLine: String,
        subLine: String,
        nextLine: String,
        progress: Float,
        isPlaying: Bool,
        singActive: Bool
    ) {
        guard #available(iOS 16.2, *) else { return }
        workQueue.async {
            self.latestState = (videoId, title, artist, lyricLine, subLine, nextLine, progress, isPlaying, singActive)
            if artworkUrl != self.cachedArtUrl {
                self.cachedArtUrl = artworkUrl
                if artworkUrl == nil {
                    self.cachedArtFile = nil
                    self.cachedAccentRgb = 0xFF4D6D
                }
                self.fetchArtwork(artworkUrl) { fileName, accent in
                    guard self.cachedArtUrl == artworkUrl else { return }
                    self.cachedArtFile = fileName
                    self.cachedAccentRgb = accent
                    self.cleanOldArtwork(keeping: fileName)
                    if let s = self.latestState {
                        self.pushState(s)
                    }
                }
            }
            if let s = self.latestState {
                self.pushState(s)
            }
        }
    }

    func end() {
        guard #available(iOS 16.2, *) else { return }
        workQueue.async {
            self.current = nil
            self.latestState = nil
            Task {
                for activity in ActivityKit.Activity<ManychordLyricsAttributes>.activities {
                    await activity.end(nil, dismissalPolicy: .immediate)
                }
            }
        }
    }

    @available(iOS 16.2, *)
    private func pushState(_ s: (
        videoId: String,
        title: String,
        artist: String,
        lyricLine: String,
        subLine: String,
        nextLine: String,
        progress: Float,
        isPlaying: Bool,
        singActive: Bool
    )) {
        // Keep strings compact so ContentState never approaches ActivityKit's 4 KB payload cap.
        let state = ManychordLyricsAttributes.ContentState(
            videoId: String(s.videoId.prefix(64)),
            title: String(s.title.prefix(80)),
            artist: String(s.artist.prefix(80)),
            artFile: cachedArtFile,
            lyricLine: String(s.lyricLine.prefix(140)),
            subLine: String(s.subLine.prefix(140)),
            nextLine: String(s.nextLine.prefix(120)),
            progress: Double(min(max(s.progress, 0), 1)),
            isPlaying: s.isPlaying,
            singActive: s.singActive,
            accentRgb: cachedAccentRgb
        )
        let content = ActivityContent(state: state, staleDate: Date().addingTimeInterval(900))
        if let activity = (current as? ActivityKit.Activity<ManychordLyricsAttributes>)
            ?? ActivityKit.Activity<ManychordLyricsAttributes>.activities.first {
            current = activity
            Task { await activity.update(content) }
        } else if ActivityAuthorizationInfo().areActivitiesEnabled {
            DispatchQueue.main.async {
                guard UIApplication.shared.applicationState == .active else { return }
                let created = try? ActivityKit.Activity.request(
                    attributes: ManychordLyricsAttributes(),
                    content: content,
                    pushType: nil
                )
                if let created {
                    self.workQueue.async { self.current = created }
                }
            }
        }
    }

    private func fetchArtwork(_ url: String?, done: @escaping (String?, Int) -> Void) {
        guard let url, !url.isEmpty, let dir = LayaWidgetStore.directory else {
            return done(nil, 0xFF4D6D)
        }
        let hash = SHA256.hash(data: Data(url.utf8)).prefix(10).map { String(format: "%02x", $0) }.joined()
        let name = "liveart-\(hash).jpg"
        let file = dir.appendingPathComponent(name)
        if FileManager.default.fileExists(atPath: file.path),
           let existing = UIImage(contentsOfFile: file.path) {
            return done(name, Self.extractAccentRgb(existing))
        }
        let finish: (Data?) -> Void = { data in
            guard let data, let img = UIImage(data: data) else {
                self.workQueue.async { done(nil, 0xFF4D6D) }
                return
            }
            let thumb = Self.downscaled(img, maxPx: 240)
            let accent = Self.extractAccentRgb(thumb)
            let jpeg = thumb.jpegData(compressionQuality: 0.82)
            self.workQueue.async {
                guard let jpeg, (try? jpeg.write(to: file, options: .atomic)) != nil else {
                    done(nil, accent)
                    return
                }
                done(name, accent)
            }
        }
        if url.hasPrefix("file://"), let fileUrl = URL(string: url) {
            return finish(try? Data(contentsOf: fileUrl))
        }
        if url.hasPrefix("/") {
            return finish(FileManager.default.contents(atPath: url))
        }
        guard let remote = URL(string: url) else { return done(nil, 0xFF4D6D) }
        URLSession.shared.dataTask(with: remote) { data, _, _ in finish(data) }.resume()
    }

    private func cleanOldArtwork(keeping activeFile: String?) {
        guard let dir = LayaWidgetStore.directory,
              let files = try? FileManager.default.contentsOfDirectory(atPath: dir.path) else { return }
        for f in files where f.hasPrefix("liveart-") && f != activeFile {
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(f))
        }
    }

    private static func downscaled(_ image: UIImage, maxPx: CGFloat) -> UIImage {
        let w = image.size.width * image.scale
        let h = image.size.height * image.scale
        let k = min(1, maxPx / max(w, h, 1))
        let size = CGSize(width: max(1, (w * k).rounded()), height: max(1, (h * k).rounded()))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: size, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: size))
        }
    }

    /// Samples an 8x8 thumbnail of the cover to pick a legible, vibrant accent tint for Dynamic Island & Lock Screen.
    private static func extractAccentRgb(_ image: UIImage) -> Int {
        guard let cg = image.cgImage else { return 0xFF4D6D }
        let side = 8
        var pixels = [UInt8](repeating: 0, count: side * side * 4)
        let space = CGColorSpaceCreateDeviceRGB()
        guard let ctx = CGContext(
            data: &pixels,
            width: side,
            height: side,
            bitsPerComponent: 8,
            bytesPerRow: side * 4,
            space: space,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return 0xFF4D6D }
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: side, height: side))

        var bestR = 255, bestG = 77, bestB = 109
        var bestScore: Double = -1
        for i in stride(from: 0, to: pixels.count, by: 4) {
            let r = Double(pixels[i])
            let g = Double(pixels[i + 1])
            let b = Double(pixels[i + 2])
            let hi = max(r, g, b)
            let lo = min(r, g, b)
            let sat = hi > 0 ? (hi - lo) / hi : 0
            let lum = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
            let score = sat * 1.6 + (1.0 - abs(lum - 0.62))
            if lum > 0.18 && score > bestScore {
                bestScore = score
                // Boost lightness slightly so text/progress bars pop over dark glass.
                bestR = min(255, Int(r * 1.15 + 24))
                bestG = min(255, Int(g * 1.15 + 24))
                bestB = min(255, Int(b * 1.15 + 24))
            }
        }
        return (bestR << 16) | (bestG << 8) | bestB
    }
}

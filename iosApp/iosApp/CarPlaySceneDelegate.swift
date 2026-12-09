import CarPlay
import Foundation
import LayaKit
import UIKit

/// Native Apple CarPlay audio dashboard (`CPTemplateApplicationSceneDelegate`):
/// Home / Quick Start, Library & Playlists, Offline Downloads, Live Queue, and Now Playing controls
/// (Like, Sing Vocal Removal toggle, Shuffle, Repeat, and Up Next).
final class CarPlaySceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate, CPNowPlayingTemplateObserver {
    private var interfaceController: CPInterfaceController?
    private var homeTemplate: CPListTemplate?
    private var libraryTemplate: CPListTemplate?
    private var downloadsTemplate: CPListTemplate?
    private var queueTemplate: CPListTemplate?

    func templateApplicationScene(
        _ templateApplicationScene: CPTemplateApplicationScene,
        didConnect interfaceController: CPInterfaceController
    ) {
        self.interfaceController = interfaceController
        configureNowPlaying()

        let titles = IosCarPlay.shared.tabTitles()
        let homeTitle = titles.count > 0 ? titles[0] : "Home"
        let libTitle = titles.count > 1 ? titles[1] : "Library"
        let dlTitle = titles.count > 2 ? titles[2] : "Downloads"
        let qTitle = titles.count > 3 ? titles[3] : "Queue"

        let home = CPListTemplate(title: homeTitle, sections: [])
        home.tabTitle = homeTitle
        home.tabImage = UIImage(systemName: "house.fill")
        homeTemplate = home

        let library = CPListTemplate(title: libTitle, sections: [])
        library.tabTitle = libTitle
        library.tabImage = UIImage(systemName: "music.note.list")
        libraryTemplate = library

        let downloads = CPListTemplate(title: dlTitle, sections: [])
        downloads.tabTitle = dlTitle
        downloads.tabImage = UIImage(systemName: "arrow.down.circle.fill")
        downloadsTemplate = downloads

        let queue = CPListTemplate(title: qTitle, sections: [])
        queue.tabTitle = qTitle
        queue.tabImage = UIImage(systemName: "list.bullet")
        queueTemplate = queue

        let root = CPTabBarTemplate(templates: [home, library, downloads, queue])
        interfaceController.setRootTemplate(root, animated: false, completion: nil)

        IosCarPlay.shared.onStateChanged = { [weak self] in
            DispatchQueue.main.async {
                self?.refreshDynamicTemplates()
            }
        }

        reloadAll(forceNetwork: false)
    }

    func templateApplicationScene(
        _ templateApplicationScene: CPTemplateApplicationScene,
        didDisconnectInterfaceController interfaceController: CPInterfaceController
    ) {
        CPNowPlayingTemplate.shared.remove(self)
        if self.interfaceController === interfaceController {
            IosCarPlay.shared.onStateChanged = nil
            self.interfaceController = nil
        }
    }

    // MARK: - CPNowPlayingTemplate

    private func configureNowPlaying() {
        let nowPlaying = CPNowPlayingTemplate.shared
        nowPlaying.isUpNextButtonEnabled = true
        nowPlaying.isAlbumArtistButtonEnabled = false
        nowPlaying.add(self)
        updateNowPlayingButtons()
    }

    func nowPlayingTemplateUpNextButtonTapped(_ nowPlayingTemplate: CPNowPlayingTemplate) {
        guard let controller = interfaceController else { return }
        let titles = IosCarPlay.shared.tabTitles()
        let qTitle = titles.count > 3 ? titles[3] : "Queue"
        let page = CPListTemplate(title: qTitle, sections: [makeSection(title: nil, items: IosCarPlay.shared.loadQueue())])
        controller.pushTemplate(page, animated: true, completion: nil)
    }

    private func updateNowPlayingButtons() {
        let state = IosCarPlay.shared.nowPlayingState()
        var buttons: [CPNowPlayingButton] = []

        if state.canLike {
            let heartName = state.isLiked ? "heart.fill" : "heart"
            if let icon = UIImage(systemName: heartName) {
                let likeBtn = CPNowPlayingImageButton(image: icon) { _ in
                    IosCarPlay.shared.toggleLike()
                }
                likeBtn.isSelected = state.isLiked
                buttons.append(likeBtn)
            }
        }

        if let micIcon = UIImage(systemName: state.singEnabled ? "mic.fill" : "mic") {
            let singBtn = CPNowPlayingImageButton(image: micIcon) { _ in
                IosCarPlay.shared.toggleSing()
            }
            singBtn.isSelected = state.singEnabled
            buttons.append(singBtn)
        }

        let shuffleBtn = CPNowPlayingShuffleButton { _ in
            IosCarPlay.shared.toggleShuffle()
        }
        shuffleBtn.isSelected = state.shuffleEnabled
        buttons.append(shuffleBtn)

        let repeatBtn = CPNowPlayingRepeatButton { _ in
            IosCarPlay.shared.cycleRepeat()
        }
        repeatBtn.isSelected = state.repeatMode != 0
        buttons.append(repeatBtn)

        CPNowPlayingTemplate.shared.updateNowPlayingButtons(buttons)
    }

    // MARK: - Template Population

    private func reloadAll(forceNetwork: Bool) {
        IosCarPlay.shared.loadHome(forceRefresh: forceNetwork) { [weak self] sections in
            guard let self else { return }
            self.homeTemplate?.updateSections(sections.map { self.makeSection(title: $0.title, items: $0.items) })
        }
        IosCarPlay.shared.loadLibrary(forceRefresh: forceNetwork) { [weak self] sections in
            guard let self else { return }
            self.libraryTemplate?.updateSections(sections.map { self.makeSection(title: $0.title, items: $0.items) })
        }
        refreshDownloadsAndQueue()
    }

    private func refreshDynamicTemplates() {
        updateNowPlayingButtons()
        refreshDownloadsAndQueue()
        IosCarPlay.shared.loadHome(forceRefresh: false) { [weak self] sections in
            guard let self else { return }
            self.homeTemplate?.updateSections(sections.map { self.makeSection(title: $0.title, items: $0.items) })
        }
    }

    private func refreshDownloadsAndQueue() {
        let dlItems = IosCarPlay.shared.loadDownloads()
        downloadsTemplate?.updateSections(dlItems.isEmpty ? [] : [makeSection(title: nil, items: dlItems)])

        let qItems = IosCarPlay.shared.loadQueue()
        queueTemplate?.updateSections(qItems.isEmpty ? [] : [makeSection(title: nil, items: qItems)])
    }

    private func makeSection(title: String?, items: [CarPlayItem]) -> CPListSection {
        let rows: [CPListTemplateItem] = items.map { item in
            let row = CPListItem(
                text: item.title,
                detailText: item.subtitle.isEmpty ? nil : item.subtitle,
                image: CarPlayArtLoader.shared.placeholder
            )
            row.isPlaying = item.isPlaying
            row.isExplicitContent = item.isExplicit
            if item.isBrowsable {
                row.accessoryType = .disclosureIndicator
            }
            if let artUrl = item.artworkUrl, !artUrl.isEmpty {
                CarPlayArtLoader.shared.load(artUrl) { img in
                    guard let img else { return }
                    DispatchQueue.main.async { row.setImage(img) }
                }
            }
            row.handler = { [weak self] _, completion in
                self?.handleTap(item: item, completion: completion)
            }
            return row
        }
        return CPListSection(items: rows, header: title, sectionIndexTitle: nil)
    }

    private func handleTap(item: CarPlayItem, completion: @escaping () -> Void) {
        if item.isBrowsable, item.id.hasPrefix("browse:") {
            let browseId = String(item.id.dropFirst("browse:".count))
            let detail = CPListTemplate(title: item.title, sections: [])
            interfaceController?.pushTemplate(detail, animated: true, completion: nil)
            IosCarPlay.shared.loadCollection(browseId: browseId) { [weak self] tracks in
                guard let self else {
                    completion()
                    return
                }
                DispatchQueue.main.async {
                    detail.updateSections(tracks.isEmpty ? [] : [self.makeSection(title: nil, items: tracks)])
                    completion()
                }
            }
            return
        }

        IosCarPlay.shared.selectItem(itemId: item.id) { [weak self] started in
            DispatchQueue.main.async {
                completion()
                if started.boolValue {
                    self?.pushNowPlayingIfNeeded()
                }
            }
        }
    }

    private func pushNowPlayingIfNeeded() {
        guard let controller = interfaceController else { return }
        if controller.topTemplate !== CPNowPlayingTemplate.shared {
            controller.pushTemplate(CPNowPlayingTemplate.shared, animated: true, completion: nil)
        }
    }
}

// MARK: - Lightweight CarPlay Artwork Cache

private final class CarPlayArtLoader {
    static let shared = CarPlayArtLoader()
    private let cache = NSCache<NSString, UIImage>()
    let placeholder: UIImage

    private init() {
        cache.countLimit = 120
        let size = CGSize(width: 90, height: 90)
        placeholder = UIGraphicsImageRenderer(size: size).image { ctx in
            UIColor(white: 0.16, alpha: 1.0).setFill()
            UIBezierPath(roundedRect: CGRect(origin: .zero, size: size), cornerRadius: 12).fill()
            let config = UIImage.SymbolConfiguration(pointSize: 32, weight: .semibold)
            if let note = UIImage(systemName: "music.note", withConfiguration: config)?
                .withTintColor(UIColor(white: 0.65, alpha: 1.0), renderingMode: .alwaysOriginal) {
                let origin = CGPoint(x: (size.width - note.size.width) / 2, y: (size.height - note.size.height) / 2)
                note.draw(at: origin)
            }
        }
    }

    func load(_ urlString: String, done: @escaping (UIImage?) -> Void) {
        let key = urlString as NSString
        if let hit = cache.object(forKey: key) {
            done(hit)
            return
        }
        let decode: (Data?) -> Void = { [weak self] data in
            guard let data, let raw = UIImage(data: data) else {
                done(nil)
                return
            }
            let target = CGSize(width: 90, height: 90)
            let format = UIGraphicsImageRendererFormat()
            format.scale = 2
            format.opaque = true
            let thumb = UIGraphicsImageRenderer(size: target, format: format).image { _ in
                raw.draw(in: CGRect(origin: .zero, size: target))
            }
            self?.cache.setObject(thumb, forKey: key)
            done(thumb)
        }

        if urlString.hasPrefix("file://"), let fileUrl = URL(string: urlString) {
            DispatchQueue.global(qos: .utility).async { decode(try? Data(contentsOf: fileUrl)) }
            return
        }
        if urlString.hasPrefix("/") {
            DispatchQueue.global(qos: .utility).async { decode(FileManager.default.contents(atPath: urlString)) }
            return
        }
        guard let remote = URL(string: urlString) else {
            done(nil)
            return
        }
        URLSession.shared.dataTask(with: remote) { data, _, _ in decode(data) }.resume()
    }
}

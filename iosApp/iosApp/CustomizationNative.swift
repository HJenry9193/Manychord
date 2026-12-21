import AVFoundation
import LayaKit
import UIKit
import UniformTypeIdentifiers
import WebKit

/// Proxy UI stays native; the same transport core configures Ktor's NSURLSessions and downloads.
final class CustomizationNative: NSObject, IosCustomizationNative {
    private let launchProxySettings = UserDefaults.standard.dictionary(forKey: "LayaWireGuard") ?? [:]
    private var symbolPNGs: [String: String] = [:]
    private var activeDocumentDelegate: BackupJsonDocumentDelegate?

    func outputSymbol() -> String {
        let name = AVAudioSession.sharedInstance().currentRoute.outputs.first?.portName.lowercased() ?? ""
        var symbol = "headphones"
        if name.contains("airpods") || name.contains("에어팟") {
            if name.contains("max") || name.contains("맥스") { symbol = "airpods.max" }
            else if name.contains("pro") || name.contains("프로") { symbol = "airpods.pro" }
            else if name.contains("4") { symbol = "airpods.gen4" }
            else if name.contains("3") { symbol = "airpods.gen3" }
            else { symbol = "airpods" }
        }
        return UIImage(systemName: symbol) == nil ? "headphones" : symbol
    }
    func outputSymbolPng() -> String? {
        let symbol = outputSymbol()
        if let cached = symbolPNGs[symbol] { return cached }
        let configuration = UIImage.SymbolConfiguration(pointSize: 26, weight: .medium)
        guard let glyph = UIImage(systemName: symbol, withConfiguration: configuration)?
            .withTintColor(.white, renderingMode: .alwaysOriginal) else { return nil }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 3
        format.opaque = false
        let image = UIGraphicsImageRenderer(size: glyph.size, format: format).image { _ in
            glyph.draw(at: .zero)
        }
        guard let encoded = image.pngData()?.base64EncodedString() else { return nil }
        symbolPNGs[symbol] = encoded
        return encoded
    }

    func proxyConfiguredReady() -> Bool { YTMUWGSettingEnabled() && proxyReady() }
    func nowPlayingDiagnostics() -> String { LayaNowPlayingDiagnostics() }

    func proxyReady() -> Bool {
        let current = UserDefaults.standard.dictionary(forKey: "LayaWireGuard") ?? [:]
        guard NSDictionary(dictionary: current).isEqual(to: launchProxySettings) else { return false }
        if !YTMUWGSettingEnabled() { return true }
        let state = YTMUWGCurrentState()
        return state.rawValue == 4 || state.rawValue == 6
    }
    func showProxy() {
        DispatchQueue.main.async {
            let controller = YTMUWGSettingsController()
            controller.navigationItem.rightBarButtonItem = UIBarButtonItem(
                systemItem: .done, primaryAction: UIAction { [weak controller] _ in controller?.dismiss(animated: true) })
            let presenter = StatusBarHost.topPresenter()?.presenter
            presenter?.present(UINavigationController(rootViewController: controller), animated: true)
        }
    }

    func pickBackupJson(callback: IosBackupPickerCallback) {
        presentBackupPicker(callback: callback, attempt: 0)
    }

    private func presentBackupPicker(callback: IosBackupPickerCallback, attempt: Int) {
        DispatchQueue.main.async { [weak self] in
            guard let self else {
                callback.onFailed(reason: "Document picker unavailable")
                return
            }
            guard let resolved = StatusBarHost.topPresenter() else {
                if attempt < 12 {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.08) {
                        self.presentBackupPicker(callback: callback, attempt: attempt + 1)
                    }
                } else {
                    callback.onFailed(reason: "Could not find active window")
                }
                return
            }
            if resolved.hasDismissingModal && attempt < 12 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.08) {
                    self.presentBackupPicker(callback: callback, attempt: attempt + 1)
                }
                return
            }
            let presenter = resolved.presenter
            let types: [UTType] = [.json, .plainText, .text, .data]
            let picker = UIDocumentPickerViewController(forOpeningContentTypes: types, asCopy: true)
            picker.allowsMultipleSelection = false
            picker.modalPresentationStyle = .formSheet
            if let pop = picker.popoverPresentationController {
                pop.sourceView = presenter.view
                pop.sourceRect = CGRect(
                    x: presenter.view.bounds.midX,
                    y: presenter.view.bounds.midY,
                    width: 1,
                    height: 1
                )
                pop.permittedArrowDirections = []
            }
            let delegate = BackupJsonDocumentDelegate { [weak self] result in
                self?.activeDocumentDelegate = nil
                switch result {
                case .picked(let text):
                    callback.onPicked(json: text)
                case .cancelled:
                    callback.onCancelled()
                case .failed(let message):
                    callback.onFailed(reason: message)
                }
            }
            self.activeDocumentDelegate = delegate
            picker.delegate = delegate
            presenter.present(picker, animated: true)
        }
    }

    func configureBrowser(store: WKWebsiteDataStore) -> Bool { YTMUWGConfigureBrowserDataStore(store) }
    func configureVerificationBrowser(store: WKWebsiteDataStore) -> Bool { YTMUWGConfigureVerificationBrowserDataStore(store) }

    func applyLanguage(language: String) {
        let trimmed = language.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        UserDefaults.standard.set(trimmed, forKey: "app_language_override")
        UserDefaults.standard.set([trimmed], forKey: "AppleLanguages")
        NotificationCenter.default.post(name: NSLocale.currentLocaleDidChangeNotification, object: nil)
    }

    func setCarScreenOn(enabled: Bool) {
        CarScreenAwake.shared.enabled = enabled
        CarScreenAwake.shared.update()
    }
}

/// Car audio routes and a connected car screen cover CarPlay without a CarPlay browsing scene.
final class CarScreenAwake {
    static let shared = CarScreenAwake()
    var enabled = false
    private var observers: [NSObjectProtocol] = []
    private init() {
        for name in [AVAudioSession.routeChangeNotification, UIScreen.didConnectNotification,
                     UIScreen.didDisconnectNotification, UIApplication.didBecomeActiveNotification,
                     UIApplication.willResignActiveNotification, UIApplication.didEnterBackgroundNotification] {
            observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in self?.update() })
        }
    }
    func update() {
        let car = AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .carAudio }
            || UIScreen.screens.contains { $0.traitCollection.userInterfaceIdiom == .carPlay }
        IosScreenAwake.shared.car(keep: enabled && car && UIApplication.shared.applicationState == .active)
    }
}

private final class BackupJsonDocumentDelegate: NSObject, UIDocumentPickerDelegate {
    enum Outcome {
        case picked(String)
        case cancelled
        case failed(String)
    }

    private let onFinish: (Outcome) -> Void
    private var completed = false

    init(onFinish: @escaping (Outcome) -> Void) {
        self.onFinish = onFinish
    }

    private func deliver(_ outcome: Outcome) {
        DispatchQueue.main.async {
            guard !self.completed else { return }
            self.completed = true
            self.onFinish(outcome)
        }
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else {
            deliver(.cancelled)
            return
        }
        DispatchQueue.global(qos: .userInitiated).async {
            let scoped = url.startAccessingSecurityScopedResource()
            defer {
                if scoped { url.stopAccessingSecurityScopedResource() }
                let path = url.path
                if path.hasPrefix(NSTemporaryDirectory()) || path.contains("/tmp/") || path.contains("-Inbox/") {
                    try? FileManager.default.removeItem(at: url)
                }
            }
            do {
                let data = try Data(contentsOf: url)
                let decoded = String(data: data, encoding: .utf8)
                    ?? String(data: data, encoding: .utf16)
                    ?? String(decoding: data, as: UTF8.self)
                let cleaned = decoded.hasPrefix("\u{FEFF}") ? String(decoded.dropFirst()) : decoded
                self.deliver(.picked(cleaned))
            } catch {
                self.deliver(.failed(error.localizedDescription))
            }
        }
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        deliver(.cancelled)
    }
}

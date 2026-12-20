import AppKit
import UniformTypeIdentifiers

/// "CopyCat" in the macOS share menu. macOS insists on a view, so it gets an empty one; it hands the files to CopyCat.app (starting it if needed), which sends them.
/// Opening them through NSWorkspace passes our read permission along, so nothing is copied, however big the file.
@objc(ShareExtension)
final class ShareExtension: NSViewController {
    override func loadView() { view = NSView() }

    override func beginRequest(with context: NSExtensionContext) {
        super.beginRequest(with: context)
        clearOldCopies()
        let items = context.inputItems.compactMap { ($0 as? NSExtensionItem)?.attachments }.joined()
        let group = DispatchGroup()
        var urls: [URL] = [] // main queue only
        for p in items {
            group.enter()
            let add = { (u: URL?) in DispatchQueue.main.async { if let u { urls.append(u) }; group.leave() } }
            if p.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
                _ = p.loadObject(ofClass: URL.self) { u, _ in add(u) }
            } else { // an app sharing raw data (an image, say) instead of a file on disk: keep a copy, theirs goes when this returns
                p.loadFileRepresentation(forTypeIdentifier: UTType.data.identifier) { u, _ in
                    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
                    add(u.flatMap { u in
                        let copy = dir.appendingPathComponent(u.lastPathComponent)
                        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                        return (try? FileManager.default.copyItem(at: u, to: copy)) == nil ? nil : copy
                    })
                }
            }
        }
        group.notify(queue: .main) {
            guard !urls.isEmpty else { return context.cancelRequest(withError: CocoaError(.fileReadUnknown)) }
            // …/CopyCat.app/Contents/PlugIns/Share.appex → CopyCat.app
            let app = Bundle.main.bundleURL.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            let how = NSWorkspace.OpenConfiguration()
            how.activates = false
            how.addsToRecentItems = false
            NSWorkspace.shared.open(urls, withApplicationAt: app, configuration: how) { _, err in
                if let err {
                    NSLog("CopyCat share: \(err)")
                    context.cancelRequest(withError: err)
                } else { context.completeRequest(returningItems: nil) }
            }
        }
    }

    /// The app reads a copy some time after we exit, so copies are cleared by a later share instead.
    private func clearOldCopies() {
        let fm = FileManager.default
        for u in (try? fm.contentsOfDirectory(at: fm.temporaryDirectory, includingPropertiesForKeys: [.creationDateKey])) ?? [] {
            if let d = try? u.resourceValues(forKeys: [.creationDateKey]).creationDate, d.timeIntervalSinceNow < -86_400 { try? fm.removeItem(at: u) }
        }
    }
}

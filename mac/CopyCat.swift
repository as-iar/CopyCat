import AppKit
import CryptoKit
import Network
import ServiceManagement
import SwiftUI
import UserNotifications

let port: NWEndpoint.Port = 47820
let pkg = "com.aswin.copycat"

/// Listens on the LAN (advertised over Bonjour), relays the clipboard, mirrors the phone's notifications,
/// and tracks its battery.
final class Link: NSObject, ObservableObject, UNUserNotificationCenterDelegate {
    static let shared = Link()
    @Published var battery: Int?
    @Published var charging = false
    @Published var connected = false { didSet { if connected, !oldValue { DispatchQueue.main.async { self.sendNext() } } } }
    @Published var last: (text: String, fromPhone: Bool, at: Date)?
    @Published var pairMsg = ""
    @Published var macRinging = false // Find Device: this Mac is ringing
    @Published var phoneRinging = false
    @Published var tapMsg = "" // last tap-to-send verdict, for the panel
    @Published var sending: String? // Mac → phone file in flight

    private var outbox: [URL] = [] // files waiting their turn, or for the phone to come back

    private let files = Files()
    private lazy var notch = Notch(send: { [weak self] in self?.send($0) }, log: { [weak self] in self?.tapMsg = $0 })

    let keyHex: String
    private let key: SymmetricKey
    private var listener: NWListener!
    private var conn: NWConnection?
    private var lastSeen = Date.distantPast
    private var lastText: String?
    private var sentTs = 0.0
    private var seenTs = 0.0
    private let pb = NSPasteboard.general
    private lazy var changeCount = pb.changeCount
    private let center = UNUserNotificationCenter.current()
    private var categories: [String: UNNotificationCategory] = [:]
    private var shown = Set<String>() // notification keys already on screen
    private let alarm = NSSound(named: "Sosumi")

    override init() {
        try? SMAppService.mainApp.register() // start at login; no-op once registered
        let hex = UserDefaults.standard.string(forKey: "key")
            ?? SymmetricKey(size: .bits256).withUnsafeBytes { $0.map { String(format: "%02x", $0) }.joined() }
        UserDefaults.standard.set(hex, forKey: "key")
        keyHex = hex
        key = SymmetricKey(data: stride(from: 0, to: hex.count, by: 2).map {
            UInt8(hex.dropFirst($0).prefix(2), radix: 16)!
        })
        super.init()

        listener = try! NWListener(using: .tcp, on: port)
        listener.service = NWListener.Service(name: Host.current().localizedName, type: "_copycat._tcp")
        listener.newConnectionHandler = { [weak self] c in
            c.start(queue: .main)
            self?.read(c, Data())
        }
        listener.start(queue: .main)

        center.delegate = self
        center.requestAuthorization(options: [.alert, .sound]) { ok, _ in
            if !ok { DispatchQueue.main.async { self.pairMsg = "Mac notifications are off for CopyCat: System Settings → Notifications → CopyCat" } }
        }
        alarm?.loops = true

        Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in self?.pollPasteboard() }
        Timer.scheduledTimer(withTimeInterval: 30, repeats: true) { [weak self] _ in self?.heartbeat() }
    }

    private func read(_ c: NWConnection, _ buf: Data) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 1 << 20) { [weak self] data, _, done, err in
            guard let self else { return }
            let scanFrom = buf.endIndex // only the new bytes can hold a newline: keeps 1 MB file chunks O(n)
            var buf = buf + (data ?? Data())
            if buf.count > 8 << 20 { c.cancel(); return } // nobody gets to fill memory before proving the key
            var from = scanFrom
            while let i = buf[from...].firstIndex(of: 10) {
                let line = buf[buf.startIndex..<i]
                buf = buf[(i + 1)...]
                from = buf.startIndex
                // Wrong key = not our phone: drop it before it can displace the real connection.
                guard let msg = open(line) else { c.cancel(); return }
                if conn !== c { conn?.cancel(); conn = c; notch.active = true }
                handle(msg)
            }
            if done || err != nil {
                if conn === c { conn = nil; connected = false; notch.active = false }
                c.cancel()
            } else { read(c, buf) }
        }
    }

    private func open(_ line: Data) -> [String: Any]? {
        guard let raw = Data(base64Encoded: line), let box = try? AES.GCM.SealedBox(combined: raw),
              let plain = try? AES.GCM.open(box, using: key),
              let m = try? JSONSerialization.jsonObject(with: plain) as? [String: Any],
              m["d"] as? String == "p", let ts = m["ts"] as? Double,
              ts > seenTs, abs(Date().timeIntervalSince1970 * 1000 - ts) < 60_000 else { return nil } // replayed or reflected
        seenTs = ts
        return m
    }

    private func handle(_ m: [String: Any]) {
        lastSeen = Date()
        connected = true
        switch m["t"] as? String {
        case "bat":
            battery = m["v"] as? Int
            charging = m["c"] as? Bool ?? false
        case "clip":
            guard let text = m["v"] as? String else { return }
            lastText = text
            pb.clearContents()
            pb.setString(text, forType: .string)
            if let html = m["h"] as? String { pb.setString(html, forType: .html) }
            changeCount = pb.changeCount
            last = (text, true, Date())
        case "notif":
            guard let k = m["k"] as? String else { return }
            let c = UNMutableNotificationContent()
            c.title = m["title"] as? String ?? ""
            c.subtitle = m["app"] as? String ?? ""
            c.body = m["text"] as? String ?? ""
            // An update to one already showing (the call screen does this every couple of seconds) replaces it quietly.
            c.sound = shown.insert(k).inserted ? .default : nil
            c.categoryIdentifier = category(m["a"] as? [[String: Any]] ?? [])
            // macOS always puts CopyCat's own icon on the left; the phone app's icon or sender photo goes on the right.
            if let b64 = m["img"] as? String, let png = Data(base64Encoded: b64) {
                let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".png")
                if (try? png.write(to: url)) != nil, let a = try? UNNotificationAttachment(identifier: "img", url: url) { c.attachments = [a] }
            }
            center.add(UNNotificationRequest(identifier: k, content: c, trigger: nil))
        case "notif-x":
            if let k = m["k"] as? String { center.removeDeliveredNotifications(withIdentifiers: [k]); shown.remove(k) }
        case "file": files.receive(m) { [weak self] url, tap in self?.received(url, tap: tap) }
        case "link":
            // Tap-to-send from a browser: open the same page here. Web links only.
            if let s = m["v"] as? String, let u = URL(string: s), ["http", "https"].contains(u.scheme?.lowercased()) {
                NSWorkspace.shared.open(u)
                tapMsg = "Tap: opened \(u.host ?? s)"
            }
        case "key-on", "key-off", "grab-ack": notch.phone(m)
        case "ring":
            let on = m["v"] as? Bool ?? false
            if m["who"] as? String == "m" { ringHere(on, tell: false) } else { phoneRinging = on }
        default: break
        }
    }

    /// macOS wants a notification's buttons registered up front, so each distinct set of phone actions gets a category.
    private func category(_ actions: [[String: Any]]) -> String {
        let id = "a:" + actions.map { "\($0["r"] as? Bool == true ? "r" : "")\($0["l"] as? String ?? "")" }.joined(separator: "|")
        guard categories[id] == nil else { return id }
        let buttons = actions.enumerated().map { i, a -> UNNotificationAction in
            let title = a["l"] as? String ?? "Action"
            return a["r"] as? Bool == true
                ? UNTextInputNotificationAction(identifier: "\(i)", title: title, textInputButtonTitle: "Send", textInputPlaceholder: "")
                : UNNotificationAction(identifier: "\(i)", title: title)
        }
        // customDismissAction: closing it on the Mac clears it on the phone too.
        categories[id] = UNNotificationCategory(identifier: id, actions: buttons, intentIdentifiers: [], options: .customDismissAction)
        categories["ring"] = UNNotificationCategory(identifier: "ring", actions: [UNNotificationAction(identifier: "stop", title: "Stop")],
                                                    intentIdentifiers: [], options: .customDismissAction)
        center.setNotificationCategories(Set(categories.values))
        return id
    }

    func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification,
                                withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        done([.banner, .list, .sound]) // menu-bar apps count as "active"; show anyway
    }

    func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse,
                                withCompletionHandler done: @escaping () -> Void) {
        let k = r.notification.request.identifier
        let action = r.actionIdentifier
        let reply = (r as? UNTextInputNotificationResponse)?.userText
        DispatchQueue.main.async { [self] in
            if k.hasPrefix("file:") {
                NSWorkspace.shared.open(URL(fileURLWithPath: String(k.dropFirst(5))))
            } else if k == "outbox" { // nothing to open or tell the phone
            } else if k == "ring" {
                if action != UNNotificationDefaultActionIdentifier { ringHere(false) }
            } else if action == UNNotificationDismissActionIdentifier {
                send(["t": "dismiss", "k": k])
            } else if let i = Int(action) {
                var m: [String: Any] = ["t": "act", "k": k, "i": i]
                if let reply { m["r"] = reply }
                send(m)
            }
            done()
        }
    }

    /// Find Device, this side: loops an alert sound with a Stop notification until stopped here or on the phone.
    func ringHere(_ on: Bool, tell: Bool = true) {
        macRinging = on
        if on {
            alarm?.play()
            _ = category([]) // make sure the "ring" category exists
            let c = UNMutableNotificationContent()
            c.title = "Your phone is looking for this Mac"
            c.categoryIdentifier = "ring"
            center.add(UNNotificationRequest(identifier: "ring", content: c, trigger: nil))
        } else {
            alarm?.stop()
            center.removeDeliveredNotifications(withIdentifiers: ["ring"])
        }
        if tell { send(["t": "ring", "who": "m", "v": on]) }
    }

    func ringPhone(_ on: Bool) {
        phoneRinging = on
        send(["t": "ring", "who": "p", "v": on])
    }

    /// Calls from Mac: the phone places the call; audio stays wherever the phone routes it (e.g. your headphones).
    func dial(_ number: String) {
        let n = number.filter { $0.isNumber || "+*#".contains($0) }
        guard (3...20).contains(n.count) else { return }
        send(["t": "dial", "n": n])
    }

    private func send(_ m: [String: Any], then: ((Bool) -> Void)? = nil) {
        guard let conn else { then?(false); return }
        sentTs = max((Date().timeIntervalSince1970 * 1000).rounded(.down), sentTs + 1)
        var m = m
        m["d"] = "m"
        m["ts"] = sentTs
        guard let json = try? JSONSerialization.data(withJSONObject: m),
              let sealed = try? AES.GCM.seal(json, using: key).combined else { then?(false); return }
        conn.send(content: Data((sealed.base64EncodedString() + "\n").utf8), completion: .contentProcessed { err in
            if let then { DispatchQueue.main.async { then(err == nil) } }
        })
    }

    /// A file from the phone landed in Downloads: say so (click opens it). A tap's screenshot also goes on the clipboard.
    private func received(_ url: URL, tap: Bool) {
        if tap, let img = NSImage(contentsOf: url) {
            pb.clearContents()
            pb.writeObjects([img])
            changeCount = pb.changeCount // ours: don't echo it back
        }
        if tap { tapMsg = "Tap: got \(url.lastPathComponent)" }
        let c = UNMutableNotificationContent()
        c.title = tap ? "Tapped from phone" : "Received from phone"
        c.body = url.lastPathComponent + (tap ? " · copied" : "")
        center.add(UNNotificationRequest(identifier: "file:" + url.path, content: c, trigger: nil))
    }

    /// Mac → phone. Files queue up behind the one in flight, and wait if the phone is away.
    func sendFiles(_ urls: [URL]) {
        outbox += urls
        sendNext()
        // A share can be what starts CopyCat, and the phone needs a few seconds to reconnect: only mention real absences.
        // the queue is in memory, so quitting CopyCat drops it.
        DispatchQueue.main.asyncAfter(deadline: .now() + 10) { [self] in
            if !connected, let f = outbox.first { say("Phone not connected", "\(f.lastPathComponent) will go when it's back on this Wi-Fi") }
        }
    }

    /// 512 KB chunks, each sent once the one before is on the wire, so memory stays flat for big files.
    private func sendNext() {
        guard sending == nil, connected, let conn, !outbox.isEmpty else { return }
        let url = outbox.removeFirst()
        if url.hasDirectoryPath { zip(url); return }
        let name = url.lastPathComponent
        guard let h = try? FileHandle(forReadingFrom: url) else { say("Couldn't read file", name); sendNext(); return }
        let id = Int(Date().timeIntervalSince1970 * 1000)
        sending = name
        func finish(_ title: String) {
            try? h.close()
            sending = nil
            say(title, name)
            sendNext()
        }
        func chunk(_ i: Int) {
            // A new connection mid-file means chunks were lost: stop rather than leave a corrupt file on the phone.
            guard self.conn === conn else { finish("Not sent: connection dropped"); return }
            let d: Data
            do { d = try h.read(upToCount: 512 << 10) ?? Data() } catch { finish("Couldn't read file"); return }
            let last = d.count < 512 << 10
            send(["t": "file", "id": id, "n": name, "i": i, "last": last, "b": d.base64EncodedString()]) { ok in
                if !ok { finish("Not sent: connection dropped") } else if last { finish("Sent to phone") } else { chunk(i + 1) }
            }
        }
        chunk(0)
    }

    /// Folders (and .app/.pages style packages) go as a zip, which macOS makes for us.
    private func zip(_ folder: URL) {
        sending = folder.lastPathComponent
        DispatchQueue.global().async { [self] in
            var out: URL?
            NSFileCoordinator().coordinate(readingItemAt: folder, options: .forUploading, error: nil) { z in
                // The zip is deleted when this block ends, so move it somewhere of ours.
                let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
                let to = dir.appendingPathComponent(folder.lastPathComponent + ".zip")
                try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                if (try? FileManager.default.moveItem(at: z, to: to)) != nil || (try? FileManager.default.copyItem(at: z, to: to)) != nil { out = to }
            }
            DispatchQueue.main.async { [self] in
                sending = nil
                if let out { outbox.insert(out, at: 0) } else { say("Couldn't zip folder", folder.lastPathComponent) }
                sendNext()
            }
        }
    }

    private func say(_ title: String, _ body: String) {
        let c = UNMutableNotificationContent()
        c.title = title
        c.body = body
        center.add(UNNotificationRequest(identifier: "outbox", content: c, trigger: nil)) // one banner, updated in place
    }

    func pickFiles() {
        let p = NSOpenPanel()
        p.allowsMultipleSelection = true
        NSApp.activate()
        if p.runModal() == .OK { sendFiles(p.urls) }
    }

    private func pollPasteboard() {
        guard pb.changeCount != changeCount else { return }
        changeCount = pb.changeCount
        // Password managers tag secrets with ConcealedType; never ship those.
        guard pb.types?.contains(.init("org.nspasteboard.ConcealedType")) != true,
              let text = pb.string(forType: .string), text != lastText else { return }
        lastText = text
        last = (text, false, Date())
        var m: [String: Any] = ["t": "clip", "v": text]
        // 1 MB cap keeps giant page copies under the 8 MB line limit; plain text still goes.
        if let html = pb.string(forType: .html), html.utf8.count < 1_000_000 { m["h"] = html }
        send(m)
    }

    private func heartbeat() {
        if Date().timeIntervalSince(lastSeen) > 75 { conn?.cancel(); conn = nil; connected = false; notch.active = false }
        send(["t": "ping"]) // phone answers with its battery
        objectWillChange.send() // refresh "2m ago"
    }

    /// One-time setup over USB: hand the phone our key + IP grant the auto-send permissions, and exempt it from battery optimisation.
    func pair() {
        pairMsg = "Pairing…"
        let key = keyHex
        DispatchQueue.global().async {
            let adb = ["~/Library/Android/sdk/platform-tools/adb", "/opt/homebrew/bin/adb"]
                .map { NSString(string: $0).expandingTildeInPath }
                .first { FileManager.default.isExecutableFile(atPath: $0) }
            let ip = run("/usr/sbin/ipconfig", ["getifaddr", "en0"]).trimmingCharacters(in: .whitespacesAndNewlines)
            var msg: String
            if let adb {
                _ = run(adb, ["shell", "pm", "grant", pkg, "android.permission.READ_LOGS"])
                _ = run(adb, ["shell", "appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "allow"])
                _ = run(adb, ["shell", "pm", "grant", pkg, "android.permission.CALL_PHONE"]) // Calls from Mac
                _ = run(adb, ["shell", "pm", "grant", pkg, "android.permission.ANSWER_PHONE_CALLS"])
                // Tap to send: lets the app switch its accessibility service on just for a tap, then off again.
                _ = run(adb, ["shell", "pm", "grant", pkg, "android.permission.WRITE_SECURE_SETTINGS"])
                _ = run(adb, ["shell", "appops", "set", pkg, "ACCESS_RESTRICTED_SETTINGS", "allow"])
                _ = run(adb, ["shell", "appops", "set", pkg, "MANAGE_EXTERNAL_STORAGE", "allow"]) // tap finds the open PDF
                _ = run(adb, ["shell", "dumpsys", "deviceidle", "whitelist", "+\(pkg)"]) // keep Samsung from killing it
                _ = run(adb, ["shell", "am", "force-stop", pkg]) // restart so it picks up the new key
                // Notification access. Done over adb because Android blocks that toggle for sideloaded apps.
                _ = run(adb, ["shell", "cmd", "notification", "allow_listener", "\(pkg)/\(pkg).Notifs"])
                let out = run(adb, ["shell", "am", "start", "-n", "\(pkg)/.Pair", "--es", "key", key, "--es", "host", ip])
                msg = out.contains("Error") || out.contains("error") ? out : "Paired. Unplug whenever."
            } else { msg = "adb not found, install Android platform-tools" }
            DispatchQueue.main.async { self.pairMsg = msg }
        }
    }
}

@discardableResult
func run(_ exe: String, _ args: [String]) -> String {
    let p = Process(), pipe = Pipe()
    p.executableURL = URL(fileURLWithPath: exe)
    p.arguments = args
    p.standardOutput = pipe
    p.standardError = pipe
    guard (try? p.run()) != nil else { return "Error: couldn't run \(exe)" }
    let out = String(decoding: pipe.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
    p.waitUntilExit()
    return out
}

// MARK: - Retro look (mirrors PricePulse's Theme.kt)

func display(_ size: CGFloat) -> Font { .custom("ArchivoBlack-Regular", size: size) }
let ink = Color(hex: 0x1C1915)
let accent = Color(hex: 0xDB6596)

struct Palette {
    let bg, card, chip, line, shadow, text, muted, green, greenBg, red, redBg: Color
    static func of(_ scheme: ColorScheme) -> Palette {
        scheme == .dark
            ? Palette(bg: .init(hex: 0x1B1915), card: .init(hex: 0x2A2621), chip: .init(hex: 0x221F1A), line: .init(hex: 0x9C927F),
                      shadow: .black.opacity(0.8), text: .init(hex: 0xEDE6D8), muted: .init(hex: 0xA39A8A),
                      green: .init(hex: 0x6FCF8E), greenBg: .init(hex: 0x1F3B2A), red: .init(hex: 0xE5736A), redBg: .init(hex: 0x4A2522))
            : Palette(bg: .init(hex: 0xF1EBDF), card: .init(hex: 0xFFFBF2), chip: .init(hex: 0xF6F0E4), line: .init(hex: 0x2E2A24),
                      shadow: .init(hex: 0x2E2A24), text: ink, muted: .init(hex: 0x6B6356),
                      green: .init(hex: 0x2E8A4E), greenBg: .init(hex: 0xD9F0DF), red: .init(hex: 0xC2453B), redBg: .init(hex: 0xF7DCD8))
    }
}

extension Color {
    init(hex: UInt32) { self.init(red: Double(hex >> 16 & 255) / 255, green: Double(hex >> 8 & 255) / 255, blue: Double(hex & 255) / 255) }
}

extension View {
    /// The "sticker" look: thick border plus a hard offset shadow.
    func chunky(_ bg: Color, _ p: Palette, radius: CGFloat = 16, depth: CGFloat = 3) -> some View {
        let shape = RoundedRectangle(cornerRadius: radius)
        return background(shape.fill(bg)).overlay(shape.stroke(p.line, lineWidth: 2))
            .background(shape.fill(p.shadow).offset(x: depth, y: depth))
    }
}

struct Panel: View {
    @EnvironmentObject var link: Link
    @Environment(\.colorScheme) var scheme
    @State var number = ""

    func call() {
        link.dial(number)
        number = ""
    }

    var body: some View {
        let p = Palette.of(scheme)
        VStack(alignment: .leading, spacing: 14) {
            Text("COPYCAT").font(display(18)).tracking(2).foregroundStyle(ink)
                .padding(.horizontal, 12).padding(.vertical, 5).chunky(accent, p, radius: 10, depth: 2).rotationEffect(.degrees(-2))

            VStack(alignment: .leading, spacing: 6) {
                label("Galaxy battery", p)
                HStack(alignment: .firstTextBaseline) {
                    Text(link.battery.map { "\($0)%" } ?? "--").font(display(46)).foregroundStyle(p.text)
                    if link.charging { Image(systemName: "bolt.fill").font(.title2).foregroundStyle(accent) }
                }
                GeometryReader { g in
                    RoundedRectangle(cornerRadius: 6).fill(accent)
                        .frame(width: g.size.width * CGFloat(link.battery ?? 0) / 100)
                }
                .frame(height: 14).padding(3).chunky(p.chip, p, radius: 9, depth: 2)
                HStack {
                    chip(link.connected ? "Linked" : "Offline", link.connected ? p.greenBg : p.redBg, link.connected ? p.green : p.red, p)
                }.padding(.top, 6)
            }
            .padding(16).frame(maxWidth: .infinity, alignment: .leading).chunky(p.card, p, radius: 20)

            VStack(alignment: .leading, spacing: 8) {
                if let last = link.last {
                    label("\(last.fromPhone ? "From phone" : "To phone") · \(ago(last.at))", p)
                    Text(last.text).font(.system(size: 12, design: .monospaced)).foregroundStyle(p.text).lineLimit(4)
                } else {
                    label("Last clip", p)
                    Text("Nothing yet.").font(.system(size: 12, design: .monospaced)).foregroundStyle(p.muted)
                }
            }
            .padding(16).frame(maxWidth: .infinity, alignment: .leading).chunky(p.card, p, radius: 20)

            VStack(alignment: .leading, spacing: 8) {
                label("Tap to send", p)
                Text(link.tapMsg.isEmpty ? "Touch the top of the phone's screen to the notch." : link.tapMsg)
                    .font(.system(size: 12, design: .monospaced)).foregroundStyle(p.text).lineLimit(2)
                button(link.sending.map { "Sending \($0)…" } ?? "Send file to phone", p.chip, p.text, p) { link.pickFiles() }
                    .disabled(!link.connected || link.sending != nil)
            }
            .padding(16).frame(maxWidth: .infinity, alignment: .leading).chunky(p.card, p, radius: 20)

            VStack(alignment: .leading, spacing: 10) {
                label("Call from phone", p)
                HStack(spacing: 10) {
                    TextField("Number", text: $number).textFieldStyle(.roundedBorder).font(.system(size: 13, design: .monospaced))
                        .onSubmit { call() }
                    button("Call", accent, ink, p) { call() }.frame(width: 80)
                }
            }
            .padding(16).frame(maxWidth: .infinity, alignment: .leading).chunky(p.card, p, radius: 20)

            if link.macRinging {
                button("Stop ringing", p.redBg, p.red, p) { link.ringHere(false) }
            } else {
                button(link.phoneRinging ? "Stop ringing phone" : "Ring phone", p.chip, p.text, p) { link.ringPhone(!link.phoneRinging) }
                    .disabled(!link.connected && !link.phoneRinging)
            }

            HStack(spacing: 12) {
                button("Pair over USB", accent, ink, p) { link.pair() }
                button("Quit", p.chip, p.text, p) { NSApp.terminate(nil) }
            }
            if !link.pairMsg.isEmpty {
                Text(link.pairMsg).font(.system(size: 11, design: .monospaced)).foregroundStyle(p.muted).textSelection(.enabled)
            }
        }
        .padding(18).frame(width: 340).background(p.bg)
    }

    func label(_ s: String, _ p: Palette) -> some View {
        Text(s.uppercased()).font(display(10)).tracking(2).foregroundStyle(p.muted)
    }

    func chip(_ s: String, _ bg: Color, _ fg: Color, _ p: Palette) -> some View {
        Text(s.uppercased()).font(display(11)).tracking(1.5).foregroundStyle(fg)
            .padding(.horizontal, 10).padding(.vertical, 5).chunky(bg, p, radius: 9, depth: 2)
    }

    func button(_ s: String, _ bg: Color, _ fg: Color, _ p: Palette, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(s.uppercased()).font(display(12)).tracking(1.5).foregroundStyle(fg)
                .frame(maxWidth: .infinity).frame(height: 40).chunky(bg, p, radius: 12)
        }.buttonStyle(.plain)
    }

    func ago(_ d: Date) -> String {
        let m = Int(-d.timeIntervalSinceNow / 60)
        return m < 1 ? "just now" : m < 60 ? "\(m)m ago" : "\(m / 60)h ago"
    }
}

/// Empty if nothing is selected, or if the user said no to CopyCat controlling Finder.
func finderSelection() -> [URL] {
    var err: NSDictionary?
    let r = NSAppleScript(source: "tell application \"Finder\" to return selection as alias list")?.executeAndReturnError(&err)
    if let err { NSLog("CopyCat Finder selection: \(err)") }
    guard let r, r.numberOfItems > 0 else { return [] }
    return (1...r.numberOfItems).compactMap { r.atIndex($0)?.fileURLValue }
}

/// Files from the share menu (mac/Share) arrive here as an "open these" request.
final class AppDelegate: NSObject, NSApplicationDelegate {
    func application(_ app: NSApplication, open urls: [URL]) { Link.shared.sendFiles(urls.filter(\.isFileURL)) }

    /// CopyCat's icon in the Finder toolbar: a click "opens" the running app, so send what's selected in Finder, or ask if nothing is.
    /// Opening CopyCat from anywhere else does nothing, as before.
    func applicationShouldHandleReopen(_ app: NSApplication, hasVisibleWindows: Bool) -> Bool {
        if NSWorkspace.shared.menuBarOwningApplication?.bundleIdentifier == "com.apple.finder" {
            DispatchQueue.main.async {
                let files = finderSelection().filter { $0.standardizedFileURL != Bundle.main.bundleURL.standardizedFileURL }
                files.isEmpty ? Link.shared.pickFiles() : Link.shared.sendFiles(files)
            }
        }
        return false
    }
}

@main
struct CopyCatApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) var delegate
    @StateObject var link = Link.shared

    var body: some Scene {
        MenuBarExtra {
            Panel().environmentObject(link)
        } label: {
            Image(systemName: link.connected ? "iphone" : "iphone.slash")
            if link.connected, let b = link.battery { Text("\(b)%") }
        }
        .menuBarExtraStyle(.window)
    }
}

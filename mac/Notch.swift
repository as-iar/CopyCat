import AppKit
import IOKit

/// Tap to send, Mac side (the light key from TapDrop's PROTOCOL.md, trimmed). The notch's ambient light sensor watches
/// for something arriving on it; the phone then proves it's a phone screen pressed on the notch by going white, then
/// black, on cue. White − black is the phone's own light whatever the room, and only a screen on the sensor gives
/// enough of it: a hand, a shadow, a lamp or a phone held near can't pass.
final class Notch {
    var active = false { didSet { if active != oldValue { active ? start() : stop() } } }

    private let send: ([String: Any]) -> Void
    private let log: (String) -> Void
    private let als = ALS()
    private var timer: Timer?
    private var samples: [(t: Double, lux: Double)] = []
    private var room: Double? // B: the room's light at the notch, followed slowly, frozen during a round
    private var round: Round?
    private var nextId = 1
    private var quietUntil = 0.0
    // While the Mac's screen is off, and for 3 s after it comes on or the phone links, the room is just followed:
    // the notch goes dark/bright as the lid shuts or opens, and that must not look like a tap (the phone flashed white).
    private var settleUntil = 0.0
    private let holdDip = 0.5 // a dip waits this long so a closing lid can report itself; raise if lid-closes still flash

    private final class Round {
        enum Stage { case grab, white, seen, black }
        let id: Int, before: Double, dark: Bool
        var start: Double
        var held: Bool // a dip, not yet sent to the phone (see holdDip)
        var stage = Stage.grab
        var on = 0.0, off = 0.0, seenAt: Double?, peak = 0.0, last = 0.0
        init(id: Int, start: Double, before: Double, dark: Bool, held: Bool) {
            self.id = id; self.start = start; self.before = before; self.dark = dark; self.held = held
        }
    }

    init(send: @escaping ([String: Any]) -> Void, log: @escaping (String) -> Void) {
        self.send = send
        self.log = log
        let nc = NSWorkspace.shared.notificationCenter
        nc.addObserver(forName: NSWorkspace.screensDidSleepNotification, object: nil, queue: .main) { [weak self] _ in
            self?.settleUntil = .infinity
            self?.abort()
        }
        nc.addObserver(forName: NSWorkspace.screensDidWakeNotification, object: nil, queue: .main) { [weak self] _ in
            self?.settleUntil = ProcessInfo.processInfo.systemUptime + 3
        }
    }

    /// E: what this phone's screen gives pressed on the notch, the median white − black of its last 12 passed taps.
    /// 200 until it has 3 (TapDrop measured 200–460 for Android phones on an M4 Air; the S24 at normal brightness gives ~95).
    private var contacts: [Double] {
        get { UserDefaults.standard.array(forKey: "contacts") as? [Double] ?? [] }
        set { UserDefaults.standard.set(Array(newValue.suffix(12)), forKey: "contacts") }
    }
    private var contact: Double {
        let c = contacts.sorted()
        return c.count < 3 ? 200 : min(1500, max(120, c[c.count / 2]))
    }

    // The sensor only runs while the phone is linked.
    private func start() {
        tapLog("watching the notch (sensor \(als.available ? "ok" : "missing"))")
        settleUntil = max(settleUntil, ProcessInfo.processInfo.systemUptime + 3)
        samples = []
        guard als.available, timer == nil else { return }
        als.fast(true)
        timer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in self?.tick() }
    }

    private func stop() {
        timer?.invalidate()
        timer = nil
        als.fast(false)
        abort()
    }

    /// Ends a round the phone already lit up for, so it goes dark now instead of after its own timeout.
    private func abort() {
        if let r = round, !r.held { send(["t": "key-fail", "id": r.id, "why": "mac asleep"]) }
        round = nil
    }

    private static func lidClosed() -> Bool {
        let s = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
        defer { IOObjectRelease(s) }
        return IORegistryEntryCreateCFProperty(s, "AppleClamshellState" as CFString, kCFAllocatorDefault, 0)?
            .takeRetainedValue() as? Bool ?? false
    }

    private func tick() {
        guard let lux = als.read() else { return }
        feed(lux, at: ProcessInfo.processInfo.systemUptime)
    }

    /// One sensor reading (separate from `tick` so recorded traces can be replayed through it).
    func feed(_ lux: Double, at t: Double) {
        samples.append((t, lux))
        samples.removeAll { $0.t < t - 3 }
        if let r = round { step(r, t, lux) } else { watch(t, lux) }
    }

    /// Triggers only start a round; nothing is sent unless the phone's light passes.
    private func watch(_ t: Double, _ lux: Double) {
        if t < settleUntil { room = lux; return }
        let b = room ?? lux
        let recent = samples.filter { $0.t >= t - 1.2 }.map(\.lux)
        let peak = recent.max() ?? lux, low = recent.min() ?? lux
        let dark = b < 6
        // DIP (lit room): something covered the notch. RISE (dark room only, where nothing can dip): a lit screen
        // arrived on it. In a lit room a real tap always dips first; rises there were the Mac's own screen or the
        // room changing, and each one flashed the phone white (log, 14–17 Nov: 1 real tap vs 17 flashes).
        let dip = !dark && lux <= max(2, 0.3 * b) && peak >= 0.75 * b && peak - lux >= 3
        let rise = dark && lux >= max(b + 15, 1.6 * b) && lux - low >= 15
        if t >= quietUntil, dip || rise {
            let r = Round(id: nextId, start: t, before: samples.filter { $0.t >= t - 0.3 }.map(\.lux).max() ?? lux, dark: dark, held: dip)
            nextId += 1
            round = r
            tapLog(String(format: "%@ %.0f → %.0f lux (room %.0f), grab %d", dip ? "dip" : "rise", dip ? peak : low, lux, b, r.id))
            if !dip { send(["t": "grab", "id": r.id, "dark": dark]) }
            return
        }
        // Follow the room in ~4 s, but only ~30 s while something sits on the notch, so lifting a phone off it
        // doesn't look like a light arriving.
        room = b + (1 - exp(-0.1 / (abs(lux - b) <= 0.5 * b ? 4 : 30))) * (lux - b)
    }

    private func step(_ r: Round, _ t: Double, _ lux: Double) {
        let e = contact
        switch r.stage {
        case .grab where r.held:
            guard t - r.start >= holdDip else { return }
            let lid = Notch.lidClosed()
            // Light coming back isn't a reason to drop: a phone showing a white page lights the notch itself (S24: ~95 lux).
            // A hand that passed gets this far too; the phone declines it, dark, by its tilt.
            if lid || t < settleUntil {
                tapLog("\(r.id): dropped (\(lid ? "lid closed" : "screen off"))")
                round = nil
                quietUntil = t + 1.5
            } else {
                r.held = false
                r.start = t
                send(["t": "grab", "id": r.id, "dark": r.dark])
            }
        case .grab:
            if t - r.start > 3 { fail(r, t, "no light from the phone") }
        case .white:
            r.peak = max(r.peak, lux)
            let need = max(40, min(0.45 * e, r.before + 0.4 * e))
            if r.seenAt == nil, lux >= need { r.seenAt = t }
            // Seen: hold until the readings stop climbing (or 0.25 s), so the peak is the screen at full brightness.
            if let s = r.seenAt, abs(lux - r.last) <= 0.04 * max(lux, 1) || t - s >= 0.25 {
                r.stage = .seen
                r.seenAt = t
                send(["t": "key-seen", "id": r.id])
            } else if r.seenAt == nil, t - r.on > 0.9 {
                fail(r, t, String(format: "not seen (%.0f of %.0f lux)", r.peak, need))
            }
            r.last = lux
        case .seen:
            r.peak = max(r.peak, lux)
            if t - (r.seenAt ?? t) > 1 { fail(r, t, "phone didn't go dark") }
        case .black:
            // The sensor integrates ~100 ms, so take the darkest reading since key-off.
            let fall = samples.filter { $0.t > r.off }.map(\.lux).min() ?? lux
            let b = room ?? 0
            if r.peak - fall >= 0.45 * e, r.dark || fall <= max(0.75 * b, 12) {
                tapLog(String(format: "%d: ok, white %.0f black %.0f (E %.0f)", r.id, r.peak, fall, e))
                contacts = contacts + [r.peak - fall]
                send(["t": "key-ok", "id": r.id])
                log("Tap: sending…")
                round = nil
                quietUntil = t + 2.5
            } else if t - r.off > 0.5 {
                fail(r, t, String(format: "stayed lit (white %.0f, black %.0f)", r.peak, fall))
            }
        }
    }

    private func fail(_ r: Round, _ t: Double, _ why: String) {
        tapLog("\(r.id): \(why)")
        send(["t": "key-fail", "id": r.id, "why": why])
        log("Tap: nothing sent, \(why)")
        round = nil
        quietUntil = t + 1.5
    }

    /// key-on / key-off / grab-ack from the phone (main queue).
    func phone(_ m: [String: Any]) {
        guard let r = round, m["id"] as? Int == r.id else { return }
        let t = ProcessInfo.processInfo.systemUptime
        switch m["t"] as? String {
        case "key-on" where r.stage == .grab: r.stage = .white; r.on = t
        case "key-off" where r.stage == .seen: r.stage = .black; r.off = t
        case "grab-ack":
            // Declined before lighting up: screen off, locked, not near the notch. Normal for false triggers; say nothing.
            tapLog("\(r.id): phone declined (\(m["why"] as? String ?? "?"))")
            round = nil
            quietUntil = t + 1.5
        default: break
        }
    }
}

/// Tap diagnostics in ~/Library/Logs/CopyCat.log (NSLog text is redacted in the unified log).
func tapLog(_ s: String) {
    let url = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Logs/CopyCat.log")
    let line = Data("\(Date()) \(s)\n".utf8)
    if let h = try? FileHandle(forWritingTo: url) { h.seekToEndOfFile(); h.write(line); try? h.close() }
    else { try? line.write(to: url) }
}

/// The notch's ambient light sensor, via the private IOHIDEventSystemClient calls (as TapDrop's NotchSensor does).
final class ALS {
    private typealias CreateFn = @convention(c) (CFAllocator?) -> Unmanaged<AnyObject>?
    private typealias SetMatchingFn = @convention(c) (AnyObject, CFDictionary) -> Void
    private typealias CopyServicesFn = @convention(c) (AnyObject) -> Unmanaged<CFArray>?
    private typealias CopyEventFn = @convention(c) (AnyObject, Int64, Int32, Int64) -> Unmanaged<AnyObject>?
    private typealias GetFloatFn = @convention(c) (AnyObject, Int32) -> Double
    private typealias SetPropFn = @convention(c) (AnyObject, CFString, AnyObject) -> Bool

    private var client: AnyObject?
    private var service: AnyObject?
    private var copyEvent: CopyEventFn?
    private var getFloat: GetFloatFn?
    private var setProp: SetPropFn?
    var available: Bool { service != nil }

    init() {
        guard let h = dlopen("/System/Library/Frameworks/IOKit.framework/IOKit", RTLD_NOW),
              let c = dlsym(h, "IOHIDEventSystemClientCreate"), let m = dlsym(h, "IOHIDEventSystemClientSetMatching"),
              let s = dlsym(h, "IOHIDEventSystemClientCopyServices"), let e = dlsym(h, "IOHIDServiceClientCopyEvent"),
              let f = dlsym(h, "IOHIDEventGetFloatValue"), let p = dlsym(h, "IOHIDServiceClientSetProperty"),
              let cl = unsafeBitCast(c, to: CreateFn.self)(kCFAllocatorDefault)?.takeRetainedValue() else { return }
        unsafeBitCast(m, to: SetMatchingFn.self)(cl, ["PrimaryUsagePage": 0xff00, "PrimaryUsage": 4] as CFDictionary) // Apple ALS
        client = cl
        copyEvent = unsafeBitCast(e, to: CopyEventFn.self)
        getFloat = unsafeBitCast(f, to: GetFloatFn.self)
        setProp = unsafeBitCast(p, to: SetPropFn.self)
        service = (unsafeBitCast(s, to: CopyServicesFn.self)(cl)?.takeRetainedValue() as? [AnyObject])?.first
        if read() == nil { service = nil }
    }

    func read() -> Double? {
        guard let service, let ev = copyEvent?(service, 12, 0, 0)?.takeRetainedValue() else { return nil } // 12: ambient light
        return getFloat?(ev, 12 << 16)
    }

    /// ~10 readings/s while linked (the sensor's top speed); the driver's own ~5/s otherwise.
    // 197 380 µs is the driver default measured on an M4 Air; read it from the I/O Registry if another Mac differs.
    func fast(_ on: Bool) {
        guard let service else { return }
        _ = setProp?(service, "ReportInterval" as CFString, NSNumber(value: on ? 100_000 : 197_380))
    }
}

/// Phone → Mac files arrive as 512 KB chunks; each one is written straight to Downloads.
final class Files {
    private var open: [Int: (h: FileHandle, url: URL)] = [:]

    func receive(_ m: [String: Any], done: (URL, Bool) -> Void) {
        guard let id = m["id"] as? Int, let i = m["i"] as? Int,
              let b = (m["b"] as? String).flatMap({ Data(base64Encoded: $0) }) else { return }
        if i == 0 {
            try? open[id]?.h.close()
            guard let url = Files.unique(m["n"] as? String ?? ""),
                  FileManager.default.createFile(atPath: url.path, contents: nil),
                  let h = try? FileHandle(forWritingTo: url) else { return }
            open[id] = (h, url)
        }
        guard let f = open[id] else { return }
        try? f.h.write(contentsOf: b)
        if m["last"] as? Bool == true {
            try? f.h.close()
            open[id] = nil
            done(f.url, m["tap"] as? Bool == true)
        }
    }

    /// Downloads/<name>, or "<name> 2.ext"… if taken. Only the last path component of the phone's name is used.
    static func unique(_ raw: String) -> URL? {
        var name = (raw as NSString).lastPathComponent.replacingOccurrences(of: ":", with: "-")
        if name.isEmpty || name.hasPrefix(".") { name = "From phone" + name }
        guard let dir = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first else { return nil }
        let base = (name as NSString).deletingPathExtension, ext = (name as NSString).pathExtension
        var url = dir.appendingPathComponent(name)
        var n = 2
        while FileManager.default.fileExists(atPath: url.path) {
            url = dir.appendingPathComponent(ext.isEmpty ? "\(base) \(n)" : "\(base) \(n).\(ext)")
            n += 1
        }
        return url
    }
}

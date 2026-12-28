import AppKit
import AudioToolbox
import CoreAudio
import Darwin
import Foundation

// MARK: - Protocol Constants

let PSTR_MAGIC: UInt32 = 0x50535452 // "PSTR"
let SERVER_UDP_PORT: UInt16 = 49820
let PORTAL_UDP_PORT: UInt16 = 49821
let PORTAL_TCP_PORT: UInt16 = 49823
let HTTP_CONTROL_PORT: UInt16 = 49822
let SAMPLE_RATE: Double = 48000.0
let BLOCK_FRAMES: Int = 240 // 5.0 ms @ 48 kHz
let FEC_STAGGER_BLOCKS: Int = 4 // 20 ms stagger for 2x UDP redundancy

let TYPE_BEACON: UInt8 = 0x01
let TYPE_HELLO: UInt8 = 0x02
let TYPE_SYNC_REQ: UInt8 = 0x03
let TYPE_SYNC_REP: UInt8 = 0x04
let TYPE_AUDIO: UInt8 = 0x05
let TYPE_CONFIG: UInt8 = 0x06
let TYPE_VOL_EVENT: UInt8 = 0x07
let TYPE_AUDIO_FEC16: UInt8 = 0x08
let TYPE_MIC_AUDIO: UInt8 = 0x09

let ROLE_UNASSIGNED: UInt8 = 0
let ROLE_LEFT: UInt8 = 1
let ROLE_RIGHT: UInt8 = 2
let ROLE_BOTH: UInt8 = 3

@inline(__always)
func monotonicNowNs() -> Int64 {
    return Int64(clock_gettime_nsec_np(CLOCK_UPTIME_RAW))
}

// MARK: - Byte Encoding Helpers

@inline(__always)
func writeBE32(_ buf: UnsafeMutablePointer<UInt8>, _ offset: Int, _ val: UInt32) {
    var be = val.bigEndian
    memcpy(buf.advanced(by: offset), &be, 4)
}

@inline(__always)
func writeBE16(_ buf: UnsafeMutablePointer<UInt8>, _ offset: Int, _ val: UInt16) {
    var be = val.bigEndian
    memcpy(buf.advanced(by: offset), &be, 2)
}

@inline(__always)
func writeBE64(_ buf: UnsafeMutablePointer<UInt8>, _ offset: Int, _ val: Int64) {
    var be = val.bigEndian
    memcpy(buf.advanced(by: offset), &be, 8)
}

@inline(__always)
func writeBEFloat(_ buf: UnsafeMutablePointer<UInt8>, _ offset: Int, _ val: Float32) {
    writeBE32(buf, offset, val.bitPattern)
}

@inline(__always)
func readBE32(_ buf: UnsafePointer<UInt8>, _ offset: Int) -> UInt32 {
    var v: UInt32 = 0
    memcpy(&v, buf.advanced(by: offset), 4)
    return UInt32(bigEndian: v)
}

@inline(__always)
func readBE16(_ buf: UnsafePointer<UInt8>, _ offset: Int) -> UInt16 {
    var v: UInt16 = 0
    memcpy(&v, buf.advanced(by: offset), 2)
    return UInt16(bigEndian: v)
}

@inline(__always)
func readBE64(_ buf: UnsafePointer<UInt8>, _ offset: Int) -> Int64 {
    var v: Int64 = 0
    memcpy(&v, buf.advanced(by: offset), 8)
    return Int64(bigEndian: v)
}

func sendAll(_ fd: Int32, _ ptr: UnsafePointer<UInt8>, _ length: Int) -> Bool {
    var sent = 0
    while sent < length {
        let n = Darwin.send(fd, ptr.advanced(by: sent), length - sent, 0)
        if n <= 0 { return false }
        sent += n
    }
    return true
}

func recvAll(_ fd: Int32, _ ptr: UnsafeMutablePointer<UInt8>, _ length: Int) -> Bool {
    var got = 0
    while got < length {
        let n = Darwin.recv(fd, ptr.advanced(by: got), length - got, 0)
        if n <= 0 { return false }
        got += n
    }
    return true
}

// MARK: - Persistent Config

struct PortalStereoConfig: Codable {
    var leftDeviceId: String
    var rightDeviceId: String
    var targetLatencyMs: Int
    var syncPortalButtons: Bool
    var dualMono: Bool
    var syncedPortalVolume: Int
    var knownPeerIps: [String]?
    var studioDspEnabled: Bool?
    var micEnabled: Bool?

    static let defaultConfig = PortalStereoConfig(
        leftDeviceId: "",
        rightDeviceId: "",
        targetLatencyMs: 270,
        syncPortalButtons: true,
        dualMono: false,
        syncedPortalVolume: -1,
        knownPeerIps: [],
        studioDspEnabled: true,
        micEnabled: true
    )

    static var configURL: URL {
        let dir = FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent(".config/portal-stereo", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir.appendingPathComponent("config.json")
    }

    static func load() -> PortalStereoConfig {
        guard let data = try? Data(contentsOf: configURL),
              var cfg = try? JSONDecoder().decode(PortalStereoConfig.self, from: data) else {
            let def = defaultConfig
            def.save()
            return def
        }
        if cfg.targetLatencyMs < 270 {
            cfg.targetLatencyMs = 350
            cfg.save()
        }
        return cfg
    }

    func save() {
        let enc = JSONEncoder()
        enc.outputFormatting = [.prettyPrinted, .sortedKeys]
        if let data = try? enc.encode(self) {
            try? data.write(to: Self.configURL, options: .atomic)
        }
    }
}

// MARK: - Zero-Drop Lock-Free SPSC Stereo Ring Buffer (1.36s capacity)

final class StereoRingBuffer {
    private let capacity: Int
    private let mask: Int
    private let leftBuf: UnsafeMutablePointer<Float32>
    private let rightBuf: UnsafeMutablePointer<Float32>
    private var writePos: UInt64 = 0
    private var readPos: UInt64 = 0

    init(capacity: Int = 65536) {
        self.capacity = capacity
        self.mask = capacity - 1
        self.leftBuf = UnsafeMutablePointer<Float32>.allocate(capacity: capacity)
        self.rightBuf = UnsafeMutablePointer<Float32>.allocate(capacity: capacity)
        self.leftBuf.initialize(repeating: 0, count: capacity)
        self.rightBuf.initialize(repeating: 0, count: capacity)
    }

    deinit {
        leftBuf.deallocate()
        rightBuf.deallocate()
    }

    func pushInterleaved(_ ptr: UnsafePointer<Float32>, frames: Int, channels: Int) {
        let r = readPos
        var w = writePos
        let avail = UInt64(capacity) - (w &- r)
        let toWrite = min(frames, Int(avail))
        if channels >= 2 {
            for i in 0..<toWrite {
                let idx = Int(w) & mask
                leftBuf[idx] = ptr[i * channels]
                rightBuf[idx] = ptr[i * channels + 1]
                w &+= 1
            }
        } else {
            for i in 0..<toWrite {
                let idx = Int(w) & mask
                let s = ptr[i]
                leftBuf[idx] = s
                rightBuf[idx] = s
                w &+= 1
            }
        }
        OSMemoryBarrier()
        writePos = w
    }

    func pushNonInterleaved(left: UnsafePointer<Float32>, right: UnsafePointer<Float32>, frames: Int) {
        let r = readPos
        var w = writePos
        let avail = UInt64(capacity) - (w &- r)
        let toWrite = min(frames, Int(avail))
        for i in 0..<toWrite {
            let idx = Int(w) & mask
            leftBuf[idx] = left[i]
            rightBuf[idx] = right[i]
            w &+= 1
        }
        OSMemoryBarrier()
        writePos = w
    }

    var availableFrames: Int {
        OSMemoryBarrier()
        return Int(writePos &- readPos)
    }

    func pop(leftDst: UnsafeMutablePointer<Float32>, rightDst: UnsafeMutablePointer<Float32>, frames: Int) -> Bool {
        OSMemoryBarrier()
        var r = readPos
        let w = writePos
        if Int(w &- r) < frames { return false }
        for i in 0..<frames {
            let idx = Int(r) & mask
            leftDst[i] = leftBuf[idx]
            rightDst[i] = rightBuf[idx]
            r &+= 1
        }
        OSMemoryBarrier()
        readPos = r
        return true
    }

    func dropOldest(keepFrames: Int) {
        OSMemoryBarrier()
        let w = writePos
        let r = readPos
        let avail = Int(w &- r)
        if avail > keepFrames {
            readPos = w &- UInt64(keepFrames)
            OSMemoryBarrier()
        }
    }
}

// MARK: - Drift-Compensated Mono Mic Ring Buffer (Per-Portal Mic Channel)

final class MonoMicRing {
    private let lock = NSLock()
    private let capacity: Int
    private let mask: Int
    private let targetFill: Int
    private let maxFill: Int
    private var buf: [Float32]
    private var readIdx: Int = 0
    private var writeIdx: Int = 0
    private var readFrac: Double = 0.0
    private var lastSample: Float32 = 0.0

    init(capacity: Int = 16384, targetFill: Int = 1440, maxFill: Int = 2880) {
        self.capacity = capacity
        self.mask = capacity - 1
        self.targetFill = targetFill
        self.maxFill = maxFill
        self.buf = [Float32](repeating: 0, count: capacity)
    }

    func clear() {
        lock.lock()
        readIdx = 0
        writeIdx = 0
        readFrac = 0.0
        lastSample = 0.0
        lock.unlock()
    }

    func pushInt16LE(_ src: UnsafePointer<UInt8>, frames: Int) -> Float32 {
        var peak: Float32 = 0
        lock.lock()
        var w = writeIdx
        for i in 0..<frames {
            let lo = UInt16(src[i * 2])
            let hi = UInt16(src[i * 2 + 1]) << 8
            let s16 = Int16(bitPattern: lo | hi)
            let v = Float32(s16) * (1.0 / 32768.0)
            let a = abs(v)
            if a > peak { peak = a }
            buf[w & mask] = v
            w &+= 1
        }
        writeIdx = w
        let avail = writeIdx &- readIdx
        if avail > maxFill {
            readIdx = writeIdx &- targetFill
            readFrac = 0.0
        }
        lock.unlock()
        return peak
    }

    @discardableResult
    func popResampled(dst: UnsafeMutablePointer<Float32>, frames: Int) -> Bool {
        lock.lock()
        let avail = writeIdx &- readIdx
        if avail < 4 {
            var s = lastSample
            for i in 0..<frames {
                s *= 0.96
                dst[i] = s
            }
            lastSample = s
            lock.unlock()
            return false
        }

        // Gentle proportional rate servo (+-2000 ppm max) to absorb Portal-vs-Mac crystal drift
        let err = Double(avail - targetFill)
        let rate = max(0.998, min(1.002, 1.0 + (err / SAMPLE_RATE) * 0.05))
        var r = readIdx
        var frac = readFrac
        let w = writeIdx
        var last = lastSample

        for i in 0..<frames {
            let rem = w &- r
            if rem < 2 {
                last *= 0.96
                dst[i] = last
                continue
            }
            let s0 = buf[r & mask]
            let s1 = buf[(r &+ 1) & mask]
            let sample = s0 + Float32(frac) * (s1 - s0)
            dst[i] = sample
            last = sample
            frac += rate
            let step = Int(frac)
            if step > 0 {
                r &+= step
                frac -= Double(step)
            }
        }
        readIdx = r
        readFrac = frac
        lastSample = last
        lock.unlock()
        return true
    }
}

// MARK: - USB TCP Tunnel (Zero-Loss Primary Transport via ADB Forward)

final class UsbTcpTunnel {
    let adbSerial: String
    let localPort: UInt16
    var remoteDeviceId: String?
    var onRemoteDeviceId: ((String) -> Void)?
    var onMicAudio: ((String, UnsafePointer<UInt8>, Int, Int64, UInt8) -> Void)?
    private let sendLock = NSLock()
    private var fd: Int32 = -1
    private var alive = false

    init(adbSerial: String, localPort: UInt16) {
        self.adbSerial = adbSerial
        self.localPort = localPort
    }

    var isConnected: Bool {
        sendLock.lock()
        let ok = alive && fd >= 0
        sendLock.unlock()
        return ok
    }

    func connect() -> Bool {
        sendLock.lock()
        if alive && fd >= 0 {
            sendLock.unlock()
            return true
        }
        sendLock.unlock()

        let sock = socket(AF_INET, SOCK_STREAM, 0)
        guard sock >= 0 else { return false }

        var one: Int32 = 1
        setsockopt(sock, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(sock, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        var sndBuf: Int32 = 256 * 1024
        setsockopt(sock, SOL_SOCKET, SO_SNDBUF, &sndBuf, socklen_t(MemoryLayout<Int32>.size))
        var tv = timeval(tv_sec: 2, tv_usec: 0)
        setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = localPort.bigEndian
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")

        let rc = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                Darwin.connect(sock, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard rc == 0 else {
            close(sock)
            return false
        }

        sendLock.lock()
        if fd >= 0 { close(fd) }
        fd = sock
        alive = true
        sendLock.unlock()

        // Dedicated reader loop to answer USB SYNC_REQ probes with <0.5ms RTT!
        let t = Thread { [weak self] in self?.recvLoop(sock: sock) }
        t.name = "pstr-usb-rx-\(adbSerial)"
        t.qualityOfService = .userInteractive
        t.start()
        return true
    }

    func disconnect() {
        sendLock.lock()
        let old = fd
        fd = -1
        alive = false
        sendLock.unlock()
        if old >= 0 {
            shutdown(old, SHUT_RDWR)
            close(old)
        }
    }

    @discardableResult
    func sendPacket(_ payload: UnsafePointer<UInt8>, length: Int) -> Bool {
        sendLock.lock()
        guard alive, fd >= 0 else {
            sendLock.unlock()
            return false
        }
        let sock = fd
        var lenBE = UInt32(length).bigEndian
        let ok1 = withUnsafeBytes(of: &lenBE) { raw in
            sendAll(sock, raw.baseAddress!.assumingMemoryBound(to: UInt8.self), 4)
        }
        let ok2 = ok1 ? sendAll(sock, payload, length) : false
        if !ok2 {
            alive = false
            fd = -1
            sendLock.unlock()
            shutdown(sock, SHUT_RDWR)
            close(sock)
            return false
        }
        sendLock.unlock()
        return true
    }

    private func recvLoop(sock: Int32) {
        var hdr = [UInt8](repeating: 0, count: 4)
        var body = [UInt8](repeating: 0, count: 2048)
        var rep = [UInt8](repeating: 0, count: 36)

        while true {
            let okLen = hdr.withUnsafeMutableBufferPointer { recvAll(sock, $0.baseAddress!, 4) }
            if !okLen { break }
            let plen = Int(hdr.withUnsafeBufferPointer { readBE32($0.baseAddress!, 0) })
            if plen < 5 || plen > body.count { break }
            let okBody = body.withUnsafeMutableBufferPointer { recvAll(sock, $0.baseAddress!, plen) }
            if !okBody { break }
            let t2 = monotonicNowNs()

            let magic = body.withUnsafeBufferPointer { readBE32($0.baseAddress!, 0) }
            if magic != PSTR_MAGIC { continue }
            if body[4] == TYPE_HELLO && plen >= 19 {
                let idLen = Int(body[18])
                if plen >= 19 + idLen && idLen > 0,
                   let rid = String(bytes: body[19..<(19 + idLen)], encoding: .utf8) {
                    remoteDeviceId = rid
                    onRemoteDeviceId?(rid)
                }
            } else if body[4] == TYPE_SYNC_REQ && plen >= 20 {
                let t1 = body.withUnsafeBufferPointer { readBE64($0.baseAddress!, 8) }
                let seq = body.withUnsafeBufferPointer { readBE32($0.baseAddress!, 16) }
                let t3 = monotonicNowNs()
                rep.withUnsafeMutableBufferPointer { p in
                    let base = p.baseAddress!
                    writeBE32(base, 0, PSTR_MAGIC)
                    base[4] = TYPE_SYNC_REP
                    base[5] = 0; base[6] = 0; base[7] = 0
                    writeBE64(base, 8, t1)
                    writeBE64(base, 16, t2)
                    writeBE64(base, 24, t3)
                    writeBE32(base, 32, seq)
                    _ = sendPacket(base, length: 36)
                }
            } else if body[4] == TYPE_MIC_AUDIO && plen >= 24 {
                let flags = body[5]
                let fc = Int(body.withUnsafeBufferPointer { readBE16($0.baseAddress!, 6) })
                let captureMacNs = body.withUnsafeBufferPointer { readBE64($0.baseAddress!, 8) }
                if fc > 0 && plen >= 24 + fc * 2, let rid = remoteDeviceId {
                    body.withUnsafeBufferPointer { p in
                        onMicAudio?(rid, p.baseAddress!.advanced(by: 24), fc, captureMacNs, flags)
                    }
                }
            }
        }

        sendLock.lock()
        if fd == sock {
            fd = -1
            alive = false
            close(sock)
        }
        sendLock.unlock()
    }
}

// MARK: - 64-bit Double-Precision Studio Mastering DSP

struct Biquad64 {
    var b0: Double = 1, b1: Double = 0, b2: Double = 0
    var a1: Double = 0, a2: Double = 0
    var z1L: Double = 0, z2L: Double = 0
    var z1R: Double = 0, z2R: Double = 0

    mutating func reset() {
        z1L = 0; z2L = 0; z1R = 0; z2R = 0
    }

    mutating func setHighPass(freq: Double, q: Double, fs: Double = SAMPLE_RATE) {
        let w0 = 2.0 * .pi * freq / fs
        let cw = cos(w0), sw = sin(w0)
        let alpha = sw / (2.0 * q)
        let a0 = 1.0 + alpha
        b0 = ((1.0 + cw) * 0.5) / a0
        b1 = (-(1.0 + cw)) / a0
        b2 = ((1.0 + cw) * 0.5) / a0
        a1 = (-2.0 * cw) / a0
        a2 = (1.0 - alpha) / a0
    }

    mutating func setPeaking(freq: Double, q: Double, gainDb: Double, fs: Double = SAMPLE_RATE) {
        let a = pow(10.0, gainDb / 40.0)
        let w0 = 2.0 * .pi * freq / fs
        let cw = cos(w0), sw = sin(w0)
        let alpha = sw / (2.0 * q)
        let a0 = 1.0 + alpha / a
        b0 = (1.0 + alpha * a) / a0
        b1 = (-2.0 * cw) / a0
        b2 = (1.0 - alpha * a) / a0
        a1 = (-2.0 * cw) / a0
        a2 = (1.0 - alpha / a) / a0
    }

    mutating func setLowShelf(freq: Double, q: Double, gainDb: Double, fs: Double = SAMPLE_RATE) {
        let a = pow(10.0, gainDb / 40.0)
        let w0 = 2.0 * .pi * freq / fs
        let cw = cos(w0), sw = sin(w0)
        let alpha = sw / (2.0 * q)
        let twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
        let a0 = (a + 1.0) + (a - 1.0) * cw + twoSqrtAAlpha
        b0 = (a * ((a + 1.0) - (a - 1.0) * cw + twoSqrtAAlpha)) / a0
        b1 = (2.0 * a * ((a - 1.0) - (a + 1.0) * cw)) / a0
        b2 = (a * ((a + 1.0) - (a - 1.0) * cw - twoSqrtAAlpha)) / a0
        a1 = (-2.0 * ((a - 1.0) + (a + 1.0) * cw)) / a0
        a2 = ((a + 1.0) + (a - 1.0) * cw - twoSqrtAAlpha) / a0
    }

    mutating func setHighShelf(freq: Double, q: Double, gainDb: Double, fs: Double = SAMPLE_RATE) {
        let a = pow(10.0, gainDb / 40.0)
        let w0 = 2.0 * .pi * freq / fs
        let cw = cos(w0), sw = sin(w0)
        let alpha = sw / (2.0 * q)
        let twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
        let a0 = (a + 1.0) - (a - 1.0) * cw + twoSqrtAAlpha
        b0 = (a * ((a + 1.0) + (a - 1.0) * cw + twoSqrtAAlpha)) / a0
        b1 = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cw)) / a0
        b2 = (a * ((a + 1.0) + (a - 1.0) * cw - twoSqrtAAlpha)) / a0
        a1 = (2.0 * ((a - 1.0) - (a + 1.0) * cw)) / a0
        a2 = ((a + 1.0) - (a - 1.0) * cw - twoSqrtAAlpha) / a0
    }

    @inline(__always)
    mutating func processStereo(_ l: Double, _ r: Double) -> (Double, Double) {
        let yL = b0 * l + z1L
        z1L = b1 * l - a1 * yL + z2L
        z2L = b2 * l - a2 * yL

        let yR = b0 * r + z1R
        z1R = b1 * r - a1 * yR + z2R
        z2R = b2 * r - a2 * yR
        return (yL, yR)
    }
}

final class MasteringDSP {
    private var hpf = Biquad64()        // 45 Hz subsonic rumble cleanup
    private var lowShelf = Biquad64()   // 95 Hz clean warmth (never boomy)
    private var voiceBell = Biquad64()  // 2.2 kHz dialogue intelligibility & consonant detail
    private var airShelf = Biquad64()   // 7.5 kHz air, foley, & harmonic sparkle

    // Smooth RMS envelope + gain smoother for transparent Cinema Dialogue / Micro-Detail Leveler
    private var envSq: Double = 0.0
    private var currentAutoGain: Double = 1.0

    init() {
        hpf.setHighPass(freq: 45.0, q: 0.707)
        lowShelf.setLowShelf(freq: 95.0, q: 0.707, gainDb: 1.2)
        voiceBell.setPeaking(freq: 2200.0, q: 0.85, gainDb: 2.6)
        airShelf.setHighShelf(freq: 7500.0, q: 0.707, gainDb: 2.0)
    }

    func reset() {
        hpf.reset(); lowShelf.reset(); voiceBell.reset(); airShelf.reset()
        envSq = 0.0
        currentAutoGain = 1.0
    }

    @inline(__always)
    private func softLimit(_ x: Double) -> Float32 {
        let ax = abs(x)
        if ax <= 0.90 { return Float32(x) }
        let limited = 0.90 + 0.085 * tanh((ax - 0.90) / 0.085)
        return Float32(x >= 0.0 ? limited : -limited)
    }

    /// Processes a 240-frame stereo block in 64-bit Double precision:
    /// 1) Recovers true full-scale macOS audio (undoing BlackHole's steep -64 dB scaling)
    /// 2) Runs vocal-first mastering EQ + pre-volume Cinema Dialogue / Micro-Detail Leveler
    ///    (lifts quiet -45..-16 dBFS movie narration by up to +16 dB without pumping or clipping!)
    /// 3) Applies natural -34 dB..0 dB Mac speaker volume curve + soft-knee limiter.
    func processBlock(
        left: UnsafeMutablePointer<Float32>,
        right: UnsafeMutablePointer<Float32>,
        frames: Int,
        unscaleGain: Double,
        outputVolGain: Double,
        enabled: Bool
    ) {
        if outputVolGain <= 0.0 {
            for i in 0..<frames { left[i] = 0; right[i] = 0 }
            return
        }

        if !enabled {
            let totalG = unscaleGain * outputVolGain
            for i in 0..<frames {
                left[i] = softLimit(Double(left[i]) * totalG)
                right[i] = softLimit(Double(right[i]) * totalG)
            }
            return
        }

        // Measure true full-scale block RMS (pre-volume, so dialogue detection works at ANY Mac volume!)
        var sumSq: Double = 0.0
        for i in 0..<frames {
            let rawL = Double(left[i]) * unscaleGain
            let rawR = Double(right[i]) * unscaleGain
            sumSq += 0.5 * (rawL * rawL + rawR * rawR)
        }
        let blockMs = sumSq / Double(frames)

        // Asymmetric RMS envelope: fast attack (40ms) to catch loud hits, smooth release (450ms) for dialogue
        let alpha = (blockMs > envSq) ? 0.12 : 0.012
        envSq = envSq + alpha * (blockMs - envSq)
        let rms = sqrt(max(1e-12, envSq))
        let rmsDb = 20.0 * log10(rms)

        // Upward Cinema Dialogue & Detail Leveler:
        // - Below -58 dBFS: noise gate (1.0x, never boosts digital silence/hiss)
        // - -52..-14 dBFS: smoothly lifts quiet speech/narration toward -14 dBFS (max +16 dB = 6.3x)
        // - Above -14 dBFS: 0 dB boost (preserves full musical dynamics!)
        let targetGainDb: Double
        if rmsDb < -58.0 {
            targetGainDb = 0.0
        } else if rmsDb < -52.0 {
            // Smooth ramp-in over [-58, -52] dBFS so noise floor never breathes
            let frac = (rmsDb + 58.0) / 6.0
            targetGainDb = frac * 16.0
        } else if rmsDb < -14.0 {
            // Lift quiet dialogue with 0.65 upward ratio, capped at +16 dB
            targetGainDb = min(16.0, (-14.0 - rmsDb) * 0.68)
        } else {
            targetGainDb = 0.0
        }
        let targetGain = pow(10.0, targetGainDb / 20.0)
        // Smooth per-block gain transition (fast drop on loud hit, silky rise on speech)
        let gAlpha = (targetGain < currentAutoGain) ? 0.25 : 0.04
        currentAutoGain = currentAutoGain + gAlpha * (targetGain - currentAutoGain)

        let midBoost = 1.12 // +1.0 dB centered dialogue/vocal focus (Mid), natural stereo stage (Side=1.0)

        for i in 0..<frames {
            var l = Double(left[i]) * unscaleGain
            var r = Double(right[i]) * unscaleGain

            (l, r) = hpf.processStereo(l, r)
            (l, r) = lowShelf.processStereo(l, r)
            (l, r) = voiceBell.processStereo(l, r)
            (l, r) = airShelf.processStereo(l, r)

            // Center-focused M/S clarity so human narration stands out cleanly above stereo score
            let mid = 0.5 * (l + r) * midBoost
            let side = 0.5 * (l - r)
            l = (mid + side) * currentAutoGain * outputVolGain
            r = (mid - side) * currentAutoGain * outputVolGain

            left[i] = softLimit(l)
            right[i] = softLimit(r)
        }
    }
}

// MARK: - Encoded Int16 History Ring (TPDF-Dithered for 2x Staggered UDP FEC!)

struct EncodedBlock16 {
    var streamId: UInt32 = 0
    var frameIndex: Int64 = -1
    var peakScale: Float32 = 1.0
    var samples = [Int16](repeating: 0, count: BLOCK_FRAMES)
}

final class FecHistory {
    private static let SIZE = 16 // power of 2 (80 ms history)
    private static let MASK = SIZE - 1
    private var slots = [EncodedBlock16](repeating: EncodedBlock16(), count: SIZE)
    private var rngState: UInt64 = 0x9E3779B97F4A7C15

    @inline(__always)
    private func nextTpdfDither() -> Float32 {
        // Fast xorshift64* -> triangular PDF noise in [-1.0, +1.0] LSB (eliminates 16-bit quantization distortion!)
        rngState ^= rngState >> 12; rngState ^= rngState << 25; rngState ^= rngState >> 27
        let r1 = Float32(rngState & 0xFFFF) / 65535.0
        rngState ^= rngState >> 12; rngState ^= rngState << 25; rngState ^= rngState >> 27
        let r2 = Float32(rngState & 0xFFFF) / 65535.0
        return r1 - r2
    }

    func encodeAndStore(src: UnsafePointer<Float32>, streamId: UInt32, frameIndex: Int64) -> Int {
        var peak: Float32 = 0
        for i in 0..<BLOCK_FRAMES {
            let v = abs(src[i])
            if v > peak { peak = v }
        }
        let scale: Float32 = min(1.0, max(1e-5, peak))
        let mult: Float32 = 32767.0 / scale
        let idx = Int((frameIndex / Int64(BLOCK_FRAMES)) & Int64(Self.MASK))
        slots[idx].streamId = streamId
        slots[idx].frameIndex = frameIndex
        slots[idx].peakScale = scale
        for i in 0..<BLOCK_FRAMES {
            let dithered = src[i] * mult + nextTpdfDither()
            let clamped = max(-32767.0, min(32767.0, dithered))
            slots[idx].samples[i] = Int16(clamped.rounded())
        }
        return idx
    }

    func slot(_ idx: Int) -> EncodedBlock16 {
        return slots[idx]
    }

    func pastBlock(streamId: UInt32, targetFrameIndex: Int64) -> EncodedBlock16? {
        guard targetFrameIndex >= 0 else { return nil }
        let idx = Int((targetFrameIndex / Int64(BLOCK_FRAMES)) & Int64(Self.MASK))
        let b = slots[idx]
        if b.streamId == streamId && b.frameIndex == targetFrameIndex {
            return b
        }
        return nil
    }
}

// MARK: - Portal Peer State

final class PortalPeer {
    let deviceId: String
    var ip: String
    var addr: sockaddr_in
    var audioPort: UInt16
    var role: UInt8
    var volCurrent: Int
    var volMax: Int
    var syncErrorUs: Int32
    var minRttUs: Int32
    var dropPpm: Int32
    var usbReported: Bool
    var lastSeenNs: Int64

    init(deviceId: String, ip: String, addr: sockaddr_in, audioPort: UInt16, role: UInt8,
         volCurrent: Int, volMax: Int, syncErrorUs: Int32, minRttUs: Int32,
         dropPpm: Int32, usbReported: Bool, lastSeenNs: Int64) {
        self.deviceId = deviceId
        self.ip = ip
        self.addr = addr
        self.audioPort = audioPort
        self.role = role
        self.volCurrent = volCurrent
        self.volMax = volMax
        self.syncErrorUs = syncErrorUs
        self.minRttUs = minRttUs
        self.dropPpm = dropPpm
        self.usbReported = usbReported
        self.lastSeenNs = lastSeenNs
    }

    var isOnline: Bool {
        return (monotonicNowNs() - lastSeenNs) < 8_000_000_000
    }
}

// MARK: - CoreAudio Utilities

struct AudioDeviceInfo {
    let id: AudioDeviceID
    let name: String
    let uid: String
    let hasOutput: Bool
    let hasInput: Bool
}

enum CoreAudioHelper {
    static func allDevices() -> [AudioDeviceInfo] {
        var propSize: UInt32 = 0
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDevices,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        guard AudioObjectGetPropertyDataSize(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, &propSize) == noErr else {
            return []
        }
        let count = Int(propSize) / MemoryLayout<AudioDeviceID>.size
        var ids = [AudioDeviceID](repeating: 0, count: count)
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, &propSize, &ids) == noErr else {
            return []
        }
        return ids.compactMap { id -> AudioDeviceInfo? in
            let name = getStringProperty(id, selector: kAudioDevicePropertyDeviceNameCFString) ?? ""
            let uid = getStringProperty(id, selector: kAudioDevicePropertyDeviceUID) ?? ""
            var streamSize: UInt32 = 0
            var streamAddr = AudioObjectPropertyAddress(
                mSelector: kAudioDevicePropertyStreams,
                mScope: kAudioObjectPropertyScopeOutput,
                mElement: kAudioObjectPropertyElementMain
            )
            AudioObjectGetPropertyDataSize(id, &streamAddr, 0, nil, &streamSize)
            var inStreamSize: UInt32 = 0
            var inStreamAddr = AudioObjectPropertyAddress(
                mSelector: kAudioDevicePropertyStreams,
                mScope: kAudioObjectPropertyScopeInput,
                mElement: kAudioObjectPropertyElementMain
            )
            AudioObjectGetPropertyDataSize(id, &inStreamAddr, 0, nil, &inStreamSize)
            return AudioDeviceInfo(id: id, name: name, uid: uid, hasOutput: streamSize > 0, hasInput: inStreamSize > 0)
        }
    }

    static func getStringProperty(_ deviceID: AudioDeviceID, selector: AudioObjectPropertySelector) -> String? {
        var cfStr: Unmanaged<CFString>?
        var size = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
        var addr = AudioObjectPropertyAddress(
            mSelector: selector,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let st = AudioObjectGetPropertyData(deviceID, &addr, 0, nil, &size, &cfStr)
        guard st == noErr, let s = cfStr?.takeRetainedValue() else { return nil }
        return s as String
    }

    static func findBlackHole2ch() -> AudioDeviceID? {
        return allDevices().first(where: { $0.uid == "BlackHole2ch_UID" || $0.name == "BlackHole 2ch" })?.id
    }

    static func findVirtualMicDevice(excluding speakerDevId: AudioDeviceID) -> AudioDeviceInfo? {
        let candidates = allDevices().filter {
            $0.hasOutput && $0.hasInput && $0.id != speakerDevId &&
            $0.uid != "BlackHole2ch_UID" && $0.name != "BlackHole 2ch"
        }
        if let custom = candidates.first(where: { $0.uid == "PortalStereoMic_UID" || $0.name == "Portal Stereo Mic" }) {
            return custom
        }
        if let bh16 = candidates.first(where: { $0.uid == "BlackHole16ch_UID" || $0.name == "BlackHole 16ch" }) {
            return bh16
        }
        return candidates.first(where: { $0.name.localizedCaseInsensitiveContains("BlackHole") })
    }

    static func getDefaultInputDevice() -> AudioDeviceID {
        var dev: AudioDeviceID = 0
        var size = UInt32(MemoryLayout<AudioDeviceID>.size)
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultInputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, &size, &dev)
        return dev
    }

    @discardableResult
    static func setDefaultInputDevice(_ dev: AudioDeviceID) -> Bool {
        var id = dev
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultInputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let st = AudioObjectSetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, UInt32(MemoryLayout<AudioDeviceID>.size), &id)
        return st == noErr
    }

    static func getDefaultOutputDevice() -> AudioDeviceID {
        var dev: AudioDeviceID = 0
        var size = UInt32(MemoryLayout<AudioDeviceID>.size)
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, &size, &dev)
        return dev
    }

    @discardableResult
    static func setDefaultOutputDevice(_ dev: AudioDeviceID) -> Bool {
        var id = dev
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let st1 = AudioObjectSetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, UInt32(MemoryLayout<AudioDeviceID>.size), &id)
        var sysAddr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultSystemOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        _ = AudioObjectSetPropertyData(AudioObjectID(kAudioObjectSystemObject), &sysAddr, 0, nil, UInt32(MemoryLayout<AudioDeviceID>.size), &id)
        return st1 == noErr
    }

    static func getVolumeAndMute(_ dev: AudioDeviceID) -> (Float32, Bool) {
        var vol: Float32 = 1.0
        var sz = UInt32(MemoryLayout<Float32>.size)
        var va = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyVolumeScalar, mScope: kAudioObjectPropertyScopeOutput, mElement: 0)
        if AudioObjectHasProperty(dev, &va) {
            AudioObjectGetPropertyData(dev, &va, 0, nil, &sz, &vol)
        }
        var mute: UInt32 = 0
        var msz = UInt32(MemoryLayout<UInt32>.size)
        var ma = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyMute, mScope: kAudioObjectPropertyScopeOutput, mElement: 0)
        if AudioObjectHasProperty(dev, &ma) {
            AudioObjectGetPropertyData(dev, &ma, 0, nil, &msz, &mute)
        }
        return (vol, mute != 0)
    }

    static func setVolumeAndMute(_ dev: AudioDeviceID, volume: Float32?, mute: Bool?) {
        if let m = mute {
            var mv: UInt32 = m ? 1 : 0
            var ma = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyMute, mScope: kAudioObjectPropertyScopeOutput, mElement: 0)
            if AudioObjectHasProperty(dev, &ma) {
                AudioObjectSetPropertyData(dev, &ma, 0, nil, UInt32(MemoryLayout<UInt32>.size), &mv)
            }
        }
        if let v = volume {
            var vv: Float32 = max(0, min(1, v))
            var va = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyVolumeScalar, mScope: kAudioObjectPropertyScopeOutput, mElement: 0)
            if AudioObjectHasProperty(dev, &va) {
                AudioObjectSetPropertyData(dev, &va, 0, nil, UInt32(MemoryLayout<Float32>.size), &vv)
            }
        }
    }

    static func ensureSampleRate(_ dev: AudioDeviceID, rate: Double) {
        var current: Double = 0
        var sz = UInt32(MemoryLayout<Double>.size)
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyNominalSampleRate,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        AudioObjectGetPropertyData(dev, &addr, 0, nil, &sz, &current)
        if abs(current - rate) > 1.0 {
            var desired = rate
            AudioObjectSetPropertyData(dev, &addr, 0, nil, sz, &desired)
        }
    }
}

// MARK: - Portal Stereo Engine

final class PortalStereoEngine {
    private let stateLock = NSLock()
    private var config: PortalStereoConfig
    private var peers: [String: PortalPeer] = [:]
    private var usbTunnels: [String: UsbTcpTunnel] = [:]          // keyed by ADB serial
    private var usbTunnelsByDeviceId: [String: UsbTcpTunnel] = [:] // keyed by open-box peer deviceId
    private var nextUsbPort: UInt16 = 49831
    private var configSeq: UInt32 = 1

    private let ring = StereoRingBuffer(capacity: 65536)
    private var blackHoleId: AudioDeviceID = 0
    private var ioProcId: AudioDeviceIOProcID?
    private var blackHoleCaptureReady = false
    private var blackHoleCaptureStarting = false
    private var blackHoleLastCallbackNs: Int64 = 0
    private var needsCoreAudioRecovery = false
    private var caRestartListenerBlock: AudioObjectPropertyListenerBlock?
    private var caDevicesListenerBlock: AudioObjectPropertyListenerBlock?
    private var previousOutputId: AudioDeviceID = 0

    // Stereo Mic (Portal L/R mics -> Mac virtual input device)
    private let micLeftRing = MonoMicRing()
    private let micRightRing = MonoMicRing()
    private var micOutputDeviceId: AudioDeviceID = 0
    private var micOutputDeviceName: String = ""
    private var micIoProcId: AudioDeviceIOProcID?
    private var micScratchL = [Float32](repeating: 0, count: 4096)
    private var micScratchR = [Float32](repeating: 0, count: 4096)
    private var micPacketsL: UInt64 = 0
    private var micPacketsR: UInt64 = 0
    private var micPeakL: Float32 = 0
    private var micPeakR: Float32 = 0
    private var micLastRxLNs: Int64 = 0
    private var micLastRxRNc: Int64 = 0
    private var micAecL: Bool = false
    private var micAecR: Bool = false
    private var micSilencedL: Bool = false
    private var micSilencedR: Bool = false
    private var micLastCallbackNs: Int64 = 0
    private var lastUnsilenceAttemptNs: [String: Int64] = [:]
    private let wavTapLock = NSLock()
    private var wavTapActive: Bool = false
    private var wavTapSamples: [Int16] = []
    private var wavTapTargetFrames: Int = 0

    private var udpFd: Int32 = -1
    private var httpFd: Int32 = -1
    private var running = false

    // Telemetry
    private var isStreamingAudio = false
    private var totalAudioPacketsSent: UInt64 = 0
    private var lastPeakL: Float32 = 0
    private var lastPeakR: Float32 = 0
    private var lastAppliedGain: Float32 = 1.0
    private var testChimeRemainingFrames: Int = 0
    private var testChimeTotalFrames: Int = 0
    private var testChimeCursor: Int = 0

    var onStateChanged: (() -> Void)?

    init() {
        self.config = PortalStereoConfig.load()
        self.previousOutputId = CoreAudioHelper.getDefaultOutputDevice()
    }

    func start() -> Bool {
        signal(SIGPIPE, SIG_IGN)
        if let bh = CoreAudioHelper.findBlackHole2ch() {
            blackHoleId = bh
            CoreAudioHelper.ensureSampleRate(bh, rate: SAMPLE_RATE)
        } else {
            fputs("WARN: BlackHole 2ch not found at startup; will auto-attach when available\n", stderr)
            blackHoleId = 0
        }

        guard setupUdpSocket() else { return false }
        setupHttpSocket()

        running = true
        registerCoreAudioListeners()
        _ = startVirtualMicOutput()
        if blackHoleId != 0 {
            triggerAsyncBlackHoleCaptureStart()
        }

        let recvThread = Thread { [weak self] in self?.udpRecvLoop() }
        recvThread.name = "pstr-udp-recv"
        recvThread.qualityOfService = .userInteractive
        recvThread.start()

        let sendThread = Thread { [weak self] in self?.audioSendLoop() }
        sendThread.name = "pstr-audio-send"
        sendThread.qualityOfService = .userInteractive
        sendThread.start()

        let beaconThread = Thread { [weak self] in self?.beaconLoop() }
        beaconThread.name = "pstr-beacon"
        beaconThread.qualityOfService = .utility
        beaconThread.start()

        let usbThread = Thread { [weak self] in self?.usbMonitorLoop() }
        usbThread.name = "pstr-usb-mon"
        usbThread.qualityOfService = .utility
        usbThread.start()

        if httpFd >= 0 {
            let httpThread = Thread { [weak self] in self?.httpLoop() }
            httpThread.name = "pstr-http"
            httpThread.qualityOfService = .utility
            httpThread.start()
        }

        return true
    }

    func stop() {
        running = false
        unregisterCoreAudioListeners()
        stopBlackHoleCapture()
        stopVirtualMicOutput()
        stateLock.lock()
        let tunnels = Array(usbTunnels.values)
        usbTunnels.removeAll()
        usbTunnelsByDeviceId.removeAll()
        stateLock.unlock()
        for t in tunnels { t.disconnect() }
        if udpFd >= 0 { close(udpFd); udpFd = -1 }
        if httpFd >= 0 { close(httpFd); httpFd = -1 }
    }

    // MARK: USB ADB Forward Monitor

    private func findAdbPath() -> String? {
        for p in ["/opt/homebrew/bin/adb", "/usr/local/bin/adb", "/usr/bin/adb"] {
            if FileManager.default.isExecutableFile(atPath: p) { return p }
        }
        return nil
    }

    private func runAdb(_ adbPath: String, _ args: [String], timeoutSec: Double = 3.0) -> String {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: adbPath)
        proc.arguments = args
        let pipe = Pipe()
        proc.standardOutput = pipe
        proc.standardError = FileHandle.nullDevice
        proc.standardInput = FileHandle.nullDevice
        var outputData = Data()
        let readDone = DispatchSemaphore(value: 0)
        do {
            try proc.run()
        } catch {
            return ""
        }
        DispatchQueue.global(qos: .utility).async {
            outputData = pipe.fileHandleForReading.readDataToEndOfFile()
            readDone.signal()
        }
        if readDone.wait(timeout: .now() + timeoutSec) == .timedOut {
            proc.terminate()
            try? pipe.fileHandleForReading.close()
            return ""
        }
        proc.waitUntilExit()
        return String(data: outputData, encoding: .utf8) ?? ""
    }

    private func usbMonitorLoop() {
        while running {
            // Fast path: immediately retry direct connect on any existing disconnected tunnel
            stateLock.lock()
            let currentTunnels = Array(usbTunnels.values)
            stateLock.unlock()
            for t in currentTunnels where !t.isConnected {
                if t.connect() { notifyUI() }
            }

            if let adb = findAdbPath() {
                let out = runAdb(adb, ["devices"])
                var attached = Set<String>()
                for line in out.split(separator: "\n").dropFirst() {
                    let parts = line.split(whereSeparator: { $0 == "\t" || $0 == " " })
                    if parts.count >= 2 && parts[1] == "device" {
                        attached.insert(String(parts[0]))
                    }
                }

                // Tear down disconnected USB tunnels only if adb returned a valid list
                if !out.isEmpty {
                    stateLock.lock()
                    let existingIds = Array(usbTunnels.keys)
                    stateLock.unlock()
                    for id in existingIds where !attached.contains(id) {
                        stateLock.lock()
                        let t = usbTunnels.removeValue(forKey: id)
                        if let rid = t?.remoteDeviceId { usbTunnelsByDeviceId.removeValue(forKey: rid) }
                        stateLock.unlock()
                        t?.disconnect()
                    }
                }

                // Ensure adb forward + active TCP connection for every attached Portal
                for serial in attached.sorted() {
                    stateLock.lock()
                    let existing = usbTunnels[serial]
                    let port: UInt16
                    if let e = existing {
                        port = e.localPort
                    } else {
                        port = nextUsbPort
                        nextUsbPort &+= 1
                        let nt = UsbTcpTunnel(adbSerial: serial, localPort: port)
                        nt.onRemoteDeviceId = { [weak self, weak nt] rid in
                            guard let self = self, let t = nt else { return }
                            self.stateLock.lock()
                            self.usbTunnelsByDeviceId[rid] = t
                            self.stateLock.unlock()
                            self.notifyUI()
                        }
                        nt.onMicAudio = { [weak self] rid, pcmPtr, fc, captureMacNs, flags in
                            self?.handleMicAudio(deviceId: rid, pcmPtr: pcmPtr, frameCount: fc, captureMacNs: captureMacNs, flags: flags)
                        }
                        usbTunnels[serial] = nt
                    }
                    let tunnel = usbTunnels[serial]!
                    stateLock.unlock()

                    if !tunnel.isConnected {
                        if !tunnel.connect() {
                            _ = runAdb(adb, ["-s", serial, "forward", "tcp:\(port)", "tcp:\(PORTAL_TCP_PORT)"])
                            if tunnel.connect() {
                                notifyUI()
                            }
                        } else {
                            notifyUI()
                        }
                    }
                }
            }
            checkAndRecoverCoreAudio()
            if let adb = findAdbPath() {
                checkAndUnsilencePortalMics(adb: adb)
            }
            Thread.sleep(forTimeInterval: 2.0)
        }
    }

    // MARK: Public Controls

    func isPortalStereoActiveOutput() -> Bool {
        return CoreAudioHelper.getDefaultOutputDevice() == blackHoleId
    }

    func selectPortalStereoOutput() {
        let cur = CoreAudioHelper.getDefaultOutputDevice()
        if cur != blackHoleId && cur != 0 {
            previousOutputId = cur
        }
        let (vol, muted) = CoreAudioHelper.getVolumeAndMute(blackHoleId)
        if muted || vol < 0.05 {
            CoreAudioHelper.setVolumeAndMute(blackHoleId, volume: vol < 0.05 ? 0.72 : nil, mute: false)
        }
        CoreAudioHelper.setDefaultOutputDevice(blackHoleId)
        notifyUI()
    }

    func selectOutputDevice(_ id: AudioDeviceID) {
        CoreAudioHelper.setDefaultOutputDevice(id)
        notifyUI()
    }

    func restorePreviousOutput() {
        if previousOutputId != 0 && previousOutputId != blackHoleId {
            CoreAudioHelper.setDefaultOutputDevice(previousOutputId)
            notifyUI()
        }
    }

    func swapLeftRight() {
        stateLock.lock()
        let oldL = config.leftDeviceId
        config.leftDeviceId = config.rightDeviceId
        config.rightDeviceId = oldL
        config.save()
        for peer in peers.values {
            peer.role = computeRoleLocked(deviceId: peer.deviceId)
        }
        configSeq &+= 1
        let seq = configSeq
        let snapPeers = Array(peers.values)
        let cfg = config
        stateLock.unlock()

        for p in snapPeers {
            sendConfigPacket(to: p, role: p.role, setVolume: -1, cfg: cfg, seq: seq)
        }
        notifyUI()
    }

    func setSyncedPortalVolume(_ level: Int) {
        let clamped = max(0, min(18, level))
        stateLock.lock()
        config.syncedPortalVolume = clamped
        config.save()
        configSeq &+= 1
        let seq = configSeq
        let snapPeers = Array(peers.values)
        let cfg = config
        for p in snapPeers { p.volCurrent = clamped }
        stateLock.unlock()

        for p in snapPeers {
            sendConfigPacket(to: p, role: p.role, setVolume: Int8(clamped), cfg: cfg, seq: seq)
        }
        notifyUI()
    }

    func setTargetLatencyMs(_ ms: Int) {
        let clamped = max(260, min(600, ms))
        stateLock.lock()
        config.targetLatencyMs = clamped
        config.save()
        configSeq &+= 1
        let seq = configSeq
        let snapPeers = Array(peers.values)
        let cfg = config
        stateLock.unlock()

        for p in snapPeers {
            sendConfigPacket(to: p, role: p.role, setVolume: -1, cfg: cfg, seq: seq)
        }
        notifyUI()
    }

    func setDualMono(_ enabled: Bool) {
        stateLock.lock()
        config.dualMono = enabled
        config.save()
        stateLock.unlock()
        notifyUI()
    }

    func setStudioDsp(_ enabled: Bool) {
        stateLock.lock()
        config.studioDspEnabled = enabled
        config.save()
        stateLock.unlock()
        notifyUI()
    }

    func setSyncPortalButtons(_ enabled: Bool) {
        stateLock.lock()
        config.syncPortalButtons = enabled
        config.save()
        configSeq &+= 1
        let seq = configSeq
        let snapPeers = Array(peers.values)
        let cfg = config
        stateLock.unlock()

        for p in snapPeers {
            sendConfigPacket(to: p, role: p.role, setVolume: -1, cfg: cfg, seq: seq)
        }
        notifyUI()
    }

    func setMicEnabled(_ enabled: Bool) {
        stateLock.lock()
        config.micEnabled = enabled
        config.save()
        configSeq &+= 1
        let seq = configSeq
        let snapPeers = Array(peers.values)
        let cfg = config
        if !enabled {
            micPeakL = 0
            micPeakR = 0
        }
        stateLock.unlock()
        if !enabled {
            micLeftRing.clear()
            micRightRing.clear()
        }
        for p in snapPeers {
            sendConfigPacket(to: p, role: p.role, setVolume: -1, cfg: cfg, seq: seq)
        }
        notifyUI()
    }

    @discardableResult
    func selectPortalMicInput() -> Bool {
        if micOutputDeviceId == 0 {
            _ = startVirtualMicOutput()
        }
        guard micOutputDeviceId != 0 else { return false }
        let ok = CoreAudioHelper.setDefaultInputDevice(micOutputDeviceId)
        notifyUI()
        return ok
    }

    private func handleMicAudio(deviceId: String, pcmPtr: UnsafePointer<UInt8>, frameCount: Int, captureMacNs: Int64, flags: UInt8) {
        stateLock.lock()
        guard config.micEnabled ?? true else {
            stateLock.unlock()
            return
        }
        let role: UInt8
        if let p = peers[deviceId] {
            role = p.role
        } else {
            role = computeRoleLocked(deviceId: deviceId)
        }
        stateLock.unlock()

        let now = monotonicNowNs()
        let aecOn = (flags & 0x01) != 0
        let silenced = (flags & 0x08) != 0
        if role == ROLE_LEFT {
            let peak = micLeftRing.pushInt16LE(pcmPtr, frames: frameCount)
            stateLock.lock()
            micPacketsL &+= 1
            micPeakL = max(peak, micPeakL * 0.85)
            micLastRxLNs = now
            micAecL = aecOn
            micSilencedL = silenced
            stateLock.unlock()
        } else if role == ROLE_RIGHT {
            let peak = micRightRing.pushInt16LE(pcmPtr, frames: frameCount)
            stateLock.lock()
            micPacketsR &+= 1
            micPeakR = max(peak, micPeakR * 0.85)
            micLastRxRNc = now
            micAecR = aecOn
            micSilencedR = silenced
            stateLock.unlock()
        }
    }

    @discardableResult
    private func startVirtualMicOutput() -> Bool {
        if micIoProcId != nil && micOutputDeviceId != 0 { return true }
        guard let dev = CoreAudioHelper.findVirtualMicDevice(excluding: blackHoleId) else {
            return false
        }
        CoreAudioHelper.ensureSampleRate(dev.id, rate: SAMPLE_RATE)

        var pid: AudioDeviceIOProcID?
        let status = AudioDeviceCreateIOProcIDWithBlock(&pid, dev.id, nil) { [weak self] _, _, _, outOutputData, _ in
            guard let self = self else { return }
            self.micLastCallbackNs = monotonicNowNs()
            let bufList = UnsafeMutableAudioBufferListPointer(outOutputData)
            if bufList.count == 0 { return }

            let frames: Int
            if bufList.count == 1 {
                let b = bufList[0]
                let ch = max(1, Int(b.mNumberChannels))
                frames = min(self.micScratchL.count, Int(b.mDataByteSize) / (MemoryLayout<Float32>.size * ch))
            } else {
                let b0 = bufList[0]
                frames = min(self.micScratchL.count, Int(b0.mDataByteSize) / MemoryLayout<Float32>.size)
            }
            if frames <= 0 { return }

            self.micScratchL.withUnsafeMutableBufferPointer { lBuf in
                self.micScratchR.withUnsafeMutableBufferPointer { rBuf in
                    let lPtr = lBuf.baseAddress!
                    let rPtr = rBuf.baseAddress!
                    _ = self.micLeftRing.popResampled(dst: lPtr, frames: frames)
                    _ = self.micRightRing.popResampled(dst: rPtr, frames: frames)

                    if bufList.count == 1 {
                        let b = bufList[0]
                        guard let raw = b.mData else { return }
                        let ch = max(1, Int(b.mNumberChannels))
                        let out = raw.assumingMemoryBound(to: Float32.self)
                        for i in 0..<frames {
                            let base = i * ch
                            out[base] = lPtr[i]
                            if ch >= 2 { out[base + 1] = rPtr[i] }
                            if ch > 2 {
                                for c in 2..<ch { out[base + c] = 0.0 }
                            }
                        }
                    } else {
                        if let raw0 = bufList[0].mData {
                            memcpy(raw0, lPtr, frames * MemoryLayout<Float32>.size)
                        }
                        if bufList.count >= 2, let raw1 = bufList[1].mData {
                            memcpy(raw1, rPtr, frames * MemoryLayout<Float32>.size)
                        }
                        if bufList.count > 2 {
                            for idx in 2..<bufList.count {
                                if let raw = bufList[idx].mData {
                                    memset(raw, 0, Int(bufList[idx].mDataByteSize))
                                }
                            }
                        }
                    }

                    if self.wavTapLock.try() {
                        if self.wavTapActive {
                            for i in 0..<frames {
                                if self.wavTapSamples.count / 2 >= self.wavTapTargetFrames {
                                    self.wavTapActive = false
                                    break
                                }
                                let sL = Int16(max(-32768.0, min(32767.0, Double(lPtr[i]) * 32767.0)))
                                let sR = Int16(max(-32768.0, min(32767.0, Double(rPtr[i]) * 32767.0)))
                                self.wavTapSamples.append(sL)
                                self.wavTapSamples.append(sR)
                            }
                        }
                        self.wavTapLock.unlock()
                    }
                }
            }
        }
        guard status == noErr, let validPid = pid else {
            fputs("WARN: Failed to create virtual mic IOProc on \(dev.name): \(status)\n", stderr)
            return false
        }
        let st2 = AudioDeviceStart(dev.id, validPid)
        guard st2 == noErr else {
            AudioDeviceDestroyIOProcID(dev.id, validPid)
            fputs("WARN: Failed to start virtual mic IOProc on \(dev.name): \(st2)\n", stderr)
            return false
        }
        micOutputDeviceId = dev.id
        micOutputDeviceName = dev.name
        micIoProcId = validPid
        micLastCallbackNs = monotonicNowNs()
        fputs("INFO: Stereo mic virtual output started on \(dev.name) (id=\(dev.id))\n", stderr)
        return true
    }

    private func stopVirtualMicOutput() {
        if let pid = micIoProcId, micOutputDeviceId != 0 {
            AudioDeviceStop(micOutputDeviceId, pid)
            AudioDeviceDestroyIOProcID(micOutputDeviceId, pid)
            micIoProcId = nil
        }
        micOutputDeviceId = 0
        micOutputDeviceName = ""
        micLastCallbackNs = 0
    }

    func recordMicWavJSON(seconds: Double, outputPath: String) -> String {
        let clampedSec = max(0.5, min(30.0, seconds))
        let totalFrames = Int(clampedSec * SAMPLE_RATE)
        var interleaved = [Int16]()
        interleaved.reserveCapacity(totalFrames * 2)

        if micIoProcId != nil && micOutputDeviceId != 0 {
            wavTapLock.lock()
            wavTapSamples.removeAll(keepingCapacity: true)
            wavTapSamples.reserveCapacity(totalFrames * 2)
            wavTapTargetFrames = totalFrames
            wavTapActive = true
            wavTapLock.unlock()

            let deadline = monotonicNowNs() + Int64((clampedSec + 1.5) * 1_000_000_000.0)
            while monotonicNowNs() < deadline {
                wavTapLock.lock()
                let done = !wavTapActive || (wavTapSamples.count / 2) >= totalFrames
                wavTapLock.unlock()
                if done { break }
                Thread.sleep(forTimeInterval: 0.02)
            }
            wavTapLock.lock()
            wavTapActive = false
            interleaved = wavTapSamples
            wavTapSamples.removeAll(keepingCapacity: false)
            wavTapLock.unlock()
        } else {
            var tmpL = [Float32](repeating: 0, count: BLOCK_FRAMES)
            var tmpR = [Float32](repeating: 0, count: BLOCK_FRAMES)
            let blocks = (totalFrames + BLOCK_FRAMES - 1) / BLOCK_FRAMES
            let startNs = monotonicNowNs()
            for b in 0..<blocks {
                let targetNs = startNs + Int64(b + 1) * Int64(BLOCK_FRAMES) * 1_000_000_000 / Int64(SAMPLE_RATE)
                let remNs = targetNs - monotonicNowNs()
                if remNs > 500_000 {
                    Thread.sleep(forTimeInterval: Double(remNs) / 1_000_000_000.0)
                }
                tmpL.withUnsafeMutableBufferPointer { lBuf in
                    tmpR.withUnsafeMutableBufferPointer { rBuf in
                        _ = micLeftRing.popResampled(dst: lBuf.baseAddress!, frames: BLOCK_FRAMES)
                        _ = micRightRing.popResampled(dst: rBuf.baseAddress!, frames: BLOCK_FRAMES)
                        for i in 0..<BLOCK_FRAMES {
                            if interleaved.count / 2 >= totalFrames { break }
                            let sL = Int16(max(-32768.0, min(32767.0, Double(lBuf[i]) * 32767.0)))
                            let sR = Int16(max(-32768.0, min(32767.0, Double(rBuf[i]) * 32767.0)))
                            interleaved.append(sL)
                            interleaved.append(sR)
                        }
                    }
                }
            }
        }

        let capturedFrames = interleaved.count / 2
        var sumSqL: Double = 0
        var sumSqR: Double = 0
        var peakL: Double = 0
        var peakR: Double = 0
        var nonZeroL: Int = 0
        var nonZeroR: Int = 0
        for i in 0..<capturedFrames {
            let l = Double(interleaved[i * 2]) / 32768.0
            let r = Double(interleaved[i * 2 + 1]) / 32768.0
            sumSqL += l * l
            sumSqR += r * r
            if abs(l) > peakL { peakL = abs(l) }
            if abs(r) > peakR { peakR = abs(r) }
            if interleaved[i * 2] != 0 { nonZeroL += 1 }
            if interleaved[i * 2 + 1] != 0 { nonZeroR += 1 }
        }
        let rmsL = capturedFrames > 0 ? sqrt(sumSqL / Double(capturedFrames)) : 0
        let rmsR = capturedFrames > 0 ? sqrt(sumSqR / Double(capturedFrames)) : 0
        let rmsDbL = rmsL > 1e-9 ? 20.0 * log10(rmsL) : -120.0
        let rmsDbR = rmsR > 1e-9 ? 20.0 * log10(rmsR) : -120.0
        let peakDbL = peakL > 1e-9 ? 20.0 * log10(peakL) : -120.0
        let peakDbR = peakR > 1e-9 ? 20.0 * log10(peakR) : -120.0

        // Write 48 kHz 16-bit stereo PCM WAV
        let dataBytes = UInt32(capturedFrames * 4)
        var wav = Data(capacity: 44 + Int(dataBytes))
        func appendLE16(_ v: UInt16) { var x = v.littleEndian; withUnsafeBytes(of: &x) { wav.append(contentsOf: $0) } }
        func appendLE32(_ v: UInt32) { var x = v.littleEndian; withUnsafeBytes(of: &x) { wav.append(contentsOf: $0) } }
        wav.append("RIFF".data(using: .ascii)!)
        appendLE32(36 + dataBytes)
        wav.append("WAVE".data(using: .ascii)!)
        wav.append("fmt ".data(using: .ascii)!)
        appendLE32(16)
        appendLE16(1)
        appendLE16(2)
        appendLE32(UInt32(SAMPLE_RATE))
        appendLE32(UInt32(SAMPLE_RATE) * 4)
        appendLE16(4)
        appendLE16(16)
        wav.append("data".data(using: .ascii)!)
        appendLE32(dataBytes)
        interleaved.withUnsafeBufferPointer { ptr in
            for i in 0..<ptr.count {
                appendLE16(UInt16(bitPattern: ptr[i]))
            }
        }

        let safePath = outputPath.isEmpty ? "/tmp/portal-mic-test.wav" : outputPath
        var writeOk = false
        do {
            try wav.write(to: URL(fileURLWithPath: safePath), options: .atomic)
            writeOk = true
        } catch {
            writeOk = false
        }

        return "{\"ok\":\(writeOk),\"path\":\"\(safePath)\",\"seconds\":\(String(format: "%.2f", Double(capturedFrames) / SAMPLE_RATE)),\"frames\":\(capturedFrames),\"sampleRate\":\(Int(SAMPLE_RATE)),\"rmsDbfsL\":\(String(format: "%.2f", rmsDbL)),\"rmsDbfsR\":\(String(format: "%.2f", rmsDbR)),\"peakDbfsL\":\(String(format: "%.2f", peakDbL)),\"peakDbfsR\":\(String(format: "%.2f", peakDbR)),\"nonZeroL\":\(nonZeroL),\"nonZeroR\":\(nonZeroR)}"
    }

    func triggerTestChime() {
        stateLock.lock()
        testChimeTotalFrames = Int(2.4 * SAMPLE_RATE)
        testChimeRemainingFrames = testChimeTotalFrames
        testChimeCursor = 0
        stateLock.unlock()
    }

    struct StatusSnapshot {
        let activeOutputName: String
        let isPortalOutputActive: Bool
        let blackHoleCaptureReady: Bool
        let blackHoleVolume: Float32
        let blackHoleMuted: Bool
        let streaming: Bool
        let targetLatencyMs: Int
        let dualMono: Bool
        let studioDsp: Bool
        let syncPortalButtons: Bool
        let syncedPortalVolume: Int
        let leftDeviceId: String
        let rightDeviceId: String
        let totalPackets: UInt64
        let peakL: Float32
        let peakR: Float32
        let appliedGain: Float32
        let micEnabled: Bool
        let micDeviceName: String
        let micDeviceReady: Bool
        let activeInputName: String
        let isPortalInputActive: Bool
        let micStreamingL: Bool
        let micStreamingR: Bool
        let micPeakL: Float32
        let micPeakR: Float32
        let micPacketsL: UInt64
        let micPacketsR: UInt64
        let micAecL: Bool
        let micAecR: Bool
        let micSilencedL: Bool
        let micSilencedR: Bool
        let peers: [(id: String, ip: String, role: String, online: Bool, usb: Bool, vol: Int, maxVol: Int, syncUs: Int32, rttUs: Int32, dropPpm: Int32)]
    }

    func snapshot() -> StatusSnapshot {
        let curOut = CoreAudioHelper.getDefaultOutputDevice()
        let outName = CoreAudioHelper.getStringProperty(curOut, selector: kAudioDevicePropertyDeviceNameCFString) ?? "Unknown"
        let curIn = CoreAudioHelper.getDefaultInputDevice()
        let inName = CoreAudioHelper.getStringProperty(curIn, selector: kAudioDevicePropertyDeviceNameCFString) ?? "Unknown"
        let (bhVol, bhMute) = CoreAudioHelper.getVolumeAndMute(blackHoleId)
        let nowNs = monotonicNowNs()

        stateLock.lock()
        let peerList = peers.values.sorted(by: { $0.role < $1.role }).map { p in
            let rStr = p.role == ROLE_LEFT ? "LEFT" : (p.role == ROLE_RIGHT ? "RIGHT" : "UNASSIGNED")
            let usbOk = (usbTunnelsByDeviceId[p.deviceId]?.isConnected ?? usbTunnels[p.deviceId]?.isConnected ?? false) || p.usbReported
            return (p.deviceId, p.ip, rStr, p.isOnline, usbOk, p.volCurrent, p.volMax, p.syncErrorUs, p.minRttUs, p.dropPpm)
        }
        let snap = StatusSnapshot(
            activeOutputName: outName,
            isPortalOutputActive: curOut == blackHoleId,
            blackHoleCaptureReady: blackHoleCaptureReady,
            blackHoleVolume: bhVol,
            blackHoleMuted: bhMute,
            streaming: isStreamingAudio,
            targetLatencyMs: config.targetLatencyMs,
            dualMono: config.dualMono,
            studioDsp: config.studioDspEnabled ?? true,
            syncPortalButtons: config.syncPortalButtons,
            syncedPortalVolume: config.syncedPortalVolume,
            leftDeviceId: config.leftDeviceId,
            rightDeviceId: config.rightDeviceId,
            totalPackets: totalAudioPacketsSent,
            peakL: lastPeakL,
            peakR: lastPeakR,
            appliedGain: lastAppliedGain,
            micEnabled: config.micEnabled ?? true,
            micDeviceName: micOutputDeviceName.isEmpty ? "none" : micOutputDeviceName,
            micDeviceReady: micOutputDeviceId != 0 && micIoProcId != nil,
            activeInputName: inName,
            isPortalInputActive: micOutputDeviceId != 0 && curIn == micOutputDeviceId,
            micStreamingL: (nowNs - micLastRxLNs) < 2_000_000_000,
            micStreamingR: (nowNs - micLastRxRNc) < 2_000_000_000,
            micPeakL: micPeakL,
            micPeakR: micPeakR,
            micPacketsL: micPacketsL,
            micPacketsR: micPacketsR,
            micAecL: micAecL,
            micAecR: micAecR,
            micSilencedL: micSilencedL,
            micSilencedR: micSilencedR,
            peers: peerList
        )
        stateLock.unlock()
        return snap
    }

    func statusJSON() -> String {
        let s = snapshot()
        let peersJson = s.peers.map { p in
            let pct = String(format: "%.4f", Double(p.dropPpm) / 10000.0)
            return """
            {"id":"\(p.id)","ip":"\(p.ip)","role":"\(p.role)","online":\(p.online),"usb":\(p.usb),"vol":\(p.vol),"maxVol":\(p.maxVol),"syncErrorUs":\(p.syncUs),"minRttUs":\(p.rttUs),"dropPpm":\(p.dropPpm),"dropRatePct":\(pct)}
            """
        }.joined(separator: ",")
        return """
        {"activeOutput":"\(s.activeOutputName)","portalOutputActive":\(s.isPortalOutputActive),"blackHoleCaptureReady":\(s.blackHoleCaptureReady),"blackHoleVolume":\(String(format: "%.3f", s.blackHoleVolume)),"blackHoleMuted":\(s.blackHoleMuted),"streaming":\(s.streaming),"targetLatencyMs":\(s.targetLatencyMs),"dualMono":\(s.dualMono),"studioDsp":\(s.studioDsp),"usbFormat":"Float32-Lossless","resampler":"8-tap-BlackmanHarris-Sinc","syncPortalButtons":\(s.syncPortalButtons),"syncedPortalVolume":\(s.syncedPortalVolume),"leftDeviceId":"\(s.leftDeviceId)","rightDeviceId":"\(s.rightDeviceId)","totalAudioPackets":\(s.totalPackets),"peakL":\(String(format: "%.4f", s.peakL)),"peakR":\(String(format: "%.4f", s.peakR)),"appliedGain":\(String(format: "%.2f", s.appliedGain)),"micEnabled":\(s.micEnabled),"micDevice":"\(s.micDeviceName)","micDeviceReady":\(s.micDeviceReady),"activeInput":"\(s.activeInputName)","portalInputActive":\(s.isPortalInputActive),"micStreamingL":\(s.micStreamingL),"micStreamingR":\(s.micStreamingR),"micPeakL":\(String(format: "%.4f", s.micPeakL)),"micPeakR":\(String(format: "%.4f", s.micPeakR)),"micPacketsL":\(s.micPacketsL),"micPacketsR":\(s.micPacketsR),"micAecL":\(s.micAecL),"micAecR":\(s.micAecR),"micSilencedL":\(s.micSilencedL),"micSilencedR":\(s.micSilencedR),"peers":[\(peersJson)]}
        """
    }

    private func notifyUI() {
        if let cb = onStateChanged {
            DispatchQueue.main.async { cb() }
        }
    }

    // MARK: CoreAudio Recovery & Portal Mic Keepalive

    private func registerCoreAudioListeners() {
        let sysObj = AudioObjectID(kAudioObjectSystemObject)
        let queue = DispatchQueue.global(qos: .utility)

        var restartAddr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyServiceRestarted,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let restartBlock: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            guard let self = self else { return }
            fputs("WARN: coreaudiod restarted; scheduling BlackHole 2ch + virtual mic recovery\n", stderr)
            self.stateLock.lock()
            self.needsCoreAudioRecovery = true
            self.blackHoleCaptureReady = false
            self.stateLock.unlock()
        }
        if AudioObjectAddPropertyListenerBlock(sysObj, &restartAddr, queue, restartBlock) == noErr {
            caRestartListenerBlock = restartBlock
        }

        var devicesAddr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDevices,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let devicesBlock: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            guard let self = self else { return }
            self.stateLock.lock()
            let bhNow = CoreAudioHelper.findBlackHole2ch() ?? 0
            if bhNow != self.blackHoleId || !self.blackHoleCaptureReady {
                self.needsCoreAudioRecovery = true
            }
            self.stateLock.unlock()
        }
        if AudioObjectAddPropertyListenerBlock(sysObj, &devicesAddr, queue, devicesBlock) == noErr {
            caDevicesListenerBlock = devicesBlock
        }
    }

    private func unregisterCoreAudioListeners() {
        let sysObj = AudioObjectID(kAudioObjectSystemObject)
        let queue = DispatchQueue.global(qos: .utility)
        if let rb = caRestartListenerBlock {
            var restartAddr = AudioObjectPropertyAddress(
                mSelector: kAudioHardwarePropertyServiceRestarted,
                mScope: kAudioObjectPropertyScopeGlobal,
                mElement: kAudioObjectPropertyElementMain
            )
            AudioObjectRemovePropertyListenerBlock(sysObj, &restartAddr, queue, rb)
            caRestartListenerBlock = nil
        }
        if let db = caDevicesListenerBlock {
            var devicesAddr = AudioObjectPropertyAddress(
                mSelector: kAudioHardwarePropertyDevices,
                mScope: kAudioObjectPropertyScopeGlobal,
                mElement: kAudioObjectPropertyElementMain
            )
            AudioObjectRemovePropertyListenerBlock(sysObj, &devicesAddr, queue, db)
            caDevicesListenerBlock = nil
        }
    }

    private func stopBlackHoleCapture() {
        stateLock.lock()
        blackHoleCaptureReady = false
        blackHoleLastCallbackNs = 0
        let pid = ioProcId
        let devId = blackHoleId
        ioProcId = nil
        stateLock.unlock()
        if let validPid = pid, devId != 0 {
            AudioDeviceStop(devId, validPid)
            AudioDeviceDestroyIOProcID(devId, validPid)
        }
    }

    private func triggerAsyncBlackHoleCaptureStart() {
        stateLock.lock()
        if blackHoleCaptureStarting {
            stateLock.unlock()
            return
        }
        blackHoleCaptureStarting = true
        stateLock.unlock()

        let bhThread = Thread { [weak self] in
            guard let self = self else { return }
            let ok = self.startBlackHoleCapture()
            self.stateLock.lock()
            self.blackHoleCaptureReady = ok
            self.blackHoleCaptureStarting = false
            self.stateLock.unlock()
            self.notifyUI()
        }
        bhThread.name = "pstr-bh-init"
        bhThread.qualityOfService = .userInitiated
        bhThread.start()
    }

    private func checkAndRecoverCoreAudio() {
        let now = monotonicNowNs()
        stateLock.lock()
        let forced = needsCoreAudioRecovery
        let bhReady = blackHoleCaptureReady
        let bhStarting = blackHoleCaptureStarting
        let curBhId = blackHoleId
        let bhLastCb = blackHoleLastCallbackNs
        let micOn = config.micEnabled ?? true
        let curMicId = micOutputDeviceId
        let micLastCb = micLastCallbackNs
        if forced { needsCoreAudioRecovery = false }
        stateLock.unlock()

        // 1) Recover BlackHole 2ch speaker capture if missing, changed, restarted, or IOProc stalled (>4s)
        let resolvedBh = CoreAudioHelper.findBlackHole2ch() ?? 0
        let bhStalled = bhReady && bhLastCb > 0 && (now - bhLastCb) > 4_000_000_000
        if resolvedBh != 0 && !bhStarting && (forced || !bhReady || resolvedBh != curBhId || bhStalled) {
            fputs("INFO: Recovering BlackHole 2ch capture (resolved=\(resolvedBh), prev=\(curBhId), forced=\(forced), stalled=\(bhStalled))\n", stderr)
            stopBlackHoleCapture()
            blackHoleId = resolvedBh
            CoreAudioHelper.ensureSampleRate(resolvedBh, rate: SAMPLE_RATE)
            triggerAsyncBlackHoleCaptureStart()
        }

        // 2) Recover virtual mic output (BlackHole 16ch / Portal Stereo Mic) if missing, changed, restarted, or stalled (>4s)
        if micOn {
            let resolvedMic = CoreAudioHelper.findVirtualMicDevice(excluding: resolvedBh != 0 ? resolvedBh : curBhId)
            let micStalled = curMicId != 0 && micLastCb > 0 && (now - micLastCb) > 4_000_000_000
            if let rMic = resolvedMic, (forced || curMicId == 0 || rMic.id != curMicId || micStalled) {
                fputs("INFO: Recovering virtual mic output on \(rMic.name) (resolved=\(rMic.id), prev=\(curMicId), forced=\(forced), stalled=\(micStalled))\n", stderr)
                stopVirtualMicOutput()
                if startVirtualMicOutput() { notifyUI() }
            }
        }
    }

    private func checkAndUnsilencePortalMics(adb: String) {
        let now = monotonicNowNs()
        stateLock.lock()
        guard config.micEnabled ?? true else {
            stateLock.unlock()
            return
        }
        let sL = micSilencedL
        let sR = micSilencedR
        let rxL = (now - micLastRxLNs) < 3_000_000_000
        let rxR = (now - micLastRxRNc) < 3_000_000_000
        let leftId = config.leftDeviceId
        let rightId = config.rightDeviceId
        let tunnels = Array(usbTunnels.values)
        stateLock.unlock()

        for t in tunnels {
            guard t.isConnected, let rid = t.remoteDeviceId else { continue }
            let isSilenced = (rid == leftId && rxL && sL) || (rid == rightId && rxR && sR)
            if !isSilenced { continue }

            stateLock.lock()
            let lastTry = lastUnsilenceAttemptNs[t.adbSerial] ?? 0
            if (now - lastTry) < 15_000_000_000 {
                stateLock.unlock()
                continue
            }
            lastUnsilenceAttemptNs[t.adbSerial] = now
            stateLock.unlock()

            fputs("INFO: Portal \(t.adbSerial) (\(rid)) mic silenced by OS; triggering invisible MicKeepaliveActivity\n", stderr)
            _ = runAdb(adb, ["-s", t.adbSerial, "shell", "am", "start", "-n", "app.portal.stereo/.MicKeepaliveActivity"])
        }
    }

    // MARK: CoreAudio Capture

    private func startBlackHoleCapture() -> Bool {
        var pid: AudioDeviceIOProcID?
        let status = AudioDeviceCreateIOProcIDWithBlock(&pid, blackHoleId, nil) { [weak self] _, inInputData, _, _, _ in
            guard let self = self else { return }
            self.blackHoleLastCallbackNs = monotonicNowNs()
            let bufList = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: inInputData))
            if bufList.count == 1 {
                let b = bufList[0]
                guard let raw = b.mData else { return }
                let ch = max(1, Int(b.mNumberChannels))
                let frames = Int(b.mDataByteSize) / (MemoryLayout<Float32>.size * ch)
                let ptr = raw.assumingMemoryBound(to: Float32.self)
                self.ring.pushInterleaved(ptr, frames: frames, channels: ch)
            } else if bufList.count >= 2 {
                let b0 = bufList[0]
                let b1 = bufList[1]
                guard let raw0 = b0.mData, let raw1 = b1.mData else { return }
                let frames = min(Int(b0.mDataByteSize), Int(b1.mDataByteSize)) / MemoryLayout<Float32>.size
                self.ring.pushNonInterleaved(
                    left: raw0.assumingMemoryBound(to: Float32.self),
                    right: raw1.assumingMemoryBound(to: Float32.self),
                    frames: frames
                )
            }
        }
        guard status == noErr, let validPid = pid else {
            fputs("ERROR: Failed to create CoreAudio IOProc: \(status)\n", stderr)
            return false
        }
        ioProcId = validPid
        let st2 = AudioDeviceStart(blackHoleId, validPid)
        guard st2 == noErr else {
            AudioDeviceDestroyIOProcID(blackHoleId, validPid)
            ioProcId = nil
            fputs("ERROR: Failed to start BlackHole capture: \(st2)\n", stderr)
            return false
        }
        blackHoleLastCallbackNs = monotonicNowNs()
        return true
    }

    // MARK: UDP Networking

    private func setupUdpSocket() -> Bool {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return false }
        var one: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &one, socklen_t(MemoryLayout<Int32>.size))
        var sndBuf: Int32 = 1024 * 1024
        setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndBuf, socklen_t(MemoryLayout<Int32>.size))

        var bindAddr = sockaddr_in()
        bindAddr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        bindAddr.sin_family = sa_family_t(AF_INET)
        bindAddr.sin_port = SERVER_UDP_PORT.bigEndian
        bindAddr.sin_addr.s_addr = INADDR_ANY.bigEndian

        let rc = withUnsafePointer(to: &bindAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                bind(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard rc == 0 else {
            fputs("ERROR: Failed to bind UDP :\(SERVER_UDP_PORT) errno=\(errno)\n", stderr)
            close(fd)
            return false
        }
        udpFd = fd
        return true
    }

    private func sendUdp(_ data: UnsafePointer<UInt8>, length: Int, to addr: sockaddr_in) {
        guard udpFd >= 0 else { return }
        var dst = addr
        withUnsafePointer(to: &dst) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                _ = sendto(udpFd, data, length, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
    }

    private func computeRoleLocked(deviceId: String) -> UInt8 {
        if deviceId == config.leftDeviceId { return ROLE_LEFT }
        if deviceId == config.rightDeviceId { return ROLE_RIGHT }
        let hasLeft = peers.values.contains(where: { $0.deviceId != deviceId && $0.role == ROLE_LEFT && $0.isOnline })
        if !hasLeft {
            config.leftDeviceId = deviceId
            config.save()
            return ROLE_LEFT
        }
        config.rightDeviceId = deviceId
        config.save()
        return ROLE_RIGHT
    }

    private func udpRecvLoop() {
        var buf = [UInt8](repeating: 0, count: 2048)
        var replyBuf = [UInt8](repeating: 0, count: 64)

        while running {
            var src = sockaddr_in()
            var srcLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let n = withUnsafeMutablePointer(to: &src) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                    recvfrom(udpFd, &buf, buf.count, 0, sa, &srcLen)
                }
            }
            let t2 = monotonicNowNs()
            if n < 5 { continue }

            let magic = buf.withUnsafeBufferPointer { readBE32($0.baseAddress!, 0) }
            if magic != PSTR_MAGIC { continue }
            let type = buf[4]

            switch type {
            case TYPE_SYNC_REQ:
                if n < 20 { break }
                let t1 = buf.withUnsafeBufferPointer { readBE64($0.baseAddress!, 8) }
                let seq = buf.withUnsafeBufferPointer { readBE32($0.baseAddress!, 16) }
                let t3 = monotonicNowNs()
                replyBuf.withUnsafeMutableBufferPointer { p in
                    let base = p.baseAddress!
                    writeBE32(base, 0, PSTR_MAGIC)
                    base[4] = TYPE_SYNC_REP
                    base[5] = 0; base[6] = 0; base[7] = 0
                    writeBE64(base, 8, t1)
                    writeBE64(base, 16, t2)
                    writeBE64(base, 24, t3)
                    writeBE32(base, 32, seq)
                    sendUdp(base, length: 36, to: src)
                }

            case TYPE_HELLO:
                if n < 19 { break }
                let volCur = Int(buf[5])
                let volMax = Int(buf[6])
                let syncErrUs = Int32(bitPattern: buf.withUnsafeBufferPointer { readBE32($0.baseAddress!, 8) })
                let minRttUs = Int32(bitPattern: buf.withUnsafeBufferPointer { readBE32($0.baseAddress!, 12) })
                let audioPort = buf.withUnsafeBufferPointer { readBE16($0.baseAddress!, 16) }
                let idLen = Int(buf[18])
                guard n >= 19 + idLen, idLen > 0 else { break }
                let devId = String(bytes: buf[19..<(19 + idLen)], encoding: .utf8) ?? "portal"

                var dropPpm: Int32 = 0
                var usbRep = false
                let extOff = 19 + idLen
                if n >= extOff + 5 {
                    dropPpm = Int32(bitPattern: buf.withUnsafeBufferPointer { readBE32($0.baseAddress!, extOff) })
                    usbRep = (buf[extOff + 4] & 0x01) != 0
                }

                var ipC = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                var inA = src.sin_addr
                inet_ntop(AF_INET, &inA, &ipC, socklen_t(INET_ADDRSTRLEN))
                let ipStr = String(cString: ipC)

                var audioAddr = src
                audioAddr.sin_port = (audioPort > 0 ? audioPort : PORTAL_UDP_PORT).bigEndian

                var sendCfgPeer: PortalPeer?
                var sendCfgVol: Int8 = -1
                var sendCfgSeq: UInt32 = 0
                var sendCfgSnap: PortalStereoConfig?
                var newlyJoined = false

                stateLock.lock()
                let role = computeRoleLocked(deviceId: devId)
                if let existing = peers[devId] {
                    newlyJoined = !existing.isOnline
                    existing.ip = ipStr
                    existing.addr = audioAddr
                    existing.audioPort = audioPort
                    existing.role = role
                    existing.volCurrent = volCur
                    existing.volMax = volMax
                    existing.syncErrorUs = syncErrUs
                    existing.minRttUs = minRttUs
                    existing.dropPpm = dropPpm
                    existing.usbReported = usbRep
                    existing.lastSeenNs = t2
                    sendCfgPeer = existing
                } else {
                    newlyJoined = true
                    let p = PortalPeer(
                        deviceId: devId, ip: ipStr, addr: audioAddr, audioPort: audioPort,
                        role: role, volCurrent: volCur, volMax: volMax,
                        syncErrorUs: syncErrUs, minRttUs: minRttUs,
                        dropPpm: dropPpm, usbReported: usbRep, lastSeenNs: t2
                    )
                    peers[devId] = p
                    sendCfgPeer = p
                }
                var ips = config.knownPeerIps ?? []
                if !ips.contains(ipStr) {
                    ips.append(ipStr)
                    config.knownPeerIps = ips
                    config.save()
                }

                if config.syncedPortalVolume < 0 {
                    let maxCurrent = peers.values.map { $0.volCurrent }.max() ?? volCur
                    config.syncedPortalVolume = max(6, maxCurrent)
                    config.save()
                }
                if newlyJoined || (config.syncPortalButtons && volCur != config.syncedPortalVolume) {
                    configSeq &+= 1
                    sendCfgSeq = configSeq
                    sendCfgVol = config.syncPortalButtons ? Int8(config.syncedPortalVolume) : -1
                    sendCfgSnap = config
                } else if buf[7] != role {
                    configSeq &+= 1
                    sendCfgSeq = configSeq
                    sendCfgVol = -1
                    sendCfgSnap = config
                }
                stateLock.unlock()

                if let p = sendCfgPeer, let cfg = sendCfgSnap {
                    sendConfigPacket(to: p, role: p.role, setVolume: sendCfgVol, cfg: cfg, seq: sendCfgSeq)
                }
                notifyUI()

            case TYPE_VOL_EVENT:
                if n < 13 { break }
                let newVol = Int(buf[5])
                let idLen = Int(buf[12])
                guard n >= 13 + idLen, idLen > 0 else { break }
                let devId = String(bytes: buf[13..<(13 + idLen)], encoding: .utf8) ?? ""

                stateLock.lock()
                if !config.syncPortalButtons {
                    stateLock.unlock()
                    break
                }
                config.syncedPortalVolume = newVol
                config.save()
                if let senderPeer = peers[devId] {
                    senderPeer.volCurrent = newVol
                }
                configSeq &+= 1
                let seq = configSeq
                let others = peers.values.filter { $0.deviceId != devId && $0.isOnline }
                let cfg = config
                for o in others { o.volCurrent = newVol }
                stateLock.unlock()

                for o in others {
                    sendConfigPacket(to: o, role: o.role, setVolume: Int8(newVol), cfg: cfg, seq: seq)
                }
                notifyUI()

            default:
                break
            }
        }
    }

    private func sendConfigPacket(to peer: PortalPeer, role: UInt8, setVolume: Int8, cfg: PortalStereoConfig, seq: UInt32) {
        var pkt = [UInt8](repeating: 0, count: 16)
        pkt.withUnsafeMutableBufferPointer { p in
            let base = p.baseAddress!
            writeBE32(base, 0, PSTR_MAGIC)
            base[4] = TYPE_CONFIG
            base[5] = role
            base[6] = UInt8(bitPattern: setVolume)
            base[7] = (cfg.syncPortalButtons ? 0x01 : 0x00) | ((cfg.micEnabled ?? true) ? 0x02 : 0x00)
            writeBE32(base, 8, UInt32(cfg.targetLatencyMs))
            writeBE32(base, 12, seq)
            sendUdp(base, length: 16, to: peer.addr)
            stateLock.lock()
            let tunnel = usbTunnelsByDeviceId[peer.deviceId] ?? usbTunnels[peer.deviceId]
            stateLock.unlock()
            _ = tunnel?.sendPacket(base, length: 16)
        }
    }

    private func beaconLoop() {
        var pkt = [UInt8](repeating: 0, count: 16)
        var fastCount = 5
        while running {
            let now = monotonicNowNs()
            pkt.withUnsafeMutableBufferPointer { p in
                let base = p.baseAddress!
                writeBE32(base, 0, PSTR_MAGIC)
                base[4] = TYPE_BEACON
                writeBE16(base, 5, SERVER_UDP_PORT)
                base[7] = isStreamingAudio ? 0x01 : 0x00
                writeBE64(base, 8, now)

                var ifaddrPtr: UnsafeMutablePointer<ifaddrs>?
                if getifaddrs(&ifaddrPtr) == 0, let first = ifaddrPtr {
                    var cur: UnsafeMutablePointer<ifaddrs>? = first
                    while let ifa = cur {
                        let flags = Int32(ifa.pointee.ifa_flags)
                        if (flags & IFF_UP) != 0 && (flags & IFF_BROADCAST) != 0 && (flags & IFF_LOOPBACK) == 0,
                           let dst = ifa.pointee.ifa_dstaddr, dst.pointee.sa_family == sa_family_t(AF_INET) {
                            var bcast = dst.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee }
                            bcast.sin_port = PORTAL_UDP_PORT.bigEndian
                            sendUdp(base, length: 16, to: bcast)
                        }
                        cur = ifa.pointee.ifa_next
                    }
                    freeifaddrs(first)
                }

                var globalBcast = sockaddr_in()
                globalBcast.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                globalBcast.sin_family = sa_family_t(AF_INET)
                globalBcast.sin_port = PORTAL_UDP_PORT.bigEndian
                globalBcast.sin_addr.s_addr = INADDR_BROADCAST
                sendUdp(base, length: 16, to: globalBcast)

                stateLock.lock()
                let known = Array(peers.values)
                let savedIps = config.knownPeerIps ?? []
                stateLock.unlock()
                var sentIps = Set<String>()
                for peer in known {
                    sendUdp(base, length: 16, to: peer.addr)
                    sentIps.insert(peer.ip)
                }
                for ipStr in savedIps where !sentIps.contains(ipStr) {
                    var a = sockaddr_in()
                    a.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                    a.sin_family = sa_family_t(AF_INET)
                    a.sin_port = PORTAL_UDP_PORT.bigEndian
                    if inet_pton(AF_INET, ipStr, &a.sin_addr) == 1 {
                        sendUdp(base, length: 16, to: a)
                    }
                }
                // 4) Keepalive over every active USB TCP tunnel so idle sockets never time out
                stateLock.lock()
                let activeTunnels = Array(usbTunnels.values)
                stateLock.unlock()
                for t in activeTunnels where t.isConnected {
                    _ = t.sendPacket(base, length: 16)
                }
            }
            if fastCount > 0 {
                fastCount -= 1
                Thread.sleep(forTimeInterval: 0.4)
            } else {
                Thread.sleep(forTimeInterval: 2.0)
            }
        }
    }

    // MARK: Zero-Drop Audio Sender (USB TCP Primary + 2x Staggered FEC Wi-Fi UDP!)

    private func packFec16Packet(
        buf: UnsafeMutablePointer<UInt8>,
        role: UInt8,
        streamId: UInt32,
        frameIndex: Int64,
        playMacNs: Int64,
        primary: EncodedBlock16,
        redundant: EncodedBlock16?,
        fecDeltaBlocks: UInt16
    ) -> Int {
        writeBE32(buf, 0, PSTR_MAGIC)
        buf[4] = TYPE_AUDIO_FEC16
        buf[5] = role
        writeBE16(buf, 6, UInt16(BLOCK_FRAMES))
        writeBE32(buf, 8, streamId)
        writeBE64(buf, 12, frameIndex)
        writeBE64(buf, 20, playMacNs)
        writeBEFloat(buf, 28, primary.peakScale)
        if let red = redundant {
            writeBE16(buf, 32, fecDeltaBlocks)
            writeBE16(buf, 34, 0)
            writeBEFloat(buf, 36, red.peakScale)
        } else {
            writeBE16(buf, 32, 0)
            writeBE16(buf, 34, 0)
            writeBEFloat(buf, 36, 0.0)
        }
        _ = primary.samples.withUnsafeBytes { raw in
            memcpy(buf.advanced(by: 40), raw.baseAddress!, BLOCK_FRAMES * 2)
        }
        if let red = redundant {
            _ = red.samples.withUnsafeBytes { raw in
                memcpy(buf.advanced(by: 40 + BLOCK_FRAMES * 2), raw.baseAddress!, BLOCK_FRAMES * 2)
            }
            return 40 + BLOCK_FRAMES * 4 // 1000 bytes (< 1472 UDP MTU)
        }
        return 40 + BLOCK_FRAMES * 2
    }

    private func packFloat32Packet(
        buf: UnsafeMutablePointer<UInt8>,
        role: UInt8,
        streamId: UInt32,
        frameIndex: Int64,
        playMacNs: Int64,
        src: UnsafePointer<Float32>
    ) -> Int {
        writeBE32(buf, 0, PSTR_MAGIC)
        buf[4] = TYPE_AUDIO
        buf[5] = role
        writeBE16(buf, 6, UInt16(BLOCK_FRAMES))
        writeBE32(buf, 8, streamId)
        writeBE64(buf, 12, frameIndex)
        writeBE64(buf, 20, playMacNs)
        writeBEFloat(buf, 28, 1.0)
        memcpy(buf.advanced(by: 32), src, BLOCK_FRAMES * 4)
        return 32 + BLOCK_FRAMES * 4 // 992 bytes pure bit-exact 32-bit Float32 PCM!
    }

    private func audioSendLoop() {
        let leftChunk = UnsafeMutablePointer<Float32>.allocate(capacity: BLOCK_FRAMES)
        let rightChunk = UnsafeMutablePointer<Float32>.allocate(capacity: BLOCK_FRAMES)
        let monoChunk = UnsafeMutablePointer<Float32>.allocate(capacity: BLOCK_FRAMES)
        let usbPktBuf = UnsafeMutablePointer<UInt8>.allocate(capacity: 32 + BLOCK_FRAMES * 4)
        let udpPktBuf = UnsafeMutablePointer<UInt8>.allocate(capacity: 40 + BLOCK_FRAMES * 4)
        defer {
            leftChunk.deallocate()
            rightChunk.deallocate()
            monoChunk.deallocate()
            usbPktBuf.deallocate()
            udpPktBuf.deallocate()
        }

        let dsp = MasteringDSP()
        let histL = FecHistory()
        let histR = FecHistory()
        let histM = FecHistory()

        var streamId: UInt32 = UInt32.random(in: 1000...0x7FFF_FFFF)
        var frameIndex: Int64 = 0
        var streamStartMacNs: Int64 = 0
        var active = false
        var silentChunks = 0
        let silenceLimitChunks = 600 // 3.0s of silence -> never pauses mid-song on quiet passages!
        var chimeNextPaceNs: Int64 = 0

        while running {
            stateLock.lock()
            let chimeLeft = testChimeRemainingFrames
            var chimeCur = testChimeCursor
            let baseLatMs = config.targetLatencyMs
            let dualMono = config.dualMono
            let dspOn = config.studioDspEnabled ?? true
            let onlinePeers = peers.values.filter { $0.isOnline }
            let tunnelByDev = usbTunnelsByDeviceId
            let tunnelBySer = usbTunnels
            stateLock.unlock()

            // Auto-adaptive Wi-Fi scan protection: if any online Portal is running over Wi-Fi
            // (not USB), raise playout cushion to >= 550ms to absorb macOS en1 off-channel scans!
            let allOnUsb = !onlinePeers.isEmpty && onlinePeers.allSatisfy {
                (tunnelByDev[$0.deviceId] ?? tunnelBySer[$0.deviceId])?.isConnected == true
            }
            let effectiveLatMs = allOnUsb ? baseLatMs : max(550, baseLatMs)
            let targetLatNs = Int64(effectiveLatMs) * 1_000_000

            var gotAudio = false
            if chimeLeft > 0 {
                let n = min(BLOCK_FRAMES, chimeLeft)
                for i in 0..<BLOCK_FRAMES {
                    if i < n {
                        let t = Double(chimeCur + i) / SAMPLE_RATE
                        var l: Float32 = 0
                        var r: Float32 = 0
                        if t < 0.60 {
                            let env = Float32(sin(min(1.0, t / 0.03) * .pi * 0.5) * exp(-t * 3.5))
                            l = env * 0.35 * (Float32(sin(2 * .pi * 440.0 * t)) + 0.5 * Float32(sin(2 * .pi * 659.25 * t)))
                        } else if t >= 0.75 && t < 1.35 {
                            let dt = t - 0.75
                            let env = Float32(sin(min(1.0, dt / 0.03) * .pi * 0.5) * exp(-dt * 3.5))
                            r = env * 0.35 * (Float32(sin(2 * .pi * 554.37 * dt)) + 0.5 * Float32(sin(2 * .pi * 830.61 * dt)))
                        } else if t >= 1.50 && t < 2.40 {
                            let dt = t - 1.50
                            let env = Float32(sin(min(1.0, dt / 0.04) * .pi * 0.5) * exp(-dt * 2.5))
                            let s = env * 0.30 * (Float32(sin(2 * .pi * 440.0 * dt)) + 0.7 * Float32(sin(2 * .pi * 554.37 * dt)) + 0.7 * Float32(sin(2 * .pi * 659.25 * dt)))
                            l = s; r = s
                        }
                        leftChunk[i] = l
                        rightChunk[i] = r
                    } else {
                        leftChunk[i] = 0
                        rightChunk[i] = 0
                    }
                }
                chimeCur += n
                stateLock.lock()
                testChimeRemainingFrames = max(0, chimeLeft - n)
                testChimeCursor = chimeCur
                stateLock.unlock()
                ring.dropOldest(keepFrames: BLOCK_FRAMES)
                let nowP = monotonicNowNs()
                if chimeNextPaceNs == 0 || nowP - chimeNextPaceNs > 25_000_000 {
                    chimeNextPaceNs = nowP + 5_000_000
                } else {
                    let waitUs = (chimeNextPaceNs - nowP) / 1000
                    if waitUs > 100 && waitUs < 15_000 {
                        usleep(useconds_t(waitUs))
                    }
                    chimeNextPaceNs += 5_000_000
                }
                gotAudio = true
            } else {
                chimeNextPaceNs = 0
                // Never drop audio unless catastrophic >500ms backlog (e.g. wake from Mac sleep)
                if ring.availableFrames > 24000 {
                    ring.dropOldest(keepFrames: BLOCK_FRAMES * 4)
                }
                if ring.pop(leftDst: leftChunk, rightDst: rightChunk, frames: BLOCK_FRAMES) {
                    gotAudio = true
                } else {
                    usleep(1000)
                    continue
                }
            }

            guard gotAudio else { continue }
            if onlinePeers.isEmpty {
                if active {
                    active = false
                    isStreamingAudio = false
                    notifyUI()
                }
                continue
            }

            var peakL: Float32 = 0
            var peakR: Float32 = 0
            for i in 0..<BLOCK_FRAMES {
                let al = abs(leftChunk[i])
                let ar = abs(rightChunk[i])
                if al > peakL { peakL = al }
                if ar > peakR { peakR = ar }
            }
            let peak = max(peakL, peakR)

            let unscaleGain: Double
            let outputVolGain: Double
            if chimeLeft > 0 {
                unscaleGain = 1.0
                outputVolGain = 0.65
            } else {
                let (bhVol, bhMuted) = CoreAudioHelper.getVolumeAndMute(blackHoleId)
                if bhMuted || bhVol < 0.005 {
                    unscaleGain = 1.0
                    outputVolGain = 0.0
                } else {
                    // Undo BlackHole 2ch's internal -64*(1-v) dB scaling in 64-bit float so our DSP
                    // measures the true full-scale audio level (critical for quiet movie narration!)
                    let bhDb = -64.0 * Double(1.0 - bhVol)
                    unscaleGain = min(1600.0, pow(10.0, -bhDb / 20.0))
                    // Apply natural -34 dB..0 dB speaker volume curve (clear & rich at 40%..100%)
                    let outDb = -34.0 * Double(1.0 - bhVol)
                    outputVolGain = pow(10.0, outDb / 20.0)
                }
            }

            if peak > 1e-7 && outputVolGain > 0.0 {
                silentChunks = 0
            } else {
                silentChunks += 1
            }

            if !active {
                if peak <= 1e-7 || outputVolGain <= 0.0 { continue }
                active = true
                isStreamingAudio = true
                streamId &+= 1
                frameIndex = 0
                streamStartMacNs = monotonicNowNs() + targetLatNs
                dsp.reset()
                notifyUI()
            } else if silentChunks > silenceLimitChunks {
                active = false
                isStreamingAudio = false
                notifyUI()
                continue
            }

            // Apply 64-bit Cinema Dialogue Clarity + Vocal-First Mastering DSP
            dsp.processBlock(
                left: leftChunk, right: rightChunk, frames: BLOCK_FRAMES,
                unscaleGain: unscaleGain, outputVolGain: outputVolGain,
                enabled: dspOn && chimeLeft == 0
            )

            var postPeakL: Float32 = 0
            var postPeakR: Float32 = 0
            for i in 0..<BLOCK_FRAMES {
                let al = abs(leftChunk[i]); let ar = abs(rightChunk[i])
                if al > postPeakL { postPeakL = al }
                if ar > postPeakR { postPeakR = ar }
            }
            lastPeakL = postPeakL
            lastPeakR = postPeakR
            lastAppliedGain = Float32(unscaleGain * outputVolGain)

            let nowNs = monotonicNowNs()
            var playMacNs = streamStartMacNs + (frameIndex * 1_000_000_000) / Int64(SAMPLE_RATE)
            let desiredPlayNs = nowNs + targetLatNs
            let driftNs = playMacNs - desiredPlayNs
            if abs(driftNs) > 300_000_000 {
                streamId &+= 1
                frameIndex = 0
                streamStartMacNs = desiredPlayNs
                playMacNs = desiredPlayNs
            } else if abs(driftNs) > 2_000_000 {
                streamStartMacNs -= driftNs / 128
                playMacNs = streamStartMacNs + (frameIndex * 1_000_000_000) / Int64(SAMPLE_RATE)
            }

            let hasBothRoles = onlinePeers.contains(where: { $0.role == ROLE_LEFT }) &&
                               onlinePeers.contains(where: { $0.role == ROLE_RIGHT })
            let useMono = dualMono || !hasBothRoles
            if useMono {
                for i in 0..<BLOCK_FRAMES {
                    monoChunk[i] = 0.5 * (leftChunk[i] + rightChunk[i])
                }
            }

            let fecTargetIdx = frameIndex - Int64(FEC_STAGGER_BLOCKS * BLOCK_FRAMES)
            var encL: EncodedBlock16?
            var redL: EncodedBlock16?
            var encR: EncodedBlock16?
            var redR: EncodedBlock16?
            var encM: EncodedBlock16?
            var redM: EncodedBlock16?

            if useMono {
                let idx = histM.encodeAndStore(src: monoChunk, streamId: streamId, frameIndex: frameIndex)
                encM = histM.slot(idx)
                redM = histM.pastBlock(streamId: streamId, targetFrameIndex: fecTargetIdx)
            } else {
                let idxL = histL.encodeAndStore(src: leftChunk, streamId: streamId, frameIndex: frameIndex)
                encL = histL.slot(idxL)
                redL = histL.pastBlock(streamId: streamId, targetFrameIndex: fecTargetIdx)

                let idxR = histR.encodeAndStore(src: rightChunk, streamId: streamId, frameIndex: frameIndex)
                encR = histR.slot(idxR)
                redR = histR.pastBlock(streamId: streamId, targetFrameIndex: fecTargetIdx)
            }

            for peer in onlinePeers {
                let floatSrc: UnsafePointer<Float32>
                let primary: EncodedBlock16
                let redundant: EncodedBlock16?
                let pktRole: UInt8
                if useMono {
                    floatSrc = UnsafePointer(monoChunk)
                    primary = encM!
                    redundant = redM
                    pktRole = ROLE_BOTH
                } else if peer.role == ROLE_LEFT {
                    floatSrc = UnsafePointer(leftChunk)
                    primary = encL!
                    redundant = redL
                    pktRole = ROLE_LEFT
                } else {
                    floatSrc = UnsafePointer(rightChunk)
                    primary = encR!
                    redundant = redR
                    pktRole = ROLE_RIGHT
                }

                // 1) Primary path: Bit-exact LOSSLESS 32-bit Float32 over USB TCP (144 dB dynamic range, 0% loss!)
                let tunnel = tunnelByDev[peer.deviceId] ?? tunnelBySer[peer.deviceId]
                var sentOverUsb = false
                if let t = tunnel, t.isConnected {
                    let usbLen = packFloat32Packet(
                        buf: usbPktBuf, role: pktRole, streamId: streamId,
                        frameIndex: frameIndex, playMacNs: playMacNs, src: floatSrc
                    )
                    sentOverUsb = t.sendPacket(usbPktBuf, length: usbLen)
                }

                // 2) Wireless fallback: TPDF-dithered 2x Staggered FEC over Wi-Fi UDP
                if !sentOverUsb {
                    let udpLen = packFec16Packet(
                        buf: udpPktBuf, role: pktRole, streamId: streamId,
                        frameIndex: frameIndex, playMacNs: playMacNs,
                        primary: primary, redundant: redundant, fecDeltaBlocks: UInt16(FEC_STAGGER_BLOCKS)
                    )
                    sendUdp(udpPktBuf, length: udpLen, to: peer.addr)
                }
            }

            frameIndex += Int64(BLOCK_FRAMES)
            totalAudioPacketsSent &+= 1
        }
    }

    // MARK: Local HTTP Control API (127.0.0.1:49822)

    private func setupHttpSocket() {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return }
        var one: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = HTTP_CONTROL_PORT.bigEndian
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let rc = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                bind(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if rc == 0 && listen(fd, 8) == 0 {
            httpFd = fd
        } else {
            close(fd)
        }
    }

    private func httpLoop() {
        var reqBuf = [UInt8](repeating: 0, count: 2048)
        while running && httpFd >= 0 {
            var cliAddr = sockaddr_in()
            var cliLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let cfd = withUnsafeMutablePointer(to: &cliAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                    accept(httpFd, sa, &cliLen)
                }
            }
            if cfd < 0 { continue }
            let n = read(cfd, &reqBuf, reqBuf.count - 1)
            if n > 0 {
                reqBuf[n] = 0
                let req = String(cString: reqBuf)
                let firstLine = req.split(separator: "\r\n").first.map(String.init) ?? ""
                let parts = firstLine.split(separator: " ")
                let path = parts.count >= 2 ? String(parts[1]) : "/"

                if path.hasPrefix("/swap") {
                    swapLeftRight()
                } else if path.hasPrefix("/select-output") {
                    selectPortalStereoOutput()
                } else if path.hasPrefix("/restore-output") {
                    restorePreviousOutput()
                } else if path.hasPrefix("/test-chime") {
                    triggerTestChime()
                } else if path.hasPrefix("/volume") {
                    if let rng = path.range(of: "level="), let lvl = Int(path[rng.upperBound...].prefix(while: { $0.isNumber })) {
                        setSyncedPortalVolume(lvl)
                    }
                } else if path.hasPrefix("/latency") {
                    if let rng = path.range(of: "ms="), let ms = Int(path[rng.upperBound...].prefix(while: { $0.isNumber })) {
                        setTargetLatencyMs(ms)
                    }
                } else if path.hasPrefix("/mode") {
                    if path.contains("mono=1") { setDualMono(true) }
                    else if path.contains("mono=0") { setDualMono(false) }
                } else if path.hasPrefix("/dsp") {
                    if path.contains("on=0") { setStudioDsp(false) }
                    else if path.contains("on=1") { setStudioDsp(true) }
                } else if path.hasPrefix("/mic-record") {
                    var sec: Double = 5.0
                    var outPath = "/tmp/portal-mic-test.wav"
                    if let rng = path.range(of: "sec=") {
                        let raw = String(path[rng.upperBound...].prefix(while: { $0.isNumber || $0 == "." }))
                        if let v = Double(raw) { sec = v }
                    }
                    if let rng = path.range(of: "out=") {
                        let raw = String(path[rng.upperBound...].prefix(while: { $0 != "&" && $0 != " " }))
                        if let decoded = raw.removingPercentEncoding, !decoded.isEmpty { outPath = decoded }
                    }
                    let recBody = recordMicWavJSON(seconds: sec, outputPath: outPath)
                    let resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: \(recBody.utf8.count)\r\nConnection: close\r\n\r\n\(recBody)"
                    _ = resp.withCString { ptr in write(cfd, ptr, strlen(ptr)) }
                    close(cfd)
                    continue
                } else if path.hasPrefix("/mic") {
                    if path.contains("on=0") { setMicEnabled(false) }
                    else if path.contains("on=1") { setMicEnabled(true) }
                } else if path.hasPrefix("/select-input") {
                    selectPortalMicInput()
                }

                let body = statusJSON()
                let resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n\(body)"
                _ = resp.withCString { ptr in
                    write(cfd, ptr, strlen(ptr))
                }
            }
            close(cfd)
        }
    }
}

// MARK: - Menu Bar Controller

final class MenuBarApp: NSObject, NSApplicationDelegate, NSMenuDelegate {
    let engine = PortalStereoEngine()
    var statusItem: NSStatusItem!
    var uiTimer: Timer?

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)

        guard engine.start() else {
            fputs("PortalStereo failed to start.\n", stderr)
            NSApp.terminate(nil)
            return
        }

        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        let menu = NSMenu()
        menu.delegate = self
        statusItem.menu = menu

        engine.onStateChanged = { [weak self] in self?.updateIcon() }
        updateIcon()

        uiTimer = Timer.scheduledTimer(withTimeInterval: 2.0, repeats: true) { [weak self] _ in
            self?.updateIcon()
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        engine.stop()
    }

    private func updateIcon() {
        let snap = engine.snapshot()
        let onlineCount = snap.peers.filter { $0.online }.count
        if let btn = statusItem.button {
            let symbolName = snap.isPortalOutputActive
                ? (onlineCount >= 2 ? "hifispeaker.2.fill" : "hifispeaker.fill")
                : "hifispeaker.2"
            if let img = NSImage(systemSymbolName: symbolName, accessibilityDescription: "Portal Stereo") {
                img.isTemplate = true
                btn.image = img
                btn.title = onlineCount >= 2 ? (snap.isPortalOutputActive ? " L·R" : "") : " \(onlineCount)/2"
            } else {
                btn.title = onlineCount >= 2 ? "P:LR" : "P:\(onlineCount)/2"
            }
        }
    }

    func menuNeedsUpdate(_ menu: NSMenu) {
        menu.removeAllItems()
        let snap = engine.snapshot()
        let online = snap.peers.filter { $0.online }

        let headerTitle = online.count >= 2
            ? (snap.streaming ? "Portal Stereo — Streaming (L + R)" : "Portal Stereo — Paired (L + R)")
            : "Portal Stereo — \(online.count)/2 Portals Online"
        let header = NSMenuItem(title: headerTitle, action: nil, keyEquivalent: "")
        header.isEnabled = false
        menu.addItem(header)

        for p in snap.peers {
            let dot = p.online ? "●" : "○"
            let path = p.usb ? "USB" : "WiFi"
            let syncStr = String(format: "%+.1fms", Double(p.syncUs) / 1000.0)
            let rttStr = String(format: "%.1fms", Double(p.rttUs) / 1000.0)
            let dropStr = String(format: "%.3f%%", Double(p.dropPpm) / 10000.0)
            let line = "\(dot) \(p.role) [\(path)]: \(p.id)  sync \(syncStr)  rtt \(rttStr)  drop \(dropStr)"
            let item = NSMenuItem(title: line, action: nil, keyEquivalent: "")
            item.isEnabled = false
            menu.addItem(item)
        }
        if snap.peers.isEmpty {
            let waitItem = NSMenuItem(title: "   Waiting for Portals...", action: nil, keyEquivalent: "")
            waitItem.isEnabled = false
            menu.addItem(waitItem)
        }

        menu.addItem(NSMenuItem.separator())

        let useItem = NSMenuItem(title: "Use Portal Stereo as Mac Output (BlackHole 2ch)", action: #selector(onUsePortalOutput), keyEquivalent: "")
        useItem.target = self
        useItem.state = snap.isPortalOutputActive ? .on : .off
        menu.addItem(useItem)

        let outSub = NSMenu()
        let curOut = CoreAudioHelper.getDefaultOutputDevice()
        for dev in CoreAudioHelper.allDevices().filter({ $0.hasOutput }) {
            let di = NSMenuItem(title: dev.name, action: #selector(onSelectOtherOutput(_:)), keyEquivalent: "")
            di.target = self
            di.tag = Int(dev.id)
            di.state = (dev.id == curOut) ? .on : .off
            outSub.addItem(di)
        }
        let switchItem = NSMenuItem(title: "Switch Mac Output Device", action: nil, keyEquivalent: "")
        switchItem.submenu = outSub
        menu.addItem(switchItem)

        menu.addItem(NSMenuItem.separator())

        let swapItem = NSMenuItem(title: "Swap Left / Right Portals", action: #selector(onSwapLR), keyEquivalent: "")
        swapItem.target = self
        menu.addItem(swapItem)

        let chimeItem = NSMenuItem(title: "Test Left / Right / Center Chime", action: #selector(onTestChime), keyEquivalent: "")
        chimeItem.target = self
        menu.addItem(chimeItem)

        let dspItem = NSMenuItem(title: "Cinema Dialogue & Detail DSP (64-bit)", action: #selector(onToggleStudioDsp), keyEquivalent: "")
        dspItem.target = self
        dspItem.state = snap.studioDsp ? .on : .off
        menu.addItem(dspItem)

        let monoItem = NSMenuItem(title: "Dual Mono Mode (Instead of Stereo L/R)", action: #selector(onToggleDualMono), keyEquivalent: "")
        monoItem.target = self
        monoItem.state = snap.dualMono ? .on : .off
        menu.addItem(monoItem)

        menu.addItem(NSMenuItem.separator())
        let micStatusText: String
        if !snap.micEnabled {
            micStatusText = "Stereo Mic: Off"
        } else if snap.micDeviceReady {
            let lr = (snap.micStreamingL ? "L✓" : "L…") + " " + (snap.micStreamingR ? "R✓" : "R…")
            micStatusText = "Stereo Mic: \(snap.micDeviceName) (\(lr))"
        } else {
            let lr = (snap.micStreamingL ? "L✓" : "L…") + " " + (snap.micStreamingR ? "R✓" : "R…")
            micStatusText = "Stereo Mic: \(lr) — install BlackHole 16ch for Mac input"
        }
        let micInfoItem = NSMenuItem(title: micStatusText, action: nil, keyEquivalent: "")
        micInfoItem.isEnabled = false
        menu.addItem(micInfoItem)

        let micToggleItem = NSMenuItem(title: "Enable Portal Stereo Mic (L/R)", action: #selector(onToggleMic), keyEquivalent: "")
        micToggleItem.target = self
        micToggleItem.state = snap.micEnabled ? .on : .off
        menu.addItem(micToggleItem)

        let useMicItem = NSMenuItem(title: "Use Portal Stereo Mic as Mac Input", action: #selector(onUsePortalInput), keyEquivalent: "")
        useMicItem.target = self
        useMicItem.state = snap.isPortalInputActive ? .on : .off
        useMicItem.isEnabled = snap.micDeviceReady
        menu.addItem(useMicItem)

        let volSub = NSMenu()
        let presets: [(String, Int)] = [
            ("Mute (0/18)", 0), ("Quiet (6/18)", 6), ("Medium (10/18)", 10),
            ("Balanced (12/18)", 12), ("Loud (15/18)", 15), ("Max (18/18)", 18)
        ]
        for (label, lvl) in presets {
            let vi = NSMenuItem(title: label, action: #selector(onSetPortalVol(_:)), keyEquivalent: "")
            vi.target = self
            vi.tag = lvl
            vi.state = (snap.syncedPortalVolume == lvl) ? .on : .off
            volSub.addItem(vi)
        }
        volSub.addItem(NSMenuItem.separator())
        let syncBtnItem = NSMenuItem(title: "Sync Physical Portal Volume Buttons", action: #selector(onToggleSyncButtons), keyEquivalent: "")
        syncBtnItem.target = self
        syncBtnItem.state = snap.syncPortalButtons ? .on : .off
        volSub.addItem(syncBtnItem)

        let volRoot = NSMenuItem(title: "Portal App Volume (\(snap.syncedPortalVolume)/18)", action: nil, keyEquivalent: "")
        volRoot.submenu = volSub
        menu.addItem(volRoot)

        let latSub = NSMenu()
        for (label, ms) in [("280 ms (USB Tight)", 280), ("350 ms (Ultra-Reliable)", 350), ("460 ms (Pure Wi-Fi Max)", 460)] {
            let li = NSMenuItem(title: label, action: #selector(onSetLatency(_:)), keyEquivalent: "")
            li.target = self
            li.tag = ms
            li.state = (snap.targetLatencyMs == ms) ? .on : .off
            latSub.addItem(li)
        }
        let latRoot = NSMenuItem(title: "Sync Buffer Latency (\(snap.targetLatencyMs) ms)", action: nil, keyEquivalent: "")
        latRoot.submenu = latSub
        menu.addItem(latRoot)

        menu.addItem(NSMenuItem.separator())
        let quitItem = NSMenuItem(title: "Quit Portal Stereo", action: #selector(onQuit), keyEquivalent: "q")
        quitItem.target = self
        menu.addItem(quitItem)
    }

    @objc func onUsePortalOutput() { engine.selectPortalStereoOutput() }
    @objc func onSelectOtherOutput(_ sender: NSMenuItem) { engine.selectOutputDevice(AudioDeviceID(sender.tag)) }
    @objc func onSwapLR() { engine.swapLeftRight() }
    @objc func onTestChime() { engine.triggerTestChime() }
    @objc func onToggleDualMono() { engine.setDualMono(!engine.snapshot().dualMono) }
    @objc func onToggleStudioDsp() { engine.setStudioDsp(!engine.snapshot().studioDsp) }
    @objc func onToggleMic() { engine.setMicEnabled(!engine.snapshot().micEnabled) }
    @objc func onUsePortalInput() { engine.selectPortalMicInput() }
    @objc func onSetPortalVol(_ sender: NSMenuItem) { engine.setSyncedPortalVolume(sender.tag) }
    @objc func onToggleSyncButtons() { engine.setSyncPortalButtons(!engine.snapshot().syncPortalButtons) }
    @objc func onSetLatency(_ sender: NSMenuItem) { engine.setTargetLatencyMs(sender.tag) }
    @objc func onQuit() { NSApp.terminate(nil) }
}

// MARK: - Main Entry

let app = NSApplication.shared
let delegate = MenuBarApp()
app.delegate = delegate
app.run()

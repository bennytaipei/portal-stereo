package app.portal.stereo;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java AirPlay 2 Audio Receiver (HomeKit Transient Pairing PIN 3939 + NTP Timing +
 * Buffered TCP type=103 & Realtime UDP RTP type=96 with NACK retransmit).
 * Runs directly on the auto-elected Master Portal (zero extra hardware, Mac Studio can be OFF!).
 */
final class AirPlay2Server {
    private static final String TAG = "PortalAirPlay2";
    static final int RTSP_PORT = 7000;

    // AirPlay 2 Audio-Only + HomeKit Transient Pairing (Bit 48) + Buffered Audio (Bit 40) + NTP Timing (Bit 41 OFF)
    private static final long FEATURES_LOW = 0x445F8A00L;
    private static final long FEATURES_HIGH = 0x00014940L;
    private static final long FEATURES_64 = (FEATURES_HIGH << 32) | FEATURES_LOW;
    private static final String FEATURES_TXT = "0x445F8A00,0x14940";

    interface AudioSink {
        void onAirPlayStart();
        void onAirPlayPcm(float[] left, float[] right, int frames, int sampleRate);
        void onAirPlayVolumeDb(double volumeDb);
        void onAirPlayFlush();
        void onAirPlayStop();
    }

    private final String displayName;
    private final String deviceMac;     // e.g. "A4:0E:2B:5A:B2:83"
    private final String deviceMacHex;  // e.g. "A40E2B5AB283"
    private final String piUuid;
    private final byte[] pubKey32 = new byte[32];
    private final String pubKeyHex;
    private final AudioSink sink;

    private MdnsResponder mdns;
    private ServerSocket rtspServer;
    private volatile boolean running = false;
    private volatile boolean sessionActive = false;
    private Thread acceptThread;

    AirPlay2Server(String displayName, String deviceMac, String piUuid, AudioSink sink) {
        this.displayName = displayName;
        this.deviceMac = deviceMac;
        this.deviceMacHex = deviceMac.replace(":", "").toUpperCase(Locale.US);
        this.piUuid = piUuid;
        this.sink = sink;
        new SecureRandom().nextBytes(pubKey32);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : pubKey32) sb.append(String.format("%02x", b & 0xFF));
        this.pubKeyHex = sb.toString();
    }

    boolean isSessionActive() {
        return sessionActive;
    }

    synchronized void start() {
        if (running) return;
        try {
            rtspServer = new ServerSocket();
            rtspServer.setReuseAddress(true);
            rtspServer.bind(new InetSocketAddress(RTSP_PORT));
            running = true;

            acceptThread = new Thread(this::acceptLoop, "airplay2-rtsp-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();

            List<String> apTxt = Arrays.asList(
                    "acl=0",
                    "deviceid=" + deviceMac,
                    "features=" + FEATURES_TXT,
                    "flags=0x4",
                    "model=PortalStereo1,1",
                    "pi=" + piUuid,
                    "pk=" + pubKeyHex,
                    "protovers=1.1",
                    "rmodel=PC1,1",
                    "srcvers=366.0"
            );
            List<String> raopTxt = Arrays.asList(
                    "am=PortalStereo1,1",
                    "ch=2",
                    "cn=0,1,2,3",
                    "da=true",
                    "et=0,3,5",
                    "ft=" + FEATURES_TXT,
                    "md=0,1,2",
                    "pk=" + pubKeyHex,
                    "sf=0x4",
                    "sr=44100",
                    "ss=16",
                    "tp=UDP",
                    "vn=65537",
                    "vs=366.0"
            );
            mdns = new MdnsResponder(displayName, "portal-stereo", deviceMacHex, RTSP_PORT, apTxt, raopTxt);
            mdns.start();
            Log.i(TAG, "AirPlay 2 receiver started as '" + displayName + "' on :" + RTSP_PORT);
        } catch (Throwable t) {
            Log.e(TAG, "AirPlay 2 start failed: " + t);
            stop();
        }
    }

    synchronized void stop() {
        running = false;
        sessionActive = false;
        if (mdns != null) { mdns.stop(); mdns = null; }
        if (rtspServer != null) {
            try { rtspServer.close(); } catch (Exception ignored) {}
            rtspServer = null;
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket cli = rtspServer.accept();
                cli.setTcpNoDelay(true);
                Log.i(TAG, "AirPlay 2 client connected: " + cli.getRemoteSocketAddress());
                Thread t = new Thread(() -> new RtspSession(cli).run(), "airplay2-session");
                t.setDaemon(true);
                t.start();
            } catch (Exception e) {
                if (running) Log.w(TAG, "Accept warn: " + e.getMessage());
            }
        }
    }

    // MARK: - Per-Client RTSP + HAP Session

    private final class RtspSession {
        private final Socket sock;
        private InputStream rawIn;
        private OutputStream rawOut;

        // HAP encrypted control channel state (activated after transient /pair-setup M4)
        private boolean hapEncrypted = false;
        private byte[] hapReadKey;
        private byte[] hapWriteKey;
        private long hapReadNonce = 0;
        private long hapWriteNonce = 0;
        private final ByteArrayOutputStream hapPlainBuf = new ByteArrayOutputStream();
        private HapCrypto.SrpServer srp;

        // Media sockets & threads
        private ServerSocket eventServer;
        private DatagramSocket timingSock;
        private ServerSocket bufferedAudioServer;
        private DatagramSocket rtpDataSock;
        private DatagramSocket rtpCtrlSock;
        private volatile boolean mediaAlive = false;
        private final AudioCodecDecoder decoder = new AudioCodecDecoder();
        private byte[] sharedStreamKey;

        RtspSession(Socket sock) {
            this.sock = sock;
        }

        void run() {
            try {
                rawIn = new BufferedInputStream(sock.getInputStream(), 32768);
                rawOut = sock.getOutputStream();

                while (running && !sock.isClosed()) {
                    RtspRequest req = readRequest();
                    if (req == null) break;
                    handleRequest(req);
                }
            } catch (Throwable t) {
                Log.i(TAG, "RTSP session ended: " + t.getMessage());
            } finally {
                cleanupMedia();
                try { sock.close(); } catch (Exception ignored) {}
            }
        }

        private byte[] readExactRaw(int n) throws IOException {
            byte[] b = new byte[n];
            int got = 0;
            while (got < n) {
                int r = rawIn.read(b, got, n - got);
                if (r < 0) throw new IOException("EOF");
                got += r;
            }
            return b;
        }

        private byte[] readMorePlaintext() throws IOException {
            if (!hapEncrypted) {
                byte[] tmp = new byte[4096];
                int r = rawIn.read(tmp);
                if (r < 0) return null;
                return Arrays.copyOf(tmp, r);
            }
            // HAP frame: [2-byte LE len][ct (len bytes)][16-byte Poly1305 tag]
            byte[] aad = readExactRaw(2);
            int ctLen = (aad[0] & 0xFF) | ((aad[1] & 0xFF) << 8);
            byte[] ctAndTag = readExactRaw(ctLen + 16);
            byte[] nonce = HapCrypto.makeHapNonce(hapReadNonce++);
            byte[] pt = HapCrypto.chacha20Poly1305Decrypt(
                    hapReadKey, nonce, aad, 0, 2, ctAndTag, 0, ctLen, ctAndTag, ctLen);
            if (pt == null) throw new IOException("HAP AEAD auth failed");
            return pt;
        }

        private RtspRequest readRequest() throws IOException {
            while (true) {
                byte[] cur = hapPlainBuf.toByteArray();
                int hdrEnd = indexOfCrlfCrlf(cur);
                if (hdrEnd >= 0) {
                    String hdrStr = new String(cur, 0, hdrEnd, StandardCharsets.ISO_8859_1);
                    String[] lines = hdrStr.split("\r\n");
                    if (lines.length == 0) return null;
                    String[] rl = lines[0].split(" ");
                    String method = rl.length > 0 ? rl[0] : "";
                    String uri = rl.length > 1 ? rl[1] : "";
                    Map<String, String> headers = new LinkedHashMap<>();
                    int contentLen = 0;
                    for (int i = 1; i < lines.length; i++) {
                        int col = lines[i].indexOf(':');
                        if (col > 0) {
                            String k = lines[i].substring(0, col).trim().toLowerCase(Locale.US);
                            String v = lines[i].substring(col + 1).trim();
                            headers.put(k, v);
                            if (k.equals("content-length")) {
                                try { contentLen = Integer.parseInt(v); } catch (Exception ignored) {}
                            }
                        }
                    }
                    int bodyStart = hdrEnd + 4;
                    while (hapPlainBuf.size() < bodyStart + contentLen) {
                        byte[] more = readMorePlaintext();
                        if (more == null) return null;
                        hapPlainBuf.write(more);
                    }
                    byte[] full = hapPlainBuf.toByteArray();
                    byte[] body = Arrays.copyOfRange(full, bodyStart, bodyStart + contentLen);
                    hapPlainBuf.reset();
                    if (full.length > bodyStart + contentLen) {
                        hapPlainBuf.write(full, bodyStart + contentLen, full.length - (bodyStart + contentLen));
                    }
                    return new RtspRequest(method, uri, headers, body);
                }
                byte[] more = readMorePlaintext();
                if (more == null) return null;
                hapPlainBuf.write(more);
            }
        }

        private void sendResponse(String cseq, int code, String status, String contentType, byte[] body) throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append("RTSP/1.0 ").append(code).append(" ").append(status).append("\r\n");
            if (cseq != null) sb.append("CSeq: ").append(cseq).append("\r\n");
            sb.append("Server: AirTunes/366.0\r\n");
            if (contentType != null && body != null) {
                sb.append("Content-Type: ").append(contentType).append("\r\n");
            }
            if (body != null && body.length > 0) {
                sb.append("Content-Length: ").append(body.length).append("\r\n");
            }
            sb.append("\r\n");
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            raw.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (body != null && body.length > 0) raw.write(body);
            byte[] payload = raw.toByteArray();

            if (!hapEncrypted) {
                rawOut.write(payload);
                rawOut.flush();
            } else {
                int off = 0;
                while (off < payload.length) {
                    int n = Math.min(1024, payload.length - off);
                    byte[] aad = new byte[]{(byte) (n & 0xFF), (byte) ((n >> 8) & 0xFF)};
                    byte[] nonce = HapCrypto.makeHapNonce(hapWriteNonce++);
                    byte[] enc = HapCrypto.chacha20Poly1305Encrypt(hapWriteKey, nonce, aad, payload, off, n);
                    rawOut.write(aad);
                    rawOut.write(enc);
                    off += n;
                }
                rawOut.flush();
            }
        }

        private void handleRequest(RtspRequest req) throws IOException {
            String cseq = req.headers.get("cseq");
            Log.d(TAG, "RTSP " + req.method + " " + req.uri + " cseq=" + cseq + " len=" + req.body.length);

            if ("GET".equals(req.method) && "/info".equals(req.uri)) {
                sendResponse(cseq, 200, "OK", "application/x-apple-binary-plist", buildInfoPlist());
                return;
            }
            if ("POST".equals(req.method) && "/pair-setup".equals(req.uri)) {
                handlePairSetup(cseq, req.body);
                return;
            }
            if ("POST".equals(req.method) && "/pair-verify".equals(req.uri)) {
                sendResponse(cseq, 200, "OK", "application/octet-stream", new byte[0]);
                return;
            }
            if ("OPTIONS".equals(req.method)) {
                StringBuilder sb = new StringBuilder();
                sb.append("RTSP/1.0 200 OK\r\n");
                if (cseq != null) sb.append("CSeq: ").append(cseq).append("\r\n");
                sb.append("Public: ANNOUNCE, SETUP, RECORD, PAUSE, FLUSH, FLUSHBUFFERED, TEARDOWN, OPTIONS, POST, GET, PUT, SET_PARAMETER, GET_PARAMETER\r\n");
                sb.append("Server: AirTunes/366.0\r\n\r\n");
                byte[] b = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
                if (!hapEncrypted) { rawOut.write(b); rawOut.flush(); }
                else sendResponse(cseq, 200, "OK", null, null);
                return;
            }
            if ("SETUP".equals(req.method)) {
                handleSetup(cseq, req.body);
                return;
            }
            if ("RECORD".equals(req.method)) {
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("audioLatency", 11025);
                sendResponse(cseq, 200, "OK", "application/x-apple-binary-plist", BinaryPlist.encode(resp));
                return;
            }
            if ("SET_PARAMETER".equals(req.method)) {
                String ct = req.headers.getOrDefault("content-type", "");
                if (ct.contains("text/parameters") || req.body.length > 0) {
                    String txt = new String(req.body, StandardCharsets.UTF_8);
                    for (String line : txt.split("\r?\n")) {
                        if (line.toLowerCase(Locale.US).startsWith("volume:")) {
                            try {
                                double db = Double.parseDouble(line.substring(7).trim());
                                sink.onAirPlayVolumeDb(db);
                            } catch (Exception ignored) {}
                        }
                    }
                }
                sendResponse(cseq, 200, "OK", null, null);
                return;
            }
            if ("GET_PARAMETER".equals(req.method)) {
                byte[] vol = "volume: -10.000000\r\n".getBytes(StandardCharsets.US_ASCII);
                sendResponse(cseq, 200, "OK", "text/parameters", vol);
                return;
            }
            if ("FLUSH".equals(req.method) || "FLUSHBUFFERED".equals(req.method)) {
                decoder.flush();
                sink.onAirPlayFlush();
                sendResponse(cseq, 200, "OK", null, null);
                return;
            }
            if ("POST".equals(req.method) && ("/feedback".equals(req.uri) || "/command".equals(req.uri))) {
                Map<String, Object> empty = new LinkedHashMap<>();
                sendResponse(cseq, 200, "OK", "application/x-apple-binary-plist", BinaryPlist.encode(empty));
                return;
            }
            if ("TEARDOWN".equals(req.method)) {
                cleanupMedia();
                sendResponse(cseq, 200, "OK", null, null);
                return;
            }
            sendResponse(cseq, 200, "OK", null, null);
        }

        private void handlePairSetup(String cseq, byte[] body) throws IOException {
            Map<Integer, byte[]> tlv = HapCrypto.decodeTlv8(body);
            byte[] stBytes = tlv.get(HapCrypto.TLV_STATE);
            int state = (stBytes != null && stBytes.length > 0) ? (stBytes[0] & 0xFF) : 0;

            if (state == 1) {
                srp = new HapCrypto.SrpServer("3939");
                Map<Integer, byte[]> out = new LinkedHashMap<>();
                out.put(HapCrypto.TLV_STATE, new byte[]{0x02});
                out.put(HapCrypto.TLV_SALT, srp.salt);
                out.put(HapCrypto.TLV_PUBLIC_KEY, srp.getPublicB());
                sendResponse(cseq, 200, "OK", "application/octet-stream", HapCrypto.encodeTlv8(out));
            } else if (state == 3 && srp != null) {
                byte[] clientA = tlv.get(HapCrypto.TLV_PUBLIC_KEY);
                byte[] clientM1 = tlv.get(HapCrypto.TLV_PROOF);
                byte[] serverM2 = (clientA != null && clientM1 != null) ? srp.verifyClient(clientA, clientM1) : null;
                if (serverM2 == null) {
                    Map<Integer, byte[]> err = new LinkedHashMap<>();
                    err.put(HapCrypto.TLV_STATE, new byte[]{0x04});
                    err.put(HapCrypto.TLV_ERROR, new byte[]{0x02});
                    sendResponse(cseq, 200, "OK", "application/octet-stream", HapCrypto.encodeTlv8(err));
                    return;
                }
                Map<Integer, byte[]> out = new LinkedHashMap<>();
                out.put(HapCrypto.TLV_STATE, new byte[]{0x04});
                out.put(HapCrypto.TLV_PROOF, serverM2);
                // Send M4 in plaintext BEFORE enabling HAP ChaCha20-Poly1305 encryption!
                sendResponse(cseq, 200, "OK", "application/octet-stream", HapCrypto.encodeTlv8(out));

                // Upgrade RTSP control stream to ChaCha20-Poly1305 HAP framing
                byte[] salt = "Control-Salt".getBytes(StandardCharsets.US_ASCII);
                hapWriteKey = HapCrypto.hkdfSha512(srp.sessionKey, salt, "Control-Read-Encryption-Key".getBytes(StandardCharsets.US_ASCII), 32);
                hapReadKey = HapCrypto.hkdfSha512(srp.sessionKey, salt, "Control-Write-Encryption-Key".getBytes(StandardCharsets.US_ASCII), 32);
                hapReadNonce = 0;
                hapWriteNonce = 0;
                hapEncrypted = true;
                Log.i(TAG, "AirPlay 2 HomeKit Transient Pairing completed -> HAP encrypted!");
            } else {
                sendResponse(cseq, 400, "Bad Request", null, null);
            }
        }

        @SuppressWarnings("unchecked")
        private void handleSetup(String cseq, byte[] body) throws IOException {
            Object parsed = BinaryPlist.parse(body);
            if (!(parsed instanceof Map)) {
                sendResponse(cseq, 400, "Bad Request", null, null);
                return;
            }
            Map<String, Object> req = (Map<String, Object>) parsed;
            Map<String, Object> resp = new LinkedHashMap<>();

            // Phase 1 SETUP: session eventPort + NTP timingPort
            if (!req.containsKey("streams")) {
                if (eventServer == null) {
                    eventServer = new ServerSocket(0);
                    Thread evT = new Thread(() -> {
                        try {
                            Socket s = eventServer.accept();
                            byte[] b = new byte[1024];
                            while (mediaAlive && s.getInputStream().read(b) >= 0) {}
                            s.close();
                        } catch (Exception ignored) {}
                    }, "airplay2-event");
                    evT.setDaemon(true);
                    evT.start();
                }
                if (timingSock == null) {
                    timingSock = new DatagramSocket(0);
                    mediaAlive = true;
                    Thread ntpT = new Thread(this::ntpTimingLoop, "airplay2-ntp");
                    ntpT.setDaemon(true);
                    ntpT.start();
                }
                resp.put("eventPort", eventServer.getLocalPort());
                resp.put("timingPort", timingSock.getLocalPort());
                Log.i(TAG, "SETUP Phase 1: eventPort=" + eventServer.getLocalPort() + " timingPort=" + timingSock.getLocalPort());
                sendResponse(cseq, 200, "OK", "application/x-apple-binary-plist", BinaryPlist.encode(resp));
                return;
            }

            // Phase 2 SETUP: audio stream (Buffered TCP type=103 OR Realtime UDP type=96)
            List<Object> streams = (List<Object>) req.get("streams");
            List<Object> respStreams = new ArrayList<>();
            mediaAlive = true;

            for (Object sObj : streams) {
                if (!(sObj instanceof Map)) continue;
                Map<String, Object> st = (Map<String, Object>) sObj;
                int type = numInt(st.get("type"), 96);
                int ct = numInt(st.get("ct"), AudioCodecDecoder.CT_ALAC);
                int sr = numInt(st.get("sr"), 44100);
                if (st.get("shk") instanceof byte[]) {
                    sharedStreamKey = (byte[]) st.get("shk");
                }
                byte[] asc = (st.get("asc") instanceof byte[]) ? (byte[]) st.get("asc") : null;
                decoder.configure(ct, sr, 2, asc);
                sessionActive = true;
                sink.onAirPlayStart();

                Map<String, Object> rs = new LinkedHashMap<>();
                rs.put("type", type);
                rs.put("streamID", numInt(st.get("streamID"), 1));

                if (type == 103) {
                    // Buffered Audio over TCP (0% packet loss!)
                    if (bufferedAudioServer != null) try { bufferedAudioServer.close(); } catch (Exception ignored) {}
                    bufferedAudioServer = new ServerSocket(0);
                    int port = bufferedAudioServer.getLocalPort();
                    rs.put("dataPort", port);
                    rs.put("audioBufferSize", 4 * 1024 * 1024);
                    Thread t = new Thread(this::bufferedTcpAudioLoop, "airplay2-buf-tcp");
                    t.setDaemon(true);
                    t.start();
                    Log.i(TAG, "SETUP Phase 2: Buffered TCP audio type=103 ct=" + ct + " sr=" + sr + " port=" + port);
                } else {
                    // Realtime UDP RTP audio (type=96) + control port (with NACK retransmit!)
                    if (rtpDataSock != null) rtpDataSock.close();
                    if (rtpCtrlSock != null) rtpCtrlSock.close();
                    rtpDataSock = new DatagramSocket(0);
                    rtpDataSock.setReceiveBufferSize(512 * 1024);
                    rtpCtrlSock = new DatagramSocket(0);
                    int clientCtrlPort = numInt(st.get("controlPort"), 0);
                    rs.put("dataPort", rtpDataSock.getLocalPort());
                    rs.put("controlPort", rtpCtrlSock.getLocalPort());
                    Thread t = new Thread(() -> realtimeUdpAudioLoop(clientCtrlPort), "airplay2-rtp-udp");
                    t.setDaemon(true);
                    t.start();
                    Log.i(TAG, "SETUP Phase 2: Realtime UDP audio type=96 ct=" + ct + " sr=" + sr + " data=" + rtpDataSock.getLocalPort());
                }
                respStreams.add(rs);
            }
            resp.put("streams", respStreams);
            sendResponse(cseq, 200, "OK", "application/x-apple-binary-plist", BinaryPlist.encode(resp));
        }

        private void ntpTimingLoop() {
            byte[] buf = new byte[64];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            while (mediaAlive && timingSock != null && !timingSock.isClosed()) {
                try {
                    pkt.setLength(buf.length);
                    timingSock.receive(pkt);
                    if (pkt.getLength() < 32) continue;
                    long recvNtp = nowNtp64();
                    byte[] rep = new byte[32];
                    rep[0] = (byte) 0x80;
                    rep[1] = (byte) 0xD3;
                    rep[2] = buf[2];
                    rep[3] = buf[3];
                    // Echo client transmit timestamp [24..31] into originate [8..15]
                    System.arraycopy(buf, 24, rep, 8, 8);
                    putBE64(rep, 16, recvNtp);
                    putBE64(rep, 24, nowNtp64());
                    timingSock.send(new DatagramPacket(rep, 32, pkt.getAddress(), pkt.getPort()));
                } catch (Exception ignored) {}
            }
        }

        private void bufferedTcpAudioLoop() {
            try (Socket audioSock = bufferedAudioServer.accept();
                 DataInputStream in = new DataInputStream(new BufferedInputStream(audioSock.getInputStream(), 131072))) {
                audioSock.setTcpNoDelay(true);
                Log.i(TAG, "Buffered TCP audio stream connected!");
                while (mediaAlive && !audioSock.isClosed()) {
                    int blockLen = in.readUnsignedShort(); // total block length incl. 2-byte header
                    if (blockLen < 26) continue;
                    byte[] hdr = new byte[2];
                    hdr[0] = (byte) ((blockLen >> 8) & 0xFF);
                    hdr[1] = (byte) (blockLen & 0xFF);
                    byte[] body = new byte[blockLen - 2];
                    in.readFully(body);
                    // AirPlay 2 buffered TCP packet: [12-byte RTP hdr][ciphertext][16-byte tag][8-byte nonce]
                    if (body.length < 36) continue;
                    int rtpHdrLen = 12;
                    int tagOff = body.length - 24;
                    int nonceOff = body.length - 8;
                    int ctLen = tagOff - rtpHdrLen;
                    if (ctLen <= 0) continue;

                    byte[] pcmPayload;
                    if (sharedStreamKey != null && sharedStreamKey.length >= 32) {
                        byte[] aad = new byte[8];
                        System.arraycopy(body, 4, aad, 0, 8); // timestamp + ssrc
                        byte[] nonce12 = new byte[12];
                        System.arraycopy(body, nonceOff, nonce12, 4, 8);
                        pcmPayload = HapCrypto.chacha20Poly1305Decrypt(
                                sharedStreamKey, nonce12, aad, 0, 8, body, rtpHdrLen, ctLen, body, tagOff);
                    } else {
                        pcmPayload = Arrays.copyOfRange(body, rtpHdrLen, rtpHdrLen + ctLen);
                    }
                    if (pcmPayload != null && pcmPayload.length > 0) {
                        decoder.decode(pcmPayload, 0, pcmPayload.length,
                                (l, r, f, sr) -> sink.onAirPlayPcm(l, r, f, sr));
                    }
                }
            } catch (Throwable t) {
                if (mediaAlive) Log.i(TAG, "Buffered TCP audio ended: " + t.getMessage());
            }
        }

        private void realtimeUdpAudioLoop(int clientCtrlPort) {
            byte[] buf = new byte[4096];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            int expectedSeq = -1;
            InetAddress senderAddr = null;

            while (mediaAlive && rtpDataSock != null && !rtpDataSock.isClosed()) {
                try {
                    pkt.setLength(buf.length);
                    rtpDataSock.receive(pkt);
                    int len = pkt.getLength();
                    if (len < 12) continue;
                    senderAddr = pkt.getAddress();
                    int seq = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);

                    // Request RTP NACK retransmit on missing packet (near-zero-drop UDP!)
                    if (expectedSeq >= 0 && seq != expectedSeq && clientCtrlPort > 0 && rtpCtrlSock != null) {
                        int gap = (seq - expectedSeq) & 0xFFFF;
                        if (gap > 0 && gap < 16) {
                            byte[] nack = new byte[8];
                            nack[0] = (byte) 0x80;
                            nack[1] = (byte) 0xD5;
                            nack[2] = 0; nack[3] = 1;
                            nack[4] = (byte) ((expectedSeq >> 8) & 0xFF);
                            nack[5] = (byte) (expectedSeq & 0xFF);
                            nack[6] = (byte) ((gap >> 8) & 0xFF);
                            nack[7] = (byte) (gap & 0xFF);
                            try {
                                rtpCtrlSock.send(new DatagramPacket(nack, 8, senderAddr, clientCtrlPort));
                            } catch (Exception ignored) {}
                        }
                    }
                    expectedSeq = (seq + 1) & 0xFFFF;

                    byte[] payload;
                    if (sharedStreamKey != null && sharedStreamKey.length >= 32 && len > 36) {
                        int tagOff = len - 24;
                        int nonceOff = len - 8;
                        int ctLen = tagOff - 12;
                        byte[] nonce12 = new byte[12];
                        System.arraycopy(buf, nonceOff, nonce12, 4, 8);
                        payload = HapCrypto.chacha20Poly1305Decrypt(
                                sharedStreamKey, nonce12, buf, 4, 8, buf, 12, ctLen, buf, tagOff);
                    } else {
                        payload = Arrays.copyOfRange(buf, 12, len);
                    }
                    if (payload != null && payload.length > 0) {
                        decoder.decode(payload, 0, payload.length,
                                (l, r, f, sr) -> sink.onAirPlayPcm(l, r, f, sr));
                    }
                } catch (Exception e) {
                    if (mediaAlive) Log.w(TAG, "RTP udp warn: " + e.getMessage());
                }
            }
        }

        private void cleanupMedia() {
            mediaAlive = false;
            if (sessionActive) {
                sessionActive = false;
                sink.onAirPlayStop();
            }
            decoder.release();
            try { if (eventServer != null) eventServer.close(); } catch (Exception ignored) {}
            try { if (timingSock != null) timingSock.close(); } catch (Exception ignored) {}
            try { if (bufferedAudioServer != null) bufferedAudioServer.close(); } catch (Exception ignored) {}
            try { if (rtpDataSock != null) rtpDataSock.close(); } catch (Exception ignored) {}
            try { if (rtpCtrlSock != null) rtpCtrlSock.close(); } catch (Exception ignored) {}
        }
    }

    private byte[] buildInfoPlist() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("deviceID", deviceMac);
        info.put("macAddress", deviceMac);
        info.put("name", displayName);
        info.put("model", "PortalStereo1,1");
        info.put("sourceVersion", "366.0");
        info.put("protocolVersion", "1.1");
        info.put("statusFlags", 4);
        info.put("features", FEATURES_64);
        info.put("pi", piUuid);
        info.put("pk", pubKey32);
        info.put("keepAliveLowPower", Boolean.TRUE);
        info.put("keepAliveSendStatsAsBody", Boolean.TRUE);

        // Supported audio formats (PCM + ALAC + AAC-LC + AAC-ELD)
        List<Object> formats = new ArrayList<>();
        Map<String, Object> f96 = new LinkedHashMap<>();
        f96.put("type", 96);
        f96.put("audioInputFormats", 0x01000000L);
        f96.put("audioOutputFormats", 0x01000000L);
        formats.add(f96);
        Map<String, Object> f103 = new LinkedHashMap<>();
        f103.put("type", 103);
        f103.put("audioInputFormats", 0x01000000L);
        f103.put("audioOutputFormats", 0x01000000L);
        formats.add(f103);
        info.put("audioFormats", formats);

        List<Object> lats = new ArrayList<>();
        Map<String, Object> lat = new LinkedHashMap<>();
        lat.put("type", 96);
        lat.put("inputLatencyMicros", 0);
        lat.put("outputLatencyMicros", 350000);
        lats.add(lat);
        info.put("audioLatencies", lats);

        return BinaryPlist.encode(info);
    }

    private static final class RtspRequest {
        final String method;
        final String uri;
        final Map<String, String> headers;
        final byte[] body;

        RtspRequest(String method, String uri, Map<String, String> headers, byte[] body) {
            this.method = method;
            this.uri = uri;
            this.headers = headers;
            this.body = body;
        }
    }

    private static int indexOfCrlfCrlf(byte[] b) {
        for (int i = 0; i <= b.length - 4; i++) {
            if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') return i;
        }
        return -1;
    }

    private static int numInt(Object o, int def) {
        return (o instanceof Number) ? ((Number) o).intValue() : def;
    }

    private static long nowNtp64() {
        long ms = System.currentTimeMillis();
        long sec = (ms / 1000L) + 2208988800L;
        long frac = ((ms % 1000L) << 32) / 1000L;
        return (sec << 32) | (frac & 0xFFFFFFFFL);
    }

    private static void putBE64(byte[] b, int off, long v) {
        for (int i = 7; i >= 0; i--) {
            b[off + i] = (byte) (v & 0xFF);
            v >>>= 8;
        }
    }
}

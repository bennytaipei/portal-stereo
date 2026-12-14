package app.portal.stereo;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.List;

/**
 * Pure-Java RFC 6762 Multicast DNS responder for AirPlay 2 (_airplay._tcp & _raop._tcp).
 * Works directly on Android 10 Meta Portals even when Android's mdnsd daemon is absent.
 */
final class MdnsResponder {
    private static final String TAG = "PortalAirPlayMdns";
    private static final String MDNS_GROUP = "224.0.0.251";
    private static final int MDNS_PORT = 5353;

    private static final int TYPE_A = 1;
    private static final int TYPE_PTR = 12;
    private static final int TYPE_TXT = 16;
    private static final int TYPE_SRV = 33;
    private static final int CLASS_IN = 1;
    private static final int CLASS_IN_FLUSH = 0x8001;

    private final String displayName;
    private final String hostLabel;
    private final String macNoColon;
    private final int rtspPort;
    private final List<String> airplayTxt;
    private final List<String> raopTxt;

    private MulticastSocket sock;
    private volatile boolean running = false;
    private Thread recvThread;
    private Thread announceThread;

    MdnsResponder(String displayName, String hostLabel, String macNoColon, int rtspPort,
                  List<String> airplayTxt, List<String> raopTxt) {
        this.displayName = displayName;
        this.hostLabel = hostLabel;
        this.macNoColon = macNoColon;
        this.rtspPort = rtspPort;
        this.airplayTxt = airplayTxt;
        this.raopTxt = raopTxt;
    }

    synchronized void start() {
        if (running) return;
        try {
            sock = new MulticastSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(MDNS_PORT));
            sock.setTimeToLive(255);
            InetAddress group = InetAddress.getByName(MDNS_GROUP);
            NetworkInterface wifi = findWifiInterface();
            if (wifi != null) {
                try { sock.setNetworkInterface(wifi); } catch (Exception ignored) {}
                sock.joinGroup(new InetSocketAddress(group, MDNS_PORT), wifi);
            } else {
                sock.joinGroup(group);
            }
            running = true;

            recvThread = new Thread(this::recvLoop, "airplay-mdns-rx");
            recvThread.setDaemon(true);
            recvThread.start();

            announceThread = new Thread(this::announceLoop, "airplay-mdns-tx");
            announceThread.setDaemon(true);
            announceThread.start();

            Log.i(TAG, "mDNS responder advertising '" + displayName + "' on :" + rtspPort);
        } catch (Throwable t) {
            Log.e(TAG, "mDNS start failed: " + t);
            stop();
        }
    }

    synchronized void stop() {
        running = false;
        if (sock != null) {
            try { sendAnnouncement(0); } catch (Exception ignored) {}
            try { sock.close(); } catch (Exception ignored) {}
            sock = null;
        }
    }

    private void announceLoop() {
        // Rapid initial announcements per RFC 6762, then periodic refresh every 20s
        int[] delaysMs = { 200, 1000, 2000, 5000 };
        for (int d : delaysMs) {
            if (!running) return;
            sendAnnouncement(120);
            try { Thread.sleep(d); } catch (InterruptedException ignored) {}
        }
        while (running) {
            sendAnnouncement(120);
            try { Thread.sleep(20_000); } catch (InterruptedException ignored) {}
        }
    }

    private void recvLoop() {
        byte[] buf = new byte[4096];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        long lastReplyMs = 0;

        while (running) {
            try {
                pkt.setLength(buf.length);
                sock.receive(pkt);
                int len = pkt.getLength();
                if (len < 12) continue;
                int flags = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
                if ((flags & 0x8000) != 0) continue; // ignore responses
                int qdCount = ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF);
                if (qdCount <= 0) continue;

                // Quick scan of query payload for _airplay, _raop, _dns-sd, or our host name
                String ascii = new String(buf, 12, len - 12, StandardCharsets.ISO_8859_1).toLowerCase();
                if (ascii.contains("_airplay") || ascii.contains("_raop")
                        || ascii.contains("_dns-sd") || ascii.contains(hostLabel.toLowerCase())
                        || ascii.contains(displayName.toLowerCase())) {
                    long now = System.currentTimeMillis();
                    if (now - lastReplyMs > 250) {
                        lastReplyMs = now;
                        sendAnnouncement(120);
                    }
                }
            } catch (Exception e) {
                if (running) Log.w(TAG, "mDNS recv warn: " + e.getMessage());
            }
        }
    }

    private void sendAnnouncement(int ttl) {
        MulticastSocket s = sock;
        if (s == null || s.isClosed()) return;
        byte[] ip4 = getLocalIpv4();
        if (ip4 == null) return;

        try {
            String hostFqdn = hostLabel + ".local.";
            String apType = "_airplay._tcp.local.";
            String apInst = displayName + "." + apType;
            String raopType = "_raop._tcp.local.";
            String raopInst = macNoColon + "@" + displayName + "." + raopType;
            String dnsSd = "_services._dns-sd._udp.local.";

            ByteArrayOutputStream out = new ByteArrayOutputStream(1400);
            // DNS Header: ID=0, Flags=0x8400 (Response + Authoritative), QD=0, AN=9, NS=0, AR=0
            writeU16(out, 0);
            writeU16(out, 0x8400);
            writeU16(out, 0);
            writeU16(out, 9);
            writeU16(out, 0);
            writeU16(out, 0);

            // 1) _services._dns-sd._udp.local PTR -> _airplay._tcp.local
            writePtr(out, dnsSd, apType, ttl);
            // 2) _services._dns-sd._udp.local PTR -> _raop._tcp.local
            writePtr(out, dnsSd, raopType, ttl);
            // 3) _airplay._tcp.local PTR -> Portal Stereo._airplay._tcp.local
            writePtr(out, apType, apInst, ttl);
            // 4) _raop._tcp.local PTR -> MAC@Portal Stereo._raop._tcp.local
            writePtr(out, raopType, raopInst, ttl);
            // 5) AirPlay SRV
            writeSrv(out, apInst, hostFqdn, rtspPort, ttl);
            // 6) AirPlay TXT
            writeTxt(out, apInst, airplayTxt, ttl);
            // 7) RAOP SRV
            writeSrv(out, raopInst, hostFqdn, rtspPort, ttl);
            // 8) RAOP TXT
            writeTxt(out, raopInst, raopTxt, ttl);
            // 9) Host A record
            writeA(out, hostFqdn, ip4, ttl);

            byte[] data = out.toByteArray();
            InetAddress group = InetAddress.getByName(MDNS_GROUP);
            s.send(new DatagramPacket(data, data.length, group, MDNS_PORT));
        } catch (Throwable t) {
            if (running) Log.w(TAG, "mDNS announce warn: " + t.getMessage());
        }
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeName(ByteArrayOutputStream out, String fqdn) {
        String s = fqdn.endsWith(".") ? fqdn.substring(0, fqdn.length() - 1) : fqdn;
        for (String label : s.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.UTF_8);
            out.write(b.length & 0x3F);
            out.write(b, 0, b.length);
        }
        out.write(0);
    }

    private static void writePtr(ByteArrayOutputStream out, String owner, String target, int ttl) {
        writeName(out, owner);
        writeU16(out, TYPE_PTR);
        writeU16(out, CLASS_IN);
        writeU32(out, ttl);
        ByteArrayOutputStream rd = new ByteArrayOutputStream();
        writeName(rd, target);
        byte[] r = rd.toByteArray();
        writeU16(out, r.length);
        out.write(r, 0, r.length);
    }

    private static void writeSrv(ByteArrayOutputStream out, String owner, String target, int port, int ttl) {
        writeName(out, owner);
        writeU16(out, TYPE_SRV);
        writeU16(out, CLASS_IN_FLUSH);
        writeU32(out, ttl);
        ByteArrayOutputStream rd = new ByteArrayOutputStream();
        writeU16(rd, 0); // priority
        writeU16(rd, 0); // weight
        writeU16(rd, port);
        writeName(rd, target);
        byte[] r = rd.toByteArray();
        writeU16(out, r.length);
        out.write(r, 0, r.length);
    }

    private static void writeTxt(ByteArrayOutputStream out, String owner, List<String> entries, int ttl) {
        writeName(out, owner);
        writeU16(out, TYPE_TXT);
        writeU16(out, CLASS_IN_FLUSH);
        writeU32(out, ttl);
        ByteArrayOutputStream rd = new ByteArrayOutputStream();
        for (String kv : entries) {
            byte[] b = kv.getBytes(StandardCharsets.UTF_8);
            if (b.length <= 255) {
                rd.write(b.length);
                rd.write(b, 0, b.length);
            }
        }
        byte[] r = rd.toByteArray();
        writeU16(out, r.length);
        out.write(r, 0, r.length);
    }

    private static void writeA(ByteArrayOutputStream out, String owner, byte[] ip4, int ttl) {
        writeName(out, owner);
        writeU16(out, TYPE_A);
        writeU16(out, CLASS_IN_FLUSH);
        writeU32(out, ttl);
        writeU16(out, 4);
        out.write(ip4, 0, 4);
    }

    static NetworkInterface findWifiInterface() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                if (name.startsWith("wlan") || name.startsWith("eth")) {
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        if (addrs.nextElement() instanceof Inet4Address) return ni;
                    }
                }
            }
        } catch (IOException ignored) {}
        return null;
    }

    static byte[] getLocalIpv4() {
        try {
            NetworkInterface wifi = findWifiInterface();
            if (wifi != null) {
                Enumeration<InetAddress> addrs = wifi.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getAddress();
                    }
                }
            }
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }
}

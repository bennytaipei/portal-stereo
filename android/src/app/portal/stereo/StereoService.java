package app.portal.stereo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dual-transport ultra-reliable Portal Stereo receiver service:
 * 1) USB TCP tunnel (ServerSocket on :49823 forwarded via ADB) -> 0.000% packet loss, <1ms RTT!
 * 2) Staggered 2x-FEC Wi-Fi UDP (:49821) -> seamless wireless backup if USB is ever unplugged!
 * Both paths feed the exact same deduplicated frame-indexed jitter buffer.
 */
public final class StereoService extends Service {
    private static final String TAG = "PortalStereoSvc";
    private static final String CHANNEL_ID = "portal_stereo_bg";
    private static final String PREFS = "portal_stereo_prefs";

    static final int MAGIC = 0x50535452; // "PSTR"
    static final int PORT_LOCAL_UDP = 49821;
    static final int PORT_LOCAL_TCP = 49823;
    static final int PORT_SERVER_DEFAULT = 49820;

    static final byte TYPE_BEACON = 0x01;
    static final byte TYPE_HELLO = 0x02;
    static final byte TYPE_SYNC_REQ = 0x03;
    static final byte TYPE_SYNC_REP = 0x04;
    static final byte TYPE_AUDIO = 0x05;        // Legacy Float32 single block
    static final byte TYPE_CONFIG = 0x06;
    static final byte TYPE_VOL_EVENT = 0x07;
    static final byte TYPE_AUDIO_FEC16 = 0x08;  // Normalized Int16 primary block + optional staggered redundant block
    static final byte TYPE_MIC_AUDIO = 0x09;    // 48 kHz mono Int16 LE mic block from Portal -> Mac over USB TCP

    private final ClockSync clockSync = new ClockSync();
    private SyncAudioPlayer.ClockProvider macClockProvider;
    private SyncAudioPlayer.ClockProvider peerClockProvider;
    private SyncAudioPlayer player;
    private MicCapturer micCapturer;
    private volatile MicCapturer.PacketSink activeTcpMicSink = null;
    private volatile boolean micEnabled = true;
    private PeerRelay peerRelay;
    private volatile long lastMacAudioMs = 0;
    private AudioManager audioManager;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;

    private DatagramSocket udpSocket;
    private ServerSocket tcpServer;
    private volatile boolean running = false;
    private volatile boolean usbTcpConnected = false;

    private volatile String deviceId = "portal";
    private volatile InetAddress serverAddr = null;
    private volatile int serverPort = PORT_SERVER_DEFAULT;
    private volatile int assignedRole = 0; // 1=L, 2=R, 3=BOTH
    private volatile boolean syncPortalButtons = true;
    private volatile int lastAppliedConfigSeq = -1;

    private volatile int lastObservedVol = -1;
    private volatile long suppressVolReportUntilMs = 0L;
    private final AtomicInteger syncSeq = new AtomicInteger(1);
    private final AtomicInteger volSeq = new AtomicInteger(1);

    private BroadcastReceiver volReceiver;
    static volatile StereoService instance;
    static volatile String statusLine = "Starting...";

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        macClockProvider = SyncAudioPlayer.wrapClockSync(clockSync);
        player = new SyncAudioPlayer(clockSync);
        micCapturer = new MicCapturer(this, clockSync);

        peerRelay = new PeerRelay(this, new PeerRelay.Callbacks() {
            @Override
            public boolean isMacStudioStreaming() {
                return (System.currentTimeMillis() - lastMacAudioMs) < 3500L;
            }

            @Override
            public void onPeerAudioBlock(int streamId, long frameIdx, long playMasterNs, float[] mono240, boolean isMasterLocal) {
                player.setClockProvider(isMasterLocal ? SyncAudioPlayer.LOCAL_MASTER_CLOCK : peerClockProvider);
                player.enqueueBlock(streamId, frameIdx, playMasterNs, 1.0f, mono240, SyncAudioPlayer.BLOCK_FRAMES, false);
            }

            @Override
            public void onPeerVolumeSync(int vol) {
                applyRemoteVolume(vol);
            }

            @Override
            public int getLocalMusicVol() {
                return getMusicVol();
            }
        });
        peerClockProvider = SyncAudioPlayer.wrapClockSync(peerRelay.peerClockSync);

        // Open-box zero-bound ID: use auto-generated persistent nodeId unless explicitly overridden
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        String savedId = sp.getString("device_id", null);
        if (savedId == null || savedId.isEmpty()) {
            savedId = "portal-" + peerRelay.getNodeId();
            sp.edit().putString("device_id", savedId).apply();
        }
        deviceId = savedId;

        String savedIp = sp.getString("server_ip", null);
        if (savedIp != null && !savedIp.isEmpty()) {
            try {
                serverAddr = InetAddress.getByName(savedIp);
            } catch (Exception ignored) {}
        }

        lastObservedVol = getMusicVol();
        try {
            if (audioManager != null) {
                int maxAlarm = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM);
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxAlarm, 0);
                Log.i(TAG, "Set STREAM_ALARM headroom -> " + maxAlarm + "/" + maxAlarm + " (0 dB)");
            }
        } catch (Throwable t) {
            Log.w(TAG, "STREAM_ALARM headroom warning: " + t);
        }

        startForegroundNotification();
        acquireLocks();
        registerVolumeReceiver();
        startNetworking();
        player.start();
        peerRelay.start();
        Log.i(TAG, "Portal Stereo service created (open-box): deviceId=" + deviceId + " nodeId=" + peerRelay.getNodeId()
                + " vol=" + lastObservedVol + "/" + getMusicMaxVol());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            if ("SWAP_LR".equals(intent.getAction()) && peerRelay != null) {
                peerRelay.toggleSwapLeftRight();
            } else if ("TEST_CHIME".equals(intent.getAction()) && peerRelay != null) {
                peerRelay.playStandaloneTestChime();
            }
            String extraId = intent.getStringExtra("device_id");
            if (extraId != null && !extraId.isEmpty()) {
                deviceId = extraId;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("device_id", extraId).apply();
                Log.i(TAG, "Updated device_id=" + deviceId);
            }
            String extraHost = intent.getStringExtra("server_ip");
            if (extraHost != null && !extraHost.isEmpty()) {
                try {
                    serverAddr = InetAddress.getByName(extraHost);
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("server_ip", extraHost).apply();
                    clockSync.reset();
                    Log.i(TAG, "Updated server_ip=" + extraHost);
                } catch (Exception e) {
                    Log.w(TAG, "Invalid server_ip: " + extraHost);
                }
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (volReceiver != null) {
            try { unregisterReceiver(volReceiver); } catch (Exception ignored) {}
            volReceiver = null;
        }
        if (peerRelay != null) peerRelay.stop();
        if (player != null) player.stop();
        instance = null;
        if (udpSocket != null) { try { udpSocket.close(); } catch (Exception ignored) {} }
        if (tcpServer != null) { try { tcpServer.close(); } catch (Exception ignored) {} }
        releaseLocks();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startForegroundNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Portal Stereo Speaker", NotificationManager.IMPORTANCE_MIN);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder nb = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = nb
                .setContentTitle("Portal Stereo")
                .setContentText("Synced stereo speaker active")
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1042, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST);
        } else {
            startForeground(1042, n);
        }
    }

    private void acquireLocks() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "portalstereo:wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();

                multicastLock = wm.createMulticastLock("portalstereo:mcast");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "portalstereo:cpu");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Lock acquire warning: " + t);
        }
    }

    private void releaseLocks() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
        try { if (multicastLock != null && multicastLock.isHeld()) multicastLock.release(); } catch (Exception ignored) {}
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
    }

    private void registerVolumeReceiver() {
        volReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                if (stream == AudioManager.STREAM_MUSIC || stream == -1) {
                    checkAndReportLocalVolumeChange();
                }
            }
        };
        try {
            registerReceiver(volReceiver, new IntentFilter("android.media.VOLUME_CHANGED_ACTION"));
        } catch (Throwable t) {
            Log.w(TAG, "Volume broadcast register warning: " + t);
        }
    }

    private int getMusicVol() {
        return audioManager != null ? audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) : 0;
    }

    private int getMusicMaxVol() {
        return audioManager != null ? audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 18;
    }

    private void checkAndReportLocalVolumeChange() {
        int cur = getMusicVol();
        if (cur == lastObservedVol) return;
        lastObservedVol = cur;
        if (!syncPortalButtons) return;
        if (System.currentTimeMillis() < suppressVolReportUntilMs) return;
        sendVolEvent(cur, getMusicMaxVol());
        if (peerRelay != null) peerRelay.broadcastPeerVolume(cur);
    }

    private void applyRemoteVolume(int targetVol) {
        if (audioManager == null || targetVol < 0) return;
        int max = getMusicMaxVol();
        int clamped = Math.max(0, Math.min(max, targetVol));
        int cur = getMusicVol();
        suppressVolReportUntilMs = System.currentTimeMillis() + 600L;
        lastObservedVol = clamped;
        if (cur != clamped) {
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0);
                Log.i(TAG, "Synced STREAM_MUSIC volume -> " + clamped + "/" + max);
            } catch (Throwable t) {
                Log.w(TAG, "setStreamVolume failed: " + t);
            }
        }
    }

    private void startNetworking() {
        running = true;
        try {
            udpSocket = new DatagramSocket(null);
            udpSocket.setReuseAddress(true);
            udpSocket.setBroadcast(true);
            udpSocket.setReceiveBufferSize(512 * 1024);
            udpSocket.bind(new InetSocketAddress(PORT_LOCAL_UDP));

            Thread udpThread = new Thread(this::udpRecvLoop, "portal-stereo-udp");
            udpThread.setDaemon(true);
            udpThread.start();
            Log.i(TAG, "UDP receiver listening on :" + PORT_LOCAL_UDP);
        } catch (Throwable t) {
            Log.e(TAG, "UDP start failed", t);
        }

        Thread tcpThread = new Thread(this::tcpAcceptLoop, "portal-stereo-tcp-accept");
        tcpThread.setDaemon(true);
        tcpThread.start();

        Thread ctrlThread = new Thread(this::controlLoop, "portal-stereo-ctrl");
        ctrlThread.setDaemon(true);
        ctrlThread.start();
    }

    // MARK: USB TCP Receiver (Zero-loss, <1ms RTT via adb forward!)

    private void tcpAcceptLoop() {
        try {
            tcpServer = new ServerSocket();
            tcpServer.setReuseAddress(true);
            tcpServer.bind(new InetSocketAddress("127.0.0.1", PORT_LOCAL_TCP));
            Log.i(TAG, "USB TCP receiver listening on 127.0.0.1:" + PORT_LOCAL_TCP);
        } catch (Throwable t) {
            Log.e(TAG, "TCP bind failed", t);
            return;
        }

        while (running) {
            try {
                Socket cli = tcpServer.accept();
                cli.setTcpNoDelay(true);
                cli.setReceiveBufferSize(256 * 1024);
                cli.setSoTimeout(15000);
                Log.i(TAG, "USB TCP tunnel connected from Mac Studio!");
                handleTcpClient(cli);
            } catch (Throwable t) {
                if (running) Log.w(TAG, "TCP accept/client ended: " + t.getMessage());
                usbTcpConnected = false;
                try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            }
        }
    }

    private void handleTcpClient(Socket cli) {
        usbTcpConnected = true;
        final float[] pcmScratch = new float[SyncAudioPlayer.BLOCK_FRAMES];
        final float[] fecScratch = new float[SyncAudioPlayer.BLOCK_FRAMES];
        final Object outLock = new Object();

        try (Socket s = cli;
             DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
             DataOutputStream out = new DataOutputStream(s.getOutputStream())) {

            // Immediately announce our open-box deviceId over USB TCP so Mac binds this tunnel automatically!
            try {
                byte[] helloPkt = buildHelloPacket();
                synchronized (outLock) {
                    out.writeInt(helloPkt.length);
                    out.write(helloPkt);
                    out.flush();
                }
            } catch (Throwable ignored) {}

            // Background USB TCP sync-probe thread (<0.6ms RTT -> ultra-tight clock lock!)
            final boolean[] connAlive = new boolean[] { true };
            Thread usbSyncThread = new Thread(() -> {
                while (running && connAlive[0] && !s.isClosed()) {
                    try {
                        ByteBuffer bb = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
                        bb.putInt(MAGIC);
                        bb.put(TYPE_SYNC_REQ);
                        bb.put((byte) 0); bb.put((byte) 0); bb.put((byte) 0);
                        bb.putLong(System.nanoTime());
                        bb.putInt(syncSeq.getAndIncrement());
                        byte[] payload = bb.array();
                        synchronized (outLock) {
                            out.writeInt(payload.length);
                            out.write(payload);
                            out.flush();
                        }
                        Thread.sleep(250);
                    } catch (Throwable ignored) {
                        break;
                    }
                }
            }, "portal-stereo-usb-sync");
            usbSyncThread.setDaemon(true);
            usbSyncThread.start();

            final MicCapturer.PacketSink tcpMicSink = (packet, length) -> {
                if (!running || !connAlive[0] || s.isClosed()) return false;
                try {
                    synchronized (outLock) {
                        out.writeInt(length);
                        out.write(packet, 0, length);
                        out.flush();
                    }
                    return true;
                } catch (Throwable ignored) {
                    return false;
                }
            };
            activeTcpMicSink = tcpMicSink;
            updateMicCaptureState();

            byte[] pktBuf = new byte[2048];
            while (running && !s.isClosed()) {
                int len = in.readInt();
                if (len < 5 || len > pktBuf.length) break;
                in.readFully(pktBuf, 0, len);
                long rxLocalNs = System.nanoTime();
                handlePacket(pktBuf, len, rxLocalNs, null, pcmScratch, fecScratch);
            }
            connAlive[0] = false;
        } catch (Throwable t) {
            if (running) Log.i(TAG, "USB TCP tunnel closed: " + t.getMessage());
        } finally {
            usbTcpConnected = false;
            activeTcpMicSink = null;
            if (micCapturer != null) micCapturer.stop();
        }
    }

    // MARK: Wi-Fi UDP Receiver (2x staggered FEC seamless wireless path)

    private void udpRecvLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        byte[] buf = new byte[2048];
        float[] pcmScratch = new float[SyncAudioPlayer.BLOCK_FRAMES];
        float[] fecScratch = new float[SyncAudioPlayer.BLOCK_FRAMES];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);

        while (running) {
            try {
                pkt.setLength(buf.length);
                udpSocket.receive(pkt);
                long rxLocalNs = System.nanoTime();
                handlePacket(buf, pkt.getLength(), rxLocalNs, pkt.getAddress(), pcmScratch, fecScratch);
            } catch (Exception e) {
                if (running) Log.w(TAG, "udp recv error: " + e.getMessage());
            }
        }
    }

    private void handlePacket(byte[] buf, int len, long rxLocalNs, InetAddress fromIp,
                              float[] pcmScratch, float[] fecScratch) {
        if (len < 5) return;
        ByteBuffer bb = ByteBuffer.wrap(buf, 0, len).order(ByteOrder.BIG_ENDIAN);
        if (bb.getInt() != MAGIC) return;
        byte type = bb.get();

        switch (type) {
            case TYPE_AUDIO_FEC16: {
                // Header (36 bytes):
                // [0..3] magic, [4] type=0x08, [5] role, [6..7] frameCount (240)
                // [8..11] streamId, [12..19] frameIdx, [20..27] playMacNs, [28..31] peakScale (float)
                // [32..33] fecDeltaBlocks (uint16, 0=none), [34..35] fecScaleFP (uint16 -> float via peakScale/fecScale)
                // Wait: cleaner header (40 bytes):
                // [32..33] fecDeltaBlocks (uint16, 0=no redundant block)
                // [34..35] reserved
                // [36..39] fecPeakScale (float32)
                // [40 .. 40 + frameCount*2 - 1] primary Int16 LE samples
                // [40 + frameCount*2 .. + frameCount*2 - 1] optional redundant Int16 LE samples (frameIdx - fecDeltaBlocks*240)
                if (len < 40) break;
                int role = bb.get() & 0xFF;
                int frameCount = bb.getShort() & 0xFFFF;
                int streamId = bb.getInt();
                long frameIdx = bb.getLong();
                long playMacNs = bb.getLong();
                float peakScale = bb.getFloat();
                int fecDeltaBlocks = bb.getShort() & 0xFFFF;
                bb.getShort(); // reserved
                float fecPeakScale = bb.getFloat();

                if (frameCount == SyncAudioPlayer.BLOCK_FRAMES && len >= 40 + frameCount * 2) {
                    ByteBuffer pcmBb = ByteBuffer.wrap(buf, 40, frameCount * 2).order(ByteOrder.LITTLE_ENDIAN);
                    float inv = peakScale / 32767.0f;
                    for (int i = 0; i < frameCount; i++) {
                        pcmScratch[i] = pcmBb.getShort() * inv;
                    }
                    player.setClockProvider(macClockProvider);
                    lastMacAudioMs = System.currentTimeMillis();
                    player.enqueueBlock(streamId, frameIdx, playMacNs, 1.0f, pcmScratch, frameCount, false);

                    // Decode staggered redundant FEC copy if present!
                    int fecOffset = 40 + frameCount * 2;
                    if (fecDeltaBlocks > 0 && len >= fecOffset + frameCount * 2) {
                        long fecFrameIdx = frameIdx - (long) fecDeltaBlocks * SyncAudioPlayer.BLOCK_FRAMES;
                        if (fecFrameIdx >= 0) {
                            long fecPlayNs = playMacNs - ((long) fecDeltaBlocks * SyncAudioPlayer.BLOCK_FRAMES * 1_000_000_000L) / SyncAudioPlayer.SAMPLE_RATE;
                            ByteBuffer fecBb = ByteBuffer.wrap(buf, fecOffset, frameCount * 2).order(ByteOrder.LITTLE_ENDIAN);
                            float fecInv = fecPeakScale / 32767.0f;
                            for (int i = 0; i < frameCount; i++) {
                                fecScratch[i] = fecBb.getShort() * fecInv;
                            }
                            player.enqueueBlock(streamId, fecFrameIdx, fecPlayNs, 1.0f, fecScratch, frameCount, true);
                        }
                    }
                }
                if (role != 0) assignedRole = role;
                break;
            }
            case TYPE_AUDIO: {
                if (len < 32) break;
                int role = bb.get() & 0xFF;
                int frameCount = bb.getShort() & 0xFFFF;
                int streamId = bb.getInt();
                long frameIdx = bb.getLong();
                long playMacNs = bb.getLong();
                float gain = bb.getFloat();
                if (frameCount == SyncAudioPlayer.BLOCK_FRAMES && len >= 32 + frameCount * 4) {
                    ByteBuffer pcmBb = ByteBuffer.wrap(buf, 32, frameCount * 4).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < frameCount; i++) {
                        pcmScratch[i] = pcmBb.getFloat();
                    }
                    player.setClockProvider(macClockProvider);
                    lastMacAudioMs = System.currentTimeMillis();
                    player.enqueueBlock(streamId, frameIdx, playMacNs, gain, pcmScratch, frameCount, false);
                }
                if (role != 0) assignedRole = role;
                break;
            }
            case TYPE_SYNC_REP: {
                if (len < 36) break;
                bb.position(8);
                long t1 = bb.getLong();
                long t2 = bb.getLong();
                long t3 = bb.getLong();
                clockSync.addSample(t1, t2, t3, rxLocalNs);
                break;
            }
            case TYPE_BEACON: {
                if (len < 16 || fromIp == null) break;
                int srvPort = bb.getShort() & 0xFFFF;
                boolean changed = (serverAddr == null || !serverAddr.equals(fromIp) || serverPort != srvPort);
                serverAddr = fromIp;
                serverPort = (srvPort > 0) ? srvPort : PORT_SERVER_DEFAULT;
                if (changed) {
                    Log.i(TAG, "Discovered Mac Studio server at " + fromIp.getHostAddress() + ":" + serverPort);
                    getSharedPreferences(PREFS, MODE_PRIVATE)
                            .edit().putString("server_ip", fromIp.getHostAddress()).apply();
                    clockSync.reset();
                    sendHello();
                    sendSyncReq();
                }
                break;
            }
            case TYPE_CONFIG: {
                if (len < 16) break;
                int role = bb.get() & 0xFF;
                int setVol = bb.get();
                int flags = bb.get() & 0xFF;
                int targetLatMs = bb.getInt();
                int cfgSeq = bb.getInt();
                if (role != 0) assignedRole = role;
                syncPortalButtons = (flags & 0x01) != 0;
                boolean newMicEnabled = (flags & 0x02) != 0;
                if (newMicEnabled != micEnabled) {
                    micEnabled = newMicEnabled;
                    updateMicCaptureState();
                }
                if (cfgSeq != lastAppliedConfigSeq) {
                    lastAppliedConfigSeq = cfgSeq;
                    if (setVol >= 0) {
                        applyRemoteVolume(setVol);
                    }
                }
                Log.d(TAG, "Config role=" + role + " setVol=" + setVol + " latMs=" + targetLatMs + " seq=" + cfgSeq);
                break;
            }
            default:
                break;
        }
    }

    private void controlLoop() {
        long lastHelloMs = 0;
        long lastSyncMs = 0;
        int fastSyncRemaining = 12;

        while (running) {
            try {
                long nowMs = System.currentTimeMillis();
                checkAndReportLocalVolumeChange();

                InetAddress srv = serverAddr;
                if (srv != null) {
                    long syncInterval = (fastSyncRemaining > 0 || !clockSync.isLocked()) ? 80L : 500L;
                    if (!usbTcpConnected && nowMs - lastSyncMs >= syncInterval) {
                        lastSyncMs = nowMs;
                        sendSyncReq();
                        if (fastSyncRemaining > 0) fastSyncRemaining--;
                    }
                    if (nowMs - lastHelloMs >= 2000L) {
                        lastHelloMs = nowMs;
                        sendHello();
                        updateStatusLine(srv);
                    }
                } else {
                    if (nowMs - lastHelloMs >= 2000L) {
                        lastHelloMs = nowMs;
                        updateStatusLine(null);
                    }
                    fastSyncRemaining = 12;
                }
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
            } catch (Throwable t) {
                Log.w(TAG, "controlLoop warn: " + t.getMessage());
            }
        }
    }

    private synchronized void updateMicCaptureState() {
        if (micCapturer == null) return;
        MicCapturer.PacketSink sink = activeTcpMicSink;
        if (usbTcpConnected && micEnabled && sink != null) {
            if (!micCapturer.isActive()) {
                micCapturer.start(sink);
            }
        } else {
            if (micCapturer.isActive()) {
                micCapturer.stop();
            }
        }
    }

    private void updateStatusLine(InetAddress macSrv) {
        String peerInfo = (peerRelay != null) ? peerRelay.getPeerSummary() : "";
        String macInfo = (macSrv != null && (System.currentTimeMillis() - lastMacAudioMs) < 5000L)
                ? ("Mac (" + (usbTcpConnected ? "USB" : "WiFi") + ")")
                : (macSrv != null ? "Mac Ready" : "Standalone (Mac Off)");
        statusLine = peerInfo + "\n" + macInfo
                + " • sync " + String.format("%+.1fms", player.getLastSyncErrorUs() / 1000.0)
                + " • drop " + String.format("%.4f%%", player.getDropPpm() / 10000.0)
                + " • vol " + getMusicVol() + "/" + getMusicMaxVol();
    }

    PeerRelay getPeerRelay() {
        return peerRelay;
    }

    private void sendSyncReq() {
        InetAddress srv = serverAddr;
        DatagramSocket s = udpSocket;
        if (srv == null || s == null || s.isClosed()) return;
        try {
            ByteBuffer bb = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
            bb.putInt(MAGIC);
            bb.put(TYPE_SYNC_REQ);
            bb.put((byte) 0); bb.put((byte) 0); bb.put((byte) 0);
            bb.putLong(System.nanoTime());
            bb.putInt(syncSeq.getAndIncrement());
            byte[] data = bb.array();
            s.send(new DatagramPacket(data, data.length, srv, serverPort));
        } catch (Exception ignored) {}
    }

    private byte[] buildHelloPacket() {
        byte[] idBytes = deviceId.getBytes(StandardCharsets.UTF_8);
        int idLen = Math.min(idBytes.length, 64);
        ByteBuffer bb = ByteBuffer.allocate(24 + idLen).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(MAGIC);
        bb.put(TYPE_HELLO);
        bb.put((byte) getMusicVol());
        bb.put((byte) getMusicMaxVol());
        bb.put((byte) assignedRole);
        bb.putInt(player.getLastSyncErrorUs());
        bb.putInt(clockSync.getMinRttUs());
        bb.putShort((short) PORT_LOCAL_UDP);
        bb.put((byte) idLen);
        bb.put(idBytes, 0, idLen);
        bb.putInt(player.getDropPpm());
        bb.put((byte) (usbTcpConnected ? 0x01 : 0x00));
        return bb.array();
    }

    private void sendHello() {
        InetAddress srv = serverAddr;
        DatagramSocket s = udpSocket;
        if (srv == null || s == null || s.isClosed()) return;
        try {
            byte[] data = buildHelloPacket();
            s.send(new DatagramPacket(data, data.length, srv, serverPort));
        } catch (Exception ignored) {}
    }

    private void sendVolEvent(int vol, int maxVol) {
        InetAddress srv = serverAddr;
        DatagramSocket s = udpSocket;
        if (srv == null || s == null || s.isClosed()) return;
        new Thread(() -> {
            try {
                byte[] idBytes = deviceId.getBytes(StandardCharsets.UTF_8);
                int idLen = Math.min(idBytes.length, 64);
                ByteBuffer bb = ByteBuffer.allocate(13 + idLen).order(ByteOrder.BIG_ENDIAN);
                bb.putInt(MAGIC);
                bb.put(TYPE_VOL_EVENT);
                bb.put((byte) vol);
                bb.put((byte) maxVol);
                bb.put((byte) 0);
                bb.putInt(volSeq.getAndIncrement());
                bb.put((byte) idLen);
                bb.put(idBytes, 0, idLen);
                byte[] data = bb.array();
                s.send(new DatagramPacket(data, data.length, srv, serverPort));
                Log.i(TAG, "Reported local volume change -> " + vol + "/" + maxVol);
            } catch (Exception ignored) {}
        }, "portal-stereo-vol").start();
    }
}

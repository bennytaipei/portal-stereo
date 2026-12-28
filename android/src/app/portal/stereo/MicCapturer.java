package app.portal.stereo;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Process;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Captures 48 kHz mono 16-bit PCM from the Portal's built-in microphone in 5 ms (240-frame)
 * blocks and streams them back to the Mac Studio over the existing USB TCP tunnel.
 * Uses VOICE_RECOGNITION (far-field smart-display path without forcing call-mode speaker ducking)
 * with AcousticEchoCanceler + NoiseSuppressor attached when available, falling back to
 * VOICE_COMMUNICATION and MIC if needed.
 */
final class MicCapturer {
    private static final String TAG = "PortalStereoMic";
    static final int SAMPLE_RATE = 48000;
    static final int BLOCK_FRAMES = SyncAudioPlayer.BLOCK_FRAMES; // 240 frames = 5.0 ms
    static final int HEADER_BYTES = 24;
    static final int PACKET_BYTES = HEADER_BYTES + BLOCK_FRAMES * 2; // 504 bytes

    static final int FLAG_AEC = 0x01;
    static final int FLAG_NS = 0x02;
    static final int FLAG_CLOCK_LOCKED = 0x04;
    static final int FLAG_SILENCED = 0x08;

    interface PacketSink {
        boolean sendPacket(byte[] packet, int length);
    }

    private final Context context;
    private final ClockSync clockSync;
    private final AtomicInteger seqCounter = new AtomicInteger(1);

    private volatile boolean active = false;
    private volatile boolean aecActive = false;
    private volatile boolean nsActive = false;
    private volatile boolean silencedByOs = false;
    private volatile int activeSessionId = -1;
    private volatile int activeSource = -1;
    private Thread captureThread;
    private PacketSink currentSink;

    MicCapturer(Context context, ClockSync clockSync) {
        this.context = context.getApplicationContext();
        this.clockSync = clockSync;
    }

    boolean isActive() {
        return active;
    }

    boolean isAecActive() {
        return aecActive;
    }

    boolean isNsActive() {
        return nsActive;
    }

    synchronized void start(PacketSink sink) {
        if (sink == null) return;
        stop();
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO permission not granted; mic capture skipped");
            return;
        }
        currentSink = sink;
        active = true;
        captureThread = new Thread(() -> runLoop(sink), "portal-stereo-mic");
        captureThread.setDaemon(true);
        captureThread.start();
    }

    synchronized void stop() {
        active = false;
        currentSink = null;
        Thread t = captureThread;
        captureThread = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(500);
            } catch (InterruptedException ignored) {
            }
        }
        aecActive = false;
        nsActive = false;
        activeSource = -1;
    }

    private AudioRecord openRecorder() {
        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufBytes = Math.max(minBuf * 2, BLOCK_FRAMES * 2 * 16); // >= 80 ms ring in HAL

        int[] sources = new int[] {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION
        };
        String[] names = new String[] { "VOICE_COMMUNICATION", "MIC", "VOICE_RECOGNITION" };

        for (int i = 0; i < sources.length; i++) {
            AudioRecord rec = null;
            try {
                rec = new AudioRecord(
                        sources[i],
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufBytes);
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    activeSource = sources[i];
                    Log.i(TAG, "Opened AudioRecord source=" + names[i]
                            + " rate=" + SAMPLE_RATE + " bufBytes=" + bufBytes
                            + " session=" + rec.getAudioSessionId());
                    return rec;
                }
            } catch (Throwable t) {
                Log.w(TAG, "AudioRecord source=" + names[i] + " failed: " + t.getMessage());
            }
            if (rec != null) {
                try { rec.release(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private void runLoop(PacketSink sink) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);

        while (active && currentSink == sink) {
            AudioRecord rec = openRecorder();
            if (rec == null) {
                Log.w(TAG, "Failed to open any AudioRecord source; retrying in 2s");
                try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
                continue;
            }

            AcousticEchoCanceler aec = null;
            NoiseSuppressor ns = null;
            try {
                int sid = rec.getAudioSessionId();
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(sid);
                    if (aec != null) {
                        aec.setEnabled(true);
                        aecActive = aec.getEnabled();
                    }
                }
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(sid);
                    if (ns != null) {
                        ns.setEnabled(true);
                        nsActive = ns.getEnabled();
                    }
                }
                Log.i(TAG, "Mic effects: AEC=" + aecActive + " NS=" + nsActive);
            } catch (Throwable t) {
                Log.w(TAG, "Mic effects init warning: " + t.getMessage());
            }

            byte[] pkt = new byte[PACKET_BYTES];
            ByteBuffer hdr = ByteBuffer.wrap(pkt, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
            short[] pcm = new short[BLOCK_FRAMES];

            final int mySessionId = rec.getAudioSessionId();
            activeSessionId = mySessionId;
            silencedByOs = false;
            final AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            final AudioManager.AudioRecordingCallback recCb = new AudioManager.AudioRecordingCallback() {
                @Override
                public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                    if (configs == null) return;
                    for (AudioRecordingConfiguration cfg : configs) {
                        if (cfg.getClientAudioSessionId() == mySessionId) {
                            boolean s = cfg.isClientSilenced();
                            if (s != silencedByOs) {
                                Log.i(TAG, "AudioRecordingCallback session=" + mySessionId + " silenced=" + s);
                            }
                            silencedByOs = s;
                            return;
                        }
                    }
                }
            };
            if (am != null) {
                try {
                    am.registerAudioRecordingCallback(recCb, null);
                } catch (Throwable ignored) {}
            }

            try {
                rec.startRecording();
                if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    Log.w(TAG, "AudioRecord failed to enter RECORDSTATE_RECORDING");
                    continue;
                }

                int consecutiveZero = 0;
                while (active && currentSink == sink) {
                    int offset = 0;
                    boolean readErr = false;
                    while (offset < BLOCK_FRAMES && active && currentSink == sink) {
                        int n = rec.read(pcm, offset, BLOCK_FRAMES - offset, AudioRecord.READ_BLOCKING);
                        if (n < 0) {
                            Log.w(TAG, "AudioRecord.read error: " + n);
                            readErr = true;
                            break;
                        }
                        if (n == 0) {
                            consecutiveZero++;
                            if (consecutiveZero > 20) {
                                readErr = true;
                                break;
                            }
                            continue;
                        }
                        consecutiveZero = 0;
                        offset += n;
                    }
                    if (readErr || !active || currentSink != sink) break;

                    boolean locked = clockSync.isLocked();
                    long captureMacNs = locked ? clockSync.nowMacNs() : 0L;
                    int flags = (aecActive ? FLAG_AEC : 0)
                            | (nsActive ? FLAG_NS : 0)
                            | (locked ? FLAG_CLOCK_LOCKED : 0)
                            | (silencedByOs ? FLAG_SILENCED : 0);

                    hdr.clear();
                    hdr.putInt(StereoService.MAGIC);
                    hdr.put(StereoService.TYPE_MIC_AUDIO);
                    hdr.put((byte) flags);
                    hdr.putShort((short) BLOCK_FRAMES);
                    hdr.putLong(captureMacNs);
                    hdr.putInt(seqCounter.getAndIncrement());
                    hdr.putInt(SAMPLE_RATE);

                    int pos = HEADER_BYTES;
                    for (int i = 0; i < BLOCK_FRAMES; i++) {
                        short v = pcm[i];
                        pkt[pos++] = (byte) (v & 0xFF);
                        pkt[pos++] = (byte) ((v >>> 8) & 0xFF);
                    }

                    if (!sink.sendPacket(pkt, PACKET_BYTES)) {
                        Log.i(TAG, "Mic packet sink closed; stopping capture");
                        break;
                    }
                }
            } catch (Throwable t) {
                if (active) Log.w(TAG, "Mic capture loop error: " + t.getMessage());
            } finally {
                if (am != null) {
                    try { am.unregisterAudioRecordingCallback(recCb); } catch (Throwable ignored) {}
                }
                activeSessionId = -1;
                silencedByOs = false;
                try { rec.stop(); } catch (Throwable ignored) {}
                if (aec != null) { try { aec.release(); } catch (Throwable ignored) {} }
                if (ns != null) { try { ns.release(); } catch (Throwable ignored) {} }
                try { rec.release(); } catch (Throwable ignored) {}
                aecActive = false;
                nsActive = false;
            }

            if (active && currentSink == sink) {
                try { Thread.sleep(500); } catch (InterruptedException e) { break; }
            }
        }
    }
}


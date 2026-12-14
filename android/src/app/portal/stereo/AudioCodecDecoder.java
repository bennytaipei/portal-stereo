package app.portal.stereo;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Multi-codec AirPlay 2 audio decoder:
 * - L16 PCM (ct=1): direct 16-bit stereo -> Float32
 * - AAC-LC (ct=4) & AAC-ELD (ct=8): Android hardware/native MediaCodec ("audio/mp4a-latm")
 * - ALAC (ct=2): pure-Java Apple Lossless stereo 16-bit decoder (uncompressed + Rice/LPC compressed)
 */
final class AudioCodecDecoder {
    private static final String TAG = "PortalAirPlayCodec";

    static final int CT_PCM = 1;
    static final int CT_ALAC = 2;
    static final int CT_AAC_LC = 4;
    static final int CT_AAC_ELD = 8;

    private int codecType = CT_PCM;
    private int sampleRate = 44100;
    private int channels = 2;
    private MediaCodec mediaCodec;
    private final MediaCodec.BufferInfo bufInfo = new MediaCodec.BufferInfo();
    private long ptsUs = 0;

    // Reusable decode buffers
    private float[] tmpL = new float[8192];
    private float[] tmpR = new float[8192];

    interface OutputCallback {
        void onDecodedStereo(float[] left, float[] right, int frames, int sampleRate);
    }

    synchronized void configure(int ct, int sr, int ch, byte[] ascOverride) {
        release();
        this.codecType = ct;
        this.sampleRate = (sr > 0) ? sr : 44100;
        this.channels = (ch > 0) ? ch : 2;
        this.ptsUs = 0;

        if (ct == CT_AAC_LC || ct == CT_AAC_ELD) {
            try {
                mediaCodec = MediaCodec.createDecoderByType("audio/mp4a-latm");
                MediaFormat fmt = MediaFormat.createAudioFormat("audio/mp4a-latm", this.sampleRate, this.channels);
                byte[] csd;
                if (ascOverride != null && ascOverride.length >= 2) {
                    csd = ascOverride;
                } else if (ct == CT_AAC_ELD) {
                    // AAC-ELD 44.1 kHz stereo 480-sample frame (AirPlay 2 realtime standard)
                    csd = (this.sampleRate == 48000)
                            ? new byte[]{(byte) 0xF8, (byte) 0xE6, 0x50, 0x00}
                            : new byte[]{(byte) 0xF8, (byte) 0xE8, 0x50, 0x00};
                } else {
                    // AAC-LC 44.1 kHz or 48 kHz stereo
                    csd = (this.sampleRate == 48000)
                            ? new byte[]{0x11, (byte) 0x90}
                            : new byte[]{0x12, 0x10};
                }
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
                mediaCodec.configure(fmt, null, null, 0);
                mediaCodec.start();
                Log.i(TAG, "MediaCodec AAC started: ct=" + ct + " sr=" + this.sampleRate + " ch=" + this.channels);
            } catch (Throwable t) {
                Log.e(TAG, "MediaCodec AAC init failed: " + t);
                release();
            }
        } else {
            Log.i(TAG, "Decoder configured: ct=" + ct + " sr=" + this.sampleRate + " ch=" + this.channels);
        }
    }

    synchronized void flush() {
        if (mediaCodec != null) {
            try { mediaCodec.flush(); } catch (Exception ignored) {}
        }
    }

    synchronized void release() {
        if (mediaCodec != null) {
            try { mediaCodec.stop(); } catch (Exception ignored) {}
            try { mediaCodec.release(); } catch (Exception ignored) {}
            mediaCodec = null;
        }
    }

    synchronized void decode(byte[] data, int off, int len, OutputCallback cb) {
        if (len <= 0 || cb == null) return;
        switch (codecType) {
            case CT_PCM:
                decodePcm(data, off, len, cb);
                break;
            case CT_AAC_LC:
            case CT_AAC_ELD:
                decodeMediaCodec(data, off, len, cb);
                break;
            case CT_ALAC:
                decodeAlac(data, off, len, cb);
                break;
            default:
                decodePcm(data, off, len, cb);
                break;
        }
    }

    private void decodePcm(byte[] data, int off, int len, OutputCallback cb) {
        int frames = len / (2 * channels);
        if (frames <= 0) return;
        ensureTmp(frames);
        // AirPlay L16 is big-endian signed 16-bit interleaved stereo
        for (int i = 0; i < frames; i++) {
            int p = off + i * 2 * channels;
            short sL = (short) (((data[p] & 0xFF) << 8) | (data[p + 1] & 0xFF));
            short sR = (channels >= 2)
                    ? (short) (((data[p + 2] & 0xFF) << 8) | (data[p + 3] & 0xFF))
                    : sL;
            tmpL[i] = sL / 32768.0f;
            tmpR[i] = sR / 32768.0f;
        }
        cb.onDecodedStereo(tmpL, tmpR, frames, sampleRate);
    }

    private void decodeMediaCodec(byte[] data, int off, int len, OutputCallback cb) {
        if (mediaCodec == null) return;
        try {
            int inIdx = mediaCodec.dequeueInputBuffer(5000);
            if (inIdx >= 0) {
                ByteBuffer inBuf = mediaCodec.getInputBuffer(inIdx);
                if (inBuf != null) {
                    inBuf.clear();
                    inBuf.put(data, off, len);
                    mediaCodec.queueInputBuffer(inIdx, 0, len, ptsUs, 0);
                    ptsUs += (codecType == CT_AAC_ELD) ? 10884 : 23220;
                }
            }
            for (int tries = 0; tries < 4; tries++) {
                int outIdx = mediaCodec.dequeueOutputBuffer(bufInfo, tries == 0 ? 4000 : 0);
                if (outIdx >= 0) {
                    ByteBuffer outBuf = mediaCodec.getOutputBuffer(outIdx);
                    if (outBuf != null && bufInfo.size > 0) {
                        outBuf.position(bufInfo.offset);
                        outBuf.limit(bufInfo.offset + bufInfo.size);
                        outBuf.order(ByteOrder.LITTLE_ENDIAN);
                        int frames = bufInfo.size / (2 * channels);
                        ensureTmp(frames);
                        for (int i = 0; i < frames; i++) {
                            float l = outBuf.getShort() / 32768.0f;
                            float r = (channels >= 2) ? (outBuf.getShort() / 32768.0f) : l;
                            tmpL[i] = l;
                            tmpR[i] = r;
                        }
                        cb.onDecodedStereo(tmpL, tmpR, frames, sampleRate);
                    }
                    mediaCodec.releaseOutputBuffer(outIdx, false);
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = mediaCodec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                } else {
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "MediaCodec decode warn: " + t.getMessage());
        }
    }

    // MARK: - Pure-Java Apple Lossless (ALAC) 16-bit Stereo Decoder (AirPlay 352 / 4096 frame packets)

    private static final class BitReader {
        final byte[] buf;
        int bytePos;
        int bitPos;
        final int endByte;

        BitReader(byte[] buf, int off, int len) {
            this.buf = buf;
            this.bytePos = off;
            this.bitPos = 0;
            this.endByte = off + len;
        }

        int readBits(int n) {
            int val = 0;
            while (n > 0 && bytePos < endByte) {
                int avail = 8 - bitPos;
                int take = Math.min(n, avail);
                int shift = avail - take;
                int mask = (1 << take) - 1;
                val = (val << take) | (((buf[bytePos] & 0xFF) >>> shift) & mask);
                bitPos += take;
                if (bitPos == 8) {
                    bitPos = 0;
                    bytePos++;
                }
                n -= take;
            }
            return val;
        }

        int readBit() {
            return readBits(1);
        }
    }

    private void decodeAlac(byte[] data, int off, int len, OutputCallback cb) {
        BitReader br = new BitReader(data, off, len);
        int tag = br.readBits(3); // 0=SCE (mono), 1=CPE (stereo)
        if (tag != 0 && tag != 1) return;
        int chCount = (tag == 1) ? 2 : 1;
        br.readBits(4); // element instance tag
        br.readBits(12); // unused
        int hasSize = br.readBit();
        int unusedShift = br.readBits(2);
        int escapeFlag = br.readBit();
        int frames = (hasSize != 0) ? br.readBits(32) : 352;
        if (frames <= 0 || frames > 16384) return;
        ensureTmp(frames);

        if (escapeFlag != 0) {
            // Uncompressed verbatim 16-bit big-endian samples inside ALAC packet
            for (int i = 0; i < frames; i++) {
                short sL = (short) br.readBits(16);
                short sR = (chCount == 2) ? (short) br.readBits(16) : sL;
                tmpL[i] = sL / 32768.0f;
                tmpR[i] = sR / 32768.0f;
            }
            cb.onDecodedStereo(tmpL, tmpR, frames, sampleRate);
            return;
        }

        int interlacingShift = br.readBits(8);
        int interlacingLeftWeight = br.readBits(8);

        int[][] chOut = new int[chCount][frames];
        int[][] predCoef = new int[chCount][32];
        int[] predOrder = new int[chCount];
        int[] predQuant = new int[chCount];
        int[] predMode = new int[chCount];

        for (int c = 0; c < chCount; c++) {
            predMode[c] = br.readBits(4);
            predQuant[c] = br.readBits(4);
            br.readBits(3); // riceModifier
            predOrder[c] = br.readBits(5);
            for (int i = 0; i < predOrder[c]; i++) {
                predCoef[c][i] = (short) br.readBits(16);
            }
        }

        // Skip unused extra bits if any
        int extraBits = unusedShift * 8;
        if (extraBits > 0) {
            for (int i = 0; i < frames * chCount; i++) br.readBits(extraBits);
        }

        int sampleSize = (chCount == 2) ? 17 : 16;
        for (int c = 0; c < chCount; c++) {
            decodeEntropy(br, chOut[c], frames, sampleSize);
            unpredict(chOut[c], frames, predOrder[c], predQuant[c], predCoef[c], sampleSize);
        }

        if (chCount == 2) {
            if (interlacingLeftWeight != 0) {
                for (int i = 0; i < frames; i++) {
                    int mid = chOut[0][i];
                    int side = chOut[1][i];
                    int r = mid - ((side * interlacingLeftWeight) >> interlacingShift);
                    int l = r + side;
                    tmpL[i] = Math.max(-1f, Math.min(1f, l / 32768.0f));
                    tmpR[i] = Math.max(-1f, Math.min(1f, r / 32768.0f));
                }
            } else {
                for (int i = 0; i < frames; i++) {
                    tmpL[i] = Math.max(-1f, Math.min(1f, chOut[0][i] / 32768.0f));
                    tmpR[i] = Math.max(-1f, Math.min(1f, chOut[1][i] / 32768.0f));
                }
            }
        } else {
            for (int i = 0; i < frames; i++) {
                float v = Math.max(-1f, Math.min(1f, chOut[0][i] / 32768.0f));
                tmpL[i] = v;
                tmpR[i] = v;
            }
        }
        cb.onDecodedStereo(tmpL, tmpR, frames, sampleRate);
    }

    private static void decodeEntropy(BitReader br, int[] out, int frames, int readSampleSize) {
        int history = 10 * 128; // initialHistory * 128 (standard ALAC kb=14, mb=10, pb=40)
        int signModifier = 0;
        final int kb = 14;
        final int pb = 40;
        int i = 0;
        while (i < frames) {
            int k = 31 - Integer.numberOfLeadingZeros((history >> 9) + 3);
            if (k > kb) k = kb;
            int val = decodeRice(br, k, readSampleSize);
            val += signModifier;
            signModifier = 0;
            int signed = ((val & 1) != 0) ? -((val + 1) >>> 1) : (val >>> 1);
            out[i++] = signed;

            if (val > 0xFFFF) history = 0xFFFF;
            else history += (val * pb) - ((history * pb) >> 9);

            if (history < 128 && i < frames) {
                int zK = 7 - (31 - Integer.numberOfLeadingZeros(history)) + ((history + 16) >> 6);
                if (zK > kb) zK = kb;
                int zeros = decodeRice(br, zK, 16);
                int run = Math.min(zeros, frames - i);
                for (int z = 0; z < run; z++) out[i++] = 0;
                if (zeros < 0xFFFF) signModifier = 1;
                history = 0;
            }
        }
    }

    private static int decodeRice(BitReader br, int k, int readSampleSize) {
        int x = 0;
        while (x < 9 && br.readBit() == 1) x++;
        if (x >= 9) return br.readBits(readSampleSize);
        if (k <= 1) return x;
        int extra = br.readBits(k);
        if (extra > 1) return (x * ((1 << k) - 1)) + extra - 1;
        // Put back 1 bit (only happens when k > 1 and extra == 0 or 1 -> handled by reading k-1 bits first)
        // Rewind 1 bit cleanly:
        if (br.bitPos == 0) { br.bytePos--; br.bitPos = 7; } else { br.bitPos--; }
        return x * ((1 << k) - 1);
    }

    private static void unpredict(int[] buf, int frames, int order, int quant, int[] coef, int bits) {
        if (order == 0 || frames <= 1) return;
        int shift = 32 - bits;
        if (order == 31) {
            for (int i = 1; i < frames; i++) {
                buf[i] = ((buf[i] + buf[i - 1]) << shift) >> shift;
            }
            return;
        }
        for (int i = 1; i <= order && i < frames; i++) {
            buf[i] = ((buf[i] + buf[i - 1]) << shift) >> shift;
        }
        int round = (quant > 0) ? (1 << (quant - 1)) : 0;
        for (int i = order + 1; i < frames; i++) {
            int base = buf[i - order - 1];
            int err = buf[i];
            long sum = round;
            for (int j = 0; j < order; j++) {
                sum += (long) (buf[i - 1 - j] - base) * coef[j];
            }
            int val = base + err + (int) (sum >> quant);
            buf[i] = (val << shift) >> shift;

            if (err > 0) {
                int remaining = err;
                for (int j = order - 1; j >= 0 && remaining > 0; j--) {
                    int d = base - buf[i - 1 - j];
                    int sgn = Integer.compare(d, 0);
                    coef[j] -= sgn;
                    remaining -= ((d * sgn) >> quant) * (order - j);
                }
            } else if (err < 0) {
                int remaining = err;
                for (int j = order - 1; j >= 0 && remaining < 0; j--) {
                    int d = base - buf[i - 1 - j];
                    int sgn = Integer.compare(d, 0);
                    coef[j] += sgn;
                    remaining -= ((d * sgn) >> quant) * (order - j);
                }
            }
        }
    }

    private void ensureTmp(int frames) {
        if (tmpL.length < frames) {
            tmpL = new float[frames + 1024];
            tmpR = new float[frames + 1024];
        }
    }
}

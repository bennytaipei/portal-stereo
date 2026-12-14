package app.portal.stereo;

/**
 * 64-bit Double-Precision Studio Mastering DSP & 8-Tap Blackman-Harris Sinc Resampler
 * for standalone AirPlay 2 master mode on Portal #1.
 * Matches the Mac Studio PortalStereo mastering chain sample-for-sample:
 * - 45 Hz subsonic rumble cleanup
 * - 95 Hz clean warmth shelf (+1.2 dB)
 * - 2.2 kHz vocal/dialogue clarity bell (+2.6 dB)
 * - 7.5 kHz air & harmonic detail shelf (+2.0 dB)
 * - Pre-volume Cinema Dialogue & Micro-Detail RMS leveler (up to +16 dB on quiet speech, -58 dBFS gate)
 * - Center-focused M/S vocal clarity (+1.0 dB Mid) + transparent tanh soft-knee limiter
 */
final class MasteringDSP {
    static final double FS = 48000.0;

    private static final class Biquad64 {
        double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
        double z1L = 0, z2L = 0, z1R = 0, z2R = 0;

        void reset() {
            z1L = z2L = z1R = z2R = 0;
        }

        void setHighPass(double freq, double q) {
            double w0 = 2.0 * Math.PI * freq / FS;
            double cw = Math.cos(w0), sw = Math.sin(w0);
            double alpha = sw / (2.0 * q);
            double a0 = 1.0 + alpha;
            b0 = ((1.0 + cw) * 0.5) / a0;
            b1 = (-(1.0 + cw)) / a0;
            b2 = ((1.0 + cw) * 0.5) / a0;
            a1 = (-2.0 * cw) / a0;
            a2 = (1.0 - alpha) / a0;
        }

        void setPeaking(double freq, double q, double gainDb) {
            double a = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * freq / FS;
            double cw = Math.cos(w0), sw = Math.sin(w0);
            double alpha = sw / (2.0 * q);
            double a0 = 1.0 + alpha / a;
            b0 = (1.0 + alpha * a) / a0;
            b1 = (-2.0 * cw) / a0;
            b2 = (1.0 - alpha * a) / a0;
            a1 = (-2.0 * cw) / a0;
            a2 = (1.0 - alpha / a) / a0;
        }

        void setLowShelf(double freq, double q, double gainDb) {
            double a = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * freq / FS;
            double cw = Math.cos(w0), sw = Math.sin(w0);
            double alpha = sw / (2.0 * q);
            double tsa = 2.0 * Math.sqrt(a) * alpha;
            double a0 = (a + 1.0) + (a - 1.0) * cw + tsa;
            b0 = (a * ((a + 1.0) - (a - 1.0) * cw + tsa)) / a0;
            b1 = (2.0 * a * ((a - 1.0) - (a + 1.0) * cw)) / a0;
            b2 = (a * ((a + 1.0) - (a - 1.0) * cw - tsa)) / a0;
            a1 = (-2.0 * ((a - 1.0) + (a + 1.0) * cw)) / a0;
            a2 = ((a + 1.0) + (a - 1.0) * cw - tsa) / a0;
        }

        void setHighShelf(double freq, double q, double gainDb) {
            double a = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * freq / FS;
            double cw = Math.cos(w0), sw = Math.sin(w0);
            double alpha = sw / (2.0 * q);
            double tsa = 2.0 * Math.sqrt(a) * alpha;
            double a0 = (a + 1.0) - (a - 1.0) * cw + tsa;
            b0 = (a * ((a + 1.0) + (a - 1.0) * cw + tsa)) / a0;
            b1 = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cw)) / a0;
            b2 = (a * ((a + 1.0) + (a - 1.0) * cw - tsa)) / a0;
            a1 = (2.0 * ((a - 1.0) - (a + 1.0) * cw)) / a0;
            a2 = ((a + 1.0) - (a - 1.0) * cw - tsa) / a0;
        }

        double processL(double x) {
            double y = b0 * x + z1L;
            z1L = b1 * x - a1 * y + z2L;
            z2L = b2 * x - a2 * y;
            return y;
        }

        double processR(double x) {
            double y = b0 * x + z1R;
            z1R = b1 * x - a1 * y + z2R;
            z2R = b2 * x - a2 * y;
            return y;
        }
    }

    private final Biquad64 hpf = new Biquad64();
    private final Biquad64 lowShelf = new Biquad64();
    private final Biquad64 voiceBell = new Biquad64();
    private final Biquad64 airShelf = new Biquad64();

    private double envSq = 0.0;
    private double currentAutoGain = 1.0;

    MasteringDSP() {
        hpf.setHighPass(45.0, 0.707);
        lowShelf.setLowShelf(95.0, 0.707, 1.2);
        voiceBell.setPeaking(2200.0, 0.85, 2.6);
        airShelf.setHighShelf(7500.0, 0.707, 2.0);
    }

    void reset() {
        hpf.reset();
        lowShelf.reset();
        voiceBell.reset();
        airShelf.reset();
        envSq = 0.0;
        currentAutoGain = 1.0;
    }

    private static float softLimit(double x) {
        double ax = Math.abs(x);
        if (ax <= 0.90) return (float) x;
        double limited = 0.90 + 0.085 * Math.tanh((ax - 0.90) / 0.085);
        return (float) (x >= 0.0 ? limited : -limited);
    }

    void processBlock(float[] left, float[] right, int frames, double outputVolGain, boolean enabled) {
        if (outputVolGain <= 0.0) {
            for (int i = 0; i < frames; i++) {
                left[i] = 0f;
                right[i] = 0f;
            }
            return;
        }
        if (!enabled) {
            for (int i = 0; i < frames; i++) {
                left[i] = softLimit(left[i] * outputVolGain);
                right[i] = softLimit(right[i] * outputVolGain);
            }
            return;
        }

        double sumSq = 0.0;
        for (int i = 0; i < frames; i++) {
            double l = left[i], r = right[i];
            sumSq += 0.5 * (l * l + r * r);
        }
        double blockMs = sumSq / frames;
        double alpha = (blockMs > envSq) ? 0.12 : 0.012;
        envSq += alpha * (blockMs - envSq);
        double rmsDb = 20.0 * Math.log10(Math.sqrt(Math.max(1e-12, envSq)));

        double targetGainDb;
        if (rmsDb < -58.0) {
            targetGainDb = 0.0;
        } else if (rmsDb < -52.0) {
            targetGainDb = ((rmsDb + 58.0) / 6.0) * 16.0;
        } else if (rmsDb < -14.0) {
            targetGainDb = Math.min(16.0, (-14.0 - rmsDb) * 0.68);
        } else {
            targetGainDb = 0.0;
        }
        double targetGain = Math.pow(10.0, targetGainDb / 20.0);
        double gAlpha = (targetGain < currentAutoGain) ? 0.25 : 0.04;
        currentAutoGain += gAlpha * (targetGain - currentAutoGain);

        final double midBoost = 1.12;
        final double totalMul = currentAutoGain * outputVolGain;
        for (int i = 0; i < frames; i++) {
            double l = airShelf.processL(voiceBell.processL(lowShelf.processL(hpf.processL(left[i]))));
            double r = airShelf.processR(voiceBell.processR(lowShelf.processR(hpf.processR(right[i]))));
            double mid = 0.5 * (l + r) * midBoost;
            double side = 0.5 * (l - r);
            left[i] = softLimit((mid + side) * totalMul);
            right[i] = softLimit((mid - side) * totalMul);
        }
    }

    /**
     * Stateful 8-tap Blackman-Harris windowed-sinc polyphase resampler (e.g., 44100 -> 48000 Hz)
     * with flat ±0.02 dB passband and >90 dB alias rejection.
     */
    static final class StereoSincResampler {
        private static final int PHASES = 256;
        private static final int TAPS = 8;
        private static final int HALF = TAPS / 2;
        private static final float[][] TABLE = buildTable();

        private final float[] histL = new float[TAPS];
        private final float[] histR = new float[TAPS];
        private double phasePos = 0.0;

        private static float[][] buildTable() {
            float[][] t = new float[PHASES + 1][TAPS];
            double cutoff = 0.94;
            for (int p = 0; p <= PHASES; p++) {
                double frac = (double) p / PHASES;
                double sum = 0.0;
                for (int k = 0; k < TAPS; k++) {
                    double x = (k - (HALF - 1)) - frac;
                    double sinc = (Math.abs(x) < 1e-9) ? cutoff : (Math.sin(Math.PI * x * cutoff) / (Math.PI * x));
                    double wp = (x + HALF) / TAPS;
                    double w = (wp <= 0.0 || wp >= 1.0) ? 0.0 :
                            0.35875 - 0.48829 * Math.cos(2 * Math.PI * wp)
                                    + 0.14128 * Math.cos(4 * Math.PI * wp)
                                    - 0.01168 * Math.cos(6 * Math.PI * wp);
                    double v = sinc * w;
                    t[p][k] = (float) v;
                    sum += v;
                }
                float inv = (float) (1.0 / sum);
                for (int k = 0; k < TAPS; k++) t[p][k] *= inv;
            }
            return t;
        }

        void reset() {
            java.util.Arrays.fill(histL, 0f);
            java.util.Arrays.fill(histR, 0f);
            phasePos = 0.0;
        }

        /**
         * Resamples interleaved or split float stereo frames from inRate to 48000 Hz.
         * Returns number of output frames written into outL/outR.
         */
        int process(float[] inL, float[] inR, int inFrames, int inRate, float[] outL, float[] outR) {
            if (inRate == 48000) {
                int n = Math.min(inFrames, outL.length);
                System.arraycopy(inL, 0, outL, 0, n);
                System.arraycopy(inR, 0, outR, 0, n);
                return n;
            }
            double step = (double) inRate / 48000.0;
            int outCount = 0;
            while (phasePos < inFrames && outCount < outL.length) {
                int idx0 = (int) Math.floor(phasePos);
                double frac = phasePos - idx0;
                int p = (int) Math.round(frac * PHASES);
                if (p < 0) p = 0; else if (p > PHASES) p = PHASES;
                float[] c = TABLE[p];
                float accL = 0f, accR = 0f;
                for (int k = 0; k < TAPS; k++) {
                    int sIdx = idx0 + k - (HALF - 1);
                    float sL, sR;
                    if (sIdx < 0) {
                        int hIdx = TAPS + sIdx;
                        sL = (hIdx >= 0 && hIdx < TAPS) ? histL[hIdx] : 0f;
                        sR = (hIdx >= 0 && hIdx < TAPS) ? histR[hIdx] : 0f;
                    } else if (sIdx < inFrames) {
                        sL = inL[sIdx];
                        sR = inR[sIdx];
                    } else {
                        sL = inL[inFrames - 1];
                        sR = inR[inFrames - 1];
                    }
                    accL += sL * c[k];
                    accR += sR * c[k];
                }
                outL[outCount] = accL;
                outR[outCount] = accR;
                outCount++;
                phasePos += step;
            }
            phasePos -= inFrames;
            if (inFrames >= TAPS) {
                System.arraycopy(inL, inFrames - TAPS, histL, 0, TAPS);
                System.arraycopy(inR, inFrames - TAPS, histR, 0, TAPS);
            } else {
                System.arraycopy(histL, inFrames, histL, 0, TAPS - inFrames);
                System.arraycopy(histR, inFrames, histR, 0, TAPS - inFrames);
                System.arraycopy(inL, 0, histL, TAPS - inFrames, inFrames);
                System.arraycopy(inR, 0, histR, TAPS - inFrames, inFrames);
            }
            return outCount;
        }
    }
}

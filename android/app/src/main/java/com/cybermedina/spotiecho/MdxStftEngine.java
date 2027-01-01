package com.cybermedina.spotiecho;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pure-Java multithreaded STFT / ISTFT engine for UVR MDX-Net models (44.1 kHz native).
 *
 * Exact mathematical parity with sing-for-android's stft_engine.cpp and PyTorch's
 * torch.stft(..., center=True, pad_mode="reflect", window=torch.hann_window(n_fft, periodic=True)):
 * - Supports N_FFT = 5120 (5 * 1024, UVR_MDXNET_KARA_2) and N_FFT = 6144 (3 * 2048, UVR_MDXNET_1_9703).
 * - HOP_LENGTH = 1024, N_FRAMES = 256, TOTAL_SAMPLES = 261,120 (~5.921 s @ 44.1 kHz), NUM_BINS = 2048.
 * - Tensor layout: [1, 4, NUM_BINS, N_FRAMES] where channel 0=L_re, 1=L_im, 2=R_re, 3=R_im.
 */
public final class MdxStftEngine {

    public static final int SAMPLE_RATE = 44100;
    public static final int HOP_LENGTH = 1024;
    public static final int N_FRAMES = 256;
    public static final int TOTAL_SAMPLES = HOP_LENGTH * (N_FRAMES - 1); // 261,120 frames (~5.921 s)
    public static final int NUM_BINS = 2048;
    public static final int TENSOR_FLOATS = 4 * NUM_BINS * N_FRAMES;     // 2,097,152 floats

    private static final int NUM_WORKERS = 4;

    private final ExecutorService pool;
    private int nFft;
    private int padSamples;
    private int paddedSamples;
    private float compensation;
    private boolean isInstrumental;

    private float[] window;
    private float[] olaInvNorm;
    private final float[][] paddedInput = new float[2][];
    private final float[][] workerPaddedOut = new float[NUM_WORKERS][];
    private final MixedRadixFft[] workerFfts = new MixedRadixFft[NUM_WORKERS];
    private final float[][] workerRealIn = new float[NUM_WORKERS][];
    private final float[][] workerSpecRe = new float[NUM_WORKERS][];
    private final float[][] workerSpecIm = new float[NUM_WORKERS][];

    public MdxStftEngine(int nFft, float compensation, boolean isInstrumental) {
        this.pool = Executors.newFixedThreadPool(NUM_WORKERS, r -> {
            Thread t = new Thread(r, "spotiecho-mdx-stft");
            t.setDaemon(true);
            return t;
        });
        configure(nFft, compensation, isInstrumental);
    }

    public synchronized void configure(int nFft, float compensation, boolean isInstrumental) {
        this.compensation = compensation;
        this.isInstrumental = isInstrumental;
        if (this.nFft == nFft && this.window != null) {
            return;
        }
        this.nFft = nFft;
        this.padSamples = nFft / 2;
        this.paddedSamples = TOTAL_SAMPLES + 2 * padSamples;

        // 1. Periodic Hann window matching torch.hann_window(n_fft, periodic=True)
        this.window = new float[nFft];
        for (int n = 0; n < nFft; n++) {
            this.window[n] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * n / nFft)));
        }

        // 2. Exact overlap-add squared-window normalization + 1/nFft IFFT scaling
        float[] olaSum = new float[paddedSamples];
        for (int t = 0; t < N_FRAMES; t++) {
            int start = t * HOP_LENGTH;
            for (int n = 0; n < nFft; n++) {
                float w = window[n];
                olaSum[start + n] += w * w;
            }
        }
        this.olaInvNorm = new float[paddedSamples];
        for (int s = 0; s < paddedSamples; s++) {
            olaInvNorm[s] = olaSum[s] > 1e-8f ? (1.0f / (olaSum[s] * nFft)) : 0f;
        }

        // 3. Per-channel reflect-padded input & per-worker scratch buffers
        paddedInput[0] = new float[paddedSamples];
        paddedInput[1] = new float[paddedSamples];
        for (int w = 0; w < NUM_WORKERS; w++) {
            workerPaddedOut[w] = new float[paddedSamples];
            workerFfts[w] = new MixedRadixFft(nFft);
            workerRealIn[w] = new float[nFft];
            workerSpecRe[w] = new float[nFft];
            workerSpecIm[w] = new float[nFft];
        }
    }

    /**
     * Forward STFT: interleaved stereo PCM [TOTAL_SAMPLES * 2] -> NCHW tensor [4 * NUM_BINS * N_FRAMES].
     */
    public synchronized void forward(float[] stereoPcm, float[] outTensor) {
        final int pad = padSamples;
        // Reflect padding matching torch.stft(..., center=True, pad_mode='reflect')
        for (int ch = 0; ch < 2; ch++) {
            float[] pin = paddedInput[ch];
            for (int k = 0; k < pad; k++) {
                pin[pad - 1 - k] = stereoPcm[(1 + k) * 2 + ch];
            }
            for (int i = 0; i < TOTAL_SAMPLES; i++) {
                pin[pad + i] = stereoPcm[i * 2 + ch];
            }
            for (int k = 0; k < pad; k++) {
                pin[pad + TOTAL_SAMPLES + k] = stereoPcm[(TOTAL_SAMPLES - 2 - k) * 2 + ch];
            }
        }

        final int totalTasks = 2 * N_FRAMES; // 512
        final int perWorker = totalTasks / NUM_WORKERS; // 128
        final int fftLen = this.nFft;
        final boolean isInst = this.isInstrumental;
        final float[] win = this.window;
        final int planeStride = NUM_BINS * N_FRAMES;

        CountDownLatch latch = new CountDownLatch(NUM_WORKERS);
        for (int w = 0; w < NUM_WORKERS; w++) {
            final int workerIdx = w;
            pool.execute(() -> {
                try {
                    int startTask = workerIdx * perWorker;
                    int endTask = startTask + perWorker;
                    MixedRadixFft fft = workerFfts[workerIdx];
                    float[] fin = workerRealIn[workerIdx];
                    float[] outRe = workerSpecRe[workerIdx];
                    float[] outIm = workerSpecIm[workerIdx];

                    for (int task = startTask; task < endTask; task++) {
                        int ch = task / N_FRAMES;
                        int t = task % N_FRAMES;
                        int startSample = t * HOP_LENGTH;
                        float[] pin = paddedInput[ch];
                        for (int n = 0; n < fftLen; n++) {
                            fin[n] = pin[startSample + n] * win[n];
                        }
                        fft.forwardReal(fin, outRe, outIm, NUM_BINS);

                        int reBase = (ch * 2) * planeStride + t;
                        int imBase = (ch * 2 + 1) * planeStride + t;
                        int startBin = 0;
                        if (!isInst) {
                            // UVR MDX-NET vocal models zero bins 0, 1, 2
                            for (int b = 0; b < 3; b++) {
                                outTensor[reBase + b * N_FRAMES] = 0f;
                                outTensor[imBase + b * N_FRAMES] = 0f;
                            }
                            startBin = 3;
                        }
                        for (int b = startBin; b < NUM_BINS; b++) {
                            outTensor[reBase + b * N_FRAMES] = outRe[b];
                            outTensor[imBase + b * N_FRAMES] = outIm[b];
                        }
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        awaitLatch(latch);
    }

    /**
     * Inverse STFT: NCHW tensor [4 * NUM_BINS * N_FRAMES] -> interleaved stereo PCM [TOTAL_SAMPLES * 2].
     */
    public synchronized void inverse(float[] inTensor, float[] outStereoPcm) {
        final int totalTasks = 2 * N_FRAMES; // 512
        final int perWorker = totalTasks / NUM_WORKERS; // 128
        final int fftLen = this.nFft;
        final int pad = this.padSamples;
        final int paddedLen = this.paddedSamples;
        final float[] win = this.window;
        final int planeStride = NUM_BINS * N_FRAMES;

        CountDownLatch latch = new CountDownLatch(NUM_WORKERS);
        for (int w = 0; w < NUM_WORKERS; w++) {
            final int workerIdx = w;
            pool.execute(() -> {
                try {
                    int startTask = workerIdx * perWorker;
                    int endTask = startTask + perWorker;
                    float[] pout = workerPaddedOut[workerIdx];
                    Arrays.fill(pout, 0, paddedLen, 0f);

                    MixedRadixFft fft = workerFfts[workerIdx];
                    float[] specRe = workerSpecRe[workerIdx];
                    float[] specIm = workerSpecIm[workerIdx];
                    float[] fout = workerRealIn[workerIdx];
                    int half = fftLen / 2;
                    int copyBins = Math.min(NUM_BINS, half + 1);

                    for (int task = startTask; task < endTask; task++) {
                        int ch = task / N_FRAMES;
                        int t = task % N_FRAMES;
                        int startSample = t * HOP_LENGTH;
                        int reBase = (ch * 2) * planeStride + t;
                        int imBase = (ch * 2 + 1) * planeStride + t;

                        // DC bin
                        specRe[0] = inTensor[reBase];
                        specIm[0] = 0f;

                        // Predicted bins 1..copyBins-1 with Hermitian mirror
                        for (int b = 1; b < copyBins; b++) {
                            float re = inTensor[reBase + b * N_FRAMES];
                            float im = inTensor[imBase + b * N_FRAMES];
                            specRe[b] = re;
                            specIm[b] = im;
                            specRe[fftLen - b] = re;
                            specIm[fftLen - b] = -im;
                        }
                        // Zero-pad cutoff bins copyBins..half (and mirror)
                        for (int b = copyBins; b <= half; b++) {
                            specRe[b] = 0f;
                            specIm[b] = 0f;
                            if (b < half) {
                                specRe[fftLen - b] = 0f;
                                specIm[fftLen - b] = 0f;
                            }
                        }

                        fft.inverseReal(specRe, specIm, fout);

                        for (int n = 0; n < fftLen; n++) {
                            pout[startSample + n] += fout[n] * win[n];
                        }
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        awaitLatch(latch);

        // Combine per-channel workers: w0+w1 -> Left (tasks 0..255), w2+w3 -> Right (tasks 256..511)
        final float[] norm = this.olaInvNorm;
        final float comp = this.compensation;
        final float[] pL0 = workerPaddedOut[0];
        final float[] pL1 = workerPaddedOut[1];
        final float[] pR0 = workerPaddedOut[2];
        final float[] pR1 = workerPaddedOut[3];
        for (int i = 0; i < TOTAL_SAMPLES; i++) {
            int s = pad + i;
            float scale = norm[s] * comp;
            outStereoPcm[i * 2] = (pL0[s] + pL1[s]) * scale;
            outStereoPcm[i * 2 + 1] = (pR0[s] + pR1[s]) * scale;
        }
    }

    public void close() {
        pool.shutdownNow();
    }

    private static void awaitLatch(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /**
     * Fast mixed-radix Cooley-Tukey FFT for N = R * M where R in {1, 3, 5} and M is a power of 2
     * (handles N = 5120 = 5 * 1024 and N = 6144 = 3 * 2048 with float32 machine-epsilon precision).
     */
    private static final class MixedRadixFft {
        final int N, R, M;
        final int[] bitRev;
        final float[] cosM, sinM;
        final float[] cosN, sinN;
        final float[] subRe, subIm;

        MixedRadixFft(int n) {
            this.N = n;
            int r = 1;
            int m = n;
            while (m % 3 == 0) { r *= 3; m /= 3; }
            while (m % 5 == 0) { r *= 5; m /= 5; }
            if ((m & (m - 1)) != 0 || (r != 1 && r != 3 && r != 5)) {
                throw new IllegalArgumentException("Unsupported MDX FFT size: " + n);
            }
            this.R = r;
            this.M = m;
            this.bitRev = new int[M];
            int bits = Integer.numberOfTrailingZeros(M);
            for (int i = 0; i < M; i++) {
                bitRev[i] = Integer.reverse(i) >>> (32 - bits);
            }
            this.cosM = new float[M / 2];
            this.sinM = new float[M / 2];
            for (int i = 0; i < M / 2; i++) {
                double a = 2.0 * Math.PI * i / M;
                cosM[i] = (float) Math.cos(a);
                sinM[i] = (float) Math.sin(a);
            }
            this.cosN = new float[N];
            this.sinN = new float[N];
            for (int i = 0; i < N; i++) {
                double a = 2.0 * Math.PI * i / N;
                cosN[i] = (float) Math.cos(a);
                sinN[i] = (float) Math.sin(a);
            }
            this.subRe = new float[N];
            this.subIm = new float[N];
        }

        private void fftRadix2(float[] re, float[] im, int off, boolean inv) {
            for (int i = 0; i < M; i++) {
                int j = bitRev[i];
                if (i < j) {
                    float tr = re[off + i]; re[off + i] = re[off + j]; re[off + j] = tr;
                    float ti = im[off + i]; im[off + i] = im[off + j]; im[off + j] = ti;
                }
            }
            for (int len = 2; len <= M; len <<= 1) {
                int half = len >> 1;
                int step = M / len;
                for (int i = 0; i < M; i += len) {
                    for (int j = 0; j < half; j++) {
                        int tw = j * step;
                        float wr = cosM[tw];
                        float wi = inv ? sinM[tw] : -sinM[tw];
                        int u = off + i + j;
                        int v = u + half;
                        float vr = re[v] * wr - im[v] * wi;
                        float vi = re[v] * wi + im[v] * wr;
                        re[v] = re[u] - vr;
                        im[v] = im[u] - vi;
                        re[u] += vr;
                        im[u] += vi;
                    }
                }
            }
        }

        void forwardReal(float[] realIn, float[] outRe, float[] outIm, int outBins) {
            final int mask = M - 1;
            if (R == 1) {
                System.arraycopy(realIn, 0, subRe, 0, N);
                Arrays.fill(subIm, 0, N, 0f);
                fftRadix2(subRe, subIm, 0, false);
                System.arraycopy(subRe, 0, outRe, 0, outBins);
                System.arraycopy(subIm, 0, outIm, 0, outBins);
                return;
            }
            for (int r = 0; r < R; r++) {
                int base = r * M;
                for (int m = 0; m < M; m++) {
                    subRe[base + m] = realIn[m * R + r];
                    subIm[base + m] = 0f;
                }
                fftRadix2(subRe, subIm, base, false);
            }
            if (R == 3) {
                int b1 = M, b2 = 2 * M;
                for (int k = 0; k < outBins; k++) {
                    int m = k & mask;
                    float x0r = subRe[m], x0i = subIm[m];
                    float w1r = cosN[k], w1i = -sinN[k];
                    float x1r = subRe[b1 + m] * w1r - subIm[b1 + m] * w1i;
                    float x1i = subRe[b1 + m] * w1i + subIm[b1 + m] * w1r;
                    int k2 = (2 * k) % N;
                    float w2r = cosN[k2], w2i = -sinN[k2];
                    float x2r = subRe[b2 + m] * w2r - subIm[b2 + m] * w2i;
                    float x2i = subRe[b2 + m] * w2i + subIm[b2 + m] * w2r;
                    outRe[k] = x0r + x1r + x2r;
                    outIm[k] = x0i + x1i + x2i;
                }
            } else {
                // R == 5
                for (int k = 0; k < outBins; k++) {
                    int m = k & mask;
                    float sr = subRe[m], si = subIm[m];
                    for (int r = 1; r < 5; r++) {
                        int kr = (r * k) % N;
                        float wr = cosN[kr], wi = -sinN[kr];
                        float xr = subRe[r * M + m], xi = subIm[r * M + m];
                        sr += xr * wr - xi * wi;
                        si += xr * wi + xi * wr;
                    }
                    outRe[k] = sr;
                    outIm[k] = si;
                }
            }
        }

        void inverseReal(float[] specRe, float[] specIm, float[] realOut) {
            final int mask = M - 1;
            if (R == 1) {
                System.arraycopy(specRe, 0, subRe, 0, N);
                System.arraycopy(specIm, 0, subIm, 0, N);
                fftRadix2(subRe, subIm, 0, true);
                System.arraycopy(subRe, 0, realOut, 0, N);
                return;
            }
            for (int r = 0; r < R; r++) {
                int base = r * M;
                for (int m = 0; m < M; m++) {
                    int idx = m * R + r;
                    subRe[base + m] = specRe[idx];
                    subIm[base + m] = specIm[idx];
                }
                fftRadix2(subRe, subIm, base, true);
            }
            if (R == 3) {
                int b1 = M, b2 = 2 * M;
                for (int n = 0; n < N; n++) {
                    int m = n & mask;
                    float x0r = subRe[m];
                    float w1r = cosN[n], w1i = sinN[n];
                    float x1r = subRe[b1 + m] * w1r - subIm[b1 + m] * w1i;
                    int n2 = (2 * n) % N;
                    float w2r = cosN[n2], w2i = sinN[n2];
                    float x2r = subRe[b2 + m] * w2r - subIm[b2 + m] * w2i;
                    realOut[n] = x0r + x1r + x2r;
                }
            } else {
                // R == 5
                for (int n = 0; n < N; n++) {
                    int m = n & mask;
                    float sr = subRe[m];
                    for (int r = 1; r < 5; r++) {
                        int nr = (r * n) % N;
                        float wr = cosN[nr], wi = sinN[nr];
                        sr += subRe[r * M + m] * wr - subIm[r * M + m] * wi;
                    }
                    realOut[n] = sr;
                }
            }
        }
    }
}

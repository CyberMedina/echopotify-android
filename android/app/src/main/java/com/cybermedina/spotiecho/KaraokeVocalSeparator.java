package com.cybermedina.spotiecho;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Real-time On-Device Karaoke Vocal Separator (Apple Music Sing style) for Android.
 *
 * Primary AI Engine: Oppo Band-SCNet (4.72 MB ONNX, 48 kHz stereo, 2048-pt STFT,
 * hop 512, 8 frames = 85.3 ms block, 32 ms algorithmic lookahead, 4 stems:
 * group 0 = vocals, groups 1+2+3 = accompaniment).
 *
 * Automatic Fallback Engine: Zero-latency 3-band Mid/Side Biquad DSP used while
 * the 4.72 MB model downloads on first use or on slow CPUs that cannot sustain
 * >1.0x real-time neural inference.
 */
public class KaraokeVocalSeparator {
    private static final String TAG = "SpotiEchoKaraoke";

    public static final String MODEL_FILE_NAME = "band_scnet.onnx";
    public static final String MODEL_DOWNLOAD_URL =
        "https://huggingface.co/Francasio/sing-android-weights-db/resolve/main/band_scnet.onnx";
    private static final long MIN_MODEL_BYTES = 4_000_000L;

    // Band-SCNet exact streaming spectral geometry
    private static final int SRC_RATE = 44100;
    private static final int MODEL_RATE = 48000;
    private static final int N_FFT = 2048;
    private static final int HOP = 512;
    private static final int FRAMES = 8;
    private static final int BINS = 1024;
    private static final int HISTORY = 1536;
    private static final int BLOCK = HOP * FRAMES; // 4096 stereo frames @ 48kHz (~85.33 ms)
    private static final int PLANES_IN = 4;
    private static final int PLANES_OUT = 16;
    private static final int INPUT_SIZE = BINS * FRAMES * PLANES_IN;   // 131,072
    private static final int OUTPUT_SIZE = BINS * FRAMES * PLANES_OUT; // 524,288
    private static final int OLA_LEN = (FRAMES + 3 - 1) * HOP + N_FFT; // 7,168
    private static final float BLOCK_DURATION_MS = (BLOCK * 1000.0f) / MODEL_RATE; // 85.333 ms

    public interface EventListener {
        void onKaraokeEvent(String jsonPayload);
    }

    private final Context appContext;
    private final EventListener listener;
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final Object modelLock = new Object();

    // User-controlled state (volatile for lock-free audio thread reads)
    private volatile boolean enabled = false;
    private volatile float targetVocalLevel = 0.20f; // 0.0 = mute vocals, 0.20 = Apple Music default, 1.0 = original
    private volatile String engineMode = "auto";     // "auto", "ai", "dsp"
    private volatile String activeEngine = "off";    // "off", "ai", "dsp"
    private volatile boolean modelReady = false;
    private volatile boolean downloading = false;
    private volatile int downloadProgress = 0;
    private volatile String lastError = "";
    private volatile float smoothedRtf = 0f;         // Real-time factor (>1.0 means faster than real time)
    private volatile float lastInferMs = 0f;
    private volatile boolean aiAutoThrottled = false;

    // Smoothed vocal gain to avoid zipper noise while dragging slider
    private float currentVocalLevel = 0.20f;
    private int slowBlockStreak = 0;
    private int aiBlocksProcessed = 0;

    // ONNX Runtime state (guarded by modelLock)
    private OrtEnvironment ortEnv = null;
    private OrtSession ortSession = null;
    private String mainInName = null;
    private String mainOutName = null;
    private final List<String> stateInNames = new ArrayList<>();
    private final List<String> stateOutNames = new ArrayList<>();
    private FloatBuffer mainInBuffer = null;
    private OnnxTensor mainInTensor = null;
    private FloatBuffer[] stateBuffersA = null;
    private FloatBuffer[] stateBuffersB = null;
    private OnnxTensor[] stateTensorsA = null;
    private OnnxTensor[] stateTensorsB = null;
    private int pingPong = 0;
    private volatile boolean pendingReset = false;

    // Precomputed Radix-2 FFT + Hamming OLA tables (zero allocation in audio loop)
    private final int[] bitRev = new int[N_FFT];
    private final float[] cosTab = new float[N_FFT / 2];
    private final float[] sinTab = new float[N_FFT / 2];
    private final float[] window = new float[N_FFT];
    private final float[] olaDenom = new float[OLA_LEN];

    // STFT/ISTFT streaming work buffers (audio thread only)
    private final float[] stftHistory = new float[HISTORY * 2];
    private final float[] stftScratch = new float[(HISTORY + BLOCK) * 2];
    private final float[] prevSynFrames = new float[2 * 3 * 2 * N_FFT]; // [lane][3][ch][N_FFT]
    private final float[] olaBuf = new float[OLA_LEN * 2 * 2];
    private final float[] fftRe = new float[N_FFT];
    private final float[] fftIm = new float[N_FFT];
    private final float[] spectralIn = new float[INPUT_SIZE];
    private final float[] spectralOut = new float[OUTPUT_SIZE];
    private final float[] vocals48k = new float[BLOCK * 2];
    private final float[] accomp48k = new float[BLOCK * 2];
    private final float[] mixed48k = new float[BLOCK * 2];

    // 44.1 kHz <-> 48 kHz streaming resampler state (audio thread only)
    private final float[] inBlock48k = new float[BLOCK * 2];
    private int inBlock48kFrames = 0;
    private double upPhase = 0.0;
    private float upPrevL = 0f, upPrevR = 0f;
    private boolean upHasPrev = false;

    private double downPhase = 0.0;
    private float downPrevL = 0f, downPrevR = 0f;
    private boolean downHasPrev = false;

    // Output PCM ring buffer (44.1 kHz S16LE bytes ready for AudioTrack)
    private byte[] outQueue = new byte[65536];
    private int outQueueHead = 0;
    private int outQueueTail = 0;
    private byte[] returnScratch = new byte[16384];

    // 3-band Mid/Side Biquad DSP fallback state (audio thread only)
    private final BiquadFilter midLpL = new BiquadFilter();
    private final BiquadFilter midLpR = new BiquadFilter();
    private final BiquadFilter midHpL = new BiquadFilter();
    private final BiquadFilter midHpR = new BiquadFilter();

    public KaraokeVocalSeparator(Context context, EventListener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        initFftAndWindowTables();
        initDspFilters();
        File f = getModelFile();
        this.modelReady = f.exists() && f.length() >= MIN_MODEL_BYTES;
    }

    private void initFftAndWindowTables() {
        int bits = Integer.numberOfTrailingZeros(N_FFT);
        for (int i = 0; i < N_FFT; i++) {
            int rev = Integer.reverse(i) >>> (32 - bits);
            bitRev[i] = rev;
        }
        for (int i = 0; i < N_FFT / 2; i++) {
            double angle = 2.0 * Math.PI * i / N_FFT;
            cosTab[i] = (float) Math.cos(angle);
            sinTab[i] = (float) Math.sin(angle);
        }
        for (int n = 0; n < N_FFT; n++) {
            window[n] = (float) (0.54 - 0.46 * Math.cos(2.0 * Math.PI * n / (N_FFT - 1)));
        }
        Arrays.fill(olaDenom, 0f);
        int olaFrames = FRAMES + 3; // 11 windows
        for (int j = 0; j < olaFrames; j++) {
            int start = j * HOP;
            for (int i = 0; i < N_FFT; i++) {
                float w = window[i];
                olaDenom[start + i] += w * w;
            }
        }
    }

    private void initDspFilters() {
        // Low crossover at 220 Hz (preserves bass/kick), High crossover at 4600 Hz (preserves cymbals/air)
        midLpL.setLowPass(SRC_RATE, 220.0, 0.7071);
        midLpR.setLowPass(SRC_RATE, 220.0, 0.7071);
        midHpL.setHighPass(SRC_RATE, 4600.0, 0.7071);
        midHpR.setHighPass(SRC_RATE, 4600.0, 0.7071);
    }

    public File getModelFile() {
        File dir = new File(appContext.getFilesDir(), "models");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, MODEL_FILE_NAME);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isModelReady() {
        return modelReady;
    }

    public int getEffectiveLatencyMs() {
        if (!enabled) return 0;
        if ("ai".equals(activeEngine)) {
            // 32 ms STFT lookahead + ~85 ms block framing
            return 115;
        }
        return 0;
    }

    public void setEnabled(boolean enable, float vocalLevel) {
        float clamped = Math.max(0.0f, Math.min(1.0f, vocalLevel));
        boolean wasEnabled = this.enabled;
        this.targetVocalLevel = clamped;
        this.enabled = enable;
        if (enable && !wasEnabled) {
            this.currentVocalLevel = clamped;
            this.aiAutoThrottled = false;
            this.slowBlockStreak = 0;
            this.pendingReset = true;
            if (modelReady && !"dsp".equals(engineMode)) {
                ioExecutor.execute(this::ensureSessionLoaded);
            } else if (!modelReady && !"dsp".equals(engineMode) && !downloading) {
                downloadModelAsync();
            }
        } else if (!enable && wasEnabled) {
            this.activeEngine = "off";
            this.pendingReset = true;
        }
        emitStatusEvent("state");
    }

    public void setVocalLevel(float vocalLevel) {
        this.targetVocalLevel = Math.max(0.0f, Math.min(1.0f, vocalLevel));
    }

    public void setEngineMode(String mode) {
        if ("ai".equals(mode) || "dsp".equals(mode) || "auto".equals(mode)) {
            this.engineMode = mode;
            if (!"dsp".equals(mode)) {
                this.aiAutoThrottled = false;
                this.slowBlockStreak = 0;
                if (modelReady && enabled) {
                    ioExecutor.execute(this::ensureSessionLoaded);
                }
            }
            emitStatusEvent("mode");
        }
    }

    public void reset() {
        this.pendingReset = true;
    }

    public void downloadModelAsync() {
        if (downloading) return;
        File existing = getModelFile();
        if (existing.exists() && existing.length() >= MIN_MODEL_BYTES) {
            modelReady = true;
            downloadProgress = 100;
            emitStatusEvent("model_ready");
            if (enabled && !"dsp".equals(engineMode)) {
                ioExecutor.execute(this::ensureSessionLoaded);
            }
            return;
        }
        downloading = true;
        downloadProgress = 0;
        lastError = "";
        emitStatusEvent("download_start");

        ioExecutor.execute(() -> {
            File target = getModelFile();
            File tmp = new File(target.getParentFile(), MODEL_FILE_NAME + ".tmp");
            HttpURLConnection conn = null;
            try {
                URL url = new URL(MODEL_DOWNLOAD_URL);
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", "SpotiEcho-Android/1.3");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IllegalStateException("HTTP " + code);
                }
                long total = conn.getContentLengthLong();
                long downloaded = 0L;
                int lastPct = -1;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384);
                     FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[16384];
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        out.write(buf, 0, read);
                        downloaded += read;
                        if (total > 0) {
                            int pct = (int) Math.min(99, (downloaded * 100L) / total);
                            if (pct != lastPct && (pct - lastPct >= 3 || pct >= 99)) {
                                lastPct = pct;
                                downloadProgress = pct;
                                emitStatusEvent("download_progress");
                            }
                        }
                    }
                    out.flush();
                }
                if (tmp.length() < MIN_MODEL_BYTES) {
                    throw new IllegalStateException("Downloaded file too small: " + tmp.length());
                }
                if (target.exists()) target.delete();
                if (!tmp.renameTo(target)) {
                    throw new IllegalStateException("Failed to finalize model file");
                }
                modelReady = true;
                downloading = false;
                downloadProgress = 100;
                lastError = "";
                Log.i(TAG, "Band-SCNet model downloaded (" + target.length() + " bytes)");
                emitStatusEvent("model_ready");
                if (enabled && !"dsp".equals(engineMode)) {
                    ensureSessionLoaded();
                }
            } catch (Exception e) {
                downloading = false;
                downloadProgress = 0;
                lastError = e.getMessage() != null ? e.getMessage() : "download_failed";
                if (tmp.exists()) tmp.delete();
                Log.w(TAG, "Model download failed: " + lastError);
                emitStatusEvent("download_error");
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    public boolean deleteModel() {
        closeSession();
        File f = getModelFile();
        boolean deleted = !f.exists() || f.delete();
        modelReady = false;
        downloadProgress = 0;
        if (enabled) activeEngine = "dsp";
        emitStatusEvent("model_deleted");
        return deleted;
    }

    private void ensureSessionLoaded() {
        synchronized (modelLock) {
            if (ortSession != null) return;
            File modelFile = getModelFile();
            if (!modelFile.exists() || modelFile.length() < MIN_MODEL_BYTES) {
                modelReady = false;
                return;
            }
            try {
                if (ortEnv == null) {
                    ortEnv = OrtEnvironment.getEnvironment();
                }
                int cores = Math.max(2, Runtime.getRuntime().availableProcessors());
                int threads = Math.min(4, Math.max(2, cores / 2));

                OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                opts.setIntraOpNumThreads(threads);
                opts.setInterOpNumThreads(1);
                try {
                    Map<String, String> xnnOpts = new HashMap<>();
                    xnnOpts.put("intra_op_num_threads", String.valueOf(threads));
                    opts.addXnnpack(xnnOpts);
                } catch (Throwable ignored) {
                    // XNNPACK EP is optional; standard optimized CPU EP handles all ops cleanly
                }

                OrtSession session = ortEnv.createSession(modelFile.getAbsolutePath(), opts);
                List<String> inNames = new ArrayList<>(session.getInputNames());
                List<String> outNames = new ArrayList<>(session.getOutputNames());
                if (inNames.size() != 29 || outNames.size() != 29) {
                    session.close();
                    throw new IllegalStateException("Unexpected Band-SCNet IO count: " + inNames.size() + "/" + outNames.size());
                }

                String mIn = inNames.get(0);
                String mOut = outNames.get(0);
                TensorInfo mInInfo = (TensorInfo) session.getInputInfo().get(mIn).getInfo();
                long[] mInShape = mInInfo.getShape();

                List<String> sIn = new ArrayList<>(inNames.subList(1, inNames.size()));
                List<String> sOut = new ArrayList<>(outNames.subList(1, outNames.size()));
                Comparator<String> suffixCmp = (a, b) -> Integer.compare(parseTrailingInt(a), parseTrailingInt(b));
                Collections.sort(sIn, suffixCmp);
                Collections.sort(sOut, suffixCmp);

                mainInBuffer = ByteBuffer.allocateDirect(INPUT_SIZE * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
                mainInTensor = OnnxTensor.createTensor(ortEnv, mainInBuffer, mInShape);

                stateBuffersA = new FloatBuffer[28];
                stateBuffersB = new FloatBuffer[28];
                stateTensorsA = new OnnxTensor[28];
                stateTensorsB = new OnnxTensor[28];

                for (int s = 0; s < 28; s++) {
                    TensorInfo ti = (TensorInfo) session.getInputInfo().get(sIn.get(s)).getInfo();
                    long[] shape = ti.getShape();
                    int count = 1;
                    for (long d : shape) count *= (int) (d > 0 ? d : 1);
                    stateBuffersA[s] = ByteBuffer.allocateDirect(count * 4)
                        .order(ByteOrder.nativeOrder()).asFloatBuffer();
                    stateBuffersB[s] = ByteBuffer.allocateDirect(count * 4)
                        .order(ByteOrder.nativeOrder()).asFloatBuffer();
                    stateTensorsA[s] = OnnxTensor.createTensor(ortEnv, stateBuffersA[s], shape);
                    stateTensorsB[s] = OnnxTensor.createTensor(ortEnv, stateBuffersB[s], shape);
                }

                mainInName = mIn;
                mainOutName = mOut;
                stateInNames.clear();
                stateInNames.addAll(sIn);
                stateOutNames.clear();
                stateOutNames.addAll(sOut);
                pingPong = 0;
                ortSession = session;
                lastError = "";
                pendingReset = true;
                Log.i(TAG, "Band-SCNet ONNX session initialized (threads=" + threads + ", shape=" + Arrays.toString(mInShape) + ")");
                emitStatusEvent("ai_loaded");
            } catch (Throwable t) {
                lastError = "onnx_init:" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                Log.w(TAG, "Failed to initialize Band-SCNet ONNX session: " + lastError);
                closeSessionLocked();
                emitStatusEvent("ai_error");
            }
        }
    }

    private static int parseTrailingInt(String name) {
        int idx = name.lastIndexOf('_');
        if (idx < 0 || idx + 1 >= name.length()) return Integer.MAX_VALUE;
        try {
            return Integer.parseInt(name.substring(idx + 1));
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    private void resetInternalStateLocked() {
        Arrays.fill(stftHistory, 0f);
        Arrays.fill(prevSynFrames, 0f);
        inBlock48kFrames = 0;
        upPhase = 0.0;
        upHasPrev = false;
        downPhase = 0.0;
        downHasPrev = false;
        outQueueHead = 0;
        outQueueTail = 0;
        midLpL.reset();
        midLpR.reset();
        midHpL.reset();
        midHpR.reset();
        if (stateBuffersA != null && stateBuffersB != null) {
            for (int s = 0; s < 28; s++) {
                zeroBuffer(stateBuffersA[s]);
                zeroBuffer(stateBuffersB[s]);
            }
            pingPong = 0;
        }
    }

    private static void zeroBuffer(FloatBuffer fb) {
        if (fb == null) return;
        fb.clear();
        int cap = fb.capacity();
        for (int i = 0; i < cap; i++) fb.put(i, 0f);
        fb.rewind();
    }

    public void closeSession() {
        synchronized (modelLock) {
            closeSessionLocked();
        }
    }

    private void closeSessionLocked() {
        try { if (mainInTensor != null) mainInTensor.close(); } catch (Throwable ignored) { }
        mainInTensor = null;
        mainInBuffer = null;
        if (stateTensorsA != null) {
            for (OnnxTensor t : stateTensorsA) {
                try { if (t != null) t.close(); } catch (Throwable ignored) { }
            }
            stateTensorsA = null;
        }
        if (stateTensorsB != null) {
            for (OnnxTensor t : stateTensorsB) {
                try { if (t != null) t.close(); } catch (Throwable ignored) { }
            }
            stateTensorsB = null;
        }
        stateBuffersA = null;
        stateBuffersB = null;
        try { if (ortSession != null) ortSession.close(); } catch (Throwable ignored) { }
        ortSession = null;
    }

    /**
     * Processes a stereo S16LE 44.1 kHz PCM chunk from librespot.
     * Returns the byte array to write to AudioTrack (length returned in outLen[0]).
     * When karaoke is OFF, returns the original buffer untouched with zero overhead.
     */
    public byte[] processPcmS16LE(byte[] input, int alignedBytes, int[] outLen) {
        if (!enabled || alignedBytes <= 0) {
            if (pendingReset) {
                pendingReset = false;
                synchronized (modelLock) {
                    resetInternalStateLocked();
                }
            }
            if (!"off".equals(activeEngine)) {
                activeEngine = "off";
            }
            outLen[0] = alignedBytes;
            return input;
        }

        if (pendingReset) {
            pendingReset = false;
            synchronized (modelLock) {
                resetInternalStateLocked();
            }
        }

        boolean wantAi = !"dsp".equals(engineMode) && !aiAutoThrottled && ortSession != null;
        if (wantAi) {
            if (!"ai".equals(activeEngine)) {
                activeEngine = "ai";
                emitStatusEvent("engine_ai");
            }
            return processAiChunk(input, alignedBytes, outLen);
        } else {
            if (!"dsp".equals(activeEngine)) {
                activeEngine = "dsp";
                emitStatusEvent("engine_dsp");
            }
            processDspInPlace(input, alignedBytes);
            outLen[0] = alignedBytes;
            return input;
        }
    }

    /**
     * Real-time Oppo Band-SCNet AI separation path (44.1k -> 48k -> STFT -> ONNX -> ISTFT -> 44.1k).
     */
    private byte[] processAiChunk(byte[] input, int alignedBytes, int[] outLen) {
        int inFrames44k = alignedBytes / 4;
        final double step44Per48 = (double) SRC_RATE / (double) MODEL_RATE; // 0.91875

        // Convert incoming S16LE stereo to float & stream-resample 44.1 kHz -> 48 kHz
        for (int i = 0; i < inFrames44k; i++) {
            int bi = i * 4;
            float curL = ((short) ((input[bi] & 0xFF) | (input[bi + 1] << 8))) * (1.0f / 32768.0f);
            float curR = ((short) ((input[bi + 2] & 0xFF) | (input[bi + 3] << 8))) * (1.0f / 32768.0f);
            if (!upHasPrev) {
                upPrevL = curL;
                upPrevR = curR;
                upHasPrev = true;
            }
            while (upPhase < 1.0) {
                float a = (float) upPhase;
                int dst = inBlock48kFrames * 2;
                inBlock48k[dst] = upPrevL + (curL - upPrevL) * a;
                inBlock48k[dst + 1] = upPrevR + (curR - upPrevR) * a;
                inBlock48kFrames++;
                if (inBlock48kFrames >= BLOCK) {
                    runBandScnetBlock();
                    inBlock48kFrames = 0;
                }
                upPhase += step44Per48;
            }
            upPhase -= 1.0;
            upPrevL = curL;
            upPrevR = curR;
        }

        int avail = outQueueTail - outQueueHead;
        if (avail <= 0) {
            outLen[0] = 0;
            return returnScratch;
        }
        int toEmit = avail - (avail % 4);
        if (returnScratch.length < toEmit) {
            returnScratch = new byte[toEmit];
        }
        System.arraycopy(outQueue, outQueueHead, returnScratch, 0, toEmit);
        outQueueHead += toEmit;
        if (outQueueHead == outQueueTail) {
            outQueueHead = 0;
            outQueueTail = 0;
        } else if (outQueueHead > 16384) {
            int rem = outQueueTail - outQueueHead;
            System.arraycopy(outQueue, outQueueHead, outQueue, 0, rem);
            outQueueHead = 0;
            outQueueTail = rem;
        }
        outLen[0] = toEmit;
        return returnScratch;
    }

    private void runBandScnetBlock() {
        long t0 = SystemClock.elapsedRealtimeNanos();
        boolean inferOk = false;

        synchronized (modelLock) {
            if (ortSession != null && mainInTensor != null) {
                try {
                    analyzeStft(inBlock48k, spectralIn);

                    mainInBuffer.clear();
                    mainInBuffer.put(spectralIn, 0, INPUT_SIZE);
                    mainInBuffer.rewind();

                    boolean useA = (pingPong == 0);
                    OnnxTensor[] inStates = useA ? stateTensorsA : stateTensorsB;
                    FloatBuffer[] outStateBufs = useA ? stateBuffersB : stateBuffersA;

                    Map<String, OnnxTensor> feed = new HashMap<>(32);
                    feed.put(mainInName, mainInTensor);
                    for (int s = 0; s < 28; s++) {
                        feed.put(stateInNames.get(s), inStates[s]);
                    }

                    try (OrtSession.Result res = ortSession.run(feed)) {
                        OnnxTensor outMain = (OnnxTensor) res.get(mainOutName).orElse(null);
                        if (outMain != null) {
                            FloatBuffer fb = outMain.getFloatBuffer();
                            fb.rewind();
                            fb.get(spectralOut, 0, OUTPUT_SIZE);
                        }
                        for (int s = 0; s < 28; s++) {
                            OnnxTensor stOut = (OnnxTensor) res.get(stateOutNames.get(s)).orElse(null);
                            if (stOut != null) {
                                FloatBuffer src = stOut.getFloatBuffer();
                                FloatBuffer dst = outStateBufs[s];
                                src.rewind();
                                dst.clear();
                                dst.put(src);
                                dst.rewind();
                            }
                        }
                    }
                    pingPong = useA ? 1 : 0;
                    synthesizeIstft(spectralOut, vocals48k, accomp48k);
                    inferOk = true;
                } catch (Throwable t) {
                    lastError = "infer:" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                    Log.w(TAG, "Band-SCNet block inference failed: " + lastError);
                }
            }
        }

        float elapsedMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0f;
        lastInferMs = elapsedMs;
        if (elapsedMs > 0.1f) {
            float rtf = BLOCK_DURATION_MS / elapsedMs;
            smoothedRtf = smoothedRtf <= 0f ? rtf : (smoothedRtf * 0.80f + rtf * 0.20f);
        }

        if (!inferOk) {
            // Pass-through original block if inference failed
            System.arraycopy(inBlock48k, 0, mixed48k, 0, BLOCK * 2);
            aiAutoThrottled = true;
            emitStatusEvent("ai_fallback_error");
        } else {
            aiBlocksProcessed++;
            // Auto-protect audio glitching on slow CPUs (only in "auto" mode, after 3 warmup blocks)
            if ("auto".equals(engineMode) && aiBlocksProcessed > 3) {
                if (elapsedMs > BLOCK_DURATION_MS * 0.96f) {
                    slowBlockStreak++;
                    if (slowBlockStreak >= 6) {
                        aiAutoThrottled = true;
                        Log.w(TAG, String.format(Locale.US,
                            "Band-SCNet too slow on this CPU (avg %.1fms > %.1fms, RTF=%.2fx); switching to DSP",
                            elapsedMs, BLOCK_DURATION_MS, smoothedRtf));
                        emitStatusEvent("ai_fallback_slow");
                    }
                } else {
                    slowBlockStreak = 0;
                }
            }

            // Mix accompaniment + scaled vocal stem with smooth slider interpolation
            float tgt = targetVocalLevel;
            float cur = currentVocalLevel;
            float alpha = 0.0025f;
            for (int n = 0; n < BLOCK; n++) {
                cur += (tgt - cur) * alpha;
                int idx = n * 2;
                float l = accomp48k[idx] + cur * vocals48k[idx];
                float r = accomp48k[idx + 1] + cur * vocals48k[idx + 1];
                mixed48k[idx] = softClip(l);
                mixed48k[idx + 1] = softClip(r);
            }
            currentVocalLevel = cur;
        }

        // Downsample 48 kHz -> 44.1 kHz and append S16LE bytes to outQueue
        final double step48Per44 = (double) MODEL_RATE / (double) SRC_RATE; // 1.08843537
        ensureOutQueueCapacity(BLOCK * 4);
        for (int i = 0; i < BLOCK; i++) {
            float curL = mixed48k[i * 2];
            float curR = mixed48k[i * 2 + 1];
            if (!downHasPrev) {
                downPrevL = curL;
                downPrevR = curR;
                downHasPrev = true;
            }
            while (downPhase < 1.0) {
                float a = (float) downPhase;
                float outL = downPrevL + (curL - downPrevL) * a;
                float outR = downPrevR + (curR - downPrevR) * a;
                short sL = floatToS16(outL);
                short sR = floatToS16(outR);
                outQueue[outQueueTail++] = (byte) (sL & 0xFF);
                outQueue[outQueueTail++] = (byte) ((sL >> 8) & 0xFF);
                outQueue[outQueueTail++] = (byte) (sR & 0xFF);
                outQueue[outQueueTail++] = (byte) ((sR >> 8) & 0xFF);
                downPhase += step48Per44;
            }
            downPhase -= 1.0;
            downPrevL = curL;
            downPrevR = curR;
        }
    }

    private void ensureOutQueueCapacity(int extraBytes) {
        if (outQueueTail + extraBytes <= outQueue.length) return;
        int rem = outQueueTail - outQueueHead;
        if (outQueueHead > 0 && rem + extraBytes <= outQueue.length) {
            System.arraycopy(outQueue, outQueueHead, outQueue, 0, rem);
            outQueueHead = 0;
            outQueueTail = rem;
            return;
        }
        int newCap = Math.max(outQueue.length * 2, rem + extraBytes + 4096);
        byte[] next = new byte[newCap];
        System.arraycopy(outQueue, outQueueHead, next, 0, rem);
        outQueue = next;
        outQueueHead = 0;
        outQueueTail = rem;
    }

    /**
     * Band-SCNet STFT analysis: 1536-sample history + 4096 new stereo frames -> [1, 1024, 8, 4].
     */
    private void analyzeStft(float[] pcm48k, float[] tensorOut) {
        System.arraycopy(stftHistory, 0, stftScratch, 0, HISTORY * 2);
        System.arraycopy(pcm48k, 0, stftScratch, HISTORY * 2, BLOCK * 2);

        final int inStride = FRAMES * PLANES_IN; // 32
        for (int t = 0; t < FRAMES; t++) {
            int offset = t * HOP;
            for (int ch = 0; ch < 2; ch++) {
                for (int i = 0; i < N_FFT; i++) {
                    fftRe[i] = stftScratch[(offset + i) * 2 + ch] * window[i];
                    fftIm[i] = 0f;
                }
                fftRadix2(fftRe, fftIm, false);
                int plane = t * PLANES_IN + ch * 2;
                for (int k = 0; k < BINS; k++) {
                    int dst = k * inStride + plane;
                    tensorOut[dst] = fftRe[k];
                    tensorOut[dst + 1] = fftIm[k];
                }
            }
        }
        System.arraycopy(stftScratch, BLOCK * 2, stftHistory, 0, HISTORY * 2);
    }

    /**
     * Band-SCNet ISTFT synthesis: [1, 1024, 8, 16] -> vocals (group 0) & accompaniment (groups 1+2+3).
     */
    private void synthesizeIstft(float[] tensorIn, float[] vocalsOut, float[] accompOut) {
        final int outStride = FRAMES * PLANES_OUT; // 128
        final float invN = 1.0f / N_FFT;
        Arrays.fill(olaBuf, 0f);

        // 1. Cached last 3 frames from previous block at hops 0, 512, 1024
        for (int lane = 0; lane < 2; lane++) {
            for (int ch = 0; ch < 2; ch++) {
                for (int j = 0; j < 3; j++) {
                    int srcBase = ((lane * 3 + j) * 2 + ch) * N_FFT;
                    int dstStart = j * HOP;
                    for (int i = 0; i < N_FFT; i++) {
                        olaBuf[((dstStart + i) * 2 + lane) * 2 + ch] += prevSynFrames[srcBase + i];
                    }
                }
            }
        }

        // 2. Inverse FFT of 8 predicted frames, windowed & overlap-added at hops 1536..5120
        for (int t = 0; t < FRAMES; t++) {
            int dstStart = (t + 3) * HOP;
            for (int ch = 0; ch < 2; ch++) {
                for (int lane = 0; lane < 2; lane++) {
                    int basePlane = t * PLANES_OUT + lane * 4 + ch * 2;
                    for (int k = 0; k < BINS; k++) {
                        int idx = k * outStride + basePlane;
                        float re = tensorIn[idx];
                        float im = tensorIn[idx + 1];
                        if (lane == 1) {
                            // Sum groups 1 + 2 + 3 for complete accompaniment
                            int idx2 = k * outStride + t * PLANES_OUT + 8 + ch * 2;
                            int idx3 = k * outStride + t * PLANES_OUT + 12 + ch * 2;
                            re += tensorIn[idx2] + tensorIn[idx3];
                            im += tensorIn[idx2 + 1] + tensorIn[idx3 + 1];
                        }
                        fftRe[k] = re;
                        fftIm[k] = im;
                    }
                    // Conjugate symmetry for real-valued inverse FFT (zero Nyquist bin)
                    fftRe[BINS] = 0f;
                    fftIm[BINS] = 0f;
                    for (int k = 1; k < BINS; k++) {
                        fftRe[N_FFT - k] = fftRe[k];
                        fftIm[N_FFT - k] = -fftIm[k];
                    }

                    fftRadix2(fftRe, fftIm, true);

                    boolean cacheFrame = (t >= FRAMES - 3);
                    int cacheBase = cacheFrame ? (((lane * 3 + (t - (FRAMES - 3))) * 2 + ch) * N_FFT) : 0;
                    for (int i = 0; i < N_FFT; i++) {
                        float val = (fftRe[i] * invN) * window[i];
                        olaBuf[((dstStart + i) * 2 + lane) * 2 + ch] += val;
                        if (cacheFrame) {
                            prevSynFrames[cacheBase + i] = val;
                        }
                    }
                }
            }
        }

        // 3. Normalize by sum of 11 squared Hamming windows and extract [HISTORY, HISTORY + BLOCK)
        for (int n = 0; n < BLOCK; n++) {
            float den = olaDenom[HISTORY + n];
            float invDen = den > 1e-8f ? (1.0f / den) : 0f;
            int olaBase = (HISTORY + n) * 4;
            int outIdx = n * 2;
            vocalsOut[outIdx] = olaBuf[olaBase] * invDen;
            vocalsOut[outIdx + 1] = olaBuf[olaBase + 1] * invDen;
            accompOut[outIdx] = olaBuf[olaBase + 2] * invDen;
            accompOut[outIdx + 1] = olaBuf[olaBase + 3] * invDen;
        }
    }

    /**
     * In-place Radix-2 Cooley-Tukey FFT (N = 2048).
     * Forward uses e^{-j 2*pi*k*n/N}; inverse uses e^{+j 2*pi*k*n/N} (caller scales by 1/N).
     */
    private void fftRadix2(float[] re, float[] im, boolean inverse) {
        for (int i = 0; i < N_FFT; i++) {
            int j = bitRev[i];
            if (i < j) {
                float tr = re[i]; re[i] = re[j]; re[j] = tr;
                float ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= N_FFT; len <<= 1) {
            int half = len >> 1;
            int step = N_FFT / len;
            for (int i = 0; i < N_FFT; i += len) {
                for (int j = 0; j < half; j++) {
                    int tw = j * step;
                    float wr = cosTab[tw];
                    float wi = inverse ? sinTab[tw] : -sinTab[tw];
                    int u = i + j;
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

    /**
     * Zero-latency 3-band Mid/Side Vocal Attenuator (fallback while downloading or on slow CPUs).
     * Keeps bass (<220 Hz) intact, attenuates centered vocal range (220-4600 Hz), preserves stereo side.
     */
    private void processDspInPlace(byte[] buf, int alignedBytes) {
        int frames = alignedBytes / 4;
        float tgt = targetVocalLevel;
        float cur = currentVocalLevel;
        float alpha = 0.0025f;

        for (int i = 0; i < frames; i++) {
            cur += (tgt - cur) * alpha;
            int bi = i * 4;
            float l = ((short) ((buf[bi] & 0xFF) | (buf[bi + 1] << 8))) * (1.0f / 32768.0f);
            float r = ((short) ((buf[bi + 2] & 0xFF) | (buf[bi + 3] << 8))) * (1.0f / 32768.0f);

            float lowL = midLpL.process(l);
            float lowR = midLpR.process(r);
            float highL = midHpL.process(l);
            float highR = midHpR.process(r);
            float voxBandL = l - lowL - highL;
            float voxBandR = r - lowR - highR;

            float mid = 0.5f * (voxBandL + voxBandR);
            float side = 0.5f * (voxBandL - voxBandR);

            // Attenuate centered vocals according to slider, gently widen side so mix stays full
            float midGain = 0.08f + 0.92f * cur;
            float sideBoost = 1.0f + (1.0f - cur) * 0.28f;
            float highMid = 0.5f * (highL + highR);
            float highSide = 0.5f * (highL - highR);
            float highMidGain = 0.55f + 0.45f * cur;

            float outL = lowL + (mid * midGain + side * sideBoost) + (highMid * highMidGain + highSide);
            float outR = lowR + (mid * midGain - side * sideBoost) + (highMid * highMidGain - highSide);

            short sL = floatToS16(softClip(outL));
            short sR = floatToS16(softClip(outR));
            buf[bi] = (byte) (sL & 0xFF);
            buf[bi + 1] = (byte) ((sL >> 8) & 0xFF);
            buf[bi + 2] = (byte) (sR & 0xFF);
            buf[bi + 3] = (byte) ((sR >> 8) & 0xFF);
        }
        currentVocalLevel = cur;
    }

    private static float softClip(float x) {
        if (x > 0.98f) return 0.98f + 0.02f * (float) Math.tanh((x - 0.98f) * 20.0);
        if (x < -0.98f) return -0.98f + 0.02f * (float) Math.tanh((x + 0.98f) * 20.0);
        return x;
    }

    private static short floatToS16(float x) {
        int v = Math.round(x * 32767.0f);
        if (v > 32767) v = 32767;
        else if (v < -32768) v = -32768;
        return (short) v;
    }

    public String getStatusJson(String eventName) {
        String safeErr = lastError == null ? "" : lastError.replace("\\", "\\\\").replace("\"", "\\\"");
        return String.format(Locale.US,
            "{\"event\":\"%s\",\"enabled\":%s,\"vocalLevel\":%.3f,\"modelReady\":%s,\"downloading\":%s,"
                + "\"progress\":%d,\"engineMode\":\"%s\",\"activeEngine\":\"%s\",\"rtf\":%.2f,"
                + "\"inferMs\":%.1f,\"autoThrottled\":%s,\"error\":\"%s\"}",
            eventName != null ? eventName : "status",
            enabled ? "true" : "false",
            targetVocalLevel,
            modelReady ? "true" : "false",
            downloading ? "true" : "false",
            downloadProgress,
            engineMode,
            activeEngine,
            smoothedRtf,
            lastInferMs,
            aiAutoThrottled ? "true" : "false",
            safeErr
        );
    }

    private void emitStatusEvent(String eventName) {
        if (listener != null) {
            try {
                listener.onKaraokeEvent(getStatusJson(eventName));
            } catch (Throwable ignored) { }
        }
    }

    private static final class BiquadFilter {
        private float b0 = 1f, b1 = 0f, b2 = 0f, a1 = 0f, a2 = 0f;
        private float z1 = 0f, z2 = 0f;

        void setLowPass(double sr, double freq, double q) {
            double w0 = 2.0 * Math.PI * freq / sr;
            double cosW0 = Math.cos(w0);
            double alpha = Math.sin(w0) / (2.0 * q);
            double a0 = 1.0 + alpha;
            b0 = (float) (((1.0 - cosW0) * 0.5) / a0);
            b1 = (float) ((1.0 - cosW0) / a0);
            b2 = b0;
            a1 = (float) ((-2.0 * cosW0) / a0);
            a2 = (float) ((1.0 - alpha) / a0);
        }

        void setHighPass(double sr, double freq, double q) {
            double w0 = 2.0 * Math.PI * freq / sr;
            double cosW0 = Math.cos(w0);
            double alpha = Math.sin(w0) / (2.0 * q);
            double a0 = 1.0 + alpha;
            b0 = (float) (((1.0 + cosW0) * 0.5) / a0);
            b1 = (float) (-(1.0 + cosW0) / a0);
            b2 = b0;
            a1 = (float) ((-2.0 * cosW0) / a0);
            a2 = (float) ((1.0 - alpha) / a0);
        }

        float process(float x) {
            float y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }

        void reset() {
            z1 = 0f;
            z2 = 0f;
        }
    }
}

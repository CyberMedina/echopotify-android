package com.cybermedina.spotiecho;

import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * Real-time studio-quality UVR MDX-Net vocal separation engine powered by
 * Qualcomm QNN Execution Provider (Hexagon HTP FP16 on V73+ SoCs, Adreno QNN GPU FP16 on
 * Snapdragon V68/V69 such as Galaxy S22 SM8450) and native 44.1 kHz asynchronous ring-buffer
 * streaming (ported from 22cms/sing-for-android architecture).
 *
 * Supported models (native 44.1 kHz, zero resampling, FP32 I/O + FP16 internal compute):
 * - kara_2   : UVR_MDXNET_KARA_2_fp16.onnx (26 MB, 14.80 dB Inst SDR — removes lead vocal,
 *              preserves backing vocals & harmonies, identical to Apple Music Sing!)
 * - mdx_9703 : UVR_MDXNET_1_9703_fp16.onnx (15 MB, 9.70 dB Vocal / 14.85 dB Inst SDR —
 *              removes all vocals cleanly)
 */
public final class MdxNetVocalEngine {

    private static final String TAG = "SpotiEchoMdxNpu";

    public enum ModelProfile {
        KARA_2(
            "kara_2",
            "UVR_MDXNET_KARA_2_fp16.onnx",
            "https://huggingface.co/Francasio/sing-android-weights-db/resolve/main/UVR_MDXNET_KARA_2_fp16.onnx",
            20_000_000L,
            5120,
            1.065f,
            true
        ),
        MDX_9703(
            "mdx_9703",
            "UVR_MDXNET_1_9703_fp16.onnx",
            "https://huggingface.co/Francasio/sing-android-weights-db/resolve/main/UVR_MDXNET_1_9703_fp16.onnx",
            12_000_000L,
            6144,
            1.035f,
            false
        );

        public final String id;
        public final String fileName;
        public final String downloadUrl;
        public final long minBytes;
        public final int fftSize;
        public final float compensation;
        public final boolean isInstrumental;

        ModelProfile(String id, String fileName, String downloadUrl, long minBytes,
                     int fftSize, float compensation, boolean isInstrumental) {
            this.id = id;
            this.fileName = fileName;
            this.downloadUrl = downloadUrl;
            this.minBytes = minBytes;
            this.fftSize = fftSize;
            this.compensation = compensation;
            this.isInstrumental = isInstrumental;
        }
    }

    public interface EventCallback {
        void onMdxEvent(String eventName);
    }

    // Ring-buffer & chunk constants (native 44.1 kHz, exact parity with sing-for-android)
    public static final int CHUNK_SAMPLES = MdxStftEngine.TOTAL_SAMPLES;        // 261,120 (~5.921 s)
    public static final int CROSSFADE_SAMPLES = 44100;                          // 44,100  (~1.000 s)
    public static final int HOP_SAMPLES = CHUNK_SAMPLES - CROSSFADE_SAMPLES;    // 217,020 (~4.921 s)
    private static final float HOP_DURATION_MS = (HOP_SAMPLES * 1000.0f) / MdxStftEngine.SAMPLE_RATE;
    private static final int RING_SIZE = 1 << 20;                               // 1,048,576 (~23.77 s)
    private static final int RING_MASK = RING_SIZE - 1;
    private static final int MAX_BUFFER_AHEAD = CHUNK_SAMPLES + HOP_SAMPLES;    // 478,140 (~10.84 s)
    private static final long STARVE_HOLD_MS = 280L;

    // Matches Qualcomm Snapdragon SoCs with QNN HTP/GPU support:
    // SM8350..SM8975 (888, 8 Gen 1/2/3, 8 Elite), SM7325..SM7675, SM6450..SM6475, QCS/QCM 6/8xxx
    private static final Pattern HTP_SOC_PATTERN = Pattern.compile(
        "\\b(?:S[MC]8[3-9]\\d{2}|SM7[3-9]\\d{2}|SM6[4-9]\\d{2}|SC8[3-9]\\d{2}|QC[SM][68]\\d{3})",
        Pattern.CASE_INSENSITIVE
    );

    // Matches Snapdragon SoCs with Hexagon V73+ (native HTP FP16 support):
    // SM8550 (8 Gen 2), SM8635 (8s Gen 3), SM8650 (8 Gen 3), SM8735/SM8750 (8 Elite), SM8850+, SM7675, SC8380
    private static final Pattern HTP_V73_PLUS_PATTERN = Pattern.compile(
        "\\b(?:SM8[5-9]\\d{2}|SM7675|SC8380|kalama|pineapple|cliffs|sun)",
        Pattern.CASE_INSENSITIVE
    );

    private final Context appContext;
    private final EventCallback callback;
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final Object sessionLock = new Object();

    // Hardware capability (checked once)
    private final boolean qnnHtpSupported;
    private final String detectedSoc;

    // Model & session state
    private volatile ModelProfile activeProfile = ModelProfile.KARA_2;
    private volatile boolean modelReady = false;
    private volatile boolean downloading = false;
    private volatile int downloadProgress = 0;
    private volatile boolean compiling = false;
    private volatile boolean sessionReady = false;
    private volatile boolean unavailable = false;
    private volatile boolean tooSlow = false;
    private volatile String activeProvider = "none";
    private volatile String lastError = "";

    // Telemetry
    private volatile float lastChunkMs = 0f;
    private volatile float lastStftMs = 0f;
    private volatile float lastNpuMs = 0f;
    private volatile float lastIstftMs = 0f;
    private volatile float smoothedRtf = 0f;
    private volatile int chunksProcessed = 0;
    private int slowChunkStreak = 0;

    // ONNX Runtime state (guarded by sessionLock)
    private OrtEnvironment ortEnv = null;
    private OrtSession ortSession = null;
    private String inputName = "input";
    private FloatBuffer directInputBuf = null;
    private OnnxTensor reusableInputTensor = null;
    private MdxStftEngine stftEngine = null;

    // Ring buffers & synchronization (native 44.1 kHz stereo interleaved)
    private final ReentrantLock ringLock = new ReentrantLock();
    private final Condition workCond = ringLock.newCondition();
    private final Condition readyCond = ringLock.newCondition();
    private final AtomicLong seekGeneration = new AtomicLong(0L);
    private volatile boolean active = false;
    private volatile boolean workerRunning = false;
    private volatile boolean pendingSessionLoad = false;
    private Thread workerThread = null;

    private float[] inRing = null;
    private float[] stemRing = null;
    private long inWriteFrames = 0L;
    private long inProcessedFrames = 0L;
    private long stemWriteFrames = 0L;
    private long stemReadFrames = 0L;
    private long starveSinceMs = 0L;
    private boolean primed = false;

    // Worker scratch buffers (allocated lazily when session becomes ready to save RAM on non-NPU phones)
    private float[] chunkInPcm = null;
    private float[] chunkStftTensor = null;
    private float[] chunkStemTensor = null;
    private float[] chunkStemPcm = null;

    // Audio thread output scratch & gain smoothing
    private float currentVocalLevel = 0.15f;
    private byte[] returnScratch = new byte[16384];

    public MdxNetVocalEngine(Context context, EventCallback callback) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        this.detectedSoc = detectSocString();
        this.qnnHtpSupported = detectQnnHtpSupport(this.appContext, this.detectedSoc);
        File f = getModelFile(activeProfile);
        this.modelReady = f.exists() && f.length() >= activeProfile.minBytes;
        this.ioExecutor.execute(this::cleanupLegacyQdqFiles);
        Log.i(TAG, "MdxNetVocalEngine init: soc=" + detectedSoc + ", qnnSupported=" + qnnHtpSupported
            + ", htpFp16Capable=" + isHtpFp16CapableSoc(detectedSoc)
            + ", model=" + activeProfile.id + ", modelReady=" + modelReady);
    }

    public boolean isHardwareSupported() {
        return qnnHtpSupported && !unavailable && !tooSlow;
    }

    public boolean isReadyToProcess() {
        return qnnHtpSupported && sessionReady && !unavailable && !tooSlow;
    }

    public boolean isModelReady() {
        return modelReady;
    }

    public boolean isDownloading() {
        return downloading;
    }

    public int getDownloadProgress() {
        return downloadProgress;
    }

    public boolean isCompiling() {
        return compiling;
    }

    public String getActiveModelId() {
        return activeProfile.id;
    }

    public String getActiveProvider() {
        return activeProvider;
    }

    public String getDetectedSoc() {
        return detectedSoc;
    }

    public String getLastError() {
        return lastError;
    }

    public float getSmoothedRtf() {
        return smoothedRtf;
    }

    public float getLastChunkMs() {
        return lastChunkMs;
    }

    public float getLastNpuMs() {
        return lastNpuMs;
    }

    public float getLastStftMs() {
        return lastStftMs;
    }

    public float getLastIstftMs() {
        return lastIstftMs;
    }

    public File getModelFile(ModelProfile profile) {
        File dir = new File(appContext.getFilesDir(), "models");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, profile.fileName);
    }

    private File getContextCacheFile(ModelProfile profile) {
        File dir = new File(appContext.getFilesDir(), "models");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, profile.id + "_qnn_htp_fp16_v2.ctx.onnx");
    }

    private void cleanupLegacyQdqFiles() {
        File dir = new File(appContext.getFilesDir(), "models");
        if (!dir.exists()) return;
        String[] legacy = new String[]{
            "UVR_MDXNET_KARA_2_qdq16.onnx",
            "UVR_MDXNET_KARA_2_qdq16.onnx.part",
            "UVR_MDXNET_1_9703_qdq16.onnx",
            "UVR_MDXNET_1_9703_qdq16.onnx.part",
            "kara_2_qnn_htp_v1.ctx.onnx",
            "kara_2_qnn_htp_v1.ctx.onnx.tmp",
            "mdx_9703_qnn_htp_v1.ctx.onnx",
            "mdx_9703_qnn_htp_v1.ctx.onnx.tmp"
        };
        for (String name : legacy) {
            File f = new File(dir, name);
            if (f.exists()) {
                if (f.delete()) {
                    Log.i(TAG, "Removed legacy QDQ16 file: " + name);
                }
            }
        }
    }

    public void setModelProfile(ModelProfile profile) {
        if (profile == null || profile == this.activeProfile) return;
        this.activeProfile = profile;
        this.unavailable = false;
        this.tooSlow = false;
        this.slowChunkStreak = 0;
        File f = getModelFile(profile);
        this.modelReady = f.exists() && f.length() >= profile.minBytes;
        ioExecutor.execute(() -> {
            closeSession();
            if (active && qnnHtpSupported) {
                prepareAsync();
            }
        });
    }

    public void setActive(boolean enable, float vocalLevel) {
        this.currentVocalLevel = Math.max(0f, Math.min(1f, vocalLevel));
        if (enable) {
            boolean wasActive = this.active;
            this.active = true;
            if (!wasActive) {
                this.tooSlow = false;
                this.slowChunkStreak = 0;
                resetRing();
                if (qnnHtpSupported && !unavailable) {
                    prepareAsync();
                }
            }
        } else {
            this.active = false;
            resetRing();
        }
    }

    public void reset() {
        resetRing();
    }

    private void resetRing() {
        seekGeneration.incrementAndGet();
        ringLock.lock();
        try {
            inWriteFrames = 0L;
            inProcessedFrames = 0L;
            stemWriteFrames = 0L;
            stemReadFrames = 0L;
            starveSinceMs = 0L;
            primed = false;
            workCond.signalAll();
            readyCond.signalAll();
        } finally {
            ringLock.unlock();
        }
    }

    public void prepareAsync() {
        if (!qnnHtpSupported || unavailable) return;
        File f = getModelFile(activeProfile);
        if (f.exists() && f.length() >= activeProfile.minBytes) {
            modelReady = true;
            scheduleSessionLoadOnWorker();
        } else if (!downloading) {
            downloadModelAsync();
        }
    }

    private void scheduleSessionLoadOnWorker() {
        synchronized (sessionLock) {
            if (ortSession != null && sessionReady) return;
            pendingSessionLoad = true;
            startWorkerIfNeededLocked();
        }
        ringLock.lock();
        try {
            workCond.signalAll();
        } finally {
            ringLock.unlock();
        }
    }

    public void downloadModelAsync() {
        if (downloading) return;
        final ModelProfile profile = this.activeProfile;
        downloading = true;
        downloadProgress = 0;
        lastError = "";
        notifyEvent("mdx_download_start");

        ioExecutor.execute(() -> {
            File target = getModelFile(profile);
            File tmp = new File(target.getParentFile(), profile.fileName + ".part");
            HttpURLConnection conn = null;
            try {
                URL url = new URL(profile.downloadUrl);
                int redirects = 0;
                while (redirects < 6) {
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", "SpotiEcho-Android/1.3");
                    int code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        if (loc == null || loc.isEmpty()) {
                            throw new IllegalStateException("Redirect without Location");
                        }
                        url = new URL(url, loc);
                        redirects++;
                        continue;
                    }
                    if (code < 200 || code >= 300) {
                        throw new IllegalStateException("HTTP " + code);
                    }
                    break;
                }
                if (conn == null) throw new IllegalStateException("Connection failed");

                long total = conn.getContentLengthLong();
                long downloaded = 0L;
                int lastPct = -1;
                byte[] buf = new byte[32768];
                try (InputStream is = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(tmp)) {
                    int r;
                    while ((r = is.read(buf)) != -1) {
                        fos.write(buf, 0, r);
                        downloaded += r;
                        if (total > 0) {
                            int pct = (int) Math.min(99L, (downloaded * 100L) / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                downloadProgress = pct;
                                notifyEvent("download_progress");
                            }
                        }
                    }
                    fos.flush();
                }

                if (downloaded < profile.minBytes) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw new IllegalStateException("Incomplete MDX model (" + downloaded + " bytes)");
                }
                if (target.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                }
                if (!tmp.renameTo(target)) {
                    throw new IllegalStateException("Failed to finalize MDX model file");
                }
                modelReady = true;
                downloadProgress = 100;
                downloading = false;
                lastError = "";
                Log.i(TAG, "MDX-Net model downloaded: " + profile.fileName + " (" + downloaded + " bytes)");
                notifyEvent("mdx_model_ready");
                if (active) {
                    scheduleSessionLoadOnWorker();
                }
            } catch (Throwable t) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                downloading = false;
                lastError = "mdx_dl:" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                Log.w(TAG, "MDX model download failed: " + lastError);
                notifyEvent("mdx_download_error");
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    public boolean deleteModels() {
        closeSession();
        boolean ok = false;
        for (ModelProfile p : ModelProfile.values()) {
            File f = getModelFile(p);
            File ctx = getContextCacheFile(p);
            if (f.exists() && f.delete()) ok = true;
            if (ctx.exists()) //noinspection ResultOfMethodCallIgnored
                ctx.delete();
        }
        modelReady = false;
        downloadProgress = 0;
        return ok;
    }

    private void ensureSessionLoaded() {
        synchronized (sessionLock) {
            if (ortSession != null && sessionReady) return;
            if (!qnnHtpSupported) {
                unavailable = true;
                return;
            }
            final ModelProfile profile = this.activeProfile;
            File modelFile = getModelFile(profile);
            if (!modelFile.exists() || modelFile.length() < profile.minBytes) {
                modelReady = false;
                return;
            }

            String nativeLibDir = appContext.getApplicationInfo().nativeLibraryDir;
            if (nativeLibDir == null || nativeLibDir.isEmpty()) {
                lastError = "no_native_lib_dir";
                unavailable = true;
                notifyEvent("mdx_unavailable");
                return;
            }

            compiling = true;
            notifyEvent("mdx_qnn_compiling");

            try {
                if (ortEnv == null) {
                    ortEnv = OrtEnvironment.getEnvironment();
                }

                OrtSession session = null;
                String provider = "none";
                String htpPath = new File(nativeLibDir, "libQnnHtp.so").getAbsolutePath();
                String gpuPath = new File(nativeLibDir, "libQnnGpu.so").getAbsolutePath();
                boolean hasHtp = new File(htpPath).exists();
                boolean hasGpu = new File(gpuPath).exists();
                boolean htpFp16Capable = isHtpFp16CapableSoc(detectedSoc);
                File ctxFile = getContextCacheFile(profile);
                StringBuilder qnnErrors = new StringBuilder();

                // Path A: Hexagon HTP FP16 NPU (requires Hexagon V73+, e.g., Snapdragon 8 Gen 2 / 8 Gen 3 / 8 Elite)
                if (htpFp16Capable && hasHtp) {
                    setupFastRpcEnv(nativeLibDir);
                    preloadQnnHtpLibraries(nativeLibDir, detectedSoc);

                    // A1: Load cached compiled QNN HTP context binary (~200ms startup)
                    if (ctxFile.exists() && ctxFile.length() > 1_000_000L) {
                        try {
                            session = createQnnSession(ortEnv, ctxFile.getAbsolutePath(), htpPath, true, true, null, true);
                            provider = "qnn_htp_fp16_cached";
                            Log.i(TAG, "Loaded cached QNN HTP FP16 context for " + profile.id);
                        } catch (Throwable t) {
                            Log.w(TAG, "Cached QNN HTP context invalid, recompiling: " + t.getMessage());
                            //noinspection ResultOfMethodCallIgnored
                            ctxFile.delete();
                        }
                    }

                    // A2: Compile fresh QNN HTP FP16 session (strict NPU, no CPU fallback) + context cache
                    if (session == null) {
                        File tmpCtx = new File(ctxFile.getParentFile(), ctxFile.getName() + ".tmp");
                        if (tmpCtx.exists()) //noinspection ResultOfMethodCallIgnored
                            tmpCtx.delete();
                        try {
                            long t0 = SystemClock.elapsedRealtime();
                            session = createQnnSession(ortEnv, modelFile.getAbsolutePath(), htpPath, true, false, tmpCtx.getAbsolutePath(), false);
                            if (tmpCtx.exists() && tmpCtx.length() > 1_000_000L) {
                                if (ctxFile.exists()) //noinspection ResultOfMethodCallIgnored
                                    ctxFile.delete();
                                //noinspection ResultOfMethodCallIgnored
                                tmpCtx.renameTo(ctxFile);
                            }
                            provider = "qnn_htp_fp16_strict";
                            Log.i(TAG, "Compiled strict QNN HTP FP16 session for " + profile.id
                                + " in " + (SystemClock.elapsedRealtime() - t0) + "ms");
                        } catch (Throwable t) {
                            //noinspection ResultOfMethodCallIgnored
                            tmpCtx.delete();
                            String msg = shortErr(t);
                            qnnErrors.append("htp_strict:").append(msg).append("; ");
                            Log.w(TAG, "Strict QNN HTP FP16 failed: " + msg);
                        }
                    }

                    // A3: Partitioned QNN HTP FP16 + context cache
                    if (session == null) {
                        File tmpCtx = new File(ctxFile.getParentFile(), ctxFile.getName() + ".tmp");
                        if (tmpCtx.exists()) //noinspection ResultOfMethodCallIgnored
                            tmpCtx.delete();
                        try {
                            long t0 = SystemClock.elapsedRealtime();
                            session = createQnnSession(ortEnv, modelFile.getAbsolutePath(), htpPath, true, true, tmpCtx.getAbsolutePath(), false);
                            if (tmpCtx.exists() && tmpCtx.length() > 1_000_000L) {
                                if (ctxFile.exists()) //noinspection ResultOfMethodCallIgnored
                                    ctxFile.delete();
                                //noinspection ResultOfMethodCallIgnored
                                tmpCtx.renameTo(ctxFile);
                            }
                            provider = "qnn_htp_fp16_mixed";
                            Log.i(TAG, "Compiled partitioned QNN HTP FP16 session for " + profile.id
                                + " in " + (SystemClock.elapsedRealtime() - t0) + "ms");
                        } catch (Throwable t) {
                            //noinspection ResultOfMethodCallIgnored
                            tmpCtx.delete();
                            String msg = shortErr(t);
                            qnnErrors.append("htp_mixed:").append(msg).append("; ");
                            Log.w(TAG, "Partitioned QNN HTP FP16 failed: " + msg);
                        }
                    }

                    // A4: Partitioned QNN HTP FP16 without context cache
                    if (session == null) {
                        try {
                            long t0 = SystemClock.elapsedRealtime();
                            session = createQnnSession(ortEnv, modelFile.getAbsolutePath(), htpPath, true, true, null, false);
                            provider = "qnn_htp_fp16_nocache";
                            Log.i(TAG, "Initialized QNN HTP FP16 (no-cache) session for " + profile.id
                                + " in " + (SystemClock.elapsedRealtime() - t0) + "ms");
                        } catch (Throwable t) {
                            String msg = shortErr(t);
                            qnnErrors.append("htp_nocache:").append(msg).append("; ");
                            Log.w(TAG, "QNN HTP FP16 (no-cache) failed: " + msg);
                        }
                    }
                } else if (!htpFp16Capable) {
                    Log.i(TAG, "SoC " + detectedSoc + " is pre-V73 HTP; routing FP16 MDX-Net directly to Adreno QNN GPU");
                }

                // Path B: Adreno QNN GPU FP16 (primary path for Snapdragon 888 / 8 Gen 1 V68/V69 like Galaxy S22,
                // and automatic fallback if HTP FP16 fails on V73+ devices).
                // Note: QNN GPU runs FP16 models natively via OpenCL without quantization and does not use EP context caching.
                if (session == null && hasGpu) {
                    preloadQnnGpuLibraries(nativeLibDir);

                    // B1: Strict Adreno GPU (no CPU fallback) — guarantees real hardware acceleration
                    try {
                        long t0 = SystemClock.elapsedRealtime();
                        session = createQnnSession(ortEnv, modelFile.getAbsolutePath(), gpuPath, false, false, null, false);
                        provider = "qnn_gpu_strict";
                        Log.i(TAG, "Initialized strict QNN GPU FP16 session for " + profile.id
                            + " in " + (SystemClock.elapsedRealtime() - t0) + "ms");
                    } catch (Throwable t) {
                        String msg = shortErr(t);
                        qnnErrors.append("gpu_strict:").append(msg).append("; ");
                        Log.w(TAG, "Strict QNN GPU FP16 failed: " + msg);
                    }

                    // B2: Partitioned Adreno GPU (allows boundary FP32<->FP16 Cast ops on CPU;
                    // protected by the >6000ms chunk-1 silent-CPU bailout in workerLoop)
                    if (session == null) {
                        try {
                            long t0 = SystemClock.elapsedRealtime();
                            session = createQnnSession(ortEnv, modelFile.getAbsolutePath(), gpuPath, false, true, null, false);
                            provider = "qnn_gpu_mixed";
                            Log.i(TAG, "Initialized partitioned QNN GPU FP16 session for " + profile.id
                                + " in " + (SystemClock.elapsedRealtime() - t0) + "ms");
                        } catch (Throwable t) {
                            String msg = shortErr(t);
                            qnnErrors.append("gpu_mixed:").append(msg);
                            Log.w(TAG, "Partitioned QNN GPU FP16 failed: " + msg);
                        }
                    }
                } else if (session == null && !hasGpu) {
                    qnnErrors.append("missing_libQnnGpu");
                }

                if (session == null) {
                    lastError = qnnErrors.length() > 0 ? qnnErrors.toString() : "qnn_unavailable";
                    unavailable = true;
                    compiling = false;
                    notifyEvent("mdx_unavailable");
                    return;
                }

                // Allocate ring & STFT buffers lazily once QNN session succeeds
                allocatePipelineBuffersLocked(profile);

                inputName = session.getInputNames().iterator().next();
                directInputBuf = ByteBuffer.allocateDirect(MdxStftEngine.TENSOR_FLOATS * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
                long[] shape = new long[]{1L, 4L, MdxStftEngine.NUM_BINS, MdxStftEngine.N_FRAMES};
                reusableInputTensor = OnnxTensor.createTensor(ortEnv, directInputBuf, shape);

                // Dry-run warmup & real-time speed gate on background thread BEFORE switching audio off Band-SCNet.
                // This warms OpenCL/HTP pipelines AND catches silent CPU fallback (>4.6s) with zero audio interruption!
                directInputBuf.clear();
                java.util.Arrays.fill(chunkStftTensor, 0f);
                directInputBuf.put(chunkStftTensor, 0, MdxStftEngine.TENSOR_FLOATS);
                directInputBuf.rewind();
                long tw0 = SystemClock.elapsedRealtimeNanos();
                try (OrtSession.Result warmRes = session.run(Collections.singletonMap(inputName, reusableInputTensor))) {
                    // Touch output tensor to ensure GPU/NPU command queue flushes completely
                    OnnxTensor outT = (OnnxTensor) warmRes.get(0);
                    FloatBuffer fb = outT.getFloatBuffer();
                    if (fb != null && fb.remaining() > 0) {
                        fb.get(0);
                    }
                }
                float warmupMs = (SystemClock.elapsedRealtimeNanos() - tw0) / 1_000_000.0f;
                lastNpuMs = warmupMs;
                Log.i(TAG, String.format(Locale.US,
                    "MDX-Net QNN warmup [%s/%s]: %.0fms (budget=%.0fms)",
                    profile.id, provider, warmupMs, HOP_DURATION_MS));

                if (warmupMs > 4600.0f) {
                    try { reusableInputTensor.close(); } catch (Throwable ignored) { }
                    reusableInputTensor = null;
                    directInputBuf = null;
                    try { session.close(); } catch (Throwable ignored) { }
                    tooSlow = true;
                    compiling = false;
                    activeProvider = provider;
                    lastError = String.format(Locale.US, "warmup_slow:%.0fms (%s)", warmupMs, provider);
                    if (qnnErrors.length() > 0) {
                        lastError += "; " + qnnErrors;
                    }
                    Log.w(TAG, "MDX-Net warmup exceeded real-time budget (" + lastError + "); staying on Band-SCNet");
                    notifyEvent("mdx_fallback_slow");
                    return;
                }

                ortSession = session;
                activeProvider = provider;
                sessionReady = true;
                compiling = false;
                lastError = qnnErrors.length() > 0 ? ("ok_after:" + qnnErrors) : "";
                chunksProcessed = 0;
                slowChunkStreak = 0;

                startWorkerIfNeededLocked();
                resetRing();
                Log.i(TAG, "MDX-Net QNN engine READY: model=" + profile.id + ", provider=" + provider
                    + ", warmupMs=" + Math.round(warmupMs));
                notifyEvent("mdx_loaded");
            } catch (Throwable t) {
                lastError = "mdx_init:" + shortErr(t);
                Log.w(TAG, "Failed to initialize MDX-Net QNN session: " + lastError);
                closeSessionLocked();
                compiling = false;
                unavailable = true;
                notifyEvent("mdx_unavailable");
            }
        }
    }

    private static boolean isHtpFp16CapableSoc(String socInfo) {
        return socInfo != null && !socInfo.isEmpty() && HTP_V73_PLUS_PATTERN.matcher(socInfo).find();
    }

    private static String shortErr(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        if (m == null || m.isEmpty()) return t.getClass().getSimpleName();
        m = m.replace('\n', ' ').replace('\r', ' ').trim();
        return m.length() > 180 ? m.substring(0, 180) : m;
    }

    private static void preloadQnnGpuLibraries(String nativeLibDir) {
        // Preload Adreno OpenCL userspace driver + QNN GPU backend before ORT dlopens libQnnGpu.so
        try {
            System.loadLibrary("OpenCL");
            Log.i(TAG, "Preloaded system libOpenCL.so");
        } catch (Throwable ignored) {
            try {
                File vendorOcl = new File("/vendor/lib64/libOpenCL.so");
                if (vendorOcl.exists()) {
                    System.load(vendorOcl.getAbsolutePath());
                    Log.i(TAG, "Preloaded vendor libOpenCL.so");
                }
            } catch (Throwable ignored2) { }
        }
        for (String name : new String[]{"libQnnSystem.so", "libQnnGpu.so"}) {
            File f = new File(nativeLibDir, name);
            if (f.exists() && f.length() > 0L) {
                try {
                    System.load(f.getAbsolutePath());
                    Log.i(TAG, "Preloaded QNN GPU lib: " + name);
                } catch (Throwable t) {
                    Log.w(TAG, "Preload failed for " + name + ": " + t.getMessage());
                }
            }
        }
    }

    private static void preloadQnnHtpLibraries(String nativeLibDir, String socInfo) {
        // Preload FastRPC client & QNN HTP core libraries in dependency order before ORT dlopens libQnnHtp.so
        try { System.loadLibrary("cdsprpc"); } catch (Throwable ignored) { }

        String lower = socInfo == null ? "" : socInfo.toLowerCase(Locale.US);
        String stubName = null;
        if (lower.contains("sm8450") || lower.contains("sm8475") || lower.contains("taro")) {
            stubName = "libQnnHtpV69Stub.so";
        } else if (lower.contains("sm8550") || lower.contains("kalama")) {
            stubName = "libQnnHtpV73Stub.so";
        } else if (lower.contains("sm8650") || lower.contains("pineapple")) {
            stubName = "libQnnHtpV75Stub.so";
        } else if (lower.contains("sm8750") || lower.contains("sun")) {
            stubName = "libQnnHtpV79Stub.so";
        } else if (lower.contains("sm8350") || lower.contains("lahaina")) {
            stubName = "libQnnHtpV68Stub.so";
        }

        String[] libs = stubName != null
            ? new String[]{stubName, "libQnnSystem.so", "libQnnHtpPrepare.so", "libQnnHtp.so"}
            : new String[]{"libQnnSystem.so", "libQnnHtpPrepare.so", "libQnnHtp.so"};

        for (String name : libs) {
            File f = new File(nativeLibDir, name);
            if (f.exists() && f.length() > 0L) {
                try {
                    System.load(f.getAbsolutePath());
                    Log.i(TAG, "Preloaded QNN lib: " + name);
                } catch (Throwable t) {
                    Log.w(TAG, "Preload failed for " + name + ": " + t.getMessage());
                }
            }
        }
    }

    private OrtSession createQnnSession(
        OrtEnvironment env,
        String modelPath,
        String backendPath,
        boolean isHtp,
        boolean allowCpuFallback,
        String contextOutputPath,
        boolean isContextModel
    ) throws Exception {
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        try {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            opts.setIntraOpNumThreads(2);
            opts.setInterOpNumThreads(1);
            if (!allowCpuFallback) {
                opts.addConfigEntry("session.disable_cpu_ep_fallback", "1");
            }
            if (isHtp && contextOutputPath != null && !isContextModel) {
                opts.addConfigEntry("ep.context_enable", "1");
                opts.addConfigEntry("ep.context_embed_mode", "1");
                opts.addConfigEntry("ep.context_file_path", contextOutputPath);
            }
            try {
                opts.setSymbolicDimensionValue("batch_size", 1L);
                opts.setSymbolicDimensionValue("batch", 1L);
            } catch (Throwable ignored) { }

            Map<String, String> qnnOpts = new HashMap<>();
            qnnOpts.put("backend_path", backendPath);
            if (isHtp) {
                qnnOpts.put("htp_performance_mode", "burst");
                qnnOpts.put("enable_htp_fp16_precision", "1");
            } else {
                qnnOpts.put("qnn_context_priority", "high");
            }
            opts.addQnn(qnnOpts);
            return env.createSession(modelPath, opts);
        } finally {
            try { opts.close(); } catch (Throwable ignored) { }
        }
    }

    private void allocatePipelineBuffersLocked(ModelProfile profile) {
        if (stftEngine == null) {
            stftEngine = new MdxStftEngine(profile.fftSize, profile.compensation, profile.isInstrumental);
        } else {
            stftEngine.configure(profile.fftSize, profile.compensation, profile.isInstrumental);
        }
        if (inRing == null) inRing = new float[RING_SIZE * 2];
        if (stemRing == null) stemRing = new float[RING_SIZE * 2];
        if (chunkInPcm == null) chunkInPcm = new float[CHUNK_SAMPLES * 2];
        if (chunkStftTensor == null) chunkStftTensor = new float[MdxStftEngine.TENSOR_FLOATS];
        if (chunkStemTensor == null) chunkStemTensor = new float[MdxStftEngine.TENSOR_FLOATS];
        if (chunkStemPcm == null) chunkStemPcm = new float[CHUNK_SAMPLES * 2];
    }

    private void startWorkerIfNeededLocked() {
        if (workerRunning && workerThread != null && workerThread.isAlive()) return;
        workerRunning = true;
        workerThread = new Thread(this::workerLoop, "spotiecho-mdx-npu");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    private void workerLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (Throwable ignored) { }

        while (workerRunning) {
            if (pendingSessionLoad) {
                pendingSessionLoad = false;
                if (!sessionReady && !unavailable && !tooSlow) {
                    ensureSessionLoaded();
                }
                continue;
            }

            long myGen;
            long startFrame;

            ringLock.lock();
            try {
                while (workerRunning && !pendingSessionLoad
                    && (!active || !sessionReady || (inWriteFrames - inProcessedFrames) < CHUNK_SAMPLES)) {
                    try {
                        workCond.await(150L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!workerRunning) break;
                if (pendingSessionLoad || !active || !sessionReady) continue;

                myGen = seekGeneration.get();
                startFrame = inProcessedFrames;
                // Copy CHUNK_SAMPLES stereo floats from circular inRing
                for (int i = 0; i < CHUNK_SAMPLES; i++) {
                    int idx = (int) (((startFrame + i) & RING_MASK) * 2L);
                    chunkInPcm[i * 2] = inRing[idx];
                    chunkInPcm[i * 2 + 1] = inRing[idx + 1];
                }
                inProcessedFrames = startFrame + HOP_SAMPLES;
            } finally {
                ringLock.unlock();
            }

            if (!workerRunning || !active || myGen != seekGeneration.get()) continue;

            boolean chunkOk = false;
            long t0 = SystemClock.elapsedRealtimeNanos();
            long tStft = t0;
            long tNpu = t0;
            long tEnd = t0;

            synchronized (sessionLock) {
                if (ortSession != null && reusableInputTensor != null && stftEngine != null
                    && myGen == seekGeneration.get()) {
                    try {
                        stftEngine.forward(chunkInPcm, chunkStftTensor);
                        tStft = SystemClock.elapsedRealtimeNanos();

                        if (myGen == seekGeneration.get()) {
                            directInputBuf.clear();
                            directInputBuf.put(chunkStftTensor, 0, MdxStftEngine.TENSOR_FLOATS);
                            directInputBuf.rewind();

                            try (OrtSession.Result res = ortSession.run(Collections.singletonMap(inputName, reusableInputTensor))) {
                                OnnxTensor outTensor = (OnnxTensor) res.get(0);
                                FloatBuffer fb = outTensor.getFloatBuffer();
                                fb.rewind();
                                fb.get(chunkStemTensor, 0, MdxStftEngine.TENSOR_FLOATS);
                            }
                            tNpu = SystemClock.elapsedRealtimeNanos();

                            if (myGen == seekGeneration.get()) {
                                stftEngine.inverse(chunkStemTensor, chunkStemPcm);
                                tEnd = SystemClock.elapsedRealtimeNanos();
                                chunkOk = true;
                            }
                        }
                    } catch (Throwable t) {
                        lastError = "mdx_run:" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                        Log.w(TAG, "MDX-Net chunk inference failed: " + lastError);
                        unavailable = true;
                        sessionReady = false;
                        notifyEvent("mdx_fallback_error");
                    }
                }
            }

            if (!chunkOk) continue;

            float stftMs = (tStft - t0) / 1_000_000.0f;
            float npuMs = (tNpu - tStft) / 1_000_000.0f;
            float istftMs = (tEnd - tNpu) / 1_000_000.0f;
            float totalMs = (tEnd - t0) / 1_000_000.0f;
            lastStftMs = stftMs;
            lastNpuMs = npuMs;
            lastIstftMs = istftMs;
            lastChunkMs = totalMs;
            if (totalMs > 1.0f) {
                float rtf = HOP_DURATION_MS / totalMs;
                smoothedRtf = smoothedRtf <= 0f ? rtf : (smoothedRtf * 0.70f + rtf * 0.30f);
            }
            chunksProcessed++;

            if (chunksProcessed == 1 || chunksProcessed % 6 == 0) {
                double inSq = 0.0;
                double stSq = 0.0;
                int nonFinite = 0;
                int nSamples = CHUNK_SAMPLES * 2;
                int step = 16; // sample every 8th stereo frame (~32,640 samples) in <0.2ms
                int count = 0;
                for (int i = 0; i < nSamples; i += step) {
                    float iv = chunkInPcm[i];
                    float sv = chunkStemPcm[i];
                    inSq += iv * iv;
                    if (Float.isFinite(sv)) {
                        stSq += sv * sv;
                    } else {
                        nonFinite++;
                    }
                    count++;
                }
                float inRms = count > 0 ? (float) Math.sqrt(inSq / count) : 0f;
                float stRms = count > 0 ? (float) Math.sqrt(stSq / count) : 0f;
                Log.i(TAG, String.format(Locale.US,
                    "MDX chunk #%d [%s/%s]: total=%.0fms (stft=%.0f, npu=%.0f, istft=%.0f) RTF=%.2fx inRms=%.4f stRms=%.4f nan=%d",
                    chunksProcessed, activeProfile.id, activeProvider, totalMs, stftMs, npuMs, istftMs, smoothedRtf,
                    inRms, stRms, nonFinite));

                if (nonFinite > 16 || (inRms > 0.015f && (stRms > inRms * 3.5f || stRms < 0.0003f))) {
                    lastError = String.format(Locale.US,
                        "mdx_bad_output(in=%.4f,st=%.4f,nan=%d,%s)", inRms, stRms, nonFinite, activeProvider);
                    Log.w(TAG, "MDX-Net numerical sanity failed: " + lastError + "; falling back to Band-SCNet");
                    unavailable = true;
                    sessionReady = false;
                    notifyEvent("mdx_fallback_error");
                    continue;
                }
                lastError = String.format(Locale.US, "ok(in=%.3f,st=%.3f,nan=%d)", inRms, stRms, nonFinite);
                notifyEvent("mdx_perf");
            }

            // Guard against silent CPU fallback: bail out immediately if chunk 1 is >6s,
            // or if 2 consecutive chunks exceed 94% of the 4.92s hop budget.
            if (totalMs > 6000.0f) {
                tooSlow = true;
                Log.w(TAG, String.format(Locale.US,
                    "MDX-Net silent CPU fallback detected (%.0fms > 6000ms, RTF=%.2fx); switching to Band-SCNet",
                    totalMs, smoothedRtf));
                notifyEvent("mdx_fallback_slow");
            } else if (chunksProcessed > 1) {
                if (totalMs > HOP_DURATION_MS * 0.94f) {
                    slowChunkStreak++;
                    if (slowChunkStreak >= 2) {
                        tooSlow = true;
                        Log.w(TAG, String.format(Locale.US,
                            "MDX-Net too slow (%.0fms / %.0fms hop, RTF=%.2fx); falling back to Band-SCNet",
                            totalMs, HOP_DURATION_MS, smoothedRtf));
                        notifyEvent("mdx_fallback_slow");
                    }
                } else {
                    slowChunkStreak = 0;
                }
            }

            // Commit separated stem into stemRing with exact 1.0s linear crossfade overlap-add
            ringLock.lock();
            try {
                if (!workerRunning || !active || myGen != seekGeneration.get()) continue;
                writeStemWithOverlapAddLocked(chunkStemPcm, startFrame);
                readyCond.signalAll();
            } finally {
                ringLock.unlock();
            }
        }
    }

    private void writeStemWithOverlapAddLocked(float[] stemPcm, long chunkStartFrame) {
        if (stemWriteFrames == 0L) {
            for (int i = 0; i < CHUNK_SAMPLES; i++) {
                int idx = (int) (((chunkStartFrame + i) & RING_MASK) * 2L);
                float sL = stemPcm[i * 2];
                float sR = stemPcm[i * 2 + 1];
                stemRing[idx] = Float.isFinite(sL) ? sL : 0f;
                stemRing[idx + 1] = Float.isFinite(sR) ? sR : 0f;
            }
            stemWriteFrames = chunkStartFrame + CHUNK_SAMPLES;
        } else {
            final float invFade = 1.0f / (float) CROSSFADE_SAMPLES;
            for (int i = 0; i < CROSSFADE_SAMPLES; i++) {
                int idx = (int) (((chunkStartFrame + i) & RING_MASK) * 2L);
                float ramp = i * invFade;
                float invRamp = 1.0f - ramp;
                float cL = stemPcm[i * 2];
                float cR = stemPcm[i * 2 + 1];
                if (!Float.isFinite(cL)) cL = 0f;
                if (!Float.isFinite(cR)) cR = 0f;
                stemRing[idx] = invRamp * stemRing[idx] + ramp * cL;
                stemRing[idx + 1] = invRamp * stemRing[idx + 1] + ramp * cR;
            }
            for (int i = CROSSFADE_SAMPLES; i < CHUNK_SAMPLES; i++) {
                int idx = (int) (((chunkStartFrame + i) & RING_MASK) * 2L);
                float sL = stemPcm[i * 2];
                float sR = stemPcm[i * 2 + 1];
                stemRing[idx] = Float.isFinite(sL) ? sL : 0f;
                stemRing[idx + 1] = Float.isFinite(sR) ? sR : 0f;
            }
            stemWriteFrames = chunkStartFrame + CHUNK_SAMPLES;
        }
    }

    /**
     * Called on PcmPump audio thread with native 44.1 kHz S16LE stereo PCM.
     * Pushes incoming frames into inRing and returns sample-exact phase-aligned blended PCM.
     * During initial ~0.6s chunk-0 priming, returns outLen[0]=0 so librespot fills the first
     * 5.92s window at decode speed (~20x) without advancing AudioTrack/lyrics clock.
     */
    public byte[] processPcmS16LE(byte[] input, int alignedBytes, int[] outLen, float targetVocalLevel) {
        if (!active || !sessionReady || inRing == null || stemRing == null || alignedBytes <= 0) {
            outLen[0] = alignedBytes;
            return input;
        }

        final int inFrames = alignedBytes / 4;
        final boolean isInst = activeProfile.isInstrumental;
        final float tgt = Math.max(0f, Math.min(1f, targetVocalLevel));

        int framesToEmit = 0;
        int blendedFrames = 0;
        long readStart = 0L;

        ringLock.lock();
        try {
            // 1. Push incoming 44.1 kHz stereo frames into inRing
            for (int i = 0; i < inFrames; i++) {
                int bi = i * 4;
                float l = ((short) ((input[bi] & 0xFF) | (input[bi + 1] << 8))) * (1.0f / 32768.0f);
                float r = ((short) ((input[bi + 2] & 0xFF) | (input[bi + 3] << 8))) * (1.0f / 32768.0f);
                int idx = (int) ((inWriteFrames & RING_MASK) * 2L);
                inRing[idx] = l;
                inRing[idx + 1] = r;
                inWriteFrames++;
            }

            if ((inWriteFrames - inProcessedFrames) >= CHUNK_SAMPLES) {
                workCond.signalAll();
            }

            // 2. Priming wait: chunk 0 starts immediately at CHUNK_SAMPLES (5.92s, ~42ms decode),
            //    and while chunk 0 computes on GPU/NPU (~1.2s) we also pre-roll +3.0s extra input
            //    cushion (8.92s total). That way chunk 1 starts at t=1.92s with 4.0s of separated
            //    stem remaining and finishes ~2.8s BEFORE playback ever reaches the 1.0s crossfade!
            final long primeCushionFrames = CHUNK_SAMPLES + 132_300L; // 393,420 frames (~8.92s)
            if (!primed) {
                if ((inWriteFrames - stemReadFrames) < primeCushionFrames) {
                    outLen[0] = 0;
                    return returnScratch;
                }
                if (stemWriteFrames == 0L) {
                    workCond.signalAll();
                    long waitDeadline = SystemClock.elapsedRealtime() + 5000L;
                    while (active && sessionReady && stemWriteFrames == 0L && !tooSlow && !unavailable) {
                        long rem = waitDeadline - SystemClock.elapsedRealtime();
                        if (rem <= 0L) break;
                        try {
                            readyCond.await(Math.min(40L, rem), TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (stemWriteFrames == 0L) {
                        tooSlow = true;
                        lastError = "mdx_prime_timeout (" + activeProvider + ")";
                        Log.w(TAG, "MDX-Net chunk 0 priming timed out (>5000ms); falling back to Band-SCNet");
                        notifyEvent("mdx_fallback_slow");
                        outLen[0] = alignedBytes;
                        return input;
                    }
                }
                primed = true;
            }

            // 3. Emit exact same frame count as incoming chunk so lookahead cushion stays constant (~5.92s)
            long availIn = inWriteFrames - stemReadFrames;
            long availStem = stemWriteFrames - stemReadFrames;
            framesToEmit = (int) Math.min(inFrames, Math.max(0L, availIn));
            blendedFrames = (int) Math.min(framesToEmit, Math.max(0L, availStem));

            if (blendedFrames < framesToEmit) {
                long now = SystemClock.elapsedRealtime();
                if (starveSinceMs == 0L) starveSinceMs = now;
                long starvedMs = now - starveSinceMs;
                if (starvedMs < STARVE_HOLD_MS && (inWriteFrames - stemReadFrames) < MAX_BUFFER_AHEAD) {
                    // Hold briefly so GPU/NPU finishes current chunk instead of pumping raw audio
                    outLen[0] = 0;
                    return returnScratch;
                }
                if (starvedMs > 650L) {
                    tooSlow = true;
                    lastError = "mdx_starved_" + starvedMs + "ms (" + activeProvider + ")";
                    Log.w(TAG, "MDX-Net stem ring starved for " + starvedMs + "ms; falling back to Band-SCNet");
                    notifyEvent("mdx_fallback_slow");
                    outLen[0] = alignedBytes;
                    return input;
                }
            } else {
                starveSinceMs = 0L;
            }

            readStart = stemReadFrames;
            int neededBytes = framesToEmit * 4;
            if (returnScratch.length < neededBytes) {
                returnScratch = new byte[neededBytes];
            }

            float cur = currentVocalLevel;
            final float alpha = 0.0025f;

            for (int i = 0; i < blendedFrames; i++) {
                cur += (tgt - cur) * alpha;
                int idx = (int) (((readStart + i) & RING_MASK) * 2L);
                float inL = inRing[idx];
                float inR = inRing[idx + 1];
                float stL = stemRing[idx];
                float stR = stemRing[idx + 1];
                float outL, outR;
                if (isInst) {
                    // Instrumental model (UVR_MDXNET_KARA_2): 0% = pure karaoke instrumental, 100% = exact original
                    outL = stL + cur * (inL - stL);
                    outR = stR + cur * (inR - stR);
                } else {
                    // Vocal model (UVR_MDXNET_1_9703): subtract attenuated vocals from exact original
                    float atten = 1.0f - cur;
                    outL = inL - atten * stL;
                    outR = inR - atten * stR;
                }
                short sL = floatToS16(softClip(outL));
                short sR = floatToS16(softClip(outR));
                int bi = i * 4;
                returnScratch[bi] = (byte) (sL & 0xFF);
                returnScratch[bi + 1] = (byte) ((sL >> 8) & 0xFF);
                returnScratch[bi + 2] = (byte) (sR & 0xFF);
                returnScratch[bi + 3] = (byte) ((sR >> 8) & 0xFF);
            }

            // Underrun tail fallback: emit clean unmodified input audio (no per-packet sawtooth gain!)
            if (blendedFrames < framesToEmit) {
                for (int i = blendedFrames; i < framesToEmit; i++) {
                    int idx = (int) (((readStart + i) & RING_MASK) * 2L);
                    short sL = floatToS16(softClip(inRing[idx]));
                    short sR = floatToS16(softClip(inRing[idx + 1]));
                    int bi = i * 4;
                    returnScratch[bi] = (byte) (sL & 0xFF);
                    returnScratch[bi + 1] = (byte) ((sL >> 8) & 0xFF);
                    returnScratch[bi + 2] = (byte) (sR & 0xFF);
                    returnScratch[bi + 3] = (byte) ((sR >> 8) & 0xFF);
                }
            }

            currentVocalLevel = cur;
            stemReadFrames += framesToEmit;
            outLen[0] = framesToEmit * 4;
            return returnScratch;
        } finally {
            ringLock.unlock();
        }
    }

    public void closeSession() {
        synchronized (sessionLock) {
            closeSessionLocked();
        }
    }

    private void closeSessionLocked() {
        sessionReady = false;
        workerRunning = false;
        ringLock.lock();
        try {
            workCond.signalAll();
            readyCond.signalAll();
        } finally {
            ringLock.unlock();
        }
        try { if (reusableInputTensor != null) reusableInputTensor.close(); } catch (Throwable ignored) { }
        reusableInputTensor = null;
        directInputBuf = null;
        try { if (ortSession != null) ortSession.close(); } catch (Throwable ignored) { }
        ortSession = null;
        activeProvider = "none";
    }

    private static void setupFastRpcEnv(String nativeLibDir) {
        String searchPath = nativeLibDir
            + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp";
        for (String envName : new String[]{"ADSP_LIBRARY_PATH", "DSP_LIBRARY_PATH"}) {
            try {
                String existing = System.getenv(envName);
                String merged = (existing != null && !existing.isEmpty() && !existing.contains(nativeLibDir))
                    ? (nativeLibDir + ";" + existing)
                    : searchPath;
                Os.setenv(envName, merged, true);
                Log.i(TAG, "Set " + envName + "=" + merged);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to set " + envName + ": " + t.getMessage());
            }
        }
    }

    private static String detectSocString() {
        StringBuilder sb = new StringBuilder();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (Build.SOC_MODEL != null && !Build.SOC_MODEL.isEmpty()) sb.append(Build.SOC_MODEL).append(' ');
            if (Build.SOC_MANUFACTURER != null && !Build.SOC_MANUFACTURER.isEmpty()) sb.append(Build.SOC_MANUFACTURER).append(' ');
        }
        for (String prop : new String[]{"ro.soc.model", "ro.vendor.qti.soc_model", "ro.board.platform", "ro.hardware.chipname"}) {
            String v = getSystemProperty(prop);
            if (!v.isEmpty()) sb.append(v).append(' ');
        }
        if (Build.BOARD != null) sb.append(Build.BOARD).append(' ');
        if (Build.HARDWARE != null) sb.append(Build.HARDWARE);
        return sb.toString().trim();
    }

    private static boolean detectQnnHtpSupport(Context ctx, String socInfo) {
        String nativeLibDir = ctx.getApplicationInfo().nativeLibraryDir;
        if (nativeLibDir == null) return false;
        boolean hasHtpLib = new File(nativeLibDir, "libQnnHtp.so").exists();
        boolean hasGpuLib = new File(nativeLibDir, "libQnnGpu.so").exists();
        if (!hasHtpLib && !hasGpuLib) return false;

        String lower = socInfo.toLowerCase(Locale.US);
        boolean isQcom = lower.contains("qcom") || lower.contains("qualcomm")
            || lower.contains("qti") || HTP_SOC_PATTERN.matcher(socInfo).find()
            || lower.contains("taro") || lower.contains("kalama") || lower.contains("pineapple")
            || lower.contains("sun") || lower.contains("lahaina");
        if (!isQcom) return false;
        // Require either a known HTP part number (SM8350..SM8975, SM7325..SM7675, etc.) or known codename
        return HTP_SOC_PATTERN.matcher(socInfo).find()
            || lower.contains("taro")       // SM8450 Snapdragon 8 Gen 1 (Galaxy S22!)
            || lower.contains("kalama")     // SM8550 Snapdragon 8 Gen 2
            || lower.contains("pineapple")  // SM8650 Snapdragon 8 Gen 3
            || lower.contains("sun")        // SM8750 Snapdragon 8 Elite
            || lower.contains("lahaina");   // SM8350 Snapdragon 888
    }

    private static String getSystemProperty(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            Object v = c.getMethod("get", String.class).invoke(null, key);
            return v instanceof String ? ((String) v).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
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

    private void notifyEvent(String eventName) {
        if (callback != null) {
            try {
                callback.onMdxEvent(eventName);
            } catch (Throwable ignored) { }
        }
    }
}

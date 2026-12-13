package fr.theorozier.webstreamer.display.render;

import fr.theorozier.webstreamer.WebStreamerMod;
import fr.theorozier.webstreamer.display.DisplayBlockEntity;
import fr.theorozier.webstreamer.display.DisplayNetworking;
import fr.theorozier.webstreamer.jni.NativeFrameGrabber;
import fr.theorozier.webstreamer.jni.NativeLibrary;
import fr.theorozier.webstreamer.util.FFmpegLibrary;
import fr.theorozier.webstreamer.util.WebStreamerConfig;
import fr.theorozier.webstreamer.display.audio.AudioStreamingBuffer;
import fr.theorozier.webstreamer.display.audio.AudioStreamingSource;
import fr.theorozier.webstreamer.display.source.ServerDisplaySource;
import fr.theorozier.webstreamer.display.source.YoutubeDisplaySource;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.util.math.Vec3i;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.net.URI;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Environment(EnvType.CLIENT)
public class DisplayLayerVideo extends DisplayLayerSimple {

    private boolean paused = false;
    private boolean externalPaused = false;
    private long pausedPlaybackMicros = 0;

    private static final int MAX_FAILED_GRABS = 5;
    private static final int FRAME_BUFFER_POOL_SIZE = 24;
    private static final int FRAME_BUFFER_SIZE = 1 * 1024 * 1024;
    /**
     * Max frames the decode thread may run ahead of the render thread. Matches
     * the buffer pool depth: deep enough (~0.8s at 30fps) to keep the OpenAL
     * sink fed through decode/render jitter on slow machines, while still
     * bounding direct-memory growth for oversized (&gt;1MiB) frames, which
     * allocate fresh buffers instead of consuming pool slots and would
     * otherwise pile up unbounded. (8 was too shallow — audio underruns.)
     */
    private static final int MAX_PENDING_FRAMES = FRAME_BUFFER_POOL_SIZE;

    /**
     * Dedicated daemon thread for closing native decode sessions. nClose can
     * destroy CUDA/VAAPI contexts (100ms+ of driver work), which must never
     * happen on the render thread.
     */
    private static final ExecutorService NATIVE_CLOSER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "WebStreamer-native-closer");
        t.setDaemon(true);
        return t;
    });
    /** Cooldown before an automatic restart attempt after a grabber failure. */
    private static final long RESTART_RETRY_INTERVAL_NS = 2L * 1_000_000_000L;
    /** Max wait for the render thread to consume the decode-ahead tail at end
     * of stream before forcing the restart (the layer can be paused/out of
     * range there, in which case the tail is dropped like it always was). */
    private static final long TAIL_DRAIN_TIMEOUT_NS = 10L * 1_000_000_000L;
    /** Bounded automatic restart attempts, so a transient failure while the
     * display is off-screen self-heals instead of staying silent until the
     * renderer rebuilds the layer (which only happens when someone looks back). */
    private static final int MAX_RESTART_RETRIES = 3;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36";

    // Native decode path
    private volatile NativeFrameGrabber nativeGrabber;
    private volatile boolean useNative = false;
    /** Set by the decode thread when a loop restart swaps native sessions;
     * consumed by the render thread, which must reset the audio source (same
     * thing playlist advance does) so the old playthrough's timeline and any
     * remaining tail buffers can't bleed into the new one. */
    private volatile boolean audioRestartPending = false;

    // JavaCV decode path
    private FFmpegFrameGrabber grabber;
    private volatile boolean grabberPending = false;
    private volatile boolean grabberReady   = false;
    private volatile boolean grabberFailed  = false;
    private boolean grabberFailureLogged = false;
    private long lastRestartAttemptNanos = 0;
    private int restartAttempts = 0;
    private int failedGrabs = 0;
    private long refTimestamp = -1;

    private long lastTickNanos  = 0;
    private long playbackMicros = 0;

    private boolean audioInRange = true;
    private ShortBuffer tempAudioBuffer;
    private ByteBuffer tempAudioByteBuf;
    private final AudioStreamingSource audioSource;

    private final DisplayBlockEntity display;
    private URI currentUri;

    private volatile boolean destroyed = false;

    private final Queue<RawAudioChunk> pendingAudioChunks = new ConcurrentLinkedQueue<>();
    private final Queue<PooledVideoFrame> pendingVideoFrames = new ConcurrentLinkedQueue<>();
    private final LinkedBlockingQueue<ByteBuffer> bufferPool = new LinkedBlockingQueue<>();
    private Thread decodeThread;
    private volatile boolean decodeFinished = false;
    /**
     * Decode-session generation, bumped by every {@link #stopGrabber()} call.
     * A decode thread captures the value when it starts and abandons its loop
     * — and releases its grabber from the finally block — as soon as it
     * differs. stopGrabber() alone cannot invalidate an old thread: restart
     * paths reset decodeFinished back to false immediately afterwards, which
     * used to resurrect the old thread alongside its replacement (two threads
     * decoding into one layer, leaked grabbers, grabber field races).
     */
    private final AtomicInteger decodeEpoch = new AtomicInteger();
    private long lastDecodedAudioTs = 0;
    private boolean linearFilterApplied = false;
    // Scratch for draining native-decoded PCM on the decode worker thread;
    // sized to tempAudioByteBuf (8192 bytes = 4096 shorts).
    private final short[] nativeAudioScratch = new short[4096];

    private static class RawAudioChunk {
        final short[] pcm;
        final int sampleRate;
        final int samples;
        final long timestamp;
        final long duration;

        RawAudioChunk(short[] pcm, int sampleRate, int samples, long timestamp, long duration) {
            this.pcm = pcm;
            this.sampleRate = sampleRate;
            this.samples = samples;
            this.timestamp = timestamp;
            this.duration = duration;
        }
    }

    private static class PooledVideoFrame {
        final ByteBuffer data;
        final int width;
        final int height;
        final int stride;
        final long timestamp;

        PooledVideoFrame(ByteBuffer data, int width, int height, int stride, long timestamp) {
            this.data = data;
            this.width = width;
            this.height = height;
            this.stride = stride;
            this.timestamp = timestamp;
        }
    }

    public DisplayLayerVideo(URI uri, DisplayLayerResources res) {
        super(uri, res);
        this.display = null;
        this.currentUri = uri;
        this.audioSource = new AudioStreamingSource(this.makeLog("audio"));
    }

    public DisplayLayerVideo(DisplayLayerNode.Key key, DisplayLayerResources res) {
        super(key.uri(), res);
        this.display = key.display();
        this.currentUri = key.uri();
        this.audioSource = new AudioStreamingSource(this.makeLog("audio"));
        if (this.display != null) {
            this.audioSource.setPosition(this.display.getPos());
            this.audioSource.setAttenuation(this.display.getAudioDistance());
            this.audioSource.setVolume(this.display.getAudioVolume());
        }
    }

    @Override
    public int cost() {
        return 30;
    }

    public URI getCurrentUri() {
        return this.currentUri;
    }

    @Override
    public boolean cleanup(long now) {
        if (super.cleanup(now)) {
            this.setInRange(false);
            this.destroyed = true;
            this.stopGrabber();
            if (this.audioSource.isValid()) {
                this.audioSource.stop();
                this.audioSource.free();
            }
            return true;
        }
        return false;
    }

    @Override
    public boolean isLost() {
        return this.grabberFailed;
    }

    public boolean isPermanentlyFailed() {
        return this.grabberFailed && this.restartAttempts >= MAX_RESTART_RETRIES;
    }

    public boolean isGrabberFailed() {
        return this.grabberFailed;
    }

    public boolean isGrabberPending() {
        return this.grabberPending;
    }

    public boolean isDecodeFinished() {
        return this.decodeFinished;
    }

    /** Whether the layer currently decodes through the native (Rust/FFmpeg)
     * path rather than the JavaCV fallback — shown in the debug overlay. */
    public boolean isUsingNative() {
        return this.useNative;
    }

    public int getFailedGrabs() {
        return this.failedGrabs;
    }

    public int getRestartAttempts() {
        return this.restartAttempts;
    }

    public boolean isInternalPaused() {
        return this.paused;
    }

    @Override
    public void setPlaybackPaused(boolean paused) {
        this.externalPaused = paused;
        if (paused) {
            this.pausePlaybackIfNeeded();
        }
    }

    @Override
    public void setInRange(boolean inRange) {
        super.setInRange(inRange);
        if (!inRange) {
            this.pausePlaybackIfNeeded();
        }
    }

    private void pausePlaybackIfNeeded() {
        if (!this.paused) {
            this.paused = true;
            this.pausedPlaybackMicros = this.playbackMicros;
            if (this.audioSource.isPlaying()) {
                this.audioSource.pause();
            }
        }
    }

    @Override
    public void pushAudioSource(Vec3i pos, float dist, float audioDistance, float audioVolume) {
        if (this.destroyed) {
            return;
        }
        this.audioInRange = audioDistance > 0f && dist <= audioDistance;
        this.audioSource.setPosition(pos);
        this.audioSource.setAttenuation(audioDistance);
        this.audioSource.setVolume(this.audioInRange ? audioVolume : 0f);
    }

    // -------------------------------------------------------------------------
    // Grabber — native path
    // -------------------------------------------------------------------------

    private void startNativeGrabber(int epoch) {
        if (this.destroyed || epoch != this.decodeEpoch.get() || !NativeLibrary.isAvailable()) {
            return;
        }

        try {
            NativeFrameGrabber ng = new NativeFrameGrabber();
            if (!ng.open(this.currentUri)) {
                WebStreamerConfig.debugLog(makeLog("Native grabber failed to open, falling back to JavaCV"));
                ng.close();
                startJavaCVGrabberAsync(epoch);
                return;
            }

            // Enable rolling packet cache for seeking (30s, 32MB)
            ng.enableCache(30_000_000L, 32 * 1024 * 1024);

            if (this.destroyed || this.decodeFinished || epoch != this.decodeEpoch.get()) {
                // Layer was stopped while the open was in flight.
                ng.close();
                if (epoch == this.decodeEpoch.get()) {
                    this.grabberPending = false;
                }
                return;
            }

            this.nativeGrabber = ng;
            this.useNative = true;
            this.refTimestamp = 0;
            this.playbackMicros = 0;
            this.lastTickNanos = System.nanoTime();
            this.lastDecodedAudioTs = 0;

            // Audio plumbing (the native backend feeds pendingAudioChunks
            // from its decode loop, drained in tickNative).
            AudioStreamingBuffer.resetTimestampTracker();
            this.tempAudioBuffer = this.res.allocAudioBuffer();
            this.tempAudioByteBuf = ByteBuffer.allocateDirect(8192)
                    .order(ByteOrder.LITTLE_ENDIAN);

            this.grabberReady = true;
            this.grabberPending = false;
            this.failedGrabs = 0;
            this.restartAttempts = 0;
            this.lastRestartAttemptNanos = 0;

            WebStreamerConfig.debugLog(makeLog("Native decoder opened for {}"), this.currentUri);

            // Pre-fetch next playlist video
            if (this.display != null) {
                if (this.display.getSource() instanceof YoutubeDisplaySource ytSource && ytSource.hasPlaylist()) {
                    ytSource.prepareNextVideo();
                } else if (this.display.getSource() instanceof ServerDisplaySource srvSource && srvSource.hasPlaylist()) {
                    srvSource.prepareNextVideo();
                }
            }

        } catch (Throwable e) {
            if (epoch == this.decodeEpoch.get()) {
                WebStreamerConfig.debugLog(makeLog("Failed to start native decoder"), e);
                this.grabberFailed = true;
                this.grabberPending = false;
            }
        }
    }

    /**
     * Open the native grabber (blocking network I/O) and then run the decode
     * loop on a background thread. Called from {@link #tick()} on the render
     * thread, which only spawns the thread — the open itself used to run
     * synchronously here and was the single largest source of frame stalls
     * (Spark: ~19% of the render thread in avformat_open_input + TLS).
     */
    private void startNativeSetup() {
        if (this.destroyed) {
            this.grabberPending = false;
            return;
        }
        final int epoch = this.decodeEpoch.get();
        this.decodeThread = new Thread(() -> {
            FFmpegFrameGrabber localGrabber = null;
            try {
                // Blocking network open (DNS/TLS/avformat) happens here.
                startNativeGrabber(epoch);
                localGrabber = this.grabber;
                if (this.destroyed || epoch != this.decodeEpoch.get()) {
                    return;
                }
                if (this.grabberReady && this.useNative && !this.decodeFinished) {
                    nativeDecodeLoop(epoch);
                } else if (this.grabberReady && !this.useNative) {
                    // Native open failed and fell back to the JavaCV path.
                    backgroundDecodeLoop(epoch);
                } else if (this.grabberPending && !this.grabberFailed) {
                    // Nothing was started (e.g. stopped while opening); let
                    // the next tick retry.
                    this.grabberPending = false;
                }
            } finally {
                if (localGrabber != null
                        && (this.destroyed || this.decodeFinished || epoch != this.decodeEpoch.get())) {
                    try { localGrabber.releaseUnsafe(); } catch (Exception ignored) { }
                }
            }
        }, "WebStreamer-decode-" + Integer.toHexString(System.identityHashCode(this)));
        this.decodeThread.setDaemon(true);
        this.decodeThread.start();
    }

    /**
     * Background decode loop for the native path: reads frames (blocking
     * network + decode), converts I420 to BGR off-thread, and publishes them
     * for the render thread to upload. Runs ahead of playback up to the
     * grabber's decode-ahead queue depth (the queue is the backpressure).
     * Visibility never gates decoding here: audio is decoded in this same
     * loop, so pausing it on look-away would starve the audio sink and cause
     * choppy stop/restart cycles. Only the GL upload is skipped for
     * off-screen displays (via tickNative's uploadVisible), matching the
     * JavaCV path and isVisibleUploadOnly's documented semantics.
     */
    private void nativeDecodeLoop(int epoch) {
        // decodeToPending() returns false only on abnormal conditions (IO/JNI
        // error, end of stream, closed handle) — count consecutive failures so
        // real problems surface as grabber failures (which log + restart)
        // instead of leaving the display black forever, matching what the old
        // render-thread path did via failedGrabs.
        int consecutiveFailures = 0;
        try {
            while (!this.destroyed && this.useNative && this.grabberReady
                    && this.nativeGrabber != null && !this.decodeFinished
                    && epoch == this.decodeEpoch.get()) {
                NativeFrameGrabber ng = this.nativeGrabber;
                if (ng == null) {
                    break;
                }

                // Collect audio decoded alongside the video packets (the
                // native backend interleaves audio into the same read loop).
                drainNativeAudio();

                if (!ng.decodeToPending()) {
                    if (ng.isAtEndOfStream()) {
                        // Clean end of stream: mirror backgroundDecodeLoop()'s
                        // structure — a playlist source sets decodeFinished so
                        // the render thread (tickNative) advances it; a single
                        // video loops by reopening the same URI, exactly like
                        // the JavaCV path's loopVideo().
                        boolean playlistSource = this.display != null && (
                                (this.display.getSource() instanceof YoutubeDisplaySource yt && yt.hasPlaylist()) ||
                                (this.display.getSource() instanceof ServerDisplaySource srv && srv.hasPlaylist()));
                        if (playlistSource) {
                            // Wait for the render thread to consume the
                            // decode-ahead tail first: at EOS the clock runs up
                            // to queueDepth frames behind the decoder, so
                            // restarting immediately would cut the video's
                            // ending (the audio tail meanwhile plays to the
                            // true end from OpenAL's queue).
                            if (!this.drainNativeTail(ng, epoch)) {
                                break; // stopped/destroyed while waiting
                            }
                            this.decodeFinished = true;
                            break;
                        }
                        if (!this.loopNativeVideo(epoch)) {
                            if (this.grabberReady && !this.destroyed && !this.decodeFinished
                                    && epoch == this.decodeEpoch.get()) {
                                WebStreamerMod.LOGGER.error(makeLog("Native video loop failed to reopen."));
                                this.grabberFailed = true;
                            }
                            break;
                        }
                        consecutiveFailures = 0;
                        continue;
                    }
                    if (++consecutiveFailures >= MAX_FAILED_GRABS) {
                        if (this.grabberReady && !this.destroyed && !this.decodeFinished
                                && epoch == this.decodeEpoch.get()) {
                            WebStreamerMod.LOGGER.error(makeLog(
                                    "Native decode failed {} consecutive times, marking grabber as failed."),
                                    consecutiveFailures);
                            this.grabberFailed = true;
                        }
                        break;
                    }
                    // No frame this pass (end of stream / transient error is
                    // handled inside); avoid busy-spinning.
                    Thread.sleep(10);
                    continue;
                }
                consecutiveFailures = 0;

                // No wall-clock pacing here: backpressure comes from the
                // grabber's decode-ahead queue (decodeToPending blocks when
                // full). Decoding faster than realtime while the queue has
                // room is intentional — it builds the cushion of decoded
                // frames and audio PCM that keeps the OpenAL sink fed through
                // render/network hitches (single-slot + pts pacing starved
                // it, causing choppy audio).
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!this.destroyed && epoch == this.decodeEpoch.get()) {
                WebStreamerConfig.debugLog(makeLog("Background native decode failed"), e);
                this.grabberFailed = true;
            }
        } finally {
            // Queue whatever audio is still buffered (end of stream / stop).
            drainNativeAudio();
        }
    }

    private void tickNative() {
        long now = System.nanoTime();

        // A loop restart swaps native sessions on the decode thread; the audio
        // source must be reset HERE on the render thread (exactly what playlist
        // advance's audioSource.stop() does) so the old playthrough's timeline
        // and any remaining tail buffers can't bleed into the new one — otherwise
        // the new audio queues behind the old tail while the video already
        // restarted, leaving the audio permanently behind. Runs before pause
        // handling and before the audio-master yank: until the source is
        // stopped it still reports the previous playthrough's (wrap-spanning)
        // timestamp, which would otherwise yank the freshly reset 0-based clock.
        if (this.audioRestartPending) {
            this.audioRestartPending = false;
            this.audioSource.stop();
        }

        boolean shouldPause = this.externalPaused;
        if (this.lastTickNanos > 0 && !shouldPause) {
            this.playbackMicros += (now - this.lastTickNanos) / 1000L;
        }
        this.lastTickNanos = now;

        if (shouldPause) {
            if (!this.paused) {
                this.paused = true;
                this.pausedPlaybackMicros = this.playbackMicros;
                this.audioSource.pause();
            }
            return;
        } else if (this.paused) {
            this.paused = false;
            this.playbackMicros = this.pausedPlaybackMicros;
            this.audioSource.playFromTimestamp(this.refTimestamp + this.playbackMicros);
        }

        NativeFrameGrabber ng = this.nativeGrabber;
        if (ng == null) {
            return;
        }

        // Audio-master sync (mirrors tickJavaCV): the audio sink plays its
        // queued PCM continuously, so its clock is the most stable timeline —
        // when it runs ahead of the video clock, yank the video clock forward.
        // Gated on !audioRestartPending: right after a loop swap the dying
        // source still reports the previous playthrough's wrap-spanning
        // timestamp, which would yank the freshly reset clock back to D.
        if (this.audioSource != null && this.audioSource.isPlaying() && this.refTimestamp >= 0 && !shouldPause
                && !this.audioRestartPending) {
            long audioTs = this.audioSource.getEstimatedPlaybackTimestamp();
            if (audioTs > 0) {
                long audioRelative = audioTs - this.refTimestamp;
                long diff = audioRelative - this.playbackMicros;
                if (diff > 50000L) {
                    this.playbackMicros = audioRelative;
                    WebStreamerMod.LOGGER.debug(makeLog("Synced native video clock to audio at {} (diff={}us)"), audioRelative, diff);
                }
            }
        }

        try {
            // Frames are decoded ahead on the background thread into a bounded
            // queue (like the JavaCV path's buffer pool); the render thread
            // only uploads frames whose pts the clock has reached, dropping
            // superseded ones to catch up.
            boolean uploadVisible = !WebStreamerConfig.isVisibleUploadOnly() || this.isVisible();
            if (ng.uploadPending(this.tex.getGlId(), this.playbackMicros, uploadVisible)) {
                if (uploadVisible) {
                    // The native path uploads through raw GL and bypasses
                    // DisplayTexture.uploadRaw, so mirror the uploaded size here —
                    // without this the texture never reports isReady() and the
                    // renderer skips drawing the video quad entirely.
                    this.tex.markReady(ng.getUploadedWidth(), ng.getUploadedHeight(), GL11.GL_RGB8);
                    if (!this.linearFilterApplied) {
                        this.linearFilterApplied = true;
                        this.tex.setLinearFilter();
                    }
                }
                this.playbackMicros = ng.getUploadedPtsUs();
            }
        } catch (Exception e) {
            WebStreamerMod.LOGGER.debug(makeLog("Native upload failed: {}"), e.getMessage());
        }

        // Queue pending audio chunks and keep audio playback running, same as
        // the JavaCV path (the native decode loop feeds the same queue). Skip
        // while a loop restart is pending: chunks that land on the dying source
        // would be discarded with its queue by stop(), so let them wait one tick
        // and get queued onto the fresh, reset source instead.
        if (!this.audioRestartPending && this.tempAudioByteBuf != null && this.tempAudioBuffer != null) {
            int audioBuffersQueued = 0;
            try {
                ShortBuffer audioDataShort = this.tempAudioByteBuf.asShortBuffer();
                RawAudioChunk chunk;
                while ((chunk = this.pendingAudioChunks.poll()) != null) {
                    audioDataShort.clear();
                    audioDataShort.put(chunk.pcm);
                    audioDataShort.flip();
                    AudioStreamingBuffer audioBuf = AudioStreamingBuffer.fromRawData(
                            this.tempAudioBuffer, audioDataShort,
                            1, chunk.sampleRate, chunk.timestamp);
                    if (audioBuf != null) {
                        this.audioSource.queueBuffer(audioBuf);
                        audioBuffersQueued++;
                    }
                }
            } catch (Exception e) {
                WebStreamerConfig.debugLog(makeLog("Native audio drain failed: {}"), e.getMessage());
            }
            if (audioBuffersQueued > 0) {
                this.audioSource.playFrom(this.refTimestamp + this.playbackMicros);
            }
        }

        // End of video (native path): mirror the JavaCV handling — drain any
        // audio still buffered, then advance the playlist or stop cleanly.
        if (this.decodeFinished) {
            try {
                RawAudioChunk chunk;
                while ((chunk = this.pendingAudioChunks.poll()) != null) {
                    ShortBuffer audioDataShort = this.tempAudioByteBuf.asShortBuffer();
                    audioDataShort.clear();
                    audioDataShort.put(chunk.pcm);
                    audioDataShort.flip();
                    AudioStreamingBuffer audioBuf = AudioStreamingBuffer.fromRawData(
                            this.tempAudioBuffer, audioDataShort,
                            1, chunk.sampleRate, chunk.timestamp);
                    if (audioBuf != null) {
                        this.audioSource.queueBuffer(audioBuf);
                    }
                }
                this.audioSource.playFrom(this.refTimestamp + this.playbackMicros);
            } catch (Exception e) {
                WebStreamerConfig.debugLog(makeLog("Native audio drain failed at end of stream: {}"), e.getMessage());
            }

            // Show the video's true final frame before advancing/stopping
            // (mirrors tickJavaCV's end block): the decode-ahead queue may
            // still hold frames the clock hasn't reached, and they would
            // otherwise be discarded unread on restart/stop.
            boolean endUploadVisible = !WebStreamerConfig.isVisibleUploadOnly() || this.isVisible();
            if (ng.uploadLastPending(this.tex.getGlId(), endUploadVisible)) {
                this.tex.markReady(ng.getUploadedWidth(), ng.getUploadedHeight(), GL11.GL_RGB8);
                if (!this.linearFilterApplied) {
                    this.linearFilterApplied = true;
                    this.tex.setLinearFilter();
                }
            }

            int restartResult = this.tryRestartNextVideo();
            if (restartResult == RESTART_RESTARTED) {
                if (this.display != null) {
                    if (this.display.getSource() instanceof YoutubeDisplaySource ytSource && ytSource.hasPlaylist()) {
                        ytSource.prepareNextVideo();
                    } else if (this.display.getSource() instanceof ServerDisplaySource srvSource && srvSource.hasPlaylist()) {
                        srvSource.prepareNextVideo();
                    }
                }
                return;
            } else if (restartResult == RESTART_WAITING) {
                return;
            }
            WebStreamerMod.LOGGER.info(makeLog("Reached end of video (native)."));
            this.stopGrabber();
            this.audioSource.stop();
        }
    }

    // -------------------------------------------------------------------------
    // Grabber — JavaCV path (original)
    // -------------------------------------------------------------------------

    private void startJavaCVGrabberAsync(int epoch) {
        if (this.destroyed || epoch != this.decodeEpoch.get()) {
            return;
        }

        this.useNative = false;
        FFmpegLibrary.ensureInitialized();

        ShortBuffer audioBuf = this.res.allocAudioBuffer();
        if (this.destroyed || epoch != this.decodeEpoch.get()) {
            this.res.freeAudioBuffer(audioBuf);
            return;
        }

        try {

            AudioStreamingBuffer.resetTimestampTracker();

            for (int i = 0; i < FRAME_BUFFER_POOL_SIZE; i++) {
                this.bufferPool.add(ByteBuffer.allocateDirect(FRAME_BUFFER_SIZE));
            }

            WebStreamerConfig.debugLog(makeLog("Opening FFmpeg with URI: {}"), this.currentUri);
            FFmpegFrameGrabber fg = new FFmpegFrameGrabber(this.currentUri.toString());
            fg.setOption("user_agent", USER_AGENT);
            fg.setOption("headers", "Referer: https://www.youtube.com/");
            fg.startUnsafe();

            Frame frame;
            PooledVideoFrame firstFrame = null;
            while (epoch == this.decodeEpoch.get() && (frame = fg.grab()) != null) {
                if (frame.image != null) {
                    ByteBuffer buf = this.bufferPool.poll();
                    if (buf != null) {
                        ByteBuffer src = (ByteBuffer) frame.image[0];
                        int srcPos = src.position();
                        int needed = src.remaining();
                        if (buf.capacity() < needed) {
                            // Hand the too-small pooled buffer back before
                            // allocating a larger one, so the pool isn't drained
                            // one slot at a time by oversized frames.
                            this.bufferPool.add(buf);
                            buf = ByteBuffer.allocateDirect(needed);
                        }
                        buf.clear();
                        buf.put(src);
                        src.position(srcPos);
                        buf.flip();
                        firstFrame = new PooledVideoFrame(buf, frame.imageWidth, frame.imageHeight, frame.imageStride, frame.timestamp);
                    }
                    break;
                }
            }

            if (this.destroyed || epoch != this.decodeEpoch.get()) {
                // Stopped/destroyed while the open (or first-frame prefetch)
                // was in flight — never publish this grabber to the layer.
                fg.releaseUnsafe();
                this.res.freeAudioBuffer(audioBuf);
                if (epoch == this.decodeEpoch.get()) {
                    // Still the current session: this call owns the pool fill
                    // and the pending flag. A superseded thread must not touch
                    // either — stopGrabber() already cleared them.
                    this.bufferPool.clear();
                    this.grabberPending = false;
                }
                return;
            }

            ByteBuffer audioByteBuf = ByteBuffer.allocateDirect(8192)
                    .order(ByteOrder.LITTLE_ENDIAN);

            this.grabber            = fg;
            this.tempAudioBuffer    = audioBuf;
            this.tempAudioByteBuf   = audioByteBuf;
            this.refTimestamp       = firstFrame != null ? firstFrame.timestamp : 0;
            this.playbackMicros     = 0;
            this.lastTickNanos      = System.nanoTime();
            this.lastDecodedAudioTs = 0;

            if (firstFrame != null) {
                this.pendingVideoFrames.add(firstFrame);
            }

            this.grabberReady   = true;
            this.grabberPending = false;
            this.failedGrabs = 0;
            this.restartAttempts = 0;
            this.lastRestartAttemptNanos = 0;

            if (this.display != null) {
                if (this.display.getSource() instanceof YoutubeDisplaySource ytSource && ytSource.hasPlaylist()) {
                    ytSource.prepareNextVideo();
                } else if (this.display.getSource() instanceof ServerDisplaySource srvSource && srvSource.hasPlaylist()) {
                    srvSource.prepareNextVideo();
                }
            }

        } catch (Throwable e) {
            if (epoch == this.decodeEpoch.get()) {
                WebStreamerConfig.debugLog(makeLog("Failed to start video stream."), e);
                this.bufferPool.clear();
                this.grabberFailed  = true;
                this.grabberPending = false;
            }
            this.res.freeAudioBuffer(audioBuf);
        }
    }

    private void backgroundDecodeLoop(int epoch) {
        try {
            while (!this.destroyed && !this.decodeFinished && epoch == this.decodeEpoch.get()) {
                // Throttle: wait if too many frames are pending. Without this the
                // decoder runs ahead of the render thread and grows the direct
                // buffer queue unboundedly (oversized frames don't consume pool
                // slots, so the pool alone doesn't bound them).
                while (!this.destroyed && !this.decodeFinished
                        && epoch == this.decodeEpoch.get() && this.pendingVideoFrames.size() >= MAX_PENDING_FRAMES) {
                    Thread.sleep(10);
                }
                if (this.destroyed || this.decodeFinished || epoch != this.decodeEpoch.get()) break;

                ByteBuffer buf = this.bufferPool.poll(100, TimeUnit.MILLISECONDS);
                if (buf == null) {
                    continue;
                }
                FFmpegFrameGrabber fg = this.grabber;
                if (fg == null || epoch != this.decodeEpoch.get()) {
                    // Superseded between the loop check and here; hand the
                    // buffer back and let the replacement thread own the layer.
                    this.bufferPool.add(buf);
                    break;
                }
                Frame frame = fg.grab();
                if (epoch != this.decodeEpoch.get()) {
                    // Stopped or restarted while blocked in grab(): this frame
                    // belongs to the dying session — drop it and exit instead
                    // of queueing it into the replacement session.
                    this.bufferPool.add(buf);
                    break;
                }
                if (frame == null) {
                    this.bufferPool.add(buf);
                    boolean playlistSource = this.display != null && (
                            (this.display.getSource() instanceof YoutubeDisplaySource yt && yt.hasPlaylist()) ||
                            (this.display.getSource() instanceof ServerDisplaySource srv && srv.hasPlaylist()));
                    if (playlistSource) {
                        this.decodeFinished = true;
                        break;
                    }
                    this.loopVideo(epoch);
                    continue;
                }
                if (frame.image != null) {
                    ByteBuffer src = (ByteBuffer) frame.image[0];
                    int srcPos = src.position();
                    int needed = src.remaining();
                    if (buf.capacity() < needed) {
                        // Return the pooled buffer before allocating a larger one
                        // so the pool isn't drained by oversized frames.
                        this.bufferPool.add(buf);
                        buf = ByteBuffer.allocateDirect(needed);
                    }
                    buf.clear();
                    buf.put(src);
                    src.position(srcPos);
                    buf.flip();
                    this.pendingVideoFrames.add(new PooledVideoFrame(buf, frame.imageWidth, frame.imageHeight, frame.imageStride, frame.timestamp));
                } else if (frame.samples != null) {
                    this.bufferPool.add(buf);
                    handleAudioFrame(frame);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!this.destroyed && epoch == this.decodeEpoch.get()) {
                WebStreamerConfig.debugLog(makeLog("Background decode failed"), e);
                this.grabberFailed = true;
                this.decodeFinished = true;
            }
        }
    }

    private void startSetup() {
        final int epoch = this.decodeEpoch.get();
        this.decodeThread = new Thread(() -> {
            FFmpegFrameGrabber localGrabber = null;
            try {
                startJavaCVGrabberAsync(epoch);
                localGrabber = this.grabber;
                if (this.grabberReady && !this.destroyed && !this.useNative
                        && epoch == this.decodeEpoch.get()) {
                    backgroundDecodeLoop(epoch);
                }
            } finally {
                if (localGrabber != null
                        && (this.destroyed || this.decodeFinished || epoch != this.decodeEpoch.get())) {
                    try { localGrabber.releaseUnsafe(); } catch (Exception ignored) { }
                }
            }
        }, "WebStreamer-decode-" + Integer.toHexString(System.identityHashCode(this)));
        this.decodeThread.setDaemon(true);
        this.decodeThread.start();
    }

    private void handleAudioFrame(Frame frame) {
        Buffer raw = frame.samples[0];
        int channels = frame.audioChannels;
        int sampleRate = frame.sampleRate;
        long timestamp = frame.timestamp;

        if (raw == null || channels <= 0 || sampleRate <= 0) {
            return;
        }

        int samples;
        short[] pcm;
        if (raw instanceof ByteBuffer sampleByte) {
            int count = sampleByte.remaining();
            samples = channels == 2 ? count / 2 : count;
            pcm = new short[samples];
            if (channels == 2) {
                for (int i = 0; i < count; i += 2) {
                    short left = (short) (sampleByte.get(i) << 8);
                    short right = (short) (sampleByte.get(i + 1) << 8);
                    pcm[i / 2] = (short) ((left + right) / 2);
                }
            } else {
                for (int i = 0; i < count; i++) {
                    pcm[i] = (short) (sampleByte.get(i) << 8);
                }
            }
        } else if (raw instanceof ShortBuffer sampleShort) {
            int count = sampleShort.remaining();
            samples = channels == 2 ? count / 2 : count;
            pcm = new short[samples];
            if (channels == 2) {
                for (int i = 0; i < count; i += 2) {
                    int left = sampleShort.get(i);
                    int right = sampleShort.get(i + 1);
                    pcm[i / 2] = (short) ((left + right) / 2);
                }
            } else {
                for (int i = 0; i < count; i++) {
                    pcm[i] = sampleShort.get(i);
                }
            }
        } else {
            return;
        }

        long duration = samples * 1000000L / sampleRate;
        if (timestamp <= this.lastDecodedAudioTs || timestamp < 0) {
            timestamp = this.lastDecodedAudioTs + duration;
        }
        this.lastDecodedAudioTs = timestamp;

        this.pendingAudioChunks.add(new RawAudioChunk(pcm, sampleRate, samples, timestamp, duration));
    }

    /**
     * Drain native-decoded PCM (the lav backend resamples audio to mono S16
     * at the source rate) into pendingAudioChunks, applying the same
     * monotonic pts clamp as {@link #handleAudioFrame}. Called from the
     * decode worker thread.
     */
    private void drainNativeAudio() {
        NativeFrameGrabber ng = this.nativeGrabber;
        if (ng == null) {
            return;
        }
        long[] info = new long[2];
        int samples;
        while ((samples = ng.readAudio(this.nativeAudioScratch, info)) > 0) {
            int sampleRate = (int) info[1];
            if (sampleRate <= 0) {
                break;
            }
            long timestamp = info[0];
            long duration = samples * 1000000L / sampleRate;
            if (timestamp <= this.lastDecodedAudioTs || timestamp < 0) {
                timestamp = this.lastDecodedAudioTs + duration;
            }
            this.lastDecodedAudioTs = timestamp;
            short[] pcm = Arrays.copyOf(this.nativeAudioScratch, samples);
            this.pendingAudioChunks.add(new RawAudioChunk(pcm, sampleRate, samples, timestamp, duration));
        }
    }

    private void stopGrabber() {
        // Invalidate any running decode thread before anything else — see
        // decodeEpoch. Bumped even when the flags below say there is nothing
        // to stop: a previous stop may have cleared them while the old thread
        // is still winding down out of a blocking native grab().
        this.decodeEpoch.incrementAndGet();
        if (!this.grabberReady && !this.grabberPending) {
            return;
        }
        this.decodeFinished = true;

        // Stop native grabber: kill immediately (non-blocking interrupt flag),
        // then close off the render thread — nClose may destroy a CUDA/VAAPI
        // context, which costs 100ms+ of driver time.
        NativeFrameGrabber ng = this.nativeGrabber;
        this.nativeGrabber = null;
        this.useNative = false;
        if (ng != null) {
            ng.kill();
            NATIVE_CLOSER.execute(() -> {
                try {
                    ng.close();
                } catch (Throwable ignored) {}
            });
        }

        // Stop JavaCV grabber
        Thread dt = this.decodeThread;
        this.decodeThread = null;
        if (dt != null) {
            dt.interrupt();
        }
        if (this.tempAudioBuffer != null) {
            this.res.freeAudioBuffer(this.tempAudioBuffer);
            this.tempAudioBuffer = null;
        }
        this.tempAudioByteBuf = null;
        this.pendingVideoFrames.clear();
        this.pendingAudioChunks.clear();
        this.bufferPool.clear();
        this.grabberReady   = false;
        this.grabberPending = false;
    }

    private int tryRestartNextVideo() {
        if (this.display != null && this.display.getSource() instanceof YoutubeDisplaySource youtubeSource) {
            if (!youtubeSource.hasPlaylist()) {
                return RESTART_NO_PLAYLIST;
            }
            if (!youtubeSource.hasPreparedNextUri()) {
                youtubeSource.prepareNextVideo();
                return RESTART_WAITING;
            }
            if (!youtubeSource.advanceVideo()) {
                return RESTART_NO_PLAYLIST;
            }
            URI nextUri = youtubeSource.consumePreparedNextUri();
            if (nextUri == null) {
                return RESTART_NO_PLAYLIST;
            }
            DisplayNetworking.sendDisplayUpdate(this.display);
            WebStreamerConfig.debugLog(makeLog("Restarting YouTube playlist with next video {}"), youtubeSource.getCurrentVideoId());
            WebStreamerConfig.debugLog(makeLog("Next video URI: {}"), nextUri);
            this.currentUri = nextUri;
            this.failedGrabs = 0;
            this.refTimestamp = -1;
            this.pausedPlaybackMicros = 0;
            this.playbackMicros = 0;
            this.lastTickNanos = 0;
            this.pendingVideoFrames.clear();
            this.pendingAudioChunks.clear();
            this.bufferPool.clear();
            this.lastDecodedAudioTs = 0;
            this.grabberFailed = false;
            this.grabberFailureLogged = false;
            this.audioSource.stop();
            this.stopGrabber();
            this.decodeFinished = false;
            this.grabberPending = true;
            // Restart through the native path when available (it now carries
            // audio too); startNativeSetup falls back to JavaCV on failure.
            if (NativeLibrary.isAvailable()) {
                this.startNativeSetup();
            } else {
                this.startSetup();
            }
            return RESTART_RESTARTED;
        }

        if (this.display != null && this.display.getSource() instanceof ServerDisplaySource serverSource) {
            if (!serverSource.hasPlaylist()) {
                return RESTART_NO_PLAYLIST;
            }
            if (!serverSource.hasPreparedNextUri()) {
                serverSource.prepareNextVideo();
                return RESTART_WAITING;
            }
            if (!serverSource.advanceVideo()) {
                return RESTART_NO_PLAYLIST;
            }
            URI nextUri = serverSource.consumePreparedNextUri();
            if (nextUri == null) {
                return RESTART_NO_PLAYLIST;
            }
            DisplayNetworking.sendDisplayUpdate(this.display);
            WebStreamerConfig.debugLog(makeLog("Restarting server playlist with next video {}"), serverSource.getCurrentVideoId());
            WebStreamerConfig.debugLog(makeLog("Next video URI: {}"), nextUri);
            this.currentUri = nextUri;
            this.failedGrabs = 0;
            this.refTimestamp = -1;
            this.pausedPlaybackMicros = 0;
            this.playbackMicros = 0;
            this.lastTickNanos = 0;
            this.pendingVideoFrames.clear();
            this.pendingAudioChunks.clear();
            this.bufferPool.clear();
            this.lastDecodedAudioTs = 0;
            this.grabberFailed = false;
            this.grabberFailureLogged = false;
            this.audioSource.stop();
            this.stopGrabber();
            this.decodeFinished = false;
            this.grabberPending = true;
            // Restart through the native path when available (it now carries
            // audio too); startNativeSetup falls back to JavaCV on failure.
            if (NativeLibrary.isAvailable()) {
                this.startNativeSetup();
            } else {
                this.startSetup();
            }
            return RESTART_RESTARTED;
        }

        return RESTART_NO_PLAYLIST;
    }

    private void loopVideo(int epoch) {
        if (epoch != this.decodeEpoch.get()) {
            // Superseded while blocked in grab(): the replacement session owns
            // this.grabber now, so do not release or recreate it from here.
            return;
        }
        WebStreamerMod.LOGGER.debug(makeLog("Video loop restart"));
        this.playbackMicros = 0;
        this.refTimestamp = -1;
        this.lastTickNanos = System.nanoTime();
        this.lastDecodedAudioTs = 0;
        this.pendingVideoFrames.clear();
        this.pendingAudioChunks.clear();
        if (this.grabber != null) {
            try {
                this.grabber.releaseUnsafe();
            } catch (Exception ignored) { }
            try {
                FFmpegFrameGrabber fg = new FFmpegFrameGrabber(this.currentUri.toString());
                fg.setOption("user_agent", USER_AGENT);
                fg.setOption("headers", "Referer: https://www.youtube.com/");
                fg.startUnsafe();
                this.grabber = fg;
            } catch (Throwable e) {
                WebStreamerConfig.debugLog(makeLog("Failed to loop video."), e);
                this.stopGrabber();
                this.grabberFailed = true;
            }
        }
    }

    /**
     * Restart the current video from the beginning when a single (non-playlist)
     * video reaches its end, mirroring {@link #loopVideo(int)} for the native path.
     * Runs on the native decode thread (the blocking reopen is fine there, just
     * like loopVideo()'s startUnsafe() on the JavaCV decode thread).
     *
     * <p>The blocking reopen happens FIRST so it overlaps with the render
     * thread consuming the current playthrough's decode-ahead tail — that tail
     * contains the video's ending, and the audio tail is playing to the true
     * end from OpenAL meanwhile. Only after the drain does this swap sessions
     * and reset the clock, so no ending is ever cut and both timelines
     * restart together.</p>
     *
     * <p>The transition replicates what a normal start and a playlist advance
     * both do, because those are proven in sync: {@code refTimestamp = 0}
     * leaves the audio-master sync block active, the static timestamp tracker
     * in {@link AudioStreamingBuffer} is reset (as {@code startNativeGrabber}
     * does), and {@link #audioRestartPending} makes the render thread call
     * {@code audioSource.stop()} on the next tick — same as
     * {@code tryRestartNextVideo()} does. Before this, the loop kept the old
     * source playing through the wrap: the not-yet-played tail sat in OpenAL
     * ahead of the new playthrough's first buffers while the video had already
     * restarted at 0, and with sync disabled by {@code ref = -1} nothing ever
     * pulled them back together — the audio lagged the video by the leftover
     * tail plus restart latency, forever. Stopping the source on the render
     * thread (never here — the render thread is concurrently queueing to it)
     * cuts that tail at the seam, and the first {@code playFrom} after the
     * restart rebases the new buffers onto the reset clock exactly like a
     * normal start, so both timelines restart together again. The tracker
     * reset is safe from this thread: {@code pendingAudioChunks} was just
     * cleared and the fresh session doesn't produce a chunk until this method
     * returns, so no in-flight timestamp can be re-bridged.</p>
     *
     * @param epoch the decode session generation of the calling decode thread
     * @return true if the native grabber was reopened on the same URI
     */
    private boolean loopNativeVideo(int epoch) {
        WebStreamerMod.LOGGER.debug(makeLog("Video loop restart (native)"));

        // 1. Open the next playthrough (blocking network open) while the
        //    render thread keeps consuming the current video's tail.
        NativeFrameGrabber fresh = new NativeFrameGrabber();
        if (!fresh.open(this.currentUri)) {
            try {
                fresh.close();
            } catch (Throwable ignored) { }
            return false;
        }

        // 2. Wait for the tail to be consumed (audio ring drained along the way).
        NativeFrameGrabber old = this.nativeGrabber;
        if (old == null || !this.drainNativeTail(old, epoch)) {
            try {
                fresh.close();
            } catch (Throwable ignored) { }
            return false;
        }

        // 3. The reopen + drain blocked; bail out if the layer was stopped or
        //    restarted meanwhile (stopGrabber bumps the epoch / nulls
        //    nativeGrabber / clears grabberReady). The epoch check matters
        //    most here: without it a superseded thread could swap `fresh`
        //    over the replacement session's grabber.
        if (this.destroyed || this.decodeFinished || !this.grabberReady || !this.useNative
                || epoch != this.decodeEpoch.get()) {
            try {
                fresh.close();
            } catch (Throwable ignored) { }
            return false;
        }

        // 4. Swap in the fresh session and reset the playback clock together —
        //    after the drain there is no queued tail left, so the 0-based clock
        //    and the 0-based new frames line up with no race.
        fresh.enableCache(30_000_000L, 32 * 1024 * 1024);
        this.playbackMicros = 0;
        // Sync stays ENABLED (ref = 0, like a fresh start / playlist advance):
        // the pending audio stop below gives the new playthrough a clean
        // 0-based audio timeline rebased onto this clock, so the yank can never
        // see the previous playthrough's wrap-spanning timestamp (it's also
        // gated on !audioRestartPending until the stop happens).
        this.refTimestamp = 0;
        this.pausedPlaybackMicros = 0;
        this.lastTickNanos = System.nanoTime();
        this.lastDecodedAudioTs = 0;
        this.pendingAudioChunks.clear();
        AudioStreamingBuffer.resetTimestampTracker();
        // The render thread must stop the audio source (old tail cut at the
        // seam, queue/offset bookkeeping reset) before it queues anything from
        // this new session — flag it; tickNative consumes it before the pause
        // logic, the yank, and the chunk drain.
        this.audioRestartPending = true;
        this.nativeGrabber = fresh;

        // Close the old grabber async (kill is immediate; close frees the lav
        // session). Safe against a concurrent render-thread uploadPending: both
        // synchronize on the old grabber's own handoff lock, and a cleared/
        // closed handle just makes upload return false.
        old.kill();
        NATIVE_CLOSER.execute(() -> {
            try {
                old.close();
            } catch (Throwable ignored) { }
        });
        return true;
    }

    /**
     * Wait for the render thread to consume the decode-ahead tail left when the
     * native decoder reaches end of stream. At EOS the playback clock runs up
     * to queueDepth frames behind the decoder (decode-ahead is by design), so
     * restarting immediately would silently discard the video's ending while
     * OpenAL kept playing the matching audio tail — the loop/advance would cut
     * the ending short. Keeps draining the native audio ring while waiting so
     * the last PCM still reaches OpenAL. Called from the decode thread.
     *
     * @param ng the grabber whose queued frames should be consumed
     * @param epoch the decode session generation of the calling decode thread
     * @return false if the layer was stopped/destroyed or restarted while
     *         waiting (the caller should abandon the restart); true when fully
     *         drained or when the wait timed out (paused/off-screen layer — the
     *         restart then falls back to the old immediate behavior)
     */
    private boolean drainNativeTail(NativeFrameGrabber ng, int epoch) {
        long deadline = System.nanoTime() + TAIL_DRAIN_TIMEOUT_NS;
        while (ng.hasPendingFrames()
                && !this.destroyed && !this.decodeFinished
                && epoch == this.decodeEpoch.get()
                && this.grabberReady && this.useNative) {
            drainNativeAudio();
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (System.nanoTime() - deadline >= 0) {
                WebStreamerConfig.debugLog(makeLog("Timed out draining video tail before restart."));
                break;
            }
        }
        return !this.destroyed && !this.decodeFinished && epoch == this.decodeEpoch.get()
                && this.grabberReady && this.useNative;
    }

    // -------------------------------------------------------------------------
    // Tick (render thread)
    // -------------------------------------------------------------------------

    @Override
    public void tick() {
        if (this.destroyed) {
            return;
        }

        this.lastUse = System.nanoTime();

        if (this.grabberFailed) {
            if (!this.grabberFailureLogged) {
                // Per-retry state (this layer may log several times while a
                // persistently failing display cycles): debug only, like the
                // other per-attempt failure logs.
                WebStreamerConfig.debugLog(makeLog("Grabber failed, stopping audio."));
                this.grabberFailureLogged = true;
            }
            this.audioSource.stop();
            if (this.restartAttempts < MAX_RESTART_RETRIES
                    && System.nanoTime() - this.lastRestartAttemptNanos >= RESTART_RETRY_INTERVAL_NS) {
                this.lastRestartAttemptNanos = System.nanoTime();
                this.restartAttempts++;
                WebStreamerConfig.debugLog(makeLog("Auto-retrying stream after grabber failure (attempt {}/{})."),
                        this.restartAttempts, MAX_RESTART_RETRIES);
                this.grabberFailed = false;
                this.grabberFailureLogged = false;
                this.failedGrabs = 0;
                this.stopGrabber();
                this.grabberReady = false;
                this.grabberPending = false;
                this.decodeFinished = false;
            }
            return;
        }

        // Start grabber on first tick. The native open performs blocking
        // network I/O (DNS/TLS/avformat), so it runs on a background thread —
        // on the render thread it caused multi-hundred-ms stalls on every
        // video start, playlist advance and layer rebuild.
        if (!this.grabberPending && !this.grabberReady && !this.decodeFinished) {
            this.grabberPending = true;
            if (NativeLibrary.isAvailable()) {
                this.startNativeSetup();
            } else {
                this.startSetup();
            }
            return;
        }

        if (!this.grabberReady) {
            if (!this.decodeFinished) {
                WebStreamerMod.LOGGER.debug(makeLog("Grabber pending, waiting for ready state."));
            }
            return;
        }

        // Dispatch to native or JavaCV tick
        if (this.useNative) {
            tickNative();
        } else {
            tickJavaCV();
        }
    }

    private static final int RESTART_RESTARTED = 1;
    private static final int RESTART_WAITING = -1;
    private static final int RESTART_NO_PLAYLIST = 0;

    private void tickJavaCV() {
        long now = System.nanoTime();

        boolean shouldPause = this.externalPaused;
        if (this.lastTickNanos > 0 && !shouldPause) {
            this.playbackMicros += (now - this.lastTickNanos) / 1000L;
        }
        this.lastTickNanos = now;

        if (this.audioSource != null && this.audioSource.isPlaying() && this.refTimestamp >= 0 && !shouldPause) {
            long audioTs = this.audioSource.getEstimatedPlaybackTimestamp();
            if (audioTs > 0) {
                long audioRelative = audioTs - this.refTimestamp;
                long diff = audioRelative - this.playbackMicros;
                if (diff > 50000L) {
                    this.playbackMicros = audioRelative;
                    WebStreamerMod.LOGGER.debug(makeLog("Synced video clock to audio at {} (diff={}us)"), audioRelative, diff);
                }
            }
        }

        try {
            boolean uploadVisible = !WebStreamerConfig.isVisibleUploadOnly() || this.isVisible();
            if (shouldPause) {
                if (!this.paused) {
                    this.paused = true;
                    this.pausedPlaybackMicros = this.playbackMicros;
                    this.audioSource.pause();
                }
                return;
            } else if (this.paused) {
                this.paused = false;
                this.playbackMicros = this.pausedPlaybackMicros;
                this.audioSource.playFromTimestamp(this.refTimestamp + this.playbackMicros);
            }

            int audioBuffersQueued = 0;
            int framesDisplayed = 0;

            try {
                ShortBuffer audioDataShort = this.tempAudioByteBuf.asShortBuffer();
                RawAudioChunk chunk;
                while ((chunk = this.pendingAudioChunks.poll()) != null) {
                    audioDataShort.clear();
                    audioDataShort.put(chunk.pcm);
                    audioDataShort.flip();
                    AudioStreamingBuffer audioBuf = AudioStreamingBuffer.fromRawData(
                            this.tempAudioBuffer, audioDataShort,
                            1, chunk.sampleRate, chunk.timestamp);
                    if (audioBuf != null) {
                        this.audioSource.queueBuffer(audioBuf);
                        audioBuffersQueued++;
                    }
                }
            } catch (Exception e) {
                WebStreamerConfig.debugLog(makeLog("Audio drain failed: {}"), e.getMessage());
            }

            PooledVideoFrame pvf;
            while ((pvf = this.pendingVideoFrames.peek()) != null) {
                long realTimestamp = pvf.timestamp - this.refTimestamp;
                if (realTimestamp <= this.playbackMicros) {
                    this.pendingVideoFrames.poll();
                    PooledVideoFrame next;
                    while ((next = this.pendingVideoFrames.peek()) != null && next.timestamp - this.refTimestamp <= this.playbackMicros) {
                        this.bufferPool.add(pvf.data);
                        pvf = this.pendingVideoFrames.poll();
                    }
                    if (uploadVisible) {
                        this.tex.uploadRaw(pvf.data, GL11.GL_RGB8, pvf.width, pvf.height, pvf.stride / 3, GL12.GL_BGR, 4);
                        if (!this.linearFilterApplied) {
                            this.linearFilterApplied = true;
                            this.tex.setLinearFilter();
                        }
                    }
                    this.bufferPool.add(pvf.data);
                    this.playbackMicros = pvf.timestamp;
                    framesDisplayed++;
                } else {
                    break;
                }
            }

            if (audioBuffersQueued > 0) {
                this.audioSource.playFrom(this.refTimestamp + this.playbackMicros);
            }

            if (this.decodeFinished) {
                try {
                    RawAudioChunk chunk;
                    while ((chunk = this.pendingAudioChunks.poll()) != null) {
                        ShortBuffer audioDataShort = this.tempAudioByteBuf.asShortBuffer();
                        audioDataShort.clear();
                        audioDataShort.put(chunk.pcm);
                        audioDataShort.flip();
                        AudioStreamingBuffer audioBuf = AudioStreamingBuffer.fromRawData(
                                this.tempAudioBuffer, audioDataShort,
                                1, chunk.sampleRate, chunk.timestamp);
                        if (audioBuf != null) {
                            this.audioSource.queueBuffer(audioBuf);
                            audioBuffersQueued++;
                        }
                    }
                } catch (Exception e) {
                    WebStreamerConfig.debugLog(makeLog("Audio drain failed at end of stream: {}"), e.getMessage());
                }
                if (audioBuffersQueued > 0) {
                    this.audioSource.playFrom(this.refTimestamp + this.playbackMicros);
                }

                PooledVideoFrame lastFrame = null;
                PooledVideoFrame tmp;
                while ((tmp = this.pendingVideoFrames.poll()) != null) {
                    if (lastFrame != null) {
                        this.bufferPool.add(lastFrame.data);
                    }
                    lastFrame = tmp;
                }
                if (lastFrame != null) {
                    if (uploadVisible) {
                        this.tex.uploadRaw(lastFrame.data, GL11.GL_RGB8, lastFrame.width, lastFrame.height, lastFrame.stride / 3, GL12.GL_BGR, 4);
                    }
                    this.bufferPool.add(lastFrame.data);
                    framesDisplayed++;
                }
                if (framesDisplayed > 0) {
                    this.audioSource.playFrom(this.refTimestamp + this.playbackMicros);
                }

                int restartResult = this.tryRestartNextVideo();
                if (restartResult == RESTART_RESTARTED) {
                    if (this.display != null) {
                        if (this.display.getSource() instanceof YoutubeDisplaySource ytSource && ytSource.hasPlaylist()) {
                            ytSource.prepareNextVideo();
                        } else if (this.display.getSource() instanceof ServerDisplaySource srvSource && srvSource.hasPlaylist()) {
                            srvSource.prepareNextVideo();
                        }
                    }
                    return;
                } else if (restartResult == RESTART_WAITING) {
                    return;
                }
                WebStreamerMod.LOGGER.info(makeLog("Reached end of video."));
                this.stopGrabber();
                this.audioSource.stop();
            }

        } catch (Exception e) {
            this.failedGrabs++;
            WebStreamerConfig.debugLog(makeLog("Failed to grab frame ({}/{})."), this.failedGrabs, MAX_FAILED_GRABS, e);
            if (this.failedGrabs >= MAX_FAILED_GRABS) {
                WebStreamerMod.LOGGER.error(makeLog("Too many failed grabs, marking layer as lost."));
                this.stopGrabber();
                this.grabberFailed = true;
                this.audioSource.stop();
            }
        }
    }

}

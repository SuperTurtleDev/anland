package com.anland.consumer;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import org.json.JSONObject;
import org.webrtc.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** One paired browser. Serialize WebRTC, native output and input on the session thread. */
final class SharePeer implements PeerConnection.Observer, DataChannel.Observer {
    private static final String TAG = "AnlandShare";
    private final HandlerThread thread = new HandlerThread("Anland desktop");
    private final Handler worker;
    private final Context context;
    private final String socket;
    private final ShareCodecs codecs;
    private String lastCodecReport;
    private final Runnable ended;
    private final CompletableFuture<String> answer;
    private final Set<Integer> keys = new HashSet<>();
    private final Set<Integer> buttons = new HashSet<>();
    private ShareAudio desktopAudio;
    private long lastAudioInput;
    private boolean audioIdle;
    private EglBase egl;
    private PeerConnectionFactory factory;
    private PeerConnection pc;
    private VideoSource source;
    private VideoTrack track;
    private RtpSender sender;
    private DataChannel control, audio, motion, clipboard;
    private int appliedLimit;
    private volatile int captureFps;
    private volatile boolean discardLate;
    private ShareFramePolicy frames;
    private Runnable refine;
    private static final int CLIP_LIMIT = 48 * 1024;
    private volatile long clipEpoch;
    private final SharePointer pointer = new SharePointer();
    private Native desktop;
    private SurfaceTextureHelper texture;
    private Surface surface;
    private ShareTestPattern pattern;
    private ShareConfig config;
    private ShareVideoPacing pacing;
    private boolean closed, ready, localSet, offline;
    private long lastResize;

    SharePeer(Context context, String socket, ShareConfig config, String offer, ShareCodecs codecs,
              CompletableFuture<String> answer, Runnable ended) {
        this.context = context;
        this.socket = socket;
        this.codecs = codecs;
        this.config = config;
        this.answer = answer;
        this.ended = ended;
        thread.start();
        worker = new Handler(thread.getLooper());
        dispatch(() -> start(offer));
    }

    private void dispatch(Runnable work) {
        worker.post(() -> {
            if (closed) return;
            try {
                work.run();
            } catch (RuntimeException | LinkageError failure) {
                Log.w(TAG, "Desktop session failed", failure);
                close();
            }
        });
    }

    private void start(String offer) {
        egl = EglBase.create();
        // Hardware is primary, with WebRTC's software fallback for matching formats.
        factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
                .createPeerConnectionFactory();
        PeerConnection.RTCConfiguration rtc = new PeerConnection.RTCConfiguration(Collections.emptyList());
        rtc.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        rtc.tcpCandidatePolicy = config.udpOnly ? PeerConnection.TcpCandidatePolicy.DISABLED
                : PeerConnection.TcpCandidatePolicy.ENABLED;
        pc = factory.createPeerConnection(rtc, this);
        if (pc == null) throw new IllegalStateException("WebRTC unavailable");
        pc.setAudioRecording(false);
        pc.setAudioPlayout(false);
        source = factory.createVideoSource(true);
        track = factory.createVideoTrack("desktop", source);
        sender = pc.addTrack(track, Collections.singletonList("anland"));
        control = channel("control", 0, true);
        audio = channel("pcm", 1, false);
        motion = channel("motion", 2, false);
        if (!config.testPattern) clipboard = channel("clipboard", 3, true);
        if (clipboard != null) clipboard.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long amount) {}
            @Override public void onStateChange() {}
            @Override public void onMessage(DataChannel.Buffer buffer) {
                if (!buffer.binary || buffer.data.remaining() < 2 || buffer.data.remaining() > CLIP_LIMIT+1)
                    return;
                int action = buffer.data.get() & 255;
                if (action > 2) return;
                byte[] bytes = new byte[buffer.data.remaining()];
                buffer.data.get(bytes);
                long epoch = clipEpoch;
                dispatch(() -> receiveClipboard(epoch, bytes, action));
            }
        });
        if (motion != null) motion.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long amount) {}
            @Override public void onStateChange() {}
            @Override public void onMessage(DataChannel.Buffer buffer) {
                if (!buffer.binary) return;
                if (buffer.data.remaining() == 1) {
                    dispatch(() -> { if (ready) status("motion:ready"); });
                } else if (pointer.offer(buffer.data)) {
                    dispatch(() -> {
                        SharePointer.Motion sample = pointer.take();
                        if (ready && pointer.accept(sample.group, sample.sequence))
                            move(sample.x, sample.y);
                    });
                }
            }
        });
        control.registerObserver(this);
        pc.setRemoteDescription(new Description() {
            @Override public void onSetSuccess() {
                dispatch(() -> pc.createAnswer(new Description(), new MediaConstraints()));
            }
        }, new SessionDescription(SessionDescription.Type.OFFER, offer));
        worker.postDelayed(() -> { if (!ready) close(); }, 25000);
    }

    private DataChannel channel(String name, int id, boolean reliable) {
        DataChannel.Init options = new DataChannel.Init();
        options.negotiated = true;
        options.id = id;
        // Stale positions have no value. PCM still needs ordering.
        options.ordered = id != 2;
        if (!reliable) options.maxRetransmits = 0;
        return pc.createDataChannel(name, options);
    }

    private class Description implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription sdp) {
            dispatch(() -> pc.setLocalDescription(new Description(), sdp));
        }
        @Override public void onSetSuccess() {
            dispatch(() -> {
                localSet = true;
                sendAnswer();
            });
        }
        @Override public void onCreateFailure(String error) { stop(); }
        @Override public void onSetFailure(String error) { stop(); }
    }

    private void sendAnswer() {
        if (localSet && pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
            if (answer.isCancelled()) close();
            else answer.complete(pc.getLocalDescription().description);
        }
    }

    @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
        if (state == PeerConnection.IceGatheringState.COMPLETE) dispatch(this::sendAnswer);
    }

    @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
        if (state == PeerConnection.PeerConnectionState.FAILED
                || state == PeerConnection.PeerConnectionState.CLOSED
                || state == PeerConnection.PeerConnectionState.DISCONNECTED) stop();
    }

    @Override public void onStateChange() {
        dispatch(() -> {
            if (control.state() == DataChannel.State.OPEN && !ready) {
                ready = true;
                if (!config.testPattern) {
                    desktop = new Native(true, true);
                    desktopAudio = new ShareAudio(desktop::readDesktopAudio,
                            pcm -> sendAudio(audio, pcm), pcm -> sendAudio(control, pcm));
                    lastAudioInput = android.os.SystemClock.elapsedRealtime();
                    boolean root = context.getSharedPreferences("anland_settings", Context.MODE_PRIVATE)
                            .getBoolean(SettingsActivity.KEY_USE_ROOT, true);
                    desktop.configure(socket, root, context.getApplicationInfo().nativeLibraryDir + "/libfdhelper.so",
                            context.getCacheDir() + "/anland_share.sock");
                }
                source.getCapturerObserver().onCapturerStarted(true);
                configure(config);
                worker.postDelayed(this::pollVideo, 1000);
                if (!config.testPattern) pumpAudio();
            } else if (control.state() == DataChannel.State.CLOSING
                    || control.state() == DataChannel.State.CLOSED) {
                close();
            }
        });
    }

    private void configure(ShareConfig next) {
        if (next.udpOnly != config.udpOnly) throw new IllegalArgumentException("Transport requires reconnect");
        if (next.testPattern != config.testPattern) throw new IllegalArgumentException("Source changed");
        boolean resize = surface == null || config.width != next.width || config.height != next.height;
        long now = android.os.SystemClock.elapsedRealtime();
        if (resize && surface != null && now - lastResize < 1000) {
            status("wait");
            return;
        }
        boolean changeRate = pacing == null || next.mbps != config.mbps;
        if (changeRate || resize || config.fps != next.fps
                || config.keepResolution != next.keepResolution || config.lowLatency != next.lowLatency) {
            int limit = next.mbps * 1000000;
            RtpParameters params = sender.getParameters();
            params.degradationPreference = next.keepResolution
                    ? RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                    : RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE;
            for (RtpParameters.Encoding encoding : params.encodings) {
                encoding.maxFramerate = next.fps;
                encoding.maxBitrateBps = limit;
            }
            // Don't restart the bandwidth estimate when changing sound, pointer or output size.
            Integer initial = pacing == null ? Math.min(limit, next.adaptivePacing() ? 12000000 : 4000000) : null;
            if (!sender.setParameters(params) || (appliedLimit != limit && !pc.setBitrate(null, initial, limit)))
                throw new IllegalStateException("Encoder limits rejected");
            appliedLimit = limit;
            pacing = new ShareVideoPacing(next);
            applyCadence(next);
        }
        config = next;
        if (resize) {
            lastResize = now;
            releaseInput();
            releaseSurface();
            // Render Linux directly into an OES texture shared with the hardware encoder.
            texture = SurfaceTextureHelper.create("Anland texture", egl.getEglBaseContext());
            // Keep texture acquisition responsive while the desktop is busy.
            texture.getHandler().post(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
                } catch (SecurityException ignored) {
                    // Some devices restrict priority changes for application threads.
                }
            });
            texture.setTextureSize(config.width, config.height);
            listen(texture);
            surface = new Surface(texture.getSurfaceTexture());
            if (config.testPattern) {
                pattern = new ShareTestPattern(surface);
                drawPattern(pattern);
            } else {
                desktop.setScreenSize(config.width, config.height);
                desktop.start(surface, clipboard == null ? null : this, null, -1, true);
                offline = false;
                Surface expected = surface;
                worker.postDelayed(() -> checkDesktop(expected), 7000);
            }
        }
        status("applied");
        if (offline) status("offline");
    }

    private void listen(SurfaceTextureHelper helper) {
        ShareFramePolicy policy = frames = new ShareFramePolicy();
        CapturerObserver sink = source.getCapturerObserver();
        Runnable refresh = refine = () -> {
            policy.request();
            helper.forceFrame();
        };
        helper.startListening(frame -> {
            long now = System.nanoTime();
            ShareFramePolicy.Decision decision = policy.receive(frame.getTimestampNs(), now,
                    captureFps, discardLate);
            helper.getHandler().removeCallbacks(refresh);
            int delay = policy.delayMs(decision);
            if (delay > 0) helper.getHandler().postDelayed(refresh, delay);
            if (decision == ShareFramePolicy.Decision.SKIP) return;
            // Borrow the current OES buffer for the synchronous callback. The helper
            // releases its reference on return. Replays need a new monotonic PTS.
            sink.onFrameCaptured(new VideoFrame(frame.getBuffer(), frame.getRotation(), now));
        });
    }

    private void applyCadence(ShareConfig output) {
        captureFps = pacing.fps();
        discardLate = output.lowLatency && !output.testPattern;
        source.adaptOutputFormat(output.width, output.height, pacing.fps());
        if (desktop != null) desktop.setRefreshRate(pacing.fps());
    }

    private void drawPattern(ShareTestPattern expected) {
        if (closed || expected != pattern) return;
        long delay = expected.draw(pacing.fps());
        worker.postDelayed(() -> dispatch(() -> drawPattern(expected)), delay);
    }

    private void pollVideo() {
        if (closed) return;
        ShareVideoPacing snapshot = pacing;
        pc.getStats(sender, report -> dispatch(() -> {
            // Discard counters from a previous resolution or preference.
            if (snapshot == pacing) {
                for (RTCStats stats : report.getStatsMap().values()) {
                    if (!"outbound-rtp".equals(stats.getType())
                            || !stats.getMembers().containsKey("framesEncoded")) continue;
                    int before = pacing.fps();
                    pacing.sample(stats.getId(), stats.getMembers());
                    if (appliedLimit != pacing.limit() && pc.setBitrate(null, null, pacing.limit()))
                        appliedLimit = pacing.limit();
                    if (pacing.fps() != before) applyCadence(config);
                    // Cumulative counters let a benchmark weight by frames, not polling intervals.
                    status("video:" + pacing.fps() + ":" + pacing.encodeMs() + ":" + pacing.queueMs()
                            + ":" + stats.getMembers().get("framesEncoded")
                            + ":" + stats.getMembers().get("totalEncodeTime") + ":" + stats.getMembers().get("ssrc")
                            + ":" + appliedLimit + ":" + frames.discarded + ":" + frames.refreshed);
                    Object codecId = stats.getMembers().get("codecId");
                    RTCStats codec = codecId == null ? null : report.getStatsMap().get(codecId);
                    String current = codecs.report(stats.getMembers(),
                            codec == null ? null : codec.getMembers().get("mimeType"));
                    if (!current.equals(lastCodecReport) && status(current)) lastCodecReport = current;
                    break;
                }
            }
            worker.postDelayed(this::pollVideo, 1000);
        }));
    }

    private void checkDesktop(Surface expected) {
        if (closed || surface != expected) return;
        boolean unavailable = desktop.activeTransportEpoch() == 0;
        if (offline != unavailable) {
            offline = unavailable;
            status(offline ? "offline" : "online");
        }
        worker.postDelayed(() -> checkDesktop(expected), 2000);
    }

    private static boolean sendAudio(DataChannel channel, ByteBuffer pcm) {
        // Keep the outgoing queue below 40 ms, including on the reliable fallback.
        return channel != null && channel.state() == DataChannel.State.OPEN
                && channel.bufferedAmount() < 7680 && channel.send(new DataChannel.Buffer(pcm, true));
    }

    private void pumpAudio() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (desktopAudio.drain(now, config.sound)) lastAudioInput = now;
        boolean idle = config.sound && now - lastAudioInput >= 2000;
        if (audioIdle != idle) {
            audioIdle = idle;
            status(idle ? "audio:idle" : "audio:active");
        }
        worker.postDelayed(() -> dispatch(this::pumpAudio), 10);
    }

    private boolean status(String message) {
        return control.send(new DataChannel.Buffer(ByteBuffer.wrap(message.getBytes(StandardCharsets.UTF_8)), false));
    }

    // JNI clipboard target. Do not read or write the Android system clipboard.
    public void nativeClipTransport(long epoch) {
        clipEpoch = epoch;
        if (epoch == 0) dispatch(() -> status("clip:reset"));
    }

    public void nativeSetClipboardText(long epoch, byte[] utf8) {
        dispatch(() -> {
            if (epoch == 0 || epoch != clipEpoch || epoch != desktop.activeTransportEpoch()) return;
            if (utf8.length > CLIP_LIMIT) {
                status("clip:large");
                return;
            }
            if (clipboard.state() != DataChannel.State.OPEN || clipboard.bufferedAmount() > CLIP_LIMIT
                    || !clipboard.send(new DataChannel.Buffer(ByteBuffer.wrap(utf8), true)))
                status("clip:failed");
        });
    }

    private void receiveClipboard(long epoch, byte[] text, int action) {
        if (!ready || epoch == 0 || epoch != clipEpoch || !desktop.sendClipboard(epoch, text)) {
            status("clip:failed");
            return;
        }
        // A manual transfer only changes the selection. A paste gesture also sends Ctrl+[Shift]+V.
        if (action != 0) {
            boolean ctrl = !keys.contains(29) && !keys.contains(97);
            boolean shift = action == 2 && !keys.contains(42) && !keys.contains(54);
            if (ctrl) desktop.sendKey(0, 29);
            if (shift) desktop.sendKey(0, 42);
            desktop.sendKey(0, 47);
            desktop.sendKey(1, 47);
            if (shift) desktop.sendKey(1, 42);
            if (ctrl) desktop.sendKey(1, 29);
        }
        status("clip:sent");
    }

    @Override public void onMessage(DataChannel.Buffer buffer) {
        if (buffer.binary || buffer.data.remaining() > 512) return;
        String message = StandardCharsets.UTF_8.decode(buffer.data).toString();
        dispatch(() -> {
            if (!ready) return;
            try {
                JSONObject event = new JSONObject(message);
                if (config.testPattern) {
                    if ("bye".equals(event.optString("type"))) close();
                    return;
                }
                switch (event.getString("type")) {
                    case "audioReceived":
                        desktopAudio.received();
                        break;
                    case "configure":
                        configure(ShareConfig.parse(event));
                        break;
                    case "move":
                        if (!event.has("seq") || pointer.accept(event.getInt("group"), event.getInt("seq")))
                            move(event.getDouble("x"), event.getDouble("y"));
                        break;
                    case "wheel":
                        pointerBoundary(event);
                        int axis = event.getInt("axis");
                        double value = event.getDouble("value");
                        if ((axis == 0 || axis == 1) && Math.abs(value) <= 120)
                            desktop.sendMouseScroll(axis, (float) value);
                        break;
                    case "button":
                        pointerBoundary(event);
                        int button = event.getInt("code");
                        boolean pressed = event.getBoolean("down");
                        if (button >= 272 && button <= 276
                                && (pressed ? buttons.add(button) : buttons.remove(button)))
                            desktop.sendMouseButton(button, pressed);
                        break;
                    case "key":
                        int key = event.getInt("code");
                        boolean down = event.getBoolean("down");
                        if (key > 0 && key <= 127 && (down ? keys.add(key) : keys.remove(key)))
                            desktop.sendKey(down ? 0 : 1, key);
                        break;
                    case "reset":
                        pointerBoundary(event);
                        releaseInput();
                        break;
                    case "bye": close(); break;
                }
            } catch (org.json.JSONException | IllegalArgumentException invalid) {
                status("invalid");
            }
        });
    }

    private void pointerBoundary(JSONObject event) throws org.json.JSONException {
        if (event.has("group")) pointer.boundary(event.getInt("group"));
        if (event.has("x")) move(event.getDouble("x"), event.getDouble("y"));
    }

    private void move(double x, double y) {
        if (desktop == null) return;
        desktop.sendMouseMotion(SharePointer.position(x, config.width),
                SharePointer.position(y, config.height), 0, 0);
    }

    private void releaseInput() {
        for (int key : keys) desktop.sendKey(1, key);
        for (int button : buttons) desktop.sendMouseButton(button, false);
        keys.clear();
        buttons.clear();
    }

    private void releaseSurface() {
        if (surface != null) {
            pattern = null;
            if (desktop != null) desktop.stop();
            surface.release();
            surface = null;
        }
        if (texture != null) {
            texture.stopListening();
            texture.getHandler().removeCallbacks(refine);
            refine = null;
            texture.dispose();
            texture = null;
        }
    }

    void stop() { worker.post(this::close); }

    private void close() {
        if (closed) return;
        closed = true;
        answer.completeExceptionally(new IllegalArgumentException("Connection ended"));
        try {
            releaseInput();
            releaseSurface();
            if (desktop != null) desktop.destroy();
            if (control != null) {
                control.unregisterObserver();
                control.dispose();
            }
            if (audio != null) audio.dispose();
            if (clipboard != null) {
                clipboard.unregisterObserver();
                clipboard.dispose();
            }
            if (motion != null) {
                motion.unregisterObserver();
                motion.dispose();
            }
            if (pc != null) pc.dispose();
            if (track != null) track.dispose();
            if (source != null) {
                source.getCapturerObserver().onCapturerStopped();
                source.dispose();
            }
            if (factory != null) factory.dispose();
            if (egl != null) egl.release();
        } finally {
            thread.quit();
            ended.run();
        }
    }

    @Override public void onBufferedAmountChange(long amount) {}
    @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
    @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {}
    @Override public void onIceConnectionReceivingChange(boolean receiving) {}
    @Override public void onIceCandidate(IceCandidate candidate) {}
    @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
    @Override public void onAddStream(MediaStream stream) {}
    @Override public void onRemoveStream(MediaStream stream) {}
    @Override public void onDataChannel(DataChannel channel) { worker.post(channel::dispose); }
    @Override public void onRenegotiationNeeded() {}
}

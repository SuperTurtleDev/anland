package com.anlandnext.awl;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import com.anlandnext.awl.PlaybackPolicy.Focus;
import android.media.*;
import android.os.*;
import android.system.*;
import android.util.Log;
import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Activity-owned PCM server. Binder only carries control and the client fd. */
final class AwlAudio {
    private static final String TAG = "AwlAudio";
    private final Activity activity;
    private final AudioManager manager;
    private final Map<Integer, Endpoint> endpoints = new HashMap<>();
    private boolean active;
    private boolean permissionRequested;
    private int focusUsers;
    private final PlaybackPolicy playback = new PlaybackPolicy();
    private final SharedPreferences preferences;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
        synchronized (AwlAudio.this) {
            if (!active && !prefs.getBoolean("background_audio", false)) setActive(false);
        }
    };
    private AudioFocusRequest focusRequest;
    private static final AudioAttributes OUTPUT_ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();

    private synchronized void acquireFocus() throws Failure {
        if (focusUsers != 0) {
            if (playback.focus() != Focus.PLAY) fail(5);
            focusUsers++; return;
        }
        final int generation = playback.begin();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(OUTPUT_ATTRIBUTES).setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(change -> {
                    Focus next;
                    switch (change) {
                        case AudioManager.AUDIOFOCUS_GAIN: next = Focus.PLAY; break;
                        case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                        case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: next = Focus.WAIT; break;
                        case AudioManager.AUDIOFOCUS_LOSS: next = Focus.STOP; break;
                        default: return;
                    }
                    synchronized (AwlAudio.this) {
                        if (focusUsers == 0 || !playback.update(generation, next) || next != Focus.STOP) return;
                        for (Endpoint e : endpoints.values())
                            for (Stream stream : e.streams.values())
                                if (stream.dir == 0) stream.close();
                    }
                }, new Handler(Looper.getMainLooper())).build();
        if (manager.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            manager.abandonAudioFocusRequest(focusRequest); focusRequest = null; fail(5);
        }
        focusUsers = 1;
    }
    private synchronized void releaseFocus() {
        if (--focusUsers == 0) {
            playback.end();
            manager.abandonAudioFocusRequest(focusRequest); focusRequest = null;
        }
    }

    AwlAudio(Activity activity) {
        this.activity = activity;
        manager = activity.getSystemService(AudioManager.class);
        preferences = activity.getSharedPreferences("awl", Activity.MODE_PRIVATE);
    }
    synchronized void pause(boolean keepPlayback) {
        active = false;
        if (keepPlayback && !endpoints.isEmpty()) {
            preferences.registerOnSharedPreferenceChangeListener(listener);
            keepPlayback = preferences.getBoolean("background_audio", false);
        }
        if (!keepPlayback) { setActive(false); return; }
        for (Endpoint endpoint : endpoints.values())
            for (Stream stream : endpoint.streams.values())
                if (!PlaybackPolicy.keepOnPause(keepPlayback, stream.dir)) stream.close();
    }
    synchronized void setActive(boolean value) {
        preferences.unregisterOnSharedPreferenceChangeListener(listener);
        active = value;
        if (!value) {
            for (Endpoint e : endpoints.values()) e.close();
            endpoints.clear();
        }
    }
    private final class Endpoint {
        final AudioDeviceInfo[][] devices = {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS),
            manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        };
        final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
        void close() { for (Stream s : streams.values()) s.close(); streams.clear(); }
    }
    private static final class Failure extends Exception {
        final int status;
        Failure(int status) { this.status = status; }
    }
    private static void fail(int status) throws Failure { throw new Failure(status); }
    private static boolean contains(int[] values, int n) {
        for (int v : values) if (v == n) return true;
        return false;
    }
    private AudioDeviceInfo resolve(AudioDeviceInfo dev, int direction) {
        int type = dev.getType();
        boolean bluetooth = direction == 0 && (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_HEARING_AID
                || (Build.VERSION.SDK_INT >= 31 && (type == AudioDeviceInfo.TYPE_BLE_HEADSET
                || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)));
        AudioDeviceInfo found = null;
        for (AudioDeviceInfo d : manager.getDevices(direction == 0 ?
                AudioManager.GET_DEVICES_OUTPUTS : AudioManager.GET_DEVICES_INPUTS)) {
            if (!PlaybackPolicy.sameDevice(dev.getId(), type, dev.getAddress(), bluetooth,
                    d.getId(), d.getType(), d.getAddress())) continue;
            if (found != null) return null;
            found = d;
        }
        return found;
    }
    private static int encoding(int format) {
        switch (format) {
            case 1: return AudioFormat.ENCODING_PCM_16BIT;
            case 2: return Build.VERSION.SDK_INT >= 31 ? AudioFormat.ENCODING_PCM_24BIT_PACKED : 0;
            case 3: return Build.VERSION.SDK_INT >= 31 ? AudioFormat.ENCODING_PCM_32BIT : 0;
            case 4: return AudioFormat.ENCODING_PCM_FLOAT;
            default: return 0;
        }
    }
    private static int channelMask(int direction, int mask) {
        if (mask == 0 || (mask & ~0x3ffff) != 0) return 0;
        if (direction == 0) return mask == 4 ? AudioFormat.CHANNEL_OUT_MONO : mask << 2;
        if (mask == 4) return AudioFormat.CHANNEL_IN_MONO;
        if (mask == 3) return AudioFormat.CHANNEL_IN_STEREO;
        return 0; // Android input positions are not output positions.
    }
    private static int minBuffer(int dir, int rate, int mask, int enc) {
        return dir == 0 ? AudioTrack.getMinBufferSize(rate, mask, enc)
                        : AudioRecord.getMinBufferSize(rate, mask, enc);
    }
    /** Enumerate each Android profile separately: its encoding determines its
     * rate/layout set. Never cross capabilities from different profiles.
     * Older APIs expose only merged metadata; use the conservative PCM16 path. */
    private static List<int[]> specs(AudioDeviceInfo dev, int dir) {
        ArrayList<int[]> result = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31 && !dev.getAudioProfiles().isEmpty()) {
            for (AudioProfile profile : dev.getAudioProfiles()) {
                for (int fmt = 1; fmt <= 4; fmt++)
                    if (encoding(fmt) == profile.getFormat())
                        addSpecs(result, dir, fmt, profile.getSampleRates(), profile.getChannelMasks(),
                                dev.getChannelCounts());
            }
        } else if (dev.getEncodings().length == 0 ||
                contains(dev.getEncodings(), AudioFormat.ENCODING_PCM_16BIT)) {
            addSpecs(result, dir, 1, dev.getSampleRates(), dev.getChannelMasks(), dev.getChannelCounts());
        }
        // The mixed AudioTrack path accepts PCM16/float client data at these
        // rates, including mono mapped to the selected output. Device profiles
        // describe the hardware side, not all mixer input configurations.
        if (dir == 0) {
            addSpecs(result, dir, 1, new int[0], new int[0], new int[0]);
            addSpecs(result, dir, 4, new int[0], new int[0], new int[0]);
        }
        return result;
    }
    private static void addSpecs(List<int[]> result, int dir, int fmt, int[] rates,
                                 int[] positions, int[] counts) {
        int[] candidates = {8000, 16000, 22050, 24000, 32000, 44100, 48000, 96000, 192000};
        LinkedHashSet<Integer> layouts = new LinkedHashSet<>();
        if (positions.length == 0) { layouts.add(4); layouts.add(3); }
        else for (int cm : positions) {
            if (dir == 0) {
                int mask = cm == AudioFormat.CHANNEL_OUT_MONO ? 4 : cm >>> 2;
                if (channelMask(dir, mask) == cm) layouts.add(mask);
            } else {
                if (cm == AudioFormat.CHANNEL_IN_MONO) layouts.add(4);
                if (cm == AudioFormat.CHANNEL_IN_STEREO) layouts.add(3);
            }
        }
        for (int rate : candidates) {
            if (rates.length != 0 && !contains(rates, rate)) continue;
            for (int mask : layouts) {
                if (counts.length != 0 && !contains(counts, Integer.bitCount(mask))) continue;
                if (minBuffer(dir, rate, channelMask(dir, mask), encoding(fmt)) <= 0) continue;
                boolean duplicate = false;
                for (int[] old : result)
                    if (old[0] == fmt && old[1] == rate && old[2] == mask) duplicate = true;
                if (!duplicate && result.size() < 341) result.add(new int[]{fmt, rate, mask});
            }
        }
    }
    /** Wire: op, endpoint, stream, direction, device, format, rate, mask.
     * Reply: status; on success count, count ints, string, [fd for OPEN]. */
    synchronized void transact(Parcel data, Parcel reply) {
        int op = data.readInt(), endpoint = data.readInt(), token = data.readInt();
        int dir = data.readInt(), id = data.readInt(), fmt = data.readInt();
        int rate = data.readInt(), mask = data.readInt();
        Stream created = null;
        try {
            if (op == 7) {
                Endpoint e = endpoints.remove(endpoint);
                if (e != null) e.close();
                success(reply, new int[0], ""); return;
            }
            if (op == 6) {
                Endpoint e = endpoints.get(endpoint);
                Stream stream = e == null ? null : e.streams.get(token);
                if (stream != null) stream.close();
                success(reply, new int[0], ""); return;
            }
            if (op == 5) {
                Endpoint e = endpoints.get(endpoint);
                Stream s = e == null ? null : e.streams.get(token);
                if (active && s != null) s.start();
                success(reply, new int[0], ""); return;
            }
            if (!active || manager == null) fail(1);
            if (op == 1) {
                if (endpoint <= 0 || endpoints.size() >= 32) fail(5);
                endpoints.put(endpoint, new Endpoint());
                success(reply, new int[0], ""); return;
            }
            Endpoint e = endpoints.get(endpoint);
            if (e == null) fail(1);
            if (dir < 0 || dir > 1) fail(6);
            if (op == 2) { success(reply, new int[]{e.devices[dir].length}, ""); return; }
            if (id < 0 || id >= e.devices[dir].length) fail(2);
            AudioDeviceInfo dev = resolve(e.devices[dir][id], dir);
            if (dev == null) fail(1);
            List<int[]> supported = specs(dev, dir);
            if (op == 3) {
                int[] values = new int[1 + supported.size() * 3];
                values[0] = dev.getType(); int i = 1;
                for (int[] spec : supported) for (int v : spec) values[i++] = v;
                String name = String.valueOf(dev.getProductName());
                // Binder's UTF-8 reply buffer is bounded, including terminator.
                while (name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 500)
                    name = name.substring(0, name.length() - 1);
                success(reply, values, name); return;
            }
            if (op != 4) fail(6);
            boolean supportedSpec = false;
            for (int[] spec : supported)
                if (spec[0] == fmt && spec[1] == rate && spec[2] == mask) supportedSpec = true;
            if (!supportedSpec) fail(3);
            if (dir == 1 && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                if (!permissionRequested) {
                    permissionRequested = true;
                    activity.runOnUiThread(() -> {
                        synchronized (AwlAudio.this) {
                            if (!active || activity.isFinishing() || activity.isDestroyed()) {
                                permissionRequested = false;
                                return;
                            }
                            activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 701);
                        }
                    });
                }
                fail(4);
            }
            int total = 0;
            for (Endpoint ep : endpoints.values()) total += ep.streams.size();
            if (token <= 0 || total >= 16) fail(5);
            created = new Stream(e, token, dev, dir, fmt, rate, mask);
            e.streams.put(token, created);
            success(reply, new int[0], "");
            reply.writeInt(1); // AParcel_readParcelFileDescriptor presence marker
            created.client.writeToParcel(reply, 0); // commFd flag + duplicated fd
            created.client.close(); created.client = null; // Parcel owns its duplicate.
            created.launch();
            created = null;
        } catch (Exception ex) {
            if (created != null) created.disposeUnlaunched();
            reply.setDataSize(0); reply.setDataPosition(0);
            int status = ex instanceof Failure ? ((Failure)ex).status :
                    ex instanceof SecurityException ? 4 : ex instanceof IllegalArgumentException ? 3 : 6;
            reply.writeInt(status);
            if (ex instanceof Failure) Log.i(TAG, "audio op=" + op + " status=" + status);
            else Log.w(TAG, "audio op=" + op + " status=" + status, ex);
        }
    }
    private static void success(Parcel reply, int[] values, String name) {
        reply.writeInt(0); reply.writeInt(values.length);
        for (int value : values) reply.writeInt(value);
        reply.writeString(name);
    }

    private final class Stream implements Runnable {
        final Endpoint endpoint;
        final int token, dir, frame, rate;
        final AudioDeviceInfo device;
        final AudioFormat format;
        int outputId;
        final PlaybackPolicy.Retry retry = new PlaybackPolicy.Retry();
        final AtomicBoolean stopped = new AtomicBoolean();
        volatile boolean started;
        boolean holdsFocus;
        AudioTrack track;
        AudioRecord record;
        ParcelFileDescriptor server, client;
        final ByteBuffer buffer;
        final byte[] bytes;

        Stream(Endpoint endpoint, int token, AudioDeviceInfo device, int dir,
               int fmt, int rate, int mask) throws Exception {
            this.endpoint = endpoint; this.token = token; this.device = device;
            this.dir = dir; this.rate = rate;
            frame = Integer.bitCount(mask) * (fmt == 1 ? 2 : fmt == 2 ? 3 : 4);
            int enc = encoding(fmt), cm = channelMask(dir, mask);
            int size = Math.max(minBuffer(dir, rate, cm, enc), rate / 50 * frame);
            size = (size + frame - 1) / frame * frame;
            buffer = ByteBuffer.allocateDirect(size);
            bytes = new byte[size];
            try {
                format = new AudioFormat.Builder().setEncoding(enc)
                        .setSampleRate(rate).setChannelMask(cm).build();
                if (dir == 0) {
                    openOutput(device);
                    acquireFocus(); holdsFocus = true;
                } else {
                    record = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                            .setAudioFormat(format).setBufferSizeInBytes(size).build();
                    if (record.getState() != AudioRecord.STATE_INITIALIZED || !record.setPreferredDevice(device)) fail(1);
                }
                FileDescriptor first = new FileDescriptor(), second = new FileDescriptor();
                Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_STREAM | OsConstants.SOCK_CLOEXEC, 0, first, second);
                try {
                    server = ParcelFileDescriptor.dup(first);
                    client = ParcelFileDescriptor.dup(second);
                } finally { Os.close(first); Os.close(second); }
                Os.fcntlInt(server.getFileDescriptor(), OsConstants.F_SETFL, OsConstants.O_NONBLOCK);
                // The capture object is initialized, but never started here.
            } catch (Exception ex) { disposeUnlaunched(); throw ex; }
        }
        private void openOutput(AudioDeviceInfo dev) throws Failure {
            track = new AudioTrack.Builder().setAudioFormat(format)
                    .setAudioAttributes(OUTPUT_ATTRIBUTES)
                    .setBufferSizeInBytes(bytes.length).setTransferMode(AudioTrack.MODE_STREAM).build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED || !track.setPreferredDevice(dev)) fail(1);
            outputId = dev.getId();
        }
        private void loseOutput(long now) {
            retry.lost(now);
            if (track != null) { track.release(); track = null; }
        }
        void launch() { new Thread(this, "awl-audio-" + token).start(); }
        void start() { if (dir == 1 && !stopped.get()) started = true; }
        void close() {
            stopped.set(true);
            // Shutdown wakes the peer immediately. The worker owns close/release,
            // avoiding descriptor reuse races with an in-flight read/write.
            synchronized (this) {
                if (server != null) try { Os.shutdown(server.getFileDescriptor(), OsConstants.SHUT_RDWR); }
                    catch (Exception ignored) {}
            }
        }
        void disposeUnlaunched() {
            stopped.set(true);
            synchronized (this) {
                if (track != null) { track.release(); track = null; }
                if (record != null) { record.release(); record = null; }
                if (server != null) { try { server.close(); } catch (Exception ignored) {} server = null; }
                if (client != null) { try { client.close(); } catch (Exception ignored) {} client = null; }
            }
            if (holdsFocus) { holdsFocus = false; releaseFocus(); }
            endpoint.streams.remove(token, this);
        }
        private boolean captureHealthy(boolean running, long elapsed) {
            if (resolve(device, dir) == null) return false;
            if (!running) return true;
            AudioDeviceInfo routed = record.getRoutedDevice();
            if (routed != null && routed.getId() != device.getId()) return false;
            if (routed == null && elapsed > 2000) return false;
            AudioRecordingConfiguration cfg = record.getActiveRecordingConfiguration();
            return record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING &&
                    (cfg == null || !cfg.isClientSilenced());
        }
        @Override public void run() {
            boolean running = false, routedOutput = false;
            long since = SystemClock.elapsedRealtime(), nextHealth = 0;
            int pending = 0;
            long transferred = 0;
            try {
                FileDescriptor fd = server.getFileDescriptor();
                StructPollfd poll = new StructPollfd(); poll.fd = fd;
                while (!stopped.get()) {
                    long now = SystemClock.elapsedRealtime();
                    boolean waiting = false;
                    if (dir == 0) {
                        Focus focus = playback.focus();
                        if (focus == Focus.STOP || retry.expired(now)) break;
                        if (running && focus == Focus.WAIT) {
                            track.pause(); running = false;
                        }
                        if (now >= nextHealth || (!running && track != null && focus == Focus.PLAY)) {
                            AudioDeviceInfo target = resolve(device, dir);
                            if (target == null || (track != null && target.getId() != outputId)) {
                                loseOutput(now); running = false;
                            }
                            if (track == null && target != null && focus == Focus.PLAY) {
                                try { openOutput(target); }
                                catch (Failure | IllegalStateException ex) { loseOutput(now); }
                            }
                            nextHealth = now + (track == null ? 250 : 100);
                        }
                        if (!running && focus == Focus.PLAY && track != null && !stopped.get()) {
                            // Some devices report the actual route only after the first write.
                            // Keep the track muted until that route has been verified.
                            if (track.setVolume(0f) != AudioTrack.SUCCESS) break;
                            routedOutput = false;
                            track.play(); running = true; since = now;
                            Log.i(TAG, "playing token=" + token + " device=" + outputId);
                        }
                        if (running) {
                            AudioDeviceInfo route = track.getRoutedDevice();
                            if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING ||
                                    (route == null ? now - since > 2000 : route.getId() != outputId)) {
                                loseOutput(now); running = false; nextHealth = now + 250;
                            } else if (route != null && !routedOutput) {
                                if (track.setVolume(1f) != AudioTrack.SUCCESS) break;
                                routedOutput = true;
                            } else if (route == null && routedOutput) {
                                loseOutput(now); running = false; nextHealth = now + 250;
                            }
                        }
                        waiting = !running;
                    } else {
                        if (!running && started && !stopped.get()) {
                            record.startRecording(); running = true; since = now;
                        }
                        if (now >= nextHealth) {
                            if (!captureHealthy(running, now - since)) break;
                            nextHealth = now + 100;
                        }
                    }
                    // events=0 still reports errors and peer hangup without draining PCM.
                    poll.events = waiting ? 0 : (short)((dir == 1 || pending < bytes.length ? OsConstants.POLLIN : 0) |
                            (dir == 1 && pending > 0 ? OsConstants.POLLOUT : 0));
                    try { Os.poll(new StructPollfd[]{poll}, waiting ? 50 : 10); }
                    catch (ErrnoException ex) {
                        if (ex.errno == OsConstants.EINTR) continue;
                        throw ex;
                    }
                    if ((poll.revents & (OsConstants.POLLHUP | OsConstants.POLLERR | OsConstants.POLLNVAL)) != 0) break;
                    if (stopped.get()) break;
                    if (dir == 0) {
                        if (waiting || playback.focus() != Focus.PLAY) continue;
                        if (pending < bytes.length && (poll.revents & OsConstants.POLLIN) != 0) {
                            int n = Os.read(fd, bytes, pending, bytes.length - pending);
                            if (n == 0) break;
                            pending += n;
                        }
                        int whole = pending / frame * frame;
                        if (whole > 0) {
                            buffer.clear(); buffer.put(bytes, 0, whole); buffer.flip();
                            int n = track.write(buffer, whole, AudioTrack.WRITE_NON_BLOCKING);
                            if (n == AudioTrack.ERROR_DEAD_OBJECT) {
                                loseOutput(now); running = false; nextHealth = now + 250;
                                continue;
                            }
                            if (n < 0) break;
                            if (n > 0 && routedOutput) retry.routed();
                            transferred += n;
                            System.arraycopy(bytes, n, bytes, 0, pending - n); pending -= n;
                        }
                    } else {
                        // Capture sockets are receive-only for clients. EOF or
                        // unexpected writes cancel even before start_stream.
                        if ((poll.revents & OsConstants.POLLIN) != 0) break;
                        if (!running) continue;
                        if (pending == 0) {
                            buffer.clear();
                            int n = record.read(buffer, buffer.capacity(), AudioRecord.READ_NON_BLOCKING);
                            if (n < 0) break;
                            if (n == 0) continue;
                            buffer.position(0); buffer.limit(n); pending = n;
                        }
                        try {
                            int n = Os.write(fd, buffer);
                            pending -= n; transferred += n;
                        }
                        catch (ErrnoException ex) {
                            if (ex.errno != OsConstants.EAGAIN && ex.errno != OsConstants.EINTR) throw ex;
                        }
                    }
                }
            } catch (Exception ex) {
                if (!stopped.get()) Log.w(TAG, "stream ended token=" + token, ex);
            } finally {
                try {
                    AudioDeviceInfo routed = dir == 1 ? record.getRoutedDevice()
                            : track == null ? null : track.getRoutedDevice();
                    Log.i(TAG, "ending token=" + token + " direction=" + dir + " bytes=" + transferred +
                            " routed=" + (routed == null ? -1 : routed.getId()) +
                            (track == null ? "" : " played_frames=" + Integer.toUnsignedLong(track.getPlaybackHeadPosition())));
                } catch (Exception ignored) {}
                close();
                disposeUnlaunched();
                Log.i(TAG, "closed token=" + token);
            }
        }
    }
}

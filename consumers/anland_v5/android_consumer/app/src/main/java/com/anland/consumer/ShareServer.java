package com.anland.consumer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Inet4Address;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/** Same-origin login and signaling. Desktop socket paths stay on Android. */
final class ShareServer implements Closeable {
    interface Sources {
        Map<String,String> list() throws Exception;
    }

    interface Signaling {
        String answer(String socket, String name, String offer, ShareConfig config) throws Exception;
    }

    private static final class Session {
        volatile Map<String,Map.Entry<String,String>> desktops = new HashMap<>();
    }
    private final LinkedHashMap<String,Session> sessions = new LinkedHashMap<>(8, .75f, true);
    private static final int REMEMBER_SECONDS = 30 * 24 * 60 * 60;
    private final Map<String,Long> devices = new HashMap<>();
    private BiConsumer<String, Long> saveDevice;
    private final byte[] password;
    private final Sources sources;
    private final ShareBindings listener;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 4, 10,
            TimeUnit.SECONDS, new SynchronousQueue<>());
    private final Signaling signaling;
    private final byte[] page;
    private long nextAttempt;
    private int failures;

    ShareServer(InetAddress address, int port, byte[] page, String password, Sources sources,
                Signaling signaling) throws IOException {
        this(address, null, port, page, password, sources, signaling);
    }

    ShareServer(InetAddress address, InetAddress extra, int port, byte[] page, String password,
                Sources sources, Signaling signaling) throws IOException {
        if (!validPassword(password)) throw new IllegalArgumentException("Missing access password");
        this.password = password.getBytes(StandardCharsets.UTF_8);
        this.sources = sources;
        this.page = page;
        this.signaling = signaling;
        listener = new ShareBindings(address, extra, port);
    }

    String url() { return listener.url(); }
    String urls() { return listener.urls(); }

    // Load before accepting requests. Persist only digests of random device credentials.
    void persistDevices(Map<String,?> stored, BiConsumer<String, Long> update) {
        saveDevice = update;
        stored.forEach((id,expires) -> {
            if (expires instanceof Long && (Long) expires > System.currentTimeMillis())
                devices.put(id,(Long) expires);
            else update.accept(id, null);
        });
    }

    private static String digest(String value) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException unavailable) { throw new AssertionError(unavailable); }
    }

    private String cookieName() { return "AnlandDevice_" + listener.port() + "="; }

    private String deviceId(String cookies) {
        if (cookies == null) return null;
        for (String cookie : cookies.split(";")) {
            String entry = cookie.trim();
            if (entry.startsWith(cookieName())) return digest(entry.substring(cookieName().length()));
        }
        return null;
    }

    private synchronized void revoke(String id) {
        if (id != null && devices.remove(id) != null && saveDevice != null)
            saveDevice.accept(id, null);
    }

    private synchronized String remember(String previous) {
        if (listener.isClosed()) return "";
        revoke(previous);
        if (devices.size() >= 16) {
            String oldest = java.util.Collections.min(devices.entrySet(),
                    Map.Entry.comparingByValue()).getKey();
            revoke(oldest);
        }
        String token = UUID.randomUUID().toString();
        String id = digest(token);
        long expires = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(REMEMBER_SECONDS);
        devices.put(id,expires);
        if (saveDevice != null) saveDevice.accept(id, expires);
        return token;
    }

    private synchronized String resume(String id) {
        if (listener.isClosed() || id == null || devices.getOrDefault(id,0L) <= System.currentTimeMillis()) {
            revoke(id);
            return null;
        }
        return newSession();
    }

    void serve() throws IOException { serve(() -> {}); }

    void serve(Runnable changed) throws IOException {
        listener.serve(client -> {
            clients.add(client);
            if (!listener.isClosed()) {
                try {
                    workers.execute(() -> handle(client));
                    return;
                } catch (java.util.concurrent.RejectedExecutionException busy) {
                    // Bound the number of partial requests.
                }
            }
            clients.remove(client);
            try { client.close(); } catch (IOException ignored) {}
        }, changed);
    }

    static boolean validPassword(String value) {
        return value != null && !value.trim().isEmpty() && value.length() <= 128;
    }

    private synchronized String login(byte[] supplied) {
        long now = System.nanoTime();
        if (listener.isClosed() || (nextAttempt != 0 && now - nextAttempt < 0)) return null;
        if (!MessageDigest.isEqual(password, supplied)) {
            nextAttempt = now + TimeUnit.SECONDS.toNanos(++failures >= 5 ? 30 : 1);
            return null;
        }
        failures = 0;
        return newSession();
    }

    private String newSession() {
        String token = UUID.randomUUID().toString();
        if (sessions.size() >= 8) sessions.remove(sessions.keySet().iterator().next());
        sessions.put(token, new Session());
        return token;
    }

    private synchronized Session session(String token, boolean logout) {
        return logout ? sessions.remove(token) : sessions.get(token);
    }

    private byte[] list(Session session) throws Exception {
        Map<String,Map.Entry<String,String>> entries = new HashMap<>();
        JSONArray choices = new JSONArray();
        for (Map.Entry<String,String> desktop : sources.list().entrySet()) {
            String id = UUID.randomUUID().toString();
            entries.put(id, desktop);
            choices.put(new JSONObject().put("id", id).put("name", desktop.getValue()));
        }
        session.desktops = entries;
        return choices.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void handle(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(5000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
            OutputStream out = client.getOutputStream();
            ByteArrayOutputStream header = new ByteArrayOutputStream();
            int tail = 0;
            while (tail != 0x0d0a0d0a) {
                if (header.size() >= 8192) return;
                int b = in.readUnsignedByte();
                header.write(b);
                tail = (tail << 8) | b;
            }
            String[] lines = header.toString("US-ASCII").split("\r\n");
            Map<String, String> fields = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int split = lines[i].indexOf(':');
                if (split < 1) return;
                String name = lines[i].substring(0, split).trim().toLowerCase(Locale.ROOT);
                if (fields.put(name, lines[i].substring(split + 1).trim()) != null) return;
            }
            String host = fields.get("host");
            String origin = "http://" + host;
            InetAddress local = client.getLocalAddress();
            boolean forwarded = local instanceof Inet4Address && local.isSiteLocalAddress()
                    && ShareAddress.publicForward(host);
            if (!forwarded && !ShareAddress.url(local, client.getLocalPort()).equals(origin)) {
                reply(out, "403 Forbidden", null);
            } else if ("GET / HTTP/1.1".equals(lines[0])) {
                reply(out, "200 OK", page);
            } else if (!lines[0].matches("POST /(login|resume|desktops|connect|logout) HTTP/1[.]1")) {
                reply(out, "404 Not Found", null);
            } else if (!origin.equals(fields.get("origin"))) {
                reply(out, "403 Forbidden", null);
            } else {
                boolean login = lines[0].startsWith("POST /login ");
                boolean logout = lines[0].startsWith("POST /logout ");
                String device = deviceId(fields.get("cookie"));
                if (lines[0].startsWith("POST /resume ")) {
                    String token = resume(device);
                    if (token == null) reply(out, "204 No Content", null, device == null ? null : "");
                    else reply(out, "200 OK", token.getBytes(StandardCharsets.US_ASCII));
                    return;
                }
                Session session = session(fields.get("x-anland-session"), logout);
                if (logout) {
                    revoke(device);
                    reply(out, "200 OK", null, "");
                    return;
                }
                if (!login && session == null) {
                    reply(out, "403 Forbidden", null);
                    return;
                }
                if (lines[0].startsWith("POST /desktops ")) {
                    byte[] desktops;
                    try { desktops = list(session); }
                    catch (Exception failure) { reply(out, "503 Unavailable", null); return; }
                    reply(out, "200 OK", desktops);
                    return;
                }
                int size = Integer.parseInt(fields.getOrDefault("content-length", "-1"));
                if (size < 1 || size > (login ? 512 : 65536) || fields.containsKey("transfer-encoding")) {
                    reply(out, "400 Bad Request", null);
                    return;
                }
                byte[] bytes = new byte[size];
                in.readFully(bytes);
                if (login) {
                    String token = login(bytes);
                    Arrays.fill(bytes, (byte) 0);
                    if (token == null) reply(out, "403 Forbidden", null);
                    else {
                        boolean save = "1".equals(fields.get("x-anland-remember"));
                        if (!save) revoke(device);
                        reply(out, "200 OK", token.getBytes(StandardCharsets.US_ASCII),
                                save ? remember(device) : "");
                    }
                    return;
                }
                String answer;
                try {
                    JSONObject request = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                    Map.Entry<String,String> desktop = session.desktops.get(request.optString("desktop"));
                    if (desktop == null) {
                        reply(out, "404 Not Found", null);
                        return;
                    }
                    answer = signaling.answer(desktop.getKey(), desktop.getValue(),
                            request.getString("sdp"), ShareConfig.parse(request));
                } catch (IllegalStateException busy) {
                    reply(out, "409 Conflict", null);
                    return;
                } catch (Exception invalid) {
                    reply(out, "400 Bad Request", null);
                    return;
                }
                reply(out, "200 OK", answer.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | NumberFormatException ignored) {
            // Broken or incomplete requests have no persistent connection state.
        } finally {
            clients.remove(socket);
        }
    }

    private void reply(OutputStream out, String status, byte[] body) throws IOException {
        reply(out, status, body, null);
    }

    private void reply(OutputStream out, String status, byte[] body, String device) throws IOException {
        String type = body == page ? "text/html" : "text/plain";
        String headers = "HTTP/1.1 " + status + "\r\nConnection: close\r\nCache-Control: no-store"
                + (device == null ? "" : "\r\nSet-Cookie: " + cookieName() + device
                    + "; HttpOnly; SameSite=Strict; Path=/; Max-Age=" + (device.isEmpty() ? 0 : REMEMBER_SECONDS))
                + "\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff"
                + "\r\nContent-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; "
                + "style-src 'unsafe-inline'; connect-src 'self'; media-src blob:; frame-ancestors 'none'"
                + "\r\nContent-Type: " + type + "; charset=utf-8\r\nContent-Length: "
                + (body == null ? 0 : body.length) + "\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        if (body != null) out.write(body);
    }

    @Override public synchronized void close() {
        listener.close();
        sessions.clear();
        devices.clear();
        Arrays.fill(password, (byte) 0);
        workers.shutdownNow();
        for (Socket socket : clients) {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }
}

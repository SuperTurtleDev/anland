package com.anland.consumer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ShareServerTest {
    private static final String BODY = "{\"sdp\":\"offer\",\"width\":1921,\"height\":1081,"
            + "\"fps\":60,\"mbps\":12,\"sound\":true}";
    private final AtomicInteger offers = new AtomicInteger();
    private ShareServer server;
    private Thread thread;
    private InetSocketAddress endpoint;
    private String host;
    private volatile ShareConfig last;
    private static final String PASSWORD = "桌面 021-abc!";
    private final Map<String,String> available = new LinkedHashMap<>();
    private String selected;

    @Before public void start() throws Exception {
        startListener(0, null);
    }

    private void startListener(int port, Map<String,Long> remembered) throws Exception {
        startListener(port, remembered, null);
    }

    private void startListener(int port, Map<String,Long> remembered, InetAddress extra) throws Exception {
        available.put("/internal/one", "Desktop 1");
        available.put("/internal/two", "容器二");
        server = new ShareServer(InetAddress.getByName("127.0.0.1"), extra, port,
                "landing".getBytes(StandardCharsets.UTF_8), PASSWORD, () -> available,
                (path, name, offer, config) -> {
                    offers.incrementAndGet();
                    selected = path;
                    last = config;
                    if (offer.equals("busy")) throw new IllegalStateException();
                    return "answer";
                });
        if (remembered != null) server.persistDevices(new LinkedHashMap<>(remembered), (id, expires) -> {
            if (expires == null) remembered.remove(id);
            else remembered.put(id, expires);
        });
        host = server.url().substring(7);
        endpoint = new InetSocketAddress("127.0.0.1", Integer.parseInt(host.split(":")[1]));
        thread = new Thread(() -> {
            try { server.serve(); } catch (IOException closed) {}
        });
        thread.start();
    }

    @After public void stop() throws Exception {
        server.close();
        thread.join(2000);
        assertFalse(thread.isAlive());
    }

    private String request(String headers, String body) throws IOException {
        try (Socket client = new Socket()) {
            client.connect(endpoint, 2000);
            client.setSoTimeout(3000);
            client.getOutputStream().write((headers + "\r\nContent-Length: " + body.getBytes(StandardCharsets.UTF_8).length
                    + "\r\n\r\n" + body).getBytes(StandardCharsets.UTF_8));
            return new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String post(String path, String token, String body) throws IOException {
        return request("POST /" + path + " HTTP/1.1\r\nHost: " + host + "\r\nOrigin: "
                + server.url() + "\r\nX-Anland-Session: " + token, body);
    }

    private String ok(String response) {
        assertTrue(response.startsWith("HTTP/1.1 200"));
        return response.split("\r\n\r\n", 2)[1];
    }

    private String login() throws IOException { return ok(post("login", "", PASSWORD)); }

    @Test public void dualStackUsesSamePortAndChecksEachOrigin() throws Exception {
        assertEquals(server.url(), server.urls());
        stop();
        InetAddress loopback6 = InetAddress.getByName("::1");
        startListener(0, null, loopback6);
        int port = endpoint.getPort();
        String v4 = host;
        String v6 = "[::1]:" + port;
        assertEquals(server.url() + "\nhttp://" + v6, server.urls());
        assertEquals("landing", ok(request("GET / HTTP/1.1\r\nHost: " + v4, "")));
        login();
        endpoint = new InetSocketAddress(loopback6, port);
        assertEquals("landing", ok(request("GET / HTTP/1.1\r\nHost: " + v6, "")));
        assertTrue(request("GET / HTTP/1.1\r\nHost: " + v4, "").startsWith("HTTP/1.1 403"));
        String login6 = "POST /login HTTP/1.1\r\nHost: " + v6 + "\r\nOrigin: http://";
        assertTrue(request(login6 + v4, PASSWORD).startsWith("HTTP/1.1 403"));
        String token = ok(request(login6 + v6, PASSWORD));
        String list = ok(request("POST /desktops HTTP/1.1\r\nHost: " + v6
                + "\r\nOrigin: http://" + v6 + "\r\nX-Anland-Session: " + token, ""));
        assertEquals(2, new JSONArray(list).length());
        stop();
        startListener(port, null, loopback6);
        assertEquals("landing", ok(request("GET / HTTP/1.1\r\nHost: " + v4, "")));
    }

    @Test public void ipv6SelectionIncludesPublicAddresses() throws Exception {
        InetAddress local = InetAddress.getByName("2001:db8:1:2::1");
        assertTrue(ShareAddress.selectable(local));
        assertTrue(ShareAddress.selectable(InetAddress.getByName("fd00::2")));
        for (String ip : new String[]{"::", "::1", "fe80::1", "ff02::1", "192.168.1.1"})
            assertFalse(ShareAddress.selectable(InetAddress.getByName(ip)));
        assertTrue(ShareAddress.selectable(InetAddress.getByName("240e:1234:abcd::1")));
    }

    @Test public void numericForwardHostOnly() {
        assertTrue(ShareAddress.publicForward("203.0.113.10:18443"));
        assertTrue(ShareAddress.publicForward("198.51.100.3"));
        for (String host : new String[]{"other", "x.example:80", "127.0.0.1:80", "192.168.1.2:8080",
                "203.0.113.10:65536", "203.0.113.10:0", "1.2.3.456", "1.02.3.4", "[::1]:8080"})
            assertFalse(ShareAddress.publicForward(host));
    }

    @Test public void allIpv4TracksInterfacesAndKeepsIpv6Independent() throws Exception {
        java.util.Set<InetAddress> ips = new java.util.LinkedHashSet<>();
        InetAddress v6 = InetAddress.getByName("::1");
        ips.add(v6);
        try (ShareBindings bindings = new ShareBindings(InetAddress.getByName("0.0.0.0"), v6, 0, () -> ips)) {
            int port = bindings.port();
            assertEquals("http://[::1]:" + port, bindings.urls());
            InetAddress v4 = InetAddress.getByName("127.0.0.2");
            ips.add(v4);
            assertTrue(bindings.refresh());
            assertTrue(bindings.urls().contains("http://127.0.0.2:" + port));
            assertFalse(bindings.refresh());
            try (Socket first = new Socket(v4, port); Socket second = new Socket(v6, port)) {
                assertTrue(first.isConnected() && second.isConnected());
            }
            ips.remove(v4);
            assertTrue(bindings.refresh());
            assertEquals("http://[::1]:" + port, bindings.urls());
            assertFalse(bindings.urls().contains("0.0.0.0"));
        }
    }

    @Test public void browserCompatibleIpv6Urls() throws Exception {
        for (String ip : new String[]{"::1", "2001:db8::", "fd00::a:0:0:1:2",
                "2001:db8:1:0:3:4:5:6", "2001:db8:1:2:3:4:5:6"})
            assertEquals("http://[" + ip + "]:8080", ShareAddress.url(InetAddress.getByName(ip), 8080));
    }

    private String withCookie(String action, String cookie) throws IOException {
        return request("POST /" + action + " HTTP/1.1\r\nHost: " + host + "\r\nOrigin: "
                + server.url() + "\r\nCookie: " + cookie, "");
    }

    @Test public void rememberedLoginIssuesFreshSessionsAndCanBeRevoked() throws Exception {
        String result = request("POST /login HTTP/1.1\r\nHost: " + host + "\r\nOrigin: "
                + server.url() + "\r\nX-Anland-Remember: 1", PASSWORD);
        String current = ok(result);
        String cookie = result.split("Set-Cookie: ")[1].split(";")[0];
        assertTrue(result.contains("HttpOnly; SameSite=Strict"));
        assertFalse(cookie.contains(current));
        assertFalse(result.contains(PASSWORD));
        String resumed = ok(withCookie("resume", cookie));
        assertNotEquals(current, resumed);
        assertTrue(ok(post("desktops", resumed, "")).contains("Desktop 1"));
        ok(withCookie("logout", cookie));
        assertTrue(withCookie("resume", cookie).startsWith("HTTP/1.1 204"));
    }

    @Test public void defaultLoginDoesNotRememberDevice() throws Exception {
        assertTrue(post("login", "", PASSWORD).contains("Max-Age=0"));
        assertTrue(withCookie("resume", "").startsWith("HTTP/1.1 204"));
    }

    @Test public void restoredDeviceSurvivesRestartButSessionsAndExpiredEntriesDoNot() throws Exception {
        Map<String,Long> saved = new LinkedHashMap<>();
        int port = endpoint.getPort();
        stop();
        startListener(port, saved);
        String response = request("POST /login HTTP/1.1\r\nHost: " + host + "\r\nOrigin: "
                + server.url() + "\r\nX-Anland-Remember: 1", PASSWORD);
        String session = ok(response);
        String cookie = response.split("Set-Cookie: ")[1].split(";")[0];
        assertEquals(1, saved.size());
        assertFalse(saved.containsKey(cookie.split("=")[1]));
        stop();
        startListener(port, saved);
        assertTrue(post("desktops", session, "").startsWith("HTTP/1.1 403"));
        ok(withCookie("resume", cookie));
        stop();
        saved.replaceAll((id, expires) -> 1L);
        startListener(port, saved);
        assertTrue(saved.isEmpty());
        assertTrue(withCookie("resume", cookie).startsWith("HTTP/1.1 204"));
    }

    private String connect(String body) throws Exception {
        String token = login();
        JSONArray list = new JSONArray(ok(post("desktops", token, "")));
        assertEquals(2, list.length());
        String id = list.getJSONObject(1).getString("id");
        return post("connect", token, new JSONObject(body).put("desktop", id).toString());
    }

    @Test public void pageDoesNotDisclosePasswordOrAcceptForeignHost() throws Exception {
        String page = request("GET / HTTP/1.1\r\nHost: " + host, "");
        assertTrue(page.endsWith("landing"));
        assertFalse(page.contains(PASSWORD));
        assertTrue(request("GET / HTTP/1.1\r\nHost: other", "").startsWith("HTTP/1.1 403"));
        assertEquals(0, offers.get());
    }

    @Test public void authenticationRequiredForListingAndNegotiation() throws Exception {
        assertTrue(request("POST /login HTTP/1.1\r\nHost: " + host + "\r\nOrigin: http://other", PASSWORD)
                .startsWith("HTTP/1.1 403"));
        assertTrue(post("login", "", "bad").startsWith("HTTP/1.1 403"));
        assertTrue(post("desktops", "", "").startsWith("HTTP/1.1 403"));
        assertTrue(post("connect", "bad", BODY).startsWith("HTTP/1.1 403"));
        assertEquals(0, offers.get());
    }

    @Test public void desktopHandlesAreSessionScopedAndLogoutRevokesAccess() throws Exception {
        String token = login();
        String list = ok(post("desktops", token, ""));
        assertTrue(list.contains("容器二"));
        assertFalse(list.contains("/internal"));
        String id = new JSONArray(list).getJSONObject(1).getString("id");
        assertTrue(post("connect", token, new JSONObject(BODY).put("desktop","/internal/two").toString())
                .startsWith("HTTP/1.1 404"));
        assertTrue(post("connect", login(), new JSONObject(BODY).put("desktop",id).toString())
                .startsWith("HTTP/1.1 404"));
        ok(post("logout", token, ""));
        assertTrue(post("desktops", token, "").startsWith("HTTP/1.1 403"));
        assertEquals(0, offers.get());
    }

    @Test public void blankPasswordIsRejected() {
        assertFalse(ShareServer.validPassword(null));
        assertFalse(ShareServer.validPassword("  "));
        assertTrue(ShareServer.validPassword(PASSWORD));
    }

    @Test public void pairedOfferAlignsDimensionsAndPreservesQuality() throws Exception {
        assertTrue(connect(BODY).endsWith("answer"));
        assertEquals("/internal/two", selected);
        assertEquals(1, offers.get());
        assertEquals(1920, last.width);
        assertEquals(1080, last.height);
        assertEquals(60, last.fps);
        assertEquals(12, last.mbps);
        assertTrue(last.sound);
    }

    @Test public void rejectInvalidDimensionsAndRates() throws Exception {
        for (String invalid : new String[] {BODY.replace("1921", "-1"), BODY.replace("60", "121"),
                BODY.replace("12", "0"), BODY.replace("1921", "4096").replace("1081", "4096")})
            assertTrue(connect(invalid).startsWith("HTTP/1.1 400"));
        assertEquals(0, offers.get());
    }

    @Test public void busyDesktopReturnsConflict() throws Exception {
        assertTrue(connect(BODY.replace("offer", "busy")).startsWith("HTTP/1.1 409"));
    }

    @Test public void shutdownClosesListener() throws Exception {
        server.close();
        try (Socket client = new Socket()) {
            client.connect(endpoint, 1000);
            fail("Listener is still open");
        } catch (IOException expected) {}
    }
}

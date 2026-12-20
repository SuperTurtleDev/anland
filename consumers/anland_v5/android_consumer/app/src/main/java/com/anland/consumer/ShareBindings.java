package com.anland.consumer;

import java.io.Closeable;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Use explicit IPv4 sockets even in all-interface mode. An Android wildcard
 * socket can also accept IPv6 and collide with the selected IPv6 listener. */
final class ShareBindings implements Closeable {
    private final Selector selector = Selector.open();
    private final Map<InetAddress,ServerSocketChannel> listeners = new LinkedHashMap<>();
    private final boolean all;
    private final InetAddress primary;
    private final int port;
    interface Addresses { Set<InetAddress> list() throws IOException; }
    private final Addresses interfaces;
    private volatile String links;

    ShareBindings(InetAddress ip, InetAddress extra, int requested) throws IOException {
        this(ip, extra, requested, () -> ShareAddress.interfaces().keySet());
    }

    ShareBindings(InetAddress ip, InetAddress extra, int requested,
                  Addresses interfaces) throws IOException {
        this.interfaces = interfaces;
        all = ip instanceof Inet4Address && ip.isAnyLocalAddress();
        primary = all ? InetAddress.getByName("127.0.0.1") : ip;
        try {
            port = bind(primary, requested).socket().getLocalPort();
            if (extra != null) bind(extra, port);
            if (all) refresh();
            updateLinks();
        } catch (IOException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    private ServerSocketChannel bind(InetAddress address, int port) throws IOException {
        ServerSocketChannel channel = ServerSocketChannel.open();
        try {
            channel.configureBlocking(false);
            channel.socket().setReuseAddress(true);
            channel.socket().bind(new InetSocketAddress(address, port), 6);
            channel.register(selector, SelectionKey.OP_ACCEPT);
            listeners.put(address, channel);
            return channel;
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    synchronized boolean refresh() throws IOException {
        if (isClosed()) return false;
        Set<InetAddress> current = new LinkedHashSet<>(interfaces.list());
        current.removeIf(ip -> !(ip instanceof Inet4Address));
        boolean changed = false;
        for (InetAddress ip : current) {
            if (!listeners.containsKey(ip)) {
                bind(ip, port);
                changed = true;
            }
        }
        Iterator<Map.Entry<InetAddress,ServerSocketChannel>> iterator = listeners.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<InetAddress,ServerSocketChannel> entry = iterator.next();
            InetAddress ip = entry.getKey();
            if (ip instanceof Inet4Address && !primary.equals(ip) && !current.contains(ip)) {
                entry.getValue().close();
                iterator.remove();
                changed = true;
            }
        }
        if (changed) updateLinks();
        return changed;
    }

    private void updateLinks() {
        StringBuilder urls = new StringBuilder();
        for (InetAddress ip : listeners.keySet()) {
            if (all && ip.equals(primary) && listeners.size() > 1) continue;
            if (urls.length() > 0) urls.append('\n');
            urls.append(ShareAddress.url(ip, port));
        }
        links = urls.toString();
    }

    String url() { return ShareAddress.url(primary, port); }
    String urls() { return links; }
    int port() { return port; }
    boolean isClosed() { return !selector.isOpen(); }

    void serve(Consumer<Socket> incoming, Runnable changed) throws IOException {
        long last = System.nanoTime();
        try {
            while (!isClosed()) {
                selector.select(all ? 3000 : 0);
                if (all && System.nanoTime() - last >= TimeUnit.SECONDS.toNanos(3)) {
                    last = System.nanoTime();
                    if (refresh()) changed.run();
                }
                Iterator<SelectionKey> keys = selector.selectedKeys().iterator();
                while (keys.hasNext()) {
                    SelectionKey key = keys.next();
                    keys.remove();
                    if (!key.isValid()) continue;
                    SocketChannel connection = ((ServerSocketChannel) key.channel()).accept();
                    if (connection != null) incoming.accept(connection.socket());
                }
            }
        } catch (ClosedSelectorException closed) {
            // Stop sharing wakes up select().
        }
    }

    @Override public synchronized void close() {
        try { selector.close(); } catch (IOException ignored) {}
        for (ServerSocketChannel channel : listeners.values()) {
            try { channel.close(); } catch (IOException ignored) {}
        }
        listeners.clear();
    }
}

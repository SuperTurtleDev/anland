package com.anland.consumer;

import java.net.Inet6Address;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

final class ShareAddress {
    private ShareAddress() {}

    // Browsers cannot reliably open link-local literals with an interface scope.
    static boolean selectable(InetAddress ip) {
        if (!(ip instanceof Inet6Address)) return false;
        int first = ip.getAddress()[0] & 255;
        return (first & 0xfe) == 0xfc || (first & 0xe0) == 0x20;
    }

    static Map<InetAddress,String> interfaces() throws SocketException {
        Map<InetAddress,String> result = new LinkedHashMap<>();
        for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!network.isUp()) continue;
            for (InetAddress ip : Collections.list(network.getInetAddresses())) {
                if (ip.isLoopbackAddress() || ip.isAnyLocalAddress() || ip.isMulticastAddress()) continue;
                if (ip instanceof Inet4Address || selectable(ip)) result.put(ip, network.getName());
            }
        }
        return result;
    }

    // An IPv4 port forward can change both the destination IP and port.
    // Only accept canonical numeric public authorities, never arbitrary DNS names.
    static boolean publicForward(String host) {
        if (host == null || host.length() > 21 || !host.matches("[0-9.]+(:[1-9][0-9]{0,4})?")) return false;
        int colon = host.indexOf(':');
        if (colon >= 0 && Integer.parseInt(host.substring(colon+1)) > 65535) return false;
        String ip = colon < 0 ? host : host.substring(0, colon);
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) return false;
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) return false;
            int value = Integer.parseInt(part);
            if (value > 255) return false;
            bytes[i] = (byte) value;
        }
        try {
            InetAddress address = InetAddress.getByAddress(bytes);
            return bytes[0] != 0 && (bytes[0] & 255) < 224 && !address.isLoopbackAddress()
                    && !address.isSiteLocalAddress() && !address.isLinkLocalAddress();
        } catch (java.net.UnknownHostException invalid) { return false; }
    }

    // Match the browser's URL serialization for Host and Origin, including
    // compression of the first longest run of two or more zero groups.
    static String literal(InetAddress address) {
        if (!(address instanceof Inet6Address)) return address.getHostAddress();
        byte[] bytes = address.getAddress();
        int[] words = new int[8];
        int best = -1, length = 1, run = 0;
        for (int i = 0; i < 8; i++) {
            words[i] = ((bytes[2*i] & 255) << 8) | (bytes[2*i+1] & 255);
            run = words[i] == 0 ? run + 1 : 0;
            if (run > length) {
                best = i + 1 - run;
                length = run;
            }
        }
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == best) {
                result.append("::");
                i += length - 1;
            } else {
                if (i > 0 && i != best + length) result.append(':');
                result.append(Integer.toHexString(words[i]));
            }
        }
        return result.toString();
    }

    static String url(InetAddress ip, int port) {
        String host = literal(ip);
        if (ip instanceof Inet6Address) host = "[" + host + "]";
        return "http://" + host + ":" + port;
    }
}

package com.anlandnext.awl;

import java.io.*;
import java.util.*;

/** Private snapshots, never paths supplied by a peer. */
final class ClipFiles {
    static final int LIMIT = 8 * 1024 * 1024;
    static final long TTL = 24 * 60 * 60 * 1000L;
    static final String BINARY = "application/octet-stream";
    private static final String[][] TYPES = {
        {"image/png", "png"}, {"image/jpeg", "jpg"}, {"image/gif", "gif"},
        {"image/webp", "webp"}, {"application/pdf", "pdf"}, {BINARY, "bin"}
    };
    static String extension(String mime) {
        for (String[] pair : TYPES) if (pair[0].equals(mime)) return pair[1];
        return null;
    }
    static String type(String name) {
        if (name != null && name.matches("[0-9a-f]{32}\\.[a-z]+"))
            for (String[] pair : TYPES) if (name.endsWith("." + pair[1])) return pair[0];
        return null;
    }
    static void prune(File dir, long now) {
        File[] files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        int count = 0;
        for (File f : files) {
            if (type(f.getName()) == null) continue;
            if (now - f.lastModified() >= TTL || ++count >= 8) f.delete();
        }
    }
    static File copy(File dir, InputStream input, String mime, long expected) throws IOException {
        String ext = extension(mime);
        if (ext == null || input == null || expected == 0 || expected > LIMIT)
            throw new IOException("Invalid clipboard item");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("No cache");
        File dst = new File(dir, UUID.randomUUID().toString().replace("-", "") + "." + ext);
        if (!dst.createNewFile()) throw new IOException("Name collision");
        boolean keep = false;
        try {
            int size = 0;
            try (FileOutputStream out = new FileOutputStream(dst)) {
                byte[] bytes = new byte[32768];
                for (int n; (n = input.read(bytes)) != -1;) {
                    if (n <= 0 || n > LIMIT - size) throw new IOException("Invalid clipboard length");
                    out.write(bytes, 0, n);
                    size += n;
                }
            }
            if (size == 0 || (expected >= 0 && size != expected)) throw new IOException("Incomplete clipboard item");
            keep = true;
            return dst;
        } finally { if (!keep) dst.delete(); }
    }
}

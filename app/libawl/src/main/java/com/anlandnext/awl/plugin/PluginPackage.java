package com.anlandnext.awl.plugin;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

/**
 * Validates and extracts an .awlplug archive. Layout:
 * classes.dex, AnlandPluginManifest.xml, optional lib/&lt;abi&gt;/lib*.so.
 * No Android dependencies; callers pass the supported ABI order.
 */
public final class PluginPackage {
    public static final String CLASSES = "classes.dex";
    public static final String MANIFEST = "AnlandPluginManifest.xml";
    public static final long MAX_UNCOMPRESSED = 64L * 1024 * 1024;
    private static final int MAX_MANIFEST = 64 * 1024;
    private static final Pattern LIBRARY = Pattern.compile("[A-Za-z0-9_.-]+\\.so");
    private static final Pattern LIB_DIR = Pattern.compile("lib/[A-Za-z0-9_-]+");
    private static final Pattern LIB_FILE = Pattern.compile("lib/[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+\\.so");
    /** Binary class name: dot-separated Java identifiers, inner classes joined with $. */
    private static final Pattern ENTRY = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(?:[.$][A-Za-z_$][A-Za-z0-9_$]*)*");
    private static final int MAX_ENTRY = 240;

    /** Entry class and declared JNI libraries, in manifest order. */
    public static final class Manifest {
        private final String entry;
        private final List<String> libraries;
        Manifest(String entry, List<String> libraries) {
            this.entry = entry;
            this.libraries = Collections.unmodifiableList(new ArrayList<>(libraries));
        }
        public String entry() { return entry; }
        public List<String> libraries() { return libraries; }
    }

    private PluginPackage() {}

    public static boolean installedDirectory(File dir) {
        return dir.isDirectory() && !dir.getName().startsWith(".") &&
                (new File(dir, MANIFEST).isFile() || new File(dir, CLASSES).isFile());
    }

    /** Register a pre-existing package transactionally and return the classes it owns. */
    public interface InstalledReader { Set<String> register(File dir) throws Exception; }

    /** Only the installed side may be skipped. Candidate conflicts remain fatal. */
    public static void checkInstalled(File[] directories, String id, Set<String> candidate,
                                      InstalledReader reader, BiConsumer<File, Throwable> report) {
        if (directories == null) return;
        Arrays.sort(directories);
        for (File dir : directories) {
            if (!installedDirectory(dir) || dir.getName().equals(id)) continue;
            Set<String> types;
            try {
                types = reader.register(dir);
            } catch (Exception | LinkageError incompatible) {
                report.accept(dir, incompatible);
                continue;
            }
            for (String type : candidate) if (types.contains(type))
                throw new IllegalArgumentException("Duplicate class " + type + " with " + dir.getName());
        }
    }

    /**
     * Extracts and validates an archive into a fresh directory. Only the first
     * supported ABI present is kept. Throws IllegalArgumentException on any
     * structural, manifest or JNI mismatch; the caller owns partial cleanup.
     */
    public static Manifest extract(InputStream archive, File destination, String[] abis) throws IOException {
        if (destination.exists() && !deleteTree(destination))
            throw new IOException("Cannot clear " + destination);
        if (!destination.mkdirs()) throw new IOException("Cannot create " + destination);
        Set<String> seen = new HashSet<>();
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(archive)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entryName(entry);
                if (!seen.add(name)) throw new IllegalArgumentException("Duplicate entry: " + name);
                File file = new File(destination, name);
                if (entry.isDirectory() || entry.getName().endsWith("/")) {
                    if (!LIB_DIR.matcher(name).matches() && !name.equals("lib"))
                        throw new IllegalArgumentException("Unexpected plugin directory: " + name);
                    if (!file.isDirectory() && !file.mkdirs()) throw new IOException("Cannot create " + name);
                } else {
                    if (!name.equals(CLASSES) && !name.equals(MANIFEST) && !LIB_FILE.matcher(name).matches())
                        throw new IllegalArgumentException("Unexpected plugin entry: " + name);
                    File parent = file.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                        throw new IOException("Cannot create " + parent);
                    try (OutputStream out = new FileOutputStream(file)) {
                        byte[] buffer = new byte[8192];
                        int n;
                        while ((n = zip.read(buffer)) != -1) {
                            total += n;
                            if (total > MAX_UNCOMPRESSED)
                                throw new IllegalArgumentException("Plugin package exceeds 64 MiB");
                            out.write(buffer, 0, n);
                        }
                    }
                }
                zip.closeEntry();
            }
        }
        File dex = new File(destination, CLASSES);
        File manifestFile = new File(destination, MANIFEST);
        if (!dex.isFile()) throw new IllegalArgumentException("Missing " + CLASSES);
        if (!manifestFile.isFile()) throw new IllegalArgumentException("Missing " + MANIFEST);
        Manifest manifest = readManifest(manifestFile);
        declaredTypes(dex, manifest);
        selectNativeDir(destination, abis, manifest, true);
        return manifest;
    }

    /** Parses AnlandPluginManifest.xml; unknown elements/attributes are rejected. */
    public static Manifest readManifest(File file) throws IOException {
        long length = file.length();
        if (length < 1 || length > MAX_MANIFEST)
            throw new IllegalArgumentException("Invalid manifest size");
        byte[] data = new byte[(int) length];
        try (InputStream in = new FileInputStream(file)) {
            int offset = 0;
            while (offset < data.length) {
                int n = in.read(data, offset, data.length - offset);
                if (n < 0) throw new IOException("Truncated manifest");
                offset += n;
            }
        }
        for (byte value : data)
            if (value == 0) throw new IllegalArgumentException("Manifest must be UTF-8");
        if (containsIgnoreCase(data, "<!DOCTYPE") || containsIgnoreCase(data, "<!ENTITY"))
            throw new IllegalArgumentException("Manifest must not declare DTDs or entities");
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setExpandEntityReferences(false);
            try { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true); }
            catch (Exception ignored) {}
            try { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); }
            catch (Exception ignored) {}
            Document document = factory.newDocumentBuilder().parse(new ByteArrayInputStream(data));
            Element root = document.getDocumentElement();
            if (root == null || !"anland-plugin".equals(root.getTagName()))
                throw new IllegalArgumentException("Manifest root must be anland-plugin");
            NamedNodeMap declared = root.getAttributes();
            if (declared.getLength() != 1 || declared.item(0) == null || !"entry".equals(declared.item(0).getNodeName()))
                throw new IllegalArgumentException("anland-plugin requires only an entry attribute");
            String entry = declared.item(0).getNodeValue();
            if (entry == null || entry.length() > MAX_ENTRY || !ENTRY.matcher(entry).matches())
                throw new IllegalArgumentException("Invalid plugin entry: " + entry);
            List<String> libraries = new ArrayList<>();
            Set<String> unique = new HashSet<>();
            boolean jni = false;
            for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (blank(node)) continue;
                Element element = element(node);
                if (!"jni".equals(element.getTagName()))
                    throw new IllegalArgumentException("Unexpected manifest element: " + element.getTagName());
                if (jni) throw new IllegalArgumentException("Duplicate jni element");
                jni = true;
                noAttributes(element);
                for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
                    if (blank(child)) continue;
                    Element library = element(child);
                    if (!"library".equals(library.getTagName()))
                        throw new IllegalArgumentException("Unexpected jni element: " + library.getTagName());
                    NamedNodeMap attributes = library.getAttributes();
                    if (attributes.getLength() != 1 || attributes.item(0) == null ||
                            !"name".equals(attributes.item(0).getNodeName()))
                        throw new IllegalArgumentException("library requires only a name attribute");
                    String name = attributes.item(0).getNodeValue();
                    if (name == null || !LIBRARY.matcher(name).matches())
                        throw new IllegalArgumentException("Invalid JNI library name: " + name);
                    if (!unique.add(name))
                        throw new IllegalArgumentException("Duplicate JNI library: " + name);
                    if (hasContent(library))
                        throw new IllegalArgumentException("library must be empty");
                    libraries.add(name);
                }
            }
            return new Manifest(entry, libraries);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid manifest: " + e.getMessage(), e);
        }
    }

    /**
     * Directory added to the plugin class loader for System.loadLibrary, or
     * null when the manifest declares no JNI libraries.
     */
    public static File nativeDir(File root, String[] abis, Manifest manifest) {
        return selectNativeDir(root, abis, manifest, false);
    }

    private static File selectNativeDir(File root, String[] abis, Manifest manifest, boolean prune) {
        Map<String, File> dirs = new LinkedHashMap<>();
        File lib = new File(root, "lib");
        File[] children = lib.listFiles();
        if (children != null) for (File child : children)
            if (child.isDirectory()) dirs.put(child.getName(), child);
        Set<String> declared = new HashSet<>(manifest.libraries());
        for (File dir : dirs.values()) {
            if (!libraries(dir).equals(declared))
                throw new IllegalArgumentException("JNI libraries in lib/" + dir.getName() +
                        " do not match the manifest");
        }
        File selected = null;
        if (!declared.isEmpty()) {
            for (String abi : abis) {
                selected = dirs.get(abi);
                if (selected != null) break;
            }
            if (selected == null)
                throw new IllegalArgumentException("JNI libraries not found for a supported ABI");
        }
        if (prune) {
            for (File dir : dirs.values()) if (dir != selected) deleteTree(dir);
            File[] left = lib.listFiles();
            if (left != null && left.length == 0) lib.delete();
        }
        return selected;
    }

    private static Set<String> libraries(File dir) {
        Set<String> names = new HashSet<>();
        File[] files = dir.listFiles();
        if (files != null) for (File file : files)
            if (file.isFile() && file.getName().endsWith(".so")) names.add(file.getName());
        return names;
    }

    /** Resolve the entry only from its own dex, even when the runtime loader is shared. */
    public static Set<String> declaredTypes(File file, Manifest manifest) throws IOException {
        Set<String> types = dexTypes(file);
        if (!types.contains("L" + manifest.entry().replace('.', '/') + ";"))
            throw new IllegalArgumentException("Plugin entry missing from classes.dex: " + manifest.entry());
        return types;
    }

    /**
     * Descriptors (Ljava/lang/String;) of the classes a dex file defines, not the
     * ones it merely references: every plugin references the SDK, so only defined
     * classes can collide between two packages.
     */
    public static Set<String> dexTypes(File file) throws IOException {
        if (!file.isFile() || file.length() > MAX_UNCOMPRESSED)
            throw new IllegalArgumentException("Invalid " + CLASSES);
        byte[] data = new byte[(int) file.length()];
        try (InputStream in = new FileInputStream(file)) {
            int offset = 0;
            while (offset < data.length) {
                int n = in.read(data, offset, data.length - offset);
                if (n < 0) throw new IOException("Truncated " + CLASSES);
                offset += n;
            }
        }
        if (data.length < 112 || data[0] != 'd' || data[1] != 'e' || data[2] != 'x' || data[3] != '\n' ||
            data[7] != 0 || u4(data, 36) != 112 || u4(data, 40) != 0x12345678)
            throw new IllegalArgumentException("Invalid " + CLASSES);
        long strings = u4(data, 56), stringIds = u4(data, 60), types = u4(data, 64), typeIds = u4(data, 68);
        long classes = u4(data, 96), classDefs = u4(data, 100);
        if (stringIds + 4L * strings > data.length || typeIds + 4L * types > data.length ||
            classDefs + 32L * classes > data.length)
            throw new IllegalArgumentException("Invalid dex tables");
        Set<String> names = new LinkedHashSet<>();
        for (long i = 0; i < classes; i++) {
            long type = u4(data, (int) (classDefs + 32 * i));
            if (type >= types) throw new IllegalArgumentException("Invalid dex class");
            long descriptor = u4(data, (int) (typeIds + 4 * type));
            if (descriptor >= strings) throw new IllegalArgumentException("Invalid dex class");
            names.add(dexString(data, u4(data, (int) (stringIds + 4 * descriptor))));
        }
        return names;
    }

    private static long u4(byte[] data, int offset) {
        return (data[offset] & 0xffL) | (data[offset + 1] & 0xffL) << 8 |
            (data[offset + 2] & 0xffL) << 16 | (data[offset + 3] & 0xffL) << 24;
    }

    /** string_data_item: uleb128 length, then NUL-terminated MUTF-8. Descriptors are ASCII, so the bytes are kept as they are. */
    private static String dexString(byte[] data, long offset) {
        if (offset < 112 || offset >= data.length) throw new IllegalArgumentException("Invalid dex string");
        int at = (int) offset;
        while (true) {
            if (at >= data.length) throw new IllegalArgumentException("Invalid dex string");
            if ((data[at++] & 0x80) == 0) break;
        }
        int end = at;
        while (end < data.length && data[end] != 0) end++;
        if (end == data.length) throw new IllegalArgumentException("Invalid dex string");
        return new String(data, at, end - at, StandardCharsets.ISO_8859_1);
    }

    private static String entryName(ZipEntry entry) {
        String raw = entry.getName();
        if (raw == null || raw.indexOf('\\') >= 0 || raw.indexOf('\0') >= 0)
            throw new IllegalArgumentException("Invalid plugin entry");
        while (raw.endsWith("/")) raw = raw.substring(0, raw.length() - 1);
        if (raw.isEmpty() || raw.startsWith("/"))
            throw new IllegalArgumentException("Invalid plugin entry: " + entry.getName());
        for (String part : raw.split("/", -1))
            if (part.isEmpty() || part.equals(".") || part.equals(".."))
                throw new IllegalArgumentException("Invalid plugin entry: " + entry.getName());
        return raw;
    }

    private static void noAttributes(Element element) {
        if (element.getAttributes().getLength() != 0)
            throw new IllegalArgumentException(element.getTagName() + " must not have attributes");
    }

    /** True for whitespace/comments; throws for unexpected text. */
    private static boolean blank(Node node) {
        switch (node.getNodeType()) {
            case Node.TEXT_NODE:
            case Node.CDATA_SECTION_NODE:
                if (!node.getNodeValue().trim().isEmpty())
                    throw new IllegalArgumentException("Unexpected manifest text");
                return true;
            case Node.COMMENT_NODE:
                return true;
            default:
                return false;
        }
    }

    private static Element element(Node node) {
        if (node.getNodeType() != Node.ELEMENT_NODE)
            throw new IllegalArgumentException("Unexpected manifest content");
        return (Element) node;
    }

    private static boolean hasContent(Element element) {
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling())
            if (!blank(node)) return true;
        return false;
    }

    private static boolean containsIgnoreCase(byte[] data, String needle) {
        int length = needle.length();
        outer:
        for (int i = 0; i + length <= data.length; i++) {
            for (int j = 0; j < length; j++) {
                int actual = data[i + j];
                if (actual >= 'a' && actual <= 'z') actual -= 'a' - 'A';
                char expected = needle.charAt(j);
                if (expected >= 'a' && expected <= 'z') expected -= 'a' - 'A';
                if (actual != expected) continue outer;
            }
            return true;
        }
        return false;
    }

    /** Recursively deletes a file or directory; true when nothing remains. */
    public static boolean deleteTree(File file) {
        if (file == null || !file.exists()) return true;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteTree(child);
        }
        return file.delete();
    }
}

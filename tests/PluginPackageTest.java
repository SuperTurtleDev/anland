import com.anlandnext.awl.plugin.PluginPackage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class PluginPackageTest {
    private static final String ENTRY = "com.anlandnext.plugin.Entry";
    private static final String NO_JNI = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<anland-plugin entry=\"" + ENTRY + "\"/>";
    private static final String JNI_FOO = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<anland-plugin entry=\"" + ENTRY + "\"><jni><library name=\"libfoo.so\"/></jni></anland-plugin>";

    /** A minimal little-endian dex whose class_defs are exactly the given descriptors. */
    private static byte[] dex(String... descriptors) {
        return dex(0x12345678, descriptors);
    }

    private static byte[] dex(int endianTag, String... descriptors) {
        int n = descriptors.length;
        int stringsAt = 112, typesAt = stringsAt + 4 * n, classesAt = typesAt + 4 * n, dataAt = classesAt + 32 * n;
        byte[][] encoded = new byte[n][];
        int size = dataAt;
        for (int i = 0; i < n; i++) {
            byte[] text = descriptors[i].getBytes(StandardCharsets.ISO_8859_1);
            encoded[i] = new byte[text.length + 2]; // uleb128 length, MUTF-8 bytes, NUL
            encoded[i][0] = (byte) text.length;
            System.arraycopy(text, 0, encoded[i], 1, text.length);
            size += encoded[i].length;
        }
        ByteBuffer out = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        out.put("dex\n035\0".getBytes(StandardCharsets.ISO_8859_1));
        out.putInt(0x20, size);
        out.putInt(0x24, 112);
        out.putInt(0x28, endianTag);
        out.putInt(0x38, n); out.putInt(0x3c, stringsAt); // string_ids
        out.putInt(0x40, n); out.putInt(0x44, typesAt);   // type_ids
        out.putInt(0x60, n); out.putInt(0x64, classesAt); // class_defs
        int offset = dataAt;
        for (int i = 0; i < n; i++) {
            out.putInt(stringsAt + 4 * i, offset);
            offset += encoded[i].length;
        }
        for (int i = 0; i < n; i++) {
            out.putInt(typesAt + 4 * i, i);
            out.putInt(classesAt + 32 * i, i);
        }
        out.position(dataAt);
        for (byte[] encodedString : encoded) out.put(encodedString);
        return out.array();
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static Map<String, byte[]> base(String manifest) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put(PluginPackage.CLASSES, dex("Lcom/anlandnext/plugin/Entry;", "Lcom/anlandnext/plugin/Util;"));
        entries.put(PluginPackage.MANIFEST, manifest.getBytes(StandardCharsets.UTF_8));
        return entries;
    }

    private static PluginPackage.Manifest extract(byte[] archive, File dest, String... abis) throws IOException {
        return PluginPackage.extract(new ByteArrayInputStream(archive), dest, abis);
    }

    private static void expect(String what, byte[] archive, File dest, String... abis) {
        boolean rejected = false;
        try {
            extract(archive, dest, abis);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        } catch (IOException e) {
            throw new AssertionError(what, e);
        }
        assert rejected : what;
    }

    private static File fileOf(File root, String name, byte[] data) throws IOException {
        File file = new File(root, name);
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(data); }
        return file;
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("awlplug-test").toFile();
        try {
            Map<String, byte[]> entries = base(JNI_FOO);
            entries.put("lib/", new byte[0]);
            entries.put("lib/arm64-v8a/", new byte[0]);
            entries.put("lib/arm64-v8a/libfoo.so", new byte[]{1});
            entries.put("lib/x86_64/libfoo.so", new byte[]{2});
            File dest = new File(root, "good");
            PluginPackage.Manifest manifest = extract(zip(entries), dest, "x86_64", "arm64-v8a");
            assert manifest.entry().equals(ENTRY);
            assert manifest.libraries().equals(Collections.singletonList("libfoo.so"));
            assert new File(dest, PluginPackage.CLASSES).isFile();
            assert new File(dest, PluginPackage.MANIFEST).isFile();
            File nativeDir = PluginPackage.nativeDir(dest, new String[]{"x86_64", "arm64-v8a"}, manifest);
            assert nativeDir != null && nativeDir.getPath().endsWith("lib/x86_64");
            assert new File(nativeDir, "libfoo.so").isFile();
            assert !new File(dest, "lib/arm64-v8a").exists();

            File arm = new File(root, "arm");
            extract(zip(entries), arm, "arm64-v8a");
            assert PluginPackage.nativeDir(arm, new String[]{"arm64-v8a"}, manifest)
                    .getPath().endsWith("lib/arm64-v8a");

            File plain = new File(root, "plain");
            PluginPackage.Manifest none = extract(zip(base(NO_JNI)), plain, "arm64-v8a");
            assert none.libraries().isEmpty();
            assert PluginPackage.nativeDir(plain, new String[]{"arm64-v8a"}, none) == null;
            assert !new File(plain, "lib").exists();

            expect("missing classes.dex", zip(Collections.singletonMap(
                    PluginPackage.MANIFEST, NO_JNI.getBytes(StandardCharsets.UTF_8))),
                    new File(root, "no-dex"), "arm64-v8a");
            expect("missing manifest", zip(Collections.singletonMap(PluginPackage.CLASSES, dex("Lx/Y;"))),
                    new File(root, "no-manifest"), "arm64-v8a");
            Map<String, byte[]> badDex = base(NO_JNI);
            badDex.put(PluginPackage.CLASSES, new byte[8]);
            expect("bad dex header", zip(badDex), new File(root, "bad-dex"), "arm64-v8a");

            Map<String, byte[]> undeclared = base(NO_JNI);
            undeclared.put("lib/arm64-v8a/libfoo.so", new byte[]{1});
            expect("undeclared JNI library", zip(undeclared), new File(root, "undeclared"), "arm64-v8a");

            Map<String, byte[]> missing = base(JNI_FOO);
            missing.put("lib/arm64-v8a/libbar.so", new byte[]{1});
            expect("declared JNI library missing", zip(missing), new File(root, "missing-lib"), "arm64-v8a");

            Map<String, byte[]> wrongAbi = base(JNI_FOO);
            wrongAbi.put("lib/x86_64/libfoo.so", new byte[]{1});
            expect("no JNI library for supported ABI", zip(wrongAbi), new File(root, "wrong-abi"), "arm64-v8a");

            Map<String, byte[]> unexpected = base(NO_JNI);
            unexpected.put("assets/data.bin", new byte[]{1});
            expect("unexpected entry", zip(unexpected), new File(root, "unexpected"), "arm64-v8a");

            Map<String, byte[]> traversal = base(NO_JNI);
            traversal.put("../evil", new byte[]{1});
            expect("path traversal", zip(traversal), new File(root, "traversal"), "arm64-v8a");

            Map<String, byte[]> absolute = base(NO_JNI);
            absolute.put("/evil", new byte[]{1});
            expect("absolute entry", zip(absolute), new File(root, "absolute"), "arm64-v8a");

            expect("doctype", zip(base("<?xml version=\"1.0\"?>\n<!DOCTYPE x [<!ENTITY y \"z\">]>"
                    + "<anland-plugin entry=\"" + ENTRY + "\"><jni><library name=\"&y;\"/></jni></anland-plugin>")),
                    new File(root, "doctype"), "arm64-v8a");
            expect("unknown manifest element", zip(base("<?xml version=\"1.0\"?><anland-plugin entry=\"" + ENTRY
                    + "\"><x/></anland-plugin>")), new File(root, "unknown-element"), "arm64-v8a");
            expect("unknown manifest attribute", zip(base("<?xml version=\"1.0\"?><anland-plugin x=\"1\"/>")),
                    new File(root, "unknown-attribute"), "arm64-v8a");
            expect("unknown manifest attribute", zip(base("<?xml version=\"1.0\"?><anland-plugin entry=\"" + ENTRY
                    + "\" x=\"1\"/>")), new File(root, "extra-attribute"), "arm64-v8a");
            expect("invalid library name", zip(base("<?xml version=\"1.0\"?><anland-plugin entry=\"" + ENTRY
                    + "\"><jni><library name=\"../libfoo.so\"/></jni></anland-plugin>")),
                    new File(root, "bad-library"), "arm64-v8a");
            expect("duplicate library", zip(base("<?xml version=\"1.0\"?><anland-plugin entry=\"" + ENTRY
                    + "\"><jni><library name=\"libfoo.so\"/><library name=\"libfoo.so\"/></jni></anland-plugin>")),
                    new File(root, "duplicate-library"), "arm64-v8a");
            expect("trailing manifest text", zip(base("<?xml version=\"1.0\"?><anland-plugin entry=\"" + ENTRY
                    + "\">x</anland-plugin>")), new File(root, "manifest-text"), "arm64-v8a");
            Map<String, byte[]> utf16 = base(NO_JNI);
            utf16.put(PluginPackage.MANIFEST, NO_JNI.getBytes(StandardCharsets.UTF_16LE));
            expect("non-UTF-8 manifest", zip(utf16), new File(root, "manifest-utf16"), "arm64-v8a");

            // The entry is declared, and it is a binary class name.
            expect("manifest without entry (old format)", zip(base("<?xml version=\"1.0\"?><anland-plugin/>")),
                    new File(root, "no-entry"), "arm64-v8a");
            StringBuilder longName = new StringBuilder("com.anlandnext.plugin.");
            while (longName.length() <= 240) longName.append("VeryLongIdentifier.");
            List<String> badEntries = new ArrayList<>(Arrays.asList("", "com..Entry", "1com.Entry", "com.Entry;",
                    ".Entry", "com.Entry.", "com.anlandnext.plugin.Entry()", "com.anlandnext.plugin.Entry ",
                    "com.anlandnext.plugin.Entré", longName.toString()));
            for (String bad : badEntries)
                expect("invalid entry " + bad, zip(base("<?xml version=\"1.0\"?><anland-plugin entry=\"" + bad + "\"/>")),
                        new File(root, "bad-entry-" + badEntries.indexOf(bad)), "arm64-v8a");
            File inner = new File(root, "inner");
            Map<String, byte[]> innerFiles = base("<anland-plugin entry=\"com.anlandnext.plugin.decor.Decor$Entry\"/>");
            expect("entry defined only by another plugin", zip(innerFiles), new File(root, "missing-entry-class"), "arm64-v8a");
            innerFiles.put(PluginPackage.CLASSES, dex("Lcom/anlandnext/plugin/decor/Decor$Entry;"));
            PluginPackage.Manifest decorated = extract(zip(innerFiles), inner, "arm64-v8a");
            assert decorated.entry().equals("com.anlandnext.plugin.decor.Decor$Entry");

            // The dex lists the classes it defines; what it only references is no collision.
            Set<String> defined = PluginPackage.dexTypes(new File(dest, PluginPackage.CLASSES));
            assert defined.equals(new LinkedHashSet<>(Arrays.asList("Lcom/anlandnext/plugin/Entry;", "Lcom/anlandnext/plugin/Util;")));
            Set<String> other = new LinkedHashSet<>(Arrays.asList("Lcom/anlandnext/plugin/Entry;", "Lcom/anlandnext/plugin/Other;"));
            Set<String> shared = new LinkedHashSet<>(defined);
            shared.retainAll(other);
            assert shared.equals(Collections.singleton("Lcom/anlandnext/plugin/Entry;"));
            assert PluginPackage.dexTypes(fileOf(root, "one.dex", dex("Lx/Y;"))).equals(Collections.singleton("Lx/Y;"));

            // Simulate the on-disk state after an upgrade. The obsolete package
            // still defines the same classes as the candidate, but cannot load.
            File installed = new File(root, "installed");
            File legacy = new File(installed, "legacy");
            extract(zip(base(NO_JNI)), legacy, "arm64-v8a");
            fileOf(legacy, PluginPackage.MANIFEST, "<anland-plugin/>".getBytes(StandardCharsets.UTF_8));
            for (String id : Arrays.asList(".staging-tmp", "replacing", "bad-api", "disabled"))
                extract(zip(base(NO_JNI)), new File(installed, id), "arm64-v8a");
            List<String> skipped = new ArrayList<>(), loaded = new ArrayList<>();
            PluginPackage.InstalledReader reader = dir -> {
                PluginPackage.Manifest m = PluginPackage.readManifest(new File(dir, PluginPackage.MANIFEST));
                if (dir.getName().equals("bad-api")) throw new NoClassDefFoundError("old API");
                loaded.add(dir.getName());
                return PluginPackage.declaredTypes(new File(dir, PluginPackage.CLASSES), m);
            };
            PluginPackage.checkInstalled(installed.listFiles(), "replacing", Collections.singleton("Lx/Y;"),
                    reader, (dir, error) -> skipped.add(dir.getName()));
            assert skipped.equals(Arrays.asList("bad-api", "legacy")) : skipped;
            assert loaded.equals(Collections.singletonList("disabled")) : loaded;
            try {
                PluginPackage.checkInstalled(installed.listFiles(), "replacing", defined, reader, (dir, error) -> {});
                throw new AssertionError("class collision with a disabled plugin went unnoticed");
            } catch (IllegalArgumentException conflict) {
                assert conflict.getMessage().contains("with disabled") : conflict;
            }
            assert PluginPackage.deleteTree(new File(installed, "disabled"));
            PluginPackage.checkInstalled(installed.listFiles(), "replacing", defined, reader, (dir, error) -> {});
            assert legacy.isDirectory(); // no cleanup without explicit user action

            byte[] valid = dex("Lx/Y;");
            String[] broken = {"truncated header", "truncated tables", "bad magic", "big endian", "class past the types",
                    "descriptor past the strings", "string past the file", "class def past the file"};
            for (String what : broken) {
                byte[] data = valid.clone();
                switch (what) {
                    case "truncated header": data = Arrays.copyOf(data, 40); break;
                    case "truncated tables": data = Arrays.copyOf(data, data.length - 1); break;
                    case "bad magic": data[3] = ' '; break;
                    case "big endian": ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(0x28, 0x78563412); break;
                    case "class past the types": data[120] = 5; break;        // class_def.class_idx, one dex: class_defs at 120
                    case "descriptor past the strings": data[116] = 1; break; // type_ids[0], type_ids at 116
                    case "string past the file": data[113] = 1; break;        // string_ids[0], string_ids at 112
                    case "class def past the file": data[101] = 1; break;     // header class_defs_off
                    default: throw new AssertionError(what);
                }
                File file = fileOf(root, what.replace(' ', '-') + ".dex", data);
                boolean rejected = false;
                try { PluginPackage.dexTypes(file); }
                catch (IllegalArgumentException expected) { rejected = true; }
                assert rejected : what;
            }

            System.out.println("PASS .awlplug extraction, entry ownership, legacy recovery, duplicate rejection and JNI ABI selection");
        } finally {
            PluginPackage.deleteTree(root);
        }
    }
}

import com.anlandnext.awl.plugin.PluginPackage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class PluginPackageTest {
    private static final byte[] DEX = {'d', 'e', 'x', '\n', '0', '3', '5', 0, 1, 2, 3};
    private static final String NO_JNI = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<anland-plugin/>";
    private static final String JNI_FOO = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<anland-plugin><jni><library name=\"libfoo.so\"/></jni></anland-plugin>";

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
        entries.put(PluginPackage.CLASSES, DEX);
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
            expect("missing manifest", zip(Collections.singletonMap(PluginPackage.CLASSES, DEX)),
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
                    + "<anland-plugin><jni><library name=\"&y;\"/></jni></anland-plugin>")),
                    new File(root, "doctype"), "arm64-v8a");
            expect("unknown manifest element", zip(base("<?xml version=\"1.0\"?><anland-plugin><x/></anland-plugin>")),
                    new File(root, "unknown-element"), "arm64-v8a");
            expect("unknown manifest attribute", zip(base("<?xml version=\"1.0\"?><anland-plugin x=\"1\"/>")),
                    new File(root, "unknown-attribute"), "arm64-v8a");
            expect("invalid library name", zip(base("<?xml version=\"1.0\"?><anland-plugin><jni>"
                    + "<library name=\"../libfoo.so\"/></jni></anland-plugin>")),
                    new File(root, "bad-library"), "arm64-v8a");
            expect("duplicate library", zip(base("<?xml version=\"1.0\"?><anland-plugin><jni>"
                    + "<library name=\"libfoo.so\"/><library name=\"libfoo.so\"/></jni></anland-plugin>")),
                    new File(root, "duplicate-library"), "arm64-v8a");
            expect("trailing manifest text", zip(base("<?xml version=\"1.0\"?><anland-plugin>x</anland-plugin>")),
                    new File(root, "manifest-text"), "arm64-v8a");
            Map<String, byte[]> utf16 = base(NO_JNI);
            utf16.put(PluginPackage.MANIFEST, NO_JNI.getBytes(StandardCharsets.UTF_16LE));
            expect("non-UTF-8 manifest", zip(utf16), new File(root, "manifest-utf16"), "arm64-v8a");

            System.out.println("PASS .awlplug extraction, manifest, JNI ABI selection and rejection paths");
        } finally {
            PluginPackage.deleteTree(root);
        }
    }
}

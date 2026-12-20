package com.anland.consumer;

import org.json.JSONArray;
import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;

public class ShareCodecsTest {
    @Test public void testPatternIsOptInAndNeverCapturesAudio() throws Exception {
        org.json.JSONObject options = new org.json.JSONObject().put("width", 1920)
                .put("height",1080).put("fps",60).put("mbps",12).put("sound",true);
        ShareConfig desktop = ShareConfig.parse(options);
        assertEquals(false, desktop.testPattern);
        assertEquals(true, desktop.sound);
        ShareConfig scene = ShareConfig.parse(options.put("testPattern",true));
        assertEquals(true, scene.testPattern);
        assertEquals(false, scene.sound);
    }

    private final Set<String> hardware = Collections.singleton("c2.vendor.avc.encoder");

    @Test public void manualChoicesIncludeSoftwareWithoutAdvertisingItAsHardware() {
        ShareCodecs codecs = new ShareCodecs();
        codecs.addEncoder("vp8");
        codecs.addEncoder("VP8");
        codecs.addEncoder("unknown,';");
        codecs.addFormat("H264", "42e01f");
        assertEquals("VP8,H264", codecs.encoders());
        assertEquals("H264-42", codecs.hints());
    }

    @Test public void onlyKnownFormatTokensGoIntoPage() {
        ShareCodecs codecs = new ShareCodecs();
        codecs.addFormat("H264", "42e01f");
        codecs.addFormat("H264", "42e02a");
        codecs.addFormat("H264", "640c1f");
        codecs.addFormat("H264", null);
        codecs.addFormat("H264", "';XXXX");
        codecs.addFormat("vp9", null);
        codecs.addFormat("not-a-format", null);
        assertEquals("H264-42,H264-64,VP9", codecs.hints());
    }

    @Test public void hardwareNeedsAnExactActiveCodecName() {
        assertEquals("hardware", ShareCodecs.encoderKind("c2.vendor.avc.encoder", hardware, false));
        assertEquals("hardware", ShareCodecs.encoderKind(
                "SimulcastEncoderAdapter (c2.vendor.avc.encoder)", hardware, true));
        assertEquals("unknown", ShareCodecs.encoderKind("c2.vendor.avc.encoder.alt", hardware, false));
        assertEquals("unknown", ShareCodecs.encoderKind("", hardware, false));
        assertEquals("likely", ShareCodecs.encoderKind("ExternalEncoder", hardware, true));
    }

    @Test public void softwareFallbackOverridesTheFailedHardwareName() {
        assertEquals("software", ShareCodecs.encoderKind(
                "libvpx (fallback from: c2.vendor.avc.encoder)", hardware, true));
        assertEquals("software", ShareCodecs.encoderKind("OpenH264", hardware, false));
        assertEquals("unknown", ShareCodecs.encoderKind(
                "fallback from: c2.vendor.avc.encoder", hardware, true));
    }

    @Test public void runtimeReportDoesNotInferUseFromCapabilities() throws Exception {
        ShareCodecs codecs = new ShareCodecs();
        codecs.addFormat("VP8", null);
        Map<String, Object> fields = new HashMap<>();
        String empty = codecs.report(fields, null);
        assertEquals("unknown", new JSONArray(empty.substring(6)).getString(1));
        fields.put("encoderImplementation", "libvpx");
        JSONArray status = new JSONArray(codecs.report(fields, "video/VP8").substring(6));
        assertEquals("video/VP8", status.getString(0));
        assertEquals("software", status.getString(1));
        assertEquals("libvpx", status.getString(2));
    }
}

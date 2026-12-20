package com.anland.consumer;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.webrtc.HardwareVideoEncoderFactory;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SoftwareVideoEncoderFactory;
import org.webrtc.VideoCodecInfo;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Advertise only format hints before pairing. Report the active implementation after pairing. */
final class ShareCodecs {
    private static final Pattern SOFTWARE = Pattern.compile(
            "libvpx|openh264|libaom|libsvtav1|libx264|libx265|c2\\.android\\.|omx\\.google\\.",
            Pattern.CASE_INSENSITIVE);
    private final Set<String> formats = new LinkedHashSet<>();
    private final Set<String> encoders = new LinkedHashSet<>();
    private final Set<String> hardwareNames = new HashSet<>();
    private static SoftwareVideoEncoderFactory software;

    static synchronized ShareCodecs discover(Context context) {
        ShareCodecs result = new ShareCodecs();
        // Initialize WebRTC once on the listener thread, before querying native encoders.
        try {
            if (software == null) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
                        .builder(context).createInitializationOptions());
                software = new SoftwareVideoEncoderFactory();
            }
            for (VideoCodecInfo info : software.getSupportedCodecs()) result.addEncoder(info.name);
        } catch (LinkageError error) {
            throw new IllegalStateException("Cannot load WebRTC", error);
        }
        try {
            // Match the hardware half of DefaultVideoEncoderFactory. Listing codecs needs
            // no EGL context. The actual encoder still gets the shared texture context.
            HardwareVideoEncoderFactory hardware = new HardwareVideoEncoderFactory(null, true, true,
                    info -> {
                        if (!info.isHardwareAccelerated() || info.isSoftwareOnly()) return false;
                        result.hardwareNames.add(info.getName());
                        result.hardwareNames.add(info.getCanonicalName());
                        return true;
                    });
            for (VideoCodecInfo info : hardware.getSupportedCodecs()) {
                result.addFormat(info.name, info.params.get("profile-level-id"));
            }
        } catch (RuntimeException | LinkageError error) {
            Log.w("AnlandShare", "Hardware codec hints unavailable", error);
        }
        return result;
    }

    void addFormat(String name, String profile) {
        addEncoder(name);
        // These tokens are substituted into a quoted string in the browser page.
        switch (name.toUpperCase(Locale.ROOT)) {
            case "H264":
                if (profile != null && profile.matches("[0-9a-fA-F]{6}"))
                    formats.add("H264-" + profile.substring(0, 2).toLowerCase(Locale.ROOT));
                break;
            case "H265": case "VP8": case "VP9": case "AV1":
                formats.add(name.toUpperCase(Locale.ROOT));
                break;
        }
    }

    String hints() { return String.join(",", formats); }

    void addEncoder(String name) {
        String format = name.toUpperCase(Locale.ROOT);
        if (format.matches("H264|H265|VP8|VP9|AV1")) encoders.add(format);
    }

    String encoders() { return String.join(",", encoders); }

    static String encoderKind(String impl, Set<String> hardware, boolean efficient) {
        // A software fallback may include the failed hardware codec in its name.
        if (SOFTWARE.matcher(impl).find()) return "software";
        if (impl.toLowerCase(Locale.ROOT).contains("fallback")) return "unknown";
        for (String part : impl.split("[\\s(),]+")) {
            if (hardware.contains(part)) return "hardware";
        }
        return efficient ? "likely" : "unknown";
    }

    String report(Map<String, Object> outbound, Object mime) {
        Object name = outbound.get("encoderImplementation");
        String impl = name instanceof String ? (String) name : "";
        String kind = encoderKind(impl, hardwareNames, Boolean.TRUE.equals(outbound.get("powerEfficientEncoder")));
        return "codec:" + new JSONArray().put(mime instanceof String ? (String) mime : "")
                .put(kind).put(impl);
    }
}

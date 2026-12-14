// media_ime_test.cpp — host unit + end-to-end Wayland/PipeWire integration test
// for KWin anland_backend audio, camera, and text-input-v3 integration.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "anland_audio.h"
#include "anland_camera.h"
#include "wayland/anland_wayland.h"

#include <wayland-server.h>
#include "wayland-xdg-shell-server-protocol.h"
#include "awl-activity-protocol-v1-server-protocol.h"
#include "awl-anw-v1-server-protocol.h"
#include "awl-audio-v1-server-protocol.h"
#include "awl-camera-v1-server-protocol.h"
#include "awl-dmabuf-v1-server-protocol.h"
#include "awl-feature-protocol-v1-server-protocol.h"
#include "text-input-unstable-v3-server-protocol.h"

#include <atomic>
#include <cassert>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <string>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <vector>

namespace {

// ---------------- Unit tests ----------------

void testSelectionAndShm() {
    std::vector<anland::AudioDevice> outputs = {
        {0, anland::AudioDirection::Output, "Earpiece", 1, {{1, 48000, 0x4}}},
        {1, anland::AudioDirection::Output, "Speaker", 2, {{1, 44100, 0x3}, {1, 48000, 0x3}, {4, 48000, 0x3}}},
    };
    uint32_t devId = 99;
    anland::AudioSpec spec{};
    assert(anland::selectAudioTarget(outputs, anland::AudioDirection::Output, &devId, &spec));
    assert(devId == 1);
    assert(spec.format == 1 && spec.sampleRate == 48000 && spec.channelMask == 0x3);

    // Plugged-in wired headphones beat built-in speaker.
    outputs.push_back({2, anland::AudioDirection::Output, "Headphones", 4, {{4, 48000, 0x3}}});
    assert(anland::selectAudioTarget(outputs, anland::AudioDirection::Output, &devId, &spec));
    assert(devId == 2);
    assert(spec.format == 4 && spec.sampleRate == 48000 && spec.channelMask == 0x3);

    std::vector<anland::AudioDevice> inputs = {
        {0, anland::AudioDirection::Input, "Submix", 25, {{1, 48000, 0x3}}},
        {1, anland::AudioDirection::Input, "Mic", 15, {{1, 48000, 0x4}, {1, 48000, 0x3}}},
    };
    assert(anland::selectAudioTarget(inputs, anland::AudioDirection::Input, &devId, &spec));
    assert(devId == 1);
    assert(spec.format == 1 && spec.sampleRate == 48000 && spec.channelMask == 0x4);

    anland::CameraInfo cam{};
    cam.id = 0;
    cam.specs = {
        {0xdeadbeefu, 1280, 720, 30, 30}, // unsupported format ignored
        {anland::kCameraFormatI420, 640, 480, 15, 30},
        {anland::kCameraFormatNV12, 1280, 720, 15, 30},
        {anland::kCameraFormatNV12, 1281, 720, 30, 30}, // odd width ignored
    };
    anland::CameraSpec camSpec{};
    assert(anland::selectCameraSpec(cam, 0, 0, 0, &camSpec));
    assert(camSpec.format == anland::kCameraFormatNV12 && camSpec.width == 1280 && camSpec.height == 720);
    assert(anland::selectCameraSpec(cam, anland::kCameraFormatI420, 640, 480, &camSpec));
    assert(camSpec.format == anland::kCameraFormatI420 && camSpec.width == 640 && camSpec.height == 480);

    anland::CameraShmBuffer shm;
    assert(shm.allocate(640 * 480 * 3 / 2));
    assert(shm.valid());
    int seals = fcntl(shm.fd(), F_GET_SEALS);
    assert(seals >= 0 && (seals & F_SEAL_SHRINK));
    struct stat st{};
    assert(fstat(shm.fd(), &st) == 0 && static_cast<size_t>(st.st_size) == shm.size());
    shm.reset();
    assert(!shm.valid());
    std::printf("PASS unit tests (selection + sealed SHM)\n");
}

// ---------------- Mock Wayland Server ----------------

struct MockServer {
    wl_display *display = nullptr;
    wl_event_loop *loop = nullptr;
    std::string socketName;
    std::atomic<bool> stop{false};
    std::thread thread;

    wl_resource *rootSurface = nullptr;
    wl_resource *outputs[2] = {};
    wl_resource *activityRes = nullptr;
    wl_resource *textInputRes = nullptr;

    // Audio mock state
    int audioOutPeerFd = -1;
    int audioInPeerFd = -1;
    std::atomic<bool> audioInputStarted{false};
    std::atomic<bool> audioDenyNextInput{false};

    // Camera mock state
    uint32_t camSeq = 0;
    std::atomic<bool> camEndNextPoll{false};
    std::atomic<int> camTorchOnCount{0};
    std::atomic<int> camTorchOffCount{0};

    // Text input mock state
    std::atomic<int> tiEnableCommits{0};
    std::atomic<int> tiDisableCommits{0};
    std::atomic<int32_t> tiLastCx{0};
    std::atomic<int32_t> tiLastCy{0};
    std::atomic<int32_t> tiLastCw{0};
    std::atomic<int32_t> tiLastCh{0};
    std::atomic<uint32_t> tiLastHint{0};
    std::atomic<uint32_t> tiLastPurpose{0};
    bool tiPendEnabled = false;
    uint32_t tiPendHint = 0;
    uint32_t tiPendPurpose = 0;
    int32_t tiPendCx = 0, tiPendCy = 0, tiPendCw = 0, tiPendCh = 0;
    uint32_t tiCommitSerial = 0;
};

void resDestroy(wl_client *, wl_resource *r) { wl_resource_destroy(r); }

// wl_compositor / wl_surface
void surfAttach(wl_client *, wl_resource *, wl_resource *, int32_t, int32_t) {}
void surfDamage(wl_client *, wl_resource *, int32_t, int32_t, int32_t, int32_t) {}
void surfFrame(wl_client *c, wl_resource *, uint32_t id) {
    wl_resource *cb = wl_resource_create(c, &wl_callback_interface, 1, id);
    wl_callback_send_done(cb, 0);
    wl_resource_destroy(cb);
}
void surfSetOpaque(wl_client *, wl_resource *, wl_resource *) {}
void surfSetInput(wl_client *, wl_resource *, wl_resource *) {}
void surfCommit(wl_client *, wl_resource *) {}
void surfSetTransform(wl_client *, wl_resource *, int32_t) {}
void surfSetScale(wl_client *, wl_resource *, int32_t) {}
void surfDamageBuf(wl_client *, wl_resource *, int32_t, int32_t, int32_t, int32_t) {}
void surfOffset(wl_client *, wl_resource *, int32_t, int32_t) {}
const struct wl_surface_interface kSurfaceIface = {
    resDestroy, surfAttach, surfDamage, surfFrame, surfSetOpaque, surfSetInput,
    surfCommit, surfSetTransform, surfSetScale, surfDamageBuf, surfOffset,
};

void compCreateSurface(wl_client *c, wl_resource *r, uint32_t id) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    wl_resource *s = wl_resource_create(c, &wl_surface_interface, 4, id);
    wl_resource_set_implementation(s, &kSurfaceIface, srv, nullptr);
    srv->rootSurface = s;
    assert(srv->outputs[0] && srv->outputs[1]);
    wl_surface_send_enter(s, srv->outputs[0]);
    wl_surface_send_leave(s, srv->outputs[0]);
    wl_surface_send_enter(s, srv->outputs[1]);
    // An unrelated display changes refresh after the move.
    wl_output_send_mode(srv->outputs[0], WL_OUTPUT_MODE_CURRENT, 1280, 720, 90000);
    wl_output_send_done(srv->outputs[0]);
}
void compCreateRegion(wl_client *c, wl_resource *, uint32_t id) {
    wl_resource *reg = wl_resource_create(c, &wl_region_interface, 1, id);
    wl_resource_set_implementation(reg, nullptr, nullptr, nullptr);
}
const struct wl_compositor_interface kCompIface = {compCreateSurface, compCreateRegion};

// xdg_wm_base / xdg_surface / xdg_toplevel
void tlNoopParent(wl_client *, wl_resource *, wl_resource *) {}
void tlNoopStr(wl_client *, wl_resource *, const char *) {}
void tlNoopMenu(wl_client *, wl_resource *, wl_resource *, uint32_t, int32_t, int32_t) {}
void tlNoopMove(wl_client *, wl_resource *, wl_resource *, uint32_t) {}
void tlNoopResize(wl_client *, wl_resource *, wl_resource *, uint32_t, uint32_t) {}
void tlNoopSize(wl_client *, wl_resource *, int32_t, int32_t) {}
void tlNoop(wl_client *, wl_resource *) {}
void tlNoopFull(wl_client *, wl_resource *, wl_resource *) {}
const struct xdg_toplevel_interface kToplevelIface = {
    resDestroy, tlNoopParent, tlNoopStr, tlNoopStr, tlNoopMenu, tlNoopMove,
    tlNoopResize, tlNoopSize, tlNoopSize, tlNoop, tlNoop, tlNoopFull, tlNoop, tlNoop,
};

void xdgGetToplevel(wl_client *c, wl_resource *r, uint32_t id) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    wl_resource *tl = wl_resource_create(c, &xdg_toplevel_interface, 1, id);
    wl_resource_set_implementation(tl, &kToplevelIface, srv, nullptr);
    wl_array states{};
    wl_array_init(&states);
    xdg_toplevel_send_configure(tl, 1280, 720, &states);
    wl_array_release(&states);
    xdg_surface_send_configure(r, 1);
    if (srv->activityRes && srv->rootSurface) {
        awl_activity_protocol_v1_send_ready(srv->activityRes, srv->rootSurface, 0, 1, 1);
    }
    if (srv->textInputRes && srv->rootSurface) {
        zwp_text_input_v3_send_enter(srv->textInputRes, srv->rootSurface);
    }
}
void xdgGetPopup(wl_client *, wl_resource *, uint32_t, wl_resource *, wl_resource *) {}
void xdgSetGeom(wl_client *, wl_resource *, int32_t, int32_t, int32_t, int32_t) {}
void xdgAck(wl_client *, wl_resource *, uint32_t) {}
const struct xdg_surface_interface kXdgSurfaceIface = {
    resDestroy, xdgGetToplevel, xdgGetPopup, xdgSetGeom, xdgAck,
};
void wmCreatePos(wl_client *, wl_resource *, uint32_t) {}
void wmGetXdgSurface(wl_client *c, wl_resource *r, uint32_t id, wl_resource *) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    wl_resource *xs = wl_resource_create(c, &xdg_surface_interface, 1, id);
    wl_resource_set_implementation(xs, &kXdgSurfaceIface, srv, nullptr);
}
void wmPong(wl_client *, wl_resource *, uint32_t) {}
const struct xdg_wm_base_interface kWmIface = {resDestroy, wmCreatePos, wmGetXdgSurface, wmPong};

// wl_seat
void seatGetPtr(wl_client *c, wl_resource *, uint32_t id) {
    wl_resource_create(c, &wl_pointer_interface, 5, id);
}
void seatGetKbd(wl_client *c, wl_resource *, uint32_t id) {
    wl_resource_create(c, &wl_keyboard_interface, 5, id);
}
void seatGetTouch(wl_client *c, wl_resource *, uint32_t id) {
    wl_resource_create(c, &wl_touch_interface, 5, id);
}
const struct wl_seat_interface kSeatIface = {seatGetPtr, seatGetKbd, seatGetTouch, resDestroy};

// awl_activity_protocol_v1
void actSetEgl(wl_client *, wl_resource *r, uint32_t serial, uint32_t hi, uint32_t lo, uint32_t en) {
    awl_activity_protocol_v1_send_egl_result(r, serial, hi, lo, 0, en);
}
const struct awl_activity_protocol_v1_interface kActIface = {resDestroy, actSetEgl};

// awl_feature_protocol_v1
void featActStart(wl_client *, wl_resource *r, uint32_t s, const char *id) {
    awl_activity_features_v1_send_result(r, s, id, 0);
}
void featActStop(wl_client *, wl_resource *r, uint32_t s, const char *id) {
    awl_activity_features_v1_send_result(r, s, id, 0);
}
void featActGetVar(wl_client *, wl_resource *r, uint32_t s, const char *k) {
    awl_activity_features_v1_send_value(r, s, k, 1, "");
}
void featActSetVar(wl_client *, wl_resource *r, uint32_t s, const char *k, const char *) {
    awl_activity_features_v1_send_result(r, s, k, 0);
}
void featActGetFd(wl_client *, wl_resource *r, uint32_t s, const char *k) {
    awl_activity_features_v1_send_result(r, s, k, 1);
}
const struct awl_activity_features_v1_interface kFeatActIface = {
    resDestroy, featActStart, featActStop, featActGetVar, featActSetVar, featActGetFd,
};
void featQuery(wl_client *, wl_resource *r, uint32_t s, const char *k) {
    awl_feature_protocol_v1_send_value(r, s, k, 1, "");
}
void featGetActivity(wl_client *c, wl_resource *, uint32_t id, wl_resource *) {
    wl_resource *f = wl_resource_create(c, &awl_activity_features_v1_interface, 1, id);
    wl_resource_set_implementation(f, &kFeatActIface, nullptr, nullptr);
}
const struct awl_feature_protocol_v1_interface kFeatIface = {resDestroy, featQuery, featGetActivity};

// awl_dmabuf_protocol_v1 & awl_anw_protcol_v1 (minimal stubs for connect())
const struct awl_dmabuf_table_v1_interface kTableIface = {resDestroy};
void dmabufGetTable(wl_client *c, wl_resource *, uint32_t id, wl_resource *) {
    wl_resource *t = wl_resource_create(c, &awl_dmabuf_table_v1_interface, 1, id);
    wl_resource_set_implementation(t, &kTableIface, nullptr, nullptr);
}
const struct awl_dmabuf_protocol_v1_interface kDmabufIface = {resDestroy, dmabufGetTable};

void anwCreate(wl_client *c, wl_resource *, uint32_t id, wl_resource *) {
    wl_resource *a = wl_resource_create(c, &awl_anw_v1_interface, 1, id);
    wl_resource_set_implementation(a, nullptr, nullptr, nullptr);
}
const struct awl_anw_protcol_v1_interface kAnwMgrIface = {resDestroy, anwCreate};

// awl_audio_protocol_v1
struct MockAudioStream {
    MockServer *srv = nullptr;
    uint32_t dir = 0;
};
void mockAudioStreamStart(wl_client *, wl_resource *r) {
    auto *st = static_cast<MockAudioStream *>(wl_resource_get_user_data(r));
    if (st && st->dir == 1) {
        st->srv->audioInputStarted = true;
        if (st->srv->audioInPeerFd >= 0) {
            const uint8_t micPcm[8] = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88};
            ssize_t w = send(st->srv->audioInPeerFd, micPcm, sizeof(micPcm), MSG_NOSIGNAL);
            assert(w == static_cast<ssize_t>(sizeof(micPcm)));
        }
    }
}
void mockAudioStreamFree(wl_resource *r) {
    auto *st = static_cast<MockAudioStream *>(wl_resource_get_user_data(r));
    delete st;
}
const struct awl_audio_stream_v1_interface kAudioStreamIface = {mockAudioStreamStart, resDestroy};

void mockAudioCount(wl_client *, wl_resource *r, uint32_t dir) {
    awl_audio_window_v1_send_device_count(r, dir == 0 ? 2 : 1);
}
void mockAudioGetDevice(wl_client *, wl_resource *r, uint32_t dir, uint32_t id) {
    if (dir == 0 && id == 0) {
        awl_audio_window_v1_send_device(r, "Built-in Earpiece", 1);
        awl_audio_window_v1_send_spec(r, 1, 48000, 0x4);
        awl_audio_window_v1_send_device_done(r, 0);
    } else if (dir == 0 && id == 1) {
        awl_audio_window_v1_send_device(r, "Built-in Speaker", 2);
        awl_audio_window_v1_send_spec(r, 1, 48000, 0x3);
        awl_audio_window_v1_send_spec(r, 4, 48000, 0x3);
        awl_audio_window_v1_send_device_done(r, 0);
    } else if (dir == 1 && id == 0) {
        awl_audio_window_v1_send_device(r, "Built-in Mic", 15);
        awl_audio_window_v1_send_spec(r, 1, 48000, 0x4);
        awl_audio_window_v1_send_device_done(r, 0);
    } else {
        awl_audio_window_v1_send_device_done(r, 2);
    }
}
void mockAudioCreateStream(wl_client *c, wl_resource *r, uint32_t id,
                           uint32_t dir, uint32_t, uint32_t, uint32_t, uint32_t) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    wl_resource *s = wl_resource_create(c, &awl_audio_stream_v1_interface, 1, id);
    auto *st = new MockAudioStream{srv, dir};
    wl_resource_set_implementation(s, &kAudioStreamIface, st, mockAudioStreamFree);
    if (dir == 1 && srv->audioDenyNextInput.exchange(false)) {
        awl_audio_stream_v1_send_failed(s, 4); // permission_denied
        return;
    }
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sv) == 0);
    if (dir == 0) {
        if (srv->audioOutPeerFd >= 0) close(srv->audioOutPeerFd);
        srv->audioOutPeerFd = sv[0];
    } else {
        if (srv->audioInPeerFd >= 0) close(srv->audioInPeerFd);
        srv->audioInPeerFd = sv[0];
        srv->audioInputStarted = false;
    }
    awl_audio_stream_v1_send_ready(s, sv[1]);
    close(sv[1]);
}
const struct awl_audio_window_v1_interface kAudioWinIface = {
    resDestroy, mockAudioCount, mockAudioGetDevice, mockAudioCreateStream,
};
void mockAudioGetAudio(wl_client *c, wl_resource *r, uint32_t id, wl_resource *) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    wl_resource *w = wl_resource_create(c, &awl_audio_window_v1_interface, 1, id);
    wl_resource_set_implementation(w, &kAudioWinIface, srv, nullptr);
    awl_audio_window_v1_send_ready(w);
}
const struct awl_audio_protocol_v1_interface kAudioMgrIface = {resDestroy, mockAudioGetAudio};

// awl_camera_protcol_v1
struct MockCamStream {
    MockServer *srv = nullptr;
    uint32_t format = 0;
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t size = 0;
};
void mockCamPoll(wl_client *, wl_resource *r, uint32_t serial, int32_t fd) {
    auto *st = static_cast<MockCamStream *>(wl_resource_get_user_data(r));
    if (st->srv->camEndNextPoll.exchange(false)) {
        close(fd);
        awl_camera_stream_v1_send_result(r, serial, 1, 0, 0, 0);
        return;
    }
    int seals = fcntl(fd, F_GET_SEALS);
    struct stat sb{};
    bool ok = (seals >= 0) && (seals & F_SEAL_SHRINK) &&
              (fstat(fd, &sb) == 0) && (static_cast<uint64_t>(sb.st_size) >= st->size);
    if (!ok) {
        close(fd);
        awl_camera_stream_v1_send_result(r, serial, 2, 0, 0, 0);
        return;
    }
    void *p = mmap(nullptr, st->size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    assert(p != MAP_FAILED);
    uint32_t seq = ++st->srv->camSeq;
    std::memset(p, static_cast<int>(0x20 + (seq & 0x3f)), st->size);
    munmap(p, st->size);
    close(fd);
    uint64_t ts = 1000000000ULL + seq * 33333333ULL;
    awl_camera_stream_v1_send_result(r, serial, 0, seq, static_cast<uint32_t>(ts >> 32), static_cast<uint32_t>(ts));
}
void mockCamTorchOn(wl_client *, wl_resource *r) {
    auto *st = static_cast<MockCamStream *>(wl_resource_get_user_data(r));
    st->srv->camTorchOnCount++;
    awl_camera_stream_v1_send_torch_result(r, 0);
}
void mockCamTorchOff(wl_client *, wl_resource *r) {
    auto *st = static_cast<MockCamStream *>(wl_resource_get_user_data(r));
    st->srv->camTorchOffCount++;
    awl_camera_stream_v1_send_torch_result(r, 0);
}
void mockCamStreamFree(wl_resource *r) {
    delete static_cast<MockCamStream *>(wl_resource_get_user_data(r));
}
const struct awl_camera_stream_v1_interface kCamStreamIface = {
    resDestroy, mockCamPoll, mockCamTorchOn, mockCamTorchOff,
};
void mockCamCount(wl_client *, wl_resource *r) {
    awl_camera_service_v1_send_camera_count(r, 2);
}
void mockCamGet(wl_client *, wl_resource *r, uint32_t id) {
    if (id == 0) {
        awl_camera_service_v1_send_camera(r, "0", 1, 90, 1, 1, 4000, 3000);
        awl_camera_service_v1_send_camera_done(r, 0);
    } else if (id == 1) {
        awl_camera_service_v1_send_camera(r, "1", 0, 270, 1, 0, 3264, 2448);
        awl_camera_service_v1_send_camera_done(r, 0);
    } else {
        awl_camera_service_v1_send_camera_done(r, 2);
    }
}
void mockCamSpecs(wl_client *, wl_resource *r, uint32_t id) {
    if (id < 2) {
        awl_camera_service_v1_send_output_spec(r, anland::kCameraFormatNV12, 640, 480, 15, 30);
        awl_camera_service_v1_send_output_spec(r, anland::kCameraFormatI420, 640, 480, 15, 30);
        awl_camera_service_v1_send_specs_done(r, 0);
    } else {
        awl_camera_service_v1_send_specs_done(r, 2);
    }
}
void mockCamCreateStream(wl_client *c, wl_resource *r, uint32_t id,
                         uint32_t, uint32_t format, uint32_t w, uint32_t h, uint32_t, uint32_t) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    wl_resource *s = wl_resource_create(c, &awl_camera_stream_v1_interface, 1, id);
    uint32_t size = w * h * 3 / 2;
    auto *st = new MockCamStream{srv, format, w, h, size};
    wl_resource_set_implementation(s, &kCamStreamIface, st, mockCamStreamFree);
    bool i420 = (format == anland::kCameraFormatI420);
    awl_camera_stream_v1_send_layout(s, format, w, h, size, w,
                                     i420 ? w / 2 : w, i420 ? w / 2 : 0,
                                     w * h, i420 ? w * h * 5 / 4 : 0);
    awl_camera_stream_v1_send_ready(s);
}
const struct awl_camera_service_v1_interface kCamSvcIface = {
    resDestroy, mockCamCount, mockCamGet, mockCamSpecs, mockCamCreateStream,
};
void mockCamStartService(wl_client *c, wl_resource *r, uint32_t id, wl_resource *) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    wl_resource *s = wl_resource_create(c, &awl_camera_service_v1_interface, 1, id);
    wl_resource_set_implementation(s, &kCamSvcIface, srv, nullptr);
    awl_camera_service_v1_send_ready(s);
}
const struct awl_camera_protcol_v1_interface kCamMgrIface = {resDestroy, mockCamStartService};

// zwp_text_input_manager_v3
void mockTiEnable(wl_client *, wl_resource *r) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    srv->tiPendEnabled = true;
}
void mockTiDisable(wl_client *, wl_resource *r) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    srv->tiPendEnabled = false;
}
void mockTiSetSurrounding(wl_client *, wl_resource *, const char *, int32_t, int32_t) {}
void mockTiSetCause(wl_client *, wl_resource *, uint32_t) {}
void mockTiSetContentType(wl_client *, wl_resource *r, uint32_t hint, uint32_t purpose) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    srv->tiPendHint = hint;
    srv->tiPendPurpose = purpose;
}
void mockTiSetCursorRect(wl_client *, wl_resource *r, int32_t x, int32_t y, int32_t w, int32_t h) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    srv->tiPendCx = x;
    srv->tiPendCy = y;
    srv->tiPendCw = w;
    srv->tiPendCh = h;
}
void mockTiCommit(wl_client *, wl_resource *r) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    ++srv->tiCommitSerial;
    if (srv->tiPendEnabled) {
        srv->tiLastHint = srv->tiPendHint;
        srv->tiLastPurpose = srv->tiPendPurpose;
        srv->tiLastCx = srv->tiPendCx;
        srv->tiLastCy = srv->tiPendCy;
        srv->tiLastCw = srv->tiPendCw;
        srv->tiLastCh = srv->tiPendCh;
        int n = ++srv->tiEnableCommits;
        if (n == 1) {
            // Reply with preedit then delete + commit on two done events.
            zwp_text_input_v3_send_preedit_string(r, "ni", 0, 2);
            zwp_text_input_v3_send_done(r, srv->tiCommitSerial);
            zwp_text_input_v3_send_delete_surrounding_text(r, 1, 0);
            zwp_text_input_v3_send_commit_string(r, "你好");
            zwp_text_input_v3_send_done(r, srv->tiCommitSerial);
        } else {
            zwp_text_input_v3_send_done(r, srv->tiCommitSerial);
        }
    } else {
        ++srv->tiDisableCommits;
        zwp_text_input_v3_send_done(r, srv->tiCommitSerial);
    }
}
const struct zwp_text_input_v3_interface kTiIface = {
    resDestroy, mockTiEnable, mockTiDisable, mockTiSetSurrounding,
    mockTiSetCause, mockTiSetContentType, mockTiSetCursorRect, mockTiCommit,
};
void mockTiGet(wl_client *c, wl_resource *r, uint32_t id, wl_resource *) {
    auto *srv = static_cast<MockServer *>(wl_resource_get_user_data(r));
    wl_resource *ti = wl_resource_create(c, &zwp_text_input_v3_interface, 1, id);
    wl_resource_set_implementation(ti, &kTiIface, srv, nullptr);
    srv->textInputRes = ti;
    if (srv->rootSurface) zwp_text_input_v3_send_enter(ti, srv->rootSurface);
}
const struct zwp_text_input_manager_v3_interface kTiMgrIface = {resDestroy, mockTiGet};

void bindComp(wl_client *c, void *d, uint32_t v, uint32_t id) {
    wl_resource_set_implementation(wl_resource_create(c, &wl_compositor_interface, v < 4 ? v : 4, id), &kCompIface, d, nullptr);
}
void bindWm(wl_client *c, void *d, uint32_t v, uint32_t id) {
    wl_resource_set_implementation(wl_resource_create(c, &xdg_wm_base_interface, v < 3 ? v : 3, id), &kWmIface, d, nullptr);
}
const struct wl_output_interface kOutputIface = {resDestroy};
void bindOutput(wl_client *c, void *d, uint32_t v, uint32_t id) {
    auto *srv = static_cast<MockServer *>(d);
    int index = srv->outputs[0] ? 1 : 0;
    wl_resource *o = wl_resource_create(c, &wl_output_interface, v < 3 ? v : 3, id);
    srv->outputs[index] = o;
    wl_resource_set_implementation(o, &kOutputIface, srv, nullptr);
    wl_output_send_mode(o, WL_OUTPUT_MODE_CURRENT, 1280, 720, index ? 59940 : 120000);
    wl_output_send_done(o);
}
void bindSeat(wl_client *c, void *d, uint32_t v, uint32_t id) {
    wl_resource *s = wl_resource_create(c, &wl_seat_interface, v < 5 ? v : 5, id);
    wl_resource_set_implementation(s, &kSeatIface, d, nullptr);
    wl_seat_send_capabilities(s, WL_SEAT_CAPABILITY_POINTER | WL_SEAT_CAPABILITY_KEYBOARD | WL_SEAT_CAPABILITY_TOUCH);
}
void bindActivity(wl_client *c, void *d, uint32_t, uint32_t id) {
    auto *srv = static_cast<MockServer *>(d);
    wl_resource *a = wl_resource_create(c, &awl_activity_protocol_v1_interface, 1, id);
    wl_resource_set_implementation(a, &kActIface, d, nullptr);
    srv->activityRes = a;
}
void bindFeature(wl_client *c, void *d, uint32_t, uint32_t id) {
    wl_resource_set_implementation(wl_resource_create(c, &awl_feature_protocol_v1_interface, 1, id), &kFeatIface, d, nullptr);
}
void bindAnw(wl_client *c, void *d, uint32_t, uint32_t id) {
    wl_resource_set_implementation(wl_resource_create(c, &awl_anw_protcol_v1_interface, 1, id), &kAnwMgrIface, d, nullptr);
}
void bindDmabuf(wl_client *c, void *d, uint32_t, uint32_t id) {
    wl_resource_set_implementation(wl_resource_create(c, &awl_dmabuf_protocol_v1_interface, 1, id), &kDmabufIface, d, nullptr);
}
void bindAudio(wl_client *c, void *d, uint32_t, uint32_t id) {
    wl_resource_set_implementation(wl_resource_create(c, &awl_audio_protocol_v1_interface, 1, id), &kAudioMgrIface, d, nullptr);
}
void bindCamera(wl_client *c, void *d, uint32_t, uint32_t id) {
    wl_resource_set_implementation(wl_resource_create(c, &awl_camera_protcol_v1_interface, 1, id), &kCamMgrIface, d, nullptr);
}
void bindTi(wl_client *c, void *d, uint32_t, uint32_t id) {
    wl_resource_set_implementation(wl_resource_create(c, &zwp_text_input_manager_v3_interface, 1, id), &kTiMgrIface, d, nullptr);
}

void startMockServer(MockServer &srv) {
    srv.display = wl_display_create();
    assert(srv.display);
    assert(wl_display_init_shm(srv.display) == 0);
    wl_global_create(srv.display, &wl_compositor_interface, 4, &srv, bindComp);
    wl_global_create(srv.display, &xdg_wm_base_interface, 3, &srv, bindWm);
    wl_global_create(srv.display, &wl_output_interface, 3, &srv, bindOutput);
    wl_global_create(srv.display, &wl_output_interface, 3, &srv, bindOutput);
    wl_global_create(srv.display, &wl_seat_interface, 5, &srv, bindSeat);
    wl_global_create(srv.display, &awl_activity_protocol_v1_interface, 1, &srv, bindActivity);
    wl_global_create(srv.display, &awl_feature_protocol_v1_interface, 1, &srv, bindFeature);
    wl_global_create(srv.display, &awl_anw_protcol_v1_interface, 1, &srv, bindAnw);
    wl_global_create(srv.display, &awl_dmabuf_protocol_v1_interface, 1, &srv, bindDmabuf);
    wl_global_create(srv.display, &awl_audio_protocol_v1_interface, 1, &srv, bindAudio);
    wl_global_create(srv.display, &awl_camera_protcol_v1_interface, 1, &srv, bindCamera);
    wl_global_create(srv.display, &zwp_text_input_manager_v3_interface, 1, &srv, bindTi);

    const char *name = wl_display_add_socket_auto(srv.display);
    assert(name != nullptr);
    srv.socketName = name;
    srv.loop = wl_display_get_event_loop(srv.display);
    srv.thread = std::thread([&srv] {
        while (!srv.stop.load()) {
            wl_event_loop_dispatch(srv.loop, 10);
            wl_display_flush_clients(srv.display);
        }
    });
}

void stopMockServer(MockServer &srv) {
    srv.stop = true;
    if (srv.thread.joinable()) srv.thread.join();
    if (srv.audioOutPeerFd >= 0) close(srv.audioOutPeerFd);
    if (srv.audioInPeerFd >= 0) close(srv.audioInPeerFd);
    if (srv.display) wl_display_destroy(srv.display);
}

void pumpUntil(anland::WaylandClient &client, const std::function<bool()> &pred) {
    for (int i = 0; i < 200 && !pred(); ++i) {
        assert(client.flush());
        assert(client.dispatch(10) >= 0);
    }
    assert(pred());
}

void testEndToEndProtocols() {
    MockServer srv;
    startMockServer(srv);

    anland::WaylandClient client;
    bool actReady = false;
    bool audioReady = false;
    std::vector<anland::AudioDevice> audioOuts, audioIns;
    int outFd = -1, inFd = -1;
    uint32_t failedAudioStatus = 0;

    bool camerasReady = false;
    std::vector<anland::CameraInfo> cameras;
    bool camStreamReady = false;
    anland::CameraLayout camLayout{};
    uint32_t camFrames = 0;
    uint32_t lastCamSeq = 0;
    uint64_t lastCamTs = 0;
    uint32_t lastCamStatus = 99;
    int torchResults = 0;
    anland::CameraShmBuffer camShm;

    bool tiEntered = false;
    std::string gotPreedit;
    std::string gotCommit;
    uint32_t gotDelBefore = 0;
    bool preeditCleared = false;

    client.onActivityReady = [&] { actReady = true; };
    client.onAudioDevicesReady = [&](const auto &outs, const auto &ins) {
        audioOuts = outs;
        audioIns = ins;
        audioReady = true;
    };
    client.onAudioStreamReady = [&](anland::AudioDirection dir, int fd, const anland::AudioSpec &) {
        if (dir == anland::AudioDirection::Output) outFd = fd;
        else inFd = fd;
    };
    client.onAudioStreamFailed = [&](anland::AudioDirection, uint32_t status) {
        failedAudioStatus = status;
    };

    client.onCamerasReady = [&](const auto &cams) {
        cameras = cams;
        camerasReady = true;
    };
    client.onCameraStreamReady = [&](uint32_t, const anland::CameraLayout &l) {
        camLayout = l;
        camStreamReady = true;
    };
    client.onCameraFrameResult = [&](uint32_t, uint32_t status, uint32_t seq, uint64_t ts) {
        lastCamStatus = status;
        if (status == 0) {
            assert(seq > lastCamSeq);
            assert(ts > lastCamTs);
            lastCamSeq = seq;
            lastCamTs = ts;
            ++camFrames;
        }
    };
    client.onCameraTorchResult = [&](uint32_t status) {
        assert(status == 0);
        ++torchResults;
    };

    client.input.textInputEnter = [&] { tiEntered = true; };
    client.input.textPreedit = [&](const std::string &t, int32_t, int32_t) {
        if (!t.empty()) gotPreedit = t;
        else if (!gotPreedit.empty()) preeditCleared = true;
    };
    client.input.textDeleteSurrounding = [&](uint32_t before, uint32_t) { gotDelBefore = before; };
    client.input.textCommit = [&](const std::string &t) { gotCommit = t; };

    assert(client.connect(srv.socketName.c_str()));
    assert(client.hasAudioProtocol());
    assert(client.hasCameraProtocol());
    assert(client.hasTextInputProtocol());
    pumpUntil(client, [&] { return actReady && tiEntered; });
    assert(client.refreshMhz() == 59940);
    std::printf("PASS root follows external output and ignores primary mode changes\n");

    // --- 1. Audio end-to-end ---
    assert(client.openAudioEndpoint());
    pumpUntil(client, [&] { return audioReady; });
    assert(audioOuts.size() == 2 && audioIns.size() == 1);

    uint32_t outId = 0, inId = 0;
    anland::AudioSpec outSpec{}, inSpec{};
    assert(anland::selectAudioTarget(audioOuts, anland::AudioDirection::Output, &outId, &outSpec));
    assert(outId == 1); // Built-in Speaker over Earpiece
    assert(client.openAudioStream(anland::AudioDirection::Output, outId, outSpec));
    pumpUntil(client, [&] { return outFd >= 0; });

    const uint8_t playBytes[8] = {1, 2, 3, 4, 5, 6, 7, 8};
    assert(send(outFd, playBytes, sizeof(playBytes), MSG_NOSIGNAL) == 8);
    uint8_t rxPlay[8]{};
    struct pollfd pfd = {srv.audioOutPeerFd, POLLIN, 0};
    assert(poll(&pfd, 1, 500) == 1);
    assert(recv(srv.audioOutPeerFd, rxPlay, sizeof(rxPlay), 0) == 8);
    assert(std::memcmp(playBytes, rxPlay, 8) == 0);
    close(outFd);
    outFd = -1;
    client.closeAudioStream(anland::AudioDirection::Output);

    // Input stream: test permission_denied first, then normal ready -> start_stream -> PCM.
    assert(anland::selectAudioTarget(audioIns, anland::AudioDirection::Input, &inId, &inSpec));
    srv.audioDenyNextInput = true;
    assert(client.openAudioStream(anland::AudioDirection::Input, inId, inSpec));
    pumpUntil(client, [&] { return failedAudioStatus == 4; });

    assert(client.openAudioStream(anland::AudioDirection::Input, inId, inSpec));
    pumpUntil(client, [&] { return inFd >= 0; });
    // Before start_stream, no PCM must arrive.
    struct pollfd pIn = {inFd, POLLIN, 0};
    assert(poll(&pIn, 1, 50) == 0);
    assert(!srv.audioInputStarted.load());
    assert(client.startAudioInputStream());
    assert(client.flush());
    assert(poll(&pIn, 1, 500) == 1);
    uint8_t rxMic[8]{};
    assert(recv(inFd, rxMic, sizeof(rxMic), 0) == 8);
    assert(rxMic[0] == 0x11 && rxMic[7] == 0x88);
    close(inFd);
    inFd = -1;
    client.closeAudioStream(anland::AudioDirection::Input);
    std::printf("PASS end-to-end audio protocol (enumerate + output PCM + input start_stream + denial)\n");

    // --- 2. Camera end-to-end ---
    assert(client.openCameraService());
    pumpUntil(client, [&] { return camerasReady; });
    assert(cameras.size() == 2);
    assert(cameras[0].facing == 1 && cameras[1].facing == 0);

    anland::CameraSpec camSpec{};
    assert(anland::selectCameraSpec(cameras[0], anland::kCameraFormatNV12, 640, 480, &camSpec));
    assert(client.openCameraStream(0, camSpec));
    pumpUntil(client, [&] { return camStreamReady; });
    assert(camLayout.size == 640u * 480u * 3u / 2u);
    assert(camShm.allocate(camLayout.size));

    assert(client.setCameraTorch(true));
    assert(client.setCameraTorch(false));
    pumpUntil(client, [&] { return torchResults == 2; });
    assert(srv.camTorchOnCount == 1 && srv.camTorchOffCount == 1);

    for (uint32_t serial = 1; serial <= 3; ++serial) {
        lastCamStatus = 99;
        assert(client.pollCameraFrame(serial, camShm.fd()));
        assert(client.cameraPollPending());
        // Duplicate in-flight poll must be refused locally.
        assert(!client.pollCameraFrame(serial + 100, camShm.fd()));
        pumpUntil(client, [&] { return lastCamStatus == 0; });
        assert(!client.cameraPollPending());
        assert(camShm.data()[0] == static_cast<uint8_t>(0x20 + (lastCamSeq & 0x3f)));
    }
    assert(camFrames == 3);

    // End status.
    srv.camEndNextPoll = true;
    lastCamStatus = 99;
    assert(client.pollCameraFrame(4, camShm.fd()));
    pumpUntil(client, [&] { return lastCamStatus == 1; });
    client.closeCameraStream();
    camShm.reset();
    std::printf("PASS end-to-end camera protocol (enumerate + sealed SHM poll + torch + end)\n");

    // --- 3. Text input / IME end-to-end ---
    client.setTextInputEnabled(true, 0x3, 5, 100, 200, 2, 24);
    pumpUntil(client, [&] { return !gotCommit.empty() && preeditCleared; });
    assert(srv.tiEnableCommits == 1);
    assert(srv.tiLastHint == 0x3 && srv.tiLastPurpose == 5);
    assert(srv.tiLastCx == 100 && srv.tiLastCy == 200 && srv.tiLastCw == 2 && srv.tiLastCh == 24);
    assert(gotPreedit == "ni");
    assert(gotDelBefore == 1);
    assert(gotCommit == "你好");

    client.setTextInputEnabled(false);
    pumpUntil(client, [&] { return srv.tiDisableCommits == 1; });
    std::printf("PASS end-to-end text-input-v3 (enter + enable/rect/commit + preedit/delete/commit + disable)\n");

    client.disconnect();
    stopMockServer(srv);
}

void testPipeWireEnginesLifecycle() {
    anland::AudioEngine audio;
    assert(audio.start());
    assert(audio.started());
    std::atomic<bool> outDisconnected{false};
    std::atomic<bool> inDisconnected{false};
    audio.onStreamDisconnected = [&](anland::AudioDirection dir) {
        if (dir == anland::AudioDirection::Output) outDisconnected = true;
        else inDisconnected = true;
    };

    anland::AudioSpec outSpec{1, 48000, 0x3};
    anland::AudioSpec inSpec{1, 48000, 0x4};
    audio.configureFormat(anland::AudioDirection::Output, outSpec);
    audio.configureFormat(anland::AudioDirection::Input, inSpec);

    int outPair[2], inPair[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, outPair) == 0);
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, inPair) == 0);
    assert(audio.attachFd(anland::AudioDirection::Output, outPair[0], outSpec));
    assert(audio.attachFd(anland::AudioDirection::Input, inPair[0], inSpec));

    // Close peer ends -> PipeWire loop must observe HUP/EOF and invoke disconnect callbacks.
    close(outPair[1]);
    close(inPair[1]);
    for (int i = 0; i < 100 && (!outDisconnected.load() || !inDisconnected.load()); ++i) {
        usleep(10000);
    }
    assert(outDisconnected.load());
    assert(inDisconnected.load());
    audio.stop();
    assert(!audio.started());

    anland::CameraEngine cam;
    assert(cam.start());
    assert(cam.started());
    std::vector<anland::CameraInfo> cams = {
        {0, "0", 1, 90, 1, 1, 4000, 3000, {{anland::kCameraFormatNV12, 640, 480, 15, 30}}},
        {1, "1", 0, 270, 1, 0, 3264, 2448, {{anland::kCameraFormatI420, 640, 480, 15, 30}}},
    };
    cam.setCameras(cams);
    std::vector<uint8_t> dummyFrame(640 * 480 * 3 / 2, 0x5a);
    anland::CameraLayout layout{anland::kCameraFormatNV12, 640, 480, static_cast<uint32_t>(dummyFrame.size()), 640, 640, 0, 640 * 480, 0};
    cam.submitFrame(0, layout, dummyFrame.data(), dummyFrame.size());
    cam.onStreamEnded(0);
    cam.onActivityLeft();
    cam.stop();
    assert(!cam.started());
    std::printf("PASS PipeWire AudioEngine + CameraEngine lifecycle & EOF disconnect\n");
}

} // namespace

int main() {
    setvbuf(stdout, nullptr, _IOLBF, 0);
    testSelectionAndShm();
    testEndToEndProtocols();
    testPipeWireEnginesLifecycle();
    std::printf("ALL MEDIA + IME TESTS PASSED\n");
    return 0;
}

// anland_audio.cpp — PipeWire audio engine for awl_audio_protocol_v1.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "anland_audio.h"

#include <pipewire/pipewire.h>
#include <spa/param/audio/format-utils.h>
#include <spa/pod/builder.h>
#include <spa/utils/hook.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

namespace anland {
namespace {

constexpr uint32_t kDefaultRate = 48000;
constexpr uint32_t kDefaultOutMask = 0x3u;  // FL | FR
constexpr uint32_t kDefaultInMask = 0x4u;   // FC (mono)
constexpr uint32_t kDefaultFmt = static_cast<uint32_t>(AudioFormat::S16LE);
constexpr size_t kMicRingBytes = 48000 * 4 * 4 / 2;  // ~0.5s worst-case 4ch f32
constexpr size_t kTxBufBytes = 64 * 1024;
constexpr size_t kRxChunkBytes = 16 * 1024;
constexpr int kReconnectSecs = 1;

// Android AudioDeviceInfo.TYPE_* values used for prioritization.
constexpr uint32_t kTypeBuiltinEarpiece = 1;
constexpr uint32_t kTypeBuiltinSpeaker = 2;
constexpr uint32_t kTypeWiredHeadset = 3;
constexpr uint32_t kTypeWiredHeadphones = 4;
constexpr uint32_t kTypeLineAnalog = 5;
constexpr uint32_t kTypeLineDigital = 6;
constexpr uint32_t kTypeBluetoothSco = 7;
constexpr uint32_t kTypeBluetoothA2dp = 8;
constexpr uint32_t kTypeHdmi = 9;
constexpr uint32_t kTypeUsbDevice = 11;
constexpr uint32_t kTypeBuiltinMic = 15;
constexpr uint32_t kTypeTelephony = 18;
constexpr uint32_t kTypeAuxLine = 19;
constexpr uint32_t kTypeBus = 21;
constexpr uint32_t kTypeUsbHeadset = 22;
constexpr uint32_t kTypeRemoteSubmix = 25;
constexpr uint32_t kTypeBleHeadset = 26;
constexpr uint32_t kTypeBleSpeaker = 27;

int outputDeviceScore(uint32_t androidType) {
    switch (androidType) {
    case kTypeUsbHeadset:     return 100;
    case kTypeWiredHeadset:   return 98;
    case kTypeWiredHeadphones:return 96;
    case kTypeBluetoothA2dp:  return 94;
    case kTypeBleHeadset:     return 92;
    case kTypeBleSpeaker:     return 90;
    case kTypeUsbDevice:      return 88;
    case kTypeHdmi:           return 85;
    case kTypeAuxLine:        return 82;
    case kTypeLineAnalog:     return 80;
    case kTypeLineDigital:    return 78;
    case kTypeBuiltinSpeaker: return 60;
    case kTypeBuiltinEarpiece:return 10;
    case kTypeTelephony:      return 5;
    case kTypeBus:            return 5;
    default:                  return 30;
    }
}

int inputDeviceScore(uint32_t androidType) {
    switch (androidType) {
    case kTypeUsbHeadset:     return 100;
    case kTypeWiredHeadset:   return 98;
    case kTypeUsbDevice:      return 94;
    case kTypeBleHeadset:     return 90;
    case kTypeBluetoothSco:   return 85;
    case kTypeBuiltinMic:     return 60;
    case kTypeRemoteSubmix:   return 10;
    case kTypeTelephony:      return 5;
    default:                  return 30;
    }
}

int specScore(const AudioSpec &s, AudioDirection dir) {
    if (audioFormatBytes(s.format) == 0 || s.sampleRate < 8000 || s.sampleRate > 384000) return -1;
    uint32_t ch = audioChannelCount(s.channelMask);
    if (ch == 0 || ch > SPA_AUDIO_MAX_CHANNELS) return -1;

    int score = 0;
    switch (static_cast<AudioFormat>(s.format)) {
    case AudioFormat::S16LE:   score += 400; break;
    case AudioFormat::F32LE:   score += 350; break;
    case AudioFormat::S32LE:   score += 250; break;
    case AudioFormat::S24_3LE: score += 200; break;
    default: return -1;
    }

    if (s.sampleRate == 48000) score += 300;
    else if (s.sampleRate == 44100) score += 260;
    else if (s.sampleRate < 48000) score += 100 + static_cast<int>(s.sampleRate / 400);
    else score += 200 - static_cast<int>((s.sampleRate - 48000) / 2000);

    if (dir == AudioDirection::Output) {
        if (s.channelMask == 0x3u) score += 200;       // stereo
        else if (s.channelMask == 0x4u) score += 120;  // mono
        else score += 80;
    } else {
        if (s.channelMask == 0x4u) score += 200;       // mono
        else if (s.channelMask == 0x3u) score += 160;  // stereo
        else score += 80;
    }
    return score;
}

enum spa_audio_format toSpaFormat(uint32_t fmt) {
    switch (static_cast<AudioFormat>(fmt)) {
    case AudioFormat::S16LE:   return SPA_AUDIO_FORMAT_S16_LE;
    case AudioFormat::S24_3LE: return SPA_AUDIO_FORMAT_S24_LE;
    case AudioFormat::S32LE:   return SPA_AUDIO_FORMAT_S32_LE;
    case AudioFormat::F32LE:   return SPA_AUDIO_FORMAT_F32_LE;
    default:                   return SPA_AUDIO_FORMAT_S16_LE;
    }
}

void fillSpaPositions(uint32_t mask, struct spa_audio_info_raw *info) {
    static constexpr struct {
        uint32_t bit;
        uint32_t pos;
    } kMap[] = {
        {0x00001u, SPA_AUDIO_CHANNEL_FL},
        {0x00002u, SPA_AUDIO_CHANNEL_FR},
        {0x00004u, SPA_AUDIO_CHANNEL_FC},
        {0x00008u, SPA_AUDIO_CHANNEL_LFE},
        {0x00010u, SPA_AUDIO_CHANNEL_RL},
        {0x00020u, SPA_AUDIO_CHANNEL_RR},
        {0x00040u, SPA_AUDIO_CHANNEL_FLC},
        {0x00080u, SPA_AUDIO_CHANNEL_FRC},
        {0x00100u, SPA_AUDIO_CHANNEL_RC},
        {0x00200u, SPA_AUDIO_CHANNEL_SL},
        {0x00400u, SPA_AUDIO_CHANNEL_SR},
        {0x00800u, SPA_AUDIO_CHANNEL_TC},
        {0x01000u, SPA_AUDIO_CHANNEL_TFL},
        {0x02000u, SPA_AUDIO_CHANNEL_TFC},
        {0x04000u, SPA_AUDIO_CHANNEL_TFR},
        {0x08000u, SPA_AUDIO_CHANNEL_TRL},
        {0x10000u, SPA_AUDIO_CHANNEL_TRC},
        {0x20000u, SPA_AUDIO_CHANNEL_TRR},
    };
    if (mask == 0x4u) {
        info->channels = 1;
        info->position[0] = SPA_AUDIO_CHANNEL_MONO;
        return;
    }
    uint32_t n = 0;
    for (const auto &e : kMap) {
        if ((mask & e.bit) && n < SPA_AUDIO_MAX_CHANNELS) {
            info->position[n++] = e.pos;
        }
    }
    if (n == 0) {
        info->channels = 2;
        info->position[0] = SPA_AUDIO_CHANNEL_FL;
        info->position[1] = SPA_AUDIO_CHANNEL_FR;
    } else {
        info->channels = n;
    }
}

const struct spa_pod *buildFormat(struct spa_pod_builder *bld, const AudioSpec &spec) {
    struct spa_audio_info_raw info{};
    info.format = toSpaFormat(spec.format);
    info.rate = spec.sampleRate ? spec.sampleRate : kDefaultRate;
    fillSpaPositions(spec.channelMask, &info);
    return spa_format_audio_raw_build(bld, SPA_PARAM_EnumFormat, &info);
}

bool sameSpec(const AudioSpec &a, const AudioSpec &b) {
    return a.format == b.format && a.sampleRate == b.sampleRate && a.channelMask == b.channelMask;
}

uint32_t frameStride(const AudioSpec &s) {
    uint32_t b = audioFormatBytes(s.format);
    uint32_t c = audioChannelCount(s.channelMask);
    return (b && c) ? (b * c) : 4u;
}

} // namespace

uint32_t audioFormatBytes(uint32_t format) {
    switch (static_cast<AudioFormat>(format)) {
    case AudioFormat::S16LE:   return 2;
    case AudioFormat::S24_3LE: return 3;
    case AudioFormat::S32LE:   return 4;
    case AudioFormat::F32LE:   return 4;
    default:                   return 0;
    }
}

uint32_t audioChannelCount(uint32_t channelMask) {
    return static_cast<uint32_t>(__builtin_popcount(channelMask & 0x3ffffu));
}

bool selectAudioTarget(const std::vector<AudioDevice> &devices,
                       AudioDirection dir,
                       uint32_t *outDeviceId,
                       AudioSpec *outSpec) {
    if (!outDeviceId || !outSpec) return false;
    int bestDevScore = -1;
    int bestSpecScore = -1;
    uint32_t bestId = 0;
    AudioSpec bestSpec{};
    bool found = false;

    for (const auto &dev : devices) {
        if (dev.specs.empty()) continue;
        int dScore = (dir == AudioDirection::Output)
                         ? outputDeviceScore(dev.androidType)
                         : inputDeviceScore(dev.androidType);
        int localBest = -1;
        AudioSpec localSpec{};
        for (const auto &s : dev.specs) {
            int ss = specScore(s, dir);
            if (ss > localBest) {
                localBest = ss;
                localSpec = s;
            }
        }
        if (localBest < 0) continue;
        if (!found || dScore > bestDevScore || (dScore == bestDevScore && localBest > bestSpecScore)) {
            found = true;
            bestDevScore = dScore;
            bestSpecScore = localBest;
            bestId = dev.id;
            bestSpec = localSpec;
        }
    }
    if (!found) return false;
    *outDeviceId = bestId;
    *outSpec = bestSpec;
    return true;
}

struct AudioEngine::Impl {
    AudioEngine *owner = nullptr;
    struct pw_thread_loop *loop = nullptr;
    struct pw_context *context = nullptr;
    struct pw_core *core = nullptr;
    struct spa_hook coreListener{};
    struct spa_source *reconnectTimer = nullptr;
    bool pwConnected = false;

    struct pw_stream *speaker = nullptr;  // Audio/Sink  -> output PCM socket
    struct spa_hook speakerListener{};
    struct pw_stream *mic = nullptr;      // Audio/Source <- input PCM socket
    struct spa_hook micListener{};

    AudioSpec outSpec{kDefaultFmt, kDefaultRate, kDefaultOutMask};
    AudioSpec inSpec{kDefaultFmt, kDefaultRate, kDefaultInMask};

    std::atomic<bool> outStreaming{false};
    std::atomic<bool> inStreaming{false};

    int outFd = -1;
    struct spa_source *outIo = nullptr;
    bool outIoWritable = false;
    std::vector<uint8_t> txBuf;
    size_t txOff = 0;
    size_t txLen = 0;

    int inFd = -1;
    struct spa_source *inIo = nullptr;
    std::vector<uint8_t> micRing;
    size_t ringHead = 0;
    size_t ringTail = 0;
    size_t ringFill = 0;
    uint8_t rxTmp[kRxChunkBytes]{};

    void ringReset() {
        ringHead = ringTail = ringFill = 0;
    }

    void ringWrite(const uint8_t *p, size_t n) {
        if (micRing.empty() || n == 0) return;
        const size_t cap = micRing.size();
        const size_t stride = frameStride(inSpec);
        if (n > cap) {
            size_t skip = n - cap;
            if (stride > 1) {
                size_t rem = skip % stride;
                if (rem) skip += (stride - rem);
            }
            if (skip >= n) return;
            p += skip;
            n -= skip;
        }
        if (ringFill + n > cap) {
            size_t drop = ringFill + n - cap;
            if (stride > 1) {
                size_t rem = drop % stride;
                if (rem) drop += (stride - rem);
            }
            if (drop >= ringFill) {
                ringReset();
            } else {
                ringTail = (ringTail + drop) % cap;
                ringFill -= drop;
            }
        }
        if (n > cap - ringFill) return;
        size_t first = std::min(n, cap - ringHead);
        std::memcpy(micRing.data() + ringHead, p, first);
        if (n > first) std::memcpy(micRing.data(), p + first, n - first);
        ringHead = (ringHead + n) % cap;
        ringFill += n;
    }

    size_t ringRead(uint8_t *p, size_t n) {
        const size_t got = std::min(n, ringFill);
        if (got == 0) return 0;
        const size_t cap = micRing.size();
        size_t first = std::min(got, cap - ringTail);
        std::memcpy(p, micRing.data() + ringTail, first);
        if (got > first) std::memcpy(p + first, micRing.data(), got - first);
        ringTail = (ringTail + got) % cap;
        ringFill -= got;
        return got;
    }

    void detachOutLocked(bool notify) {
        struct spa_source *io = outIo;
        int fd = outFd;
        outIo = nullptr;
        outFd = -1;
        outIoWritable = false;
        txOff = txLen = 0;
        if (io && loop) {
            pw_loop_destroy_source(pw_thread_loop_get_loop(loop), io);
        } else if (fd >= 0) {
            close(fd);
        }
        if (notify && owner->onStreamDisconnected) {
            owner->onStreamDisconnected(AudioDirection::Output);
        }
    }

    void detachInLocked(bool notify) {
        struct spa_source *io = inIo;
        int fd = inFd;
        inIo = nullptr;
        inFd = -1;
        ringReset();
        if (io && loop) {
            pw_loop_destroy_source(pw_thread_loop_get_loop(loop), io);
        } else if (fd >= 0) {
            close(fd);
        }
        if (notify && owner->onStreamDisconnected) {
            owner->onStreamDisconnected(AudioDirection::Input);
        }
    }

    void updateOutMaskLocked(bool wantOut) {
        if (!outIo || !loop || outIoWritable == wantOut) return;
        uint32_t mask = SPA_IO_ERR | SPA_IO_HUP | (wantOut ? SPA_IO_OUT : 0);
        pw_loop_update_io(pw_thread_loop_get_loop(loop), outIo, mask);
        outIoWritable = wantOut;
    }

    // Drain any buffered TX bytes. Returns true if txBuf is now empty.
    bool drainTxLocked() {
        while (outFd >= 0 && txOff < txLen) {
            ssize_t n = send(outFd, txBuf.data() + txOff, txLen - txOff, MSG_DONTWAIT | MSG_NOSIGNAL);
            if (n > 0) {
                txOff += static_cast<size_t>(n);
                continue;
            }
            if (n < 0 && errno == EINTR) continue;
            if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                updateOutMaskLocked(true);
                return false;
            }
            detachOutLocked(true);
            return false;
        }
        txOff = txLen = 0;
        updateOutMaskLocked(false);
        return outFd >= 0;
    }

    void applyFormatLocked(AudioDirection dir, const AudioSpec &spec) {
        if (audioFormatBytes(spec.format) == 0 || spec.sampleRate == 0 || audioChannelCount(spec.channelMask) == 0) {
            return;
        }
        AudioSpec &cur = (dir == AudioDirection::Output) ? outSpec : inSpec;
        if (sameSpec(cur, spec)) return;
        cur = spec;
        struct pw_stream *stream = (dir == AudioDirection::Output) ? speaker : mic;
        if (!pwConnected || !stream) return;
        uint8_t buf[1024];
        struct spa_pod_builder bld = SPA_POD_BUILDER_INIT(buf, sizeof(buf));
        const struct spa_pod *params[1] = {buildFormat(&bld, spec)};
        pw_stream_update_params(stream, params, 1);
    }

    void armReconnectLocked() {
        if (!loop || !reconnectTimer) return;
        struct timespec val = {.tv_sec = kReconnectSecs, .tv_nsec = 0};
        pw_loop_update_timer(pw_thread_loop_get_loop(loop), reconnectTimer, &val, nullptr, false);
    }

    void teardownPwLocked() {
        if (speaker) {
            spa_hook_remove(&speakerListener);
            pw_stream_destroy(speaker);
            speaker = nullptr;
        }
        if (mic) {
            spa_hook_remove(&micListener);
            pw_stream_destroy(mic);
            mic = nullptr;
        }
        if (core) {
            spa_hook_remove(&coreListener);
            pw_core_disconnect(core);
            core = nullptr;
        }
        pwConnected = false;
        if (outStreaming.exchange(false) && owner->onStreamDemandChanged) {
            owner->onStreamDemandChanged(AudioDirection::Output, false);
        }
        if (inStreaming.exchange(false) && owner->onStreamDemandChanged) {
            owner->onStreamDemandChanged(AudioDirection::Input, false);
        }
    }

    int buildPwLocked();
};

namespace {

void onOutIo(void *data, int fd, uint32_t mask) {
    auto *a = static_cast<AudioEngine::Impl *>(data);
    if (fd != a->outFd) return;
    if (mask & (SPA_IO_ERR | SPA_IO_HUP)) {
        a->detachOutLocked(true);
        return;
    }
    if (mask & SPA_IO_OUT) {
        a->drainTxLocked();
    }
}

void onInIo(void *data, int fd, uint32_t mask) {
    auto *a = static_cast<AudioEngine::Impl *>(data);
    if (fd != a->inFd) return;
    if (mask & SPA_IO_IN) {
        for (;;) {
            ssize_t n = recv(fd, a->rxTmp, sizeof(a->rxTmp), MSG_DONTWAIT);
            if (n > 0) {
                a->ringWrite(a->rxTmp, static_cast<size_t>(n));
                continue;
            }
            if (n == 0) {
                a->detachInLocked(true);
                return;
            }
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            a->detachInLocked(true);
            return;
        }
    }
    if (mask & (SPA_IO_ERR | SPA_IO_HUP)) {
        a->detachInLocked(true);
    }
}

void onSpeakerStateChanged(void *data, enum pw_stream_state, enum pw_stream_state state, const char *) {
    auto *a = static_cast<AudioEngine::Impl *>(data);
    const bool streaming = (state == PW_STREAM_STATE_STREAMING);
    if (a->outStreaming.exchange(streaming) != streaming && a->owner->onStreamDemandChanged) {
        a->owner->onStreamDemandChanged(AudioDirection::Output, streaming);
    }
}

void onSpeakerProcess(void *data) {
    auto *a = static_cast<AudioEngine::Impl *>(data);
    struct pw_buffer *b = pw_stream_dequeue_buffer(a->speaker);
    if (!b) return;
    struct spa_data *d = &b->buffer->datas[0];
    if (d->data && d->chunk->size > 0 && a->outFd >= 0) {
        const uint8_t *src = static_cast<const uint8_t *>(d->data) + d->chunk->offset;
        const size_t size = d->chunk->size;
        const uint32_t stride = frameStride(a->outSpec);
        const size_t aligned = (size / stride) * stride;
        if (aligned > 0 && a->drainTxLocked()) {
            size_t sent = 0;
            while (sent < aligned) {
                ssize_t n = send(a->outFd, src + sent, aligned - sent, MSG_DONTWAIT | MSG_NOSIGNAL);
                if (n > 0) {
                    sent += static_cast<size_t>(n);
                    continue;
                }
                if (n < 0 && errno == EINTR) continue;
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                    // Preserve frame alignment by finishing this partial write later.
                    if (sent > 0) {
                        size_t rem = aligned - sent;
                        if (rem <= a->txBuf.size()) {
                            std::memcpy(a->txBuf.data(), src + sent, rem);
                            a->txOff = 0;
                            a->txLen = rem;
                            a->updateOutMaskLocked(true);
                        } else {
                            // Unrecoverable frame split on oversized period: disconnect cleanly.
                            a->detachOutLocked(true);
                        }
                    }
                    break;
                }
                a->detachOutLocked(true);
                break;
            }
        }
    }
    pw_stream_queue_buffer(a->speaker, b);
}

void onMicStateChanged(void *data, enum pw_stream_state, enum pw_stream_state state, const char *) {
    auto *a = static_cast<AudioEngine::Impl *>(data);
    const bool streaming = (state == PW_STREAM_STATE_STREAMING);
    if (a->inStreaming.exchange(streaming) != streaming && a->owner->onStreamDemandChanged) {
        a->owner->onStreamDemandChanged(AudioDirection::Input, streaming);
    }
}

void onMicProcess(void *data) {
    auto *a = static_cast<AudioEngine::Impl *>(data);
    struct pw_buffer *b = pw_stream_dequeue_buffer(a->mic);
    if (!b) return;
    struct spa_data *d = &b->buffer->datas[0];
    const uint32_t stride = frameStride(a->inSpec);
    uint32_t frames = d->maxsize / stride;
    if (b->requested && b->requested < frames) frames = static_cast<uint32_t>(b->requested);
    const uint32_t bytes = frames * stride;

    if (d->data && bytes > 0) {
        const size_t availAligned = (std::min<size_t>(a->ringFill, bytes) / stride) * stride;
        const size_t got = a->ringRead(static_cast<uint8_t *>(d->data), availAligned);
        if (got < bytes) {
            std::memset(static_cast<uint8_t *>(d->data) + got, 0, bytes - got);
        }
        d->chunk->offset = 0;
        d->chunk->stride = static_cast<int32_t>(stride);
        d->chunk->size = bytes;
    }
    pw_stream_queue_buffer(a->mic, b);
}

const struct pw_stream_events kSpeakerEvents = {
    PW_VERSION_STREAM_EVENTS,
    nullptr, // destroy
    onSpeakerStateChanged,
    nullptr, // control_info
    nullptr, // io_changed
    nullptr, // param_changed
    nullptr, // add_buffer
    nullptr, // remove_buffer
    onSpeakerProcess,
    nullptr, // drained
    nullptr, // command
    nullptr, // trigger_done
};

const struct pw_stream_events kMicEvents = {
    PW_VERSION_STREAM_EVENTS,
    nullptr,
    onMicStateChanged,
    nullptr,
    nullptr,
    nullptr,
    nullptr,
    nullptr,
    onMicProcess,
    nullptr,
    nullptr,
    nullptr,
};

void onCoreError(void *data, uint32_t id, int, int res, const char *) {
    auto *a = static_cast<AudioEngine::Impl *>(data);
    if (id == PW_ID_CORE && res == -EPIPE) {
        a->pwConnected = false;
        a->armReconnectLocked();
    }
}

const struct pw_core_events kCoreEvents = {
    PW_VERSION_CORE_EVENTS,
    nullptr, // info
    nullptr, // done
    nullptr, // ping
    onCoreError,
    nullptr, // remove_id
    nullptr, // bound_id
    nullptr, // add_mem
    nullptr, // remove_mem
    nullptr, // bound_props
};

void onReconnectTimer(void *data, uint64_t) {
    auto *a = static_cast<AudioEngine::Impl *>(data);
    if (a->pwConnected) return;
    a->teardownPwLocked();
    if (a->buildPwLocked() == 0) {
        a->pwConnected = true;
    } else {
        a->teardownPwLocked();
        a->armReconnectLocked();
    }
}

int connectStream(struct pw_stream *stream, enum spa_direction dir, const AudioSpec &spec) {
    uint8_t buf[1024];
    struct spa_pod_builder bld = SPA_POD_BUILDER_INIT(buf, sizeof(buf));
    const struct spa_pod *params[1] = {buildFormat(&bld, spec)};
    return pw_stream_connect(stream, dir, PW_ID_ANY,
                             static_cast<enum pw_stream_flags>(PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS),
                             params, 1);
}

} // namespace

int AudioEngine::Impl::buildPwLocked() {
    core = pw_context_connect(context, nullptr, 0);
    if (!core) return -1;
    pw_core_add_listener(core, &coreListener, &kCoreEvents, this);

    speaker = pw_stream_new(
        core, "anland-speaker",
        pw_properties_new(
            PW_KEY_MEDIA_TYPE, "Audio",
            PW_KEY_MEDIA_CLASS, "Audio/Sink",
            PW_KEY_NODE_NAME, "anland-speaker",
            PW_KEY_NODE_DESCRIPTION, "Anland remote speaker",
            PW_KEY_PRIORITY_SESSION, "1010",
            PW_KEY_PRIORITY_DRIVER, "1010",
            nullptr));
    if (!speaker) return -1;
    pw_stream_add_listener(speaker, &speakerListener, &kSpeakerEvents, this);

    mic = pw_stream_new(
        core, "anland-mic",
        pw_properties_new(
            PW_KEY_MEDIA_TYPE, "Audio",
            PW_KEY_MEDIA_CLASS, "Audio/Source",
            PW_KEY_NODE_NAME, "anland-mic",
            PW_KEY_NODE_DESCRIPTION, "Anland remote microphone",
            PW_KEY_PRIORITY_SESSION, "1010",
            PW_KEY_PRIORITY_DRIVER, "1010",
            nullptr));
    if (!mic) return -1;
    pw_stream_add_listener(mic, &micListener, &kMicEvents, this);

    if (connectStream(speaker, PW_DIRECTION_INPUT, outSpec) < 0) return -1;
    if (connectStream(mic, PW_DIRECTION_OUTPUT, inSpec) < 0) return -1;
    return 0;
}

AudioEngine::AudioEngine() : m_impl(std::make_unique<Impl>()) {
    m_impl->owner = this;
}

AudioEngine::~AudioEngine() {
    stop();
}

bool AudioEngine::start() {
    if (m_impl->loop) return true;
    pw_init(nullptr, nullptr);
    m_impl->micRing.assign(kMicRingBytes, 0);
    m_impl->txBuf.assign(kTxBufBytes, 0);

    m_impl->loop = pw_thread_loop_new("anland-audio", nullptr);
    if (!m_impl->loop) {
        pw_deinit();
        return false;
    }
    m_impl->context = pw_context_new(pw_thread_loop_get_loop(m_impl->loop), nullptr, 0);
    if (!m_impl->context) {
        pw_thread_loop_destroy(m_impl->loop);
        m_impl->loop = nullptr;
        pw_deinit();
        return false;
    }
    m_impl->reconnectTimer = pw_loop_add_timer(pw_thread_loop_get_loop(m_impl->loop), onReconnectTimer, m_impl.get());
    if (!m_impl->reconnectTimer || pw_thread_loop_start(m_impl->loop) < 0) {
        if (m_impl->reconnectTimer) {
            pw_loop_destroy_source(pw_thread_loop_get_loop(m_impl->loop), m_impl->reconnectTimer);
            m_impl->reconnectTimer = nullptr;
        }
        pw_context_destroy(m_impl->context);
        m_impl->context = nullptr;
        pw_thread_loop_destroy(m_impl->loop);
        m_impl->loop = nullptr;
        pw_deinit();
        return false;
    }

    pw_thread_loop_lock(m_impl->loop);
    if (m_impl->buildPwLocked() == 0) {
        m_impl->pwConnected = true;
    } else {
        m_impl->teardownPwLocked();
        m_impl->armReconnectLocked();
    }
    pw_thread_loop_unlock(m_impl->loop);
    return true;
}

void AudioEngine::stop() {
    if (!m_impl || !m_impl->loop) return;
    pw_thread_loop_stop(m_impl->loop);
    m_impl->teardownPwLocked();
    m_impl->detachOutLocked(false);
    m_impl->detachInLocked(false);
    if (m_impl->reconnectTimer) {
        pw_loop_destroy_source(pw_thread_loop_get_loop(m_impl->loop), m_impl->reconnectTimer);
        m_impl->reconnectTimer = nullptr;
    }
    if (m_impl->context) {
        pw_context_destroy(m_impl->context);
        m_impl->context = nullptr;
    }
    pw_thread_loop_destroy(m_impl->loop);
    m_impl->loop = nullptr;
    m_impl->micRing.clear();
    m_impl->txBuf.clear();
    pw_deinit();
}

bool AudioEngine::started() const {
    return m_impl && m_impl->loop != nullptr;
}

void AudioEngine::configureFormat(AudioDirection dir, const AudioSpec &spec) {
    if (!m_impl || !m_impl->loop) return;
    pw_thread_loop_lock(m_impl->loop);
    m_impl->applyFormatLocked(dir, spec);
    pw_thread_loop_unlock(m_impl->loop);
}

bool AudioEngine::attachFd(AudioDirection dir, int fd, const AudioSpec &spec) {
    if (fd < 0) return false;
    if (!m_impl || !m_impl->loop) {
        close(fd);
        return false;
    }
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    fcntl(fd, F_SETFD, FD_CLOEXEC);

    pw_thread_loop_lock(m_impl->loop);
    m_impl->applyFormatLocked(dir, spec);
    bool ok = false;
    if (dir == AudioDirection::Output) {
        m_impl->detachOutLocked(false);
        m_impl->outIo = pw_loop_add_io(pw_thread_loop_get_loop(m_impl->loop),
                                       fd, SPA_IO_ERR | SPA_IO_HUP, true, onOutIo, m_impl.get());
        if (m_impl->outIo) {
            m_impl->outFd = fd;
            m_impl->outIoWritable = false;
            ok = true;
        } else {
            close(fd);
        }
    } else {
        m_impl->detachInLocked(false);
        m_impl->inIo = pw_loop_add_io(pw_thread_loop_get_loop(m_impl->loop),
                                      fd, SPA_IO_IN | SPA_IO_ERR | SPA_IO_HUP, true, onInIo, m_impl.get());
        if (m_impl->inIo) {
            m_impl->inFd = fd;
            ok = true;
        } else {
            close(fd);
        }
    }
    pw_thread_loop_unlock(m_impl->loop);
    return ok;
}

void AudioEngine::detachFd(AudioDirection dir) {
    if (!m_impl || !m_impl->loop) return;
    pw_thread_loop_lock(m_impl->loop);
    if (dir == AudioDirection::Output) m_impl->detachOutLocked(false);
    else m_impl->detachInLocked(false);
    pw_thread_loop_unlock(m_impl->loop);
}

bool AudioEngine::isStreaming(AudioDirection dir) const {
    if (!m_impl) return false;
    return dir == AudioDirection::Output ? m_impl->outStreaming.load() : m_impl->inStreaming.load();
}

} // namespace anland

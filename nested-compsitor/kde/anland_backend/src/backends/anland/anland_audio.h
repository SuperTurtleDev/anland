// anland_audio.h — PipeWire audio engine bridged to awl_audio_protocol_v1.
//
// Owns a persistent PipeWire thread-loop with two virtual devices:
//   - anland-speaker (Audio/Sink)   -> writes raw PCM to the output SOCK_STREAM fd
//   - anland-mic     (Audio/Source) <- reads raw PCM from the input SOCK_STREAM fd
//
// No Qt or Wayland dependencies: the KWin backend drives stream creation/teardown
// on its Wayland dispatch thread in response to onStreamDemandChanged /
// onStreamDisconnected callbacks.
#pragma once

#include "wayland/anland_wayland.h"

#include <cstdint>
#include <functional>
#include <memory>
#include <vector>

namespace anland {

uint32_t audioFormatBytes(uint32_t format);
uint32_t audioChannelCount(uint32_t channelMask);

// Choose the best Android device and one of its published PCM specs.
// Never synthesizes an unpublished combination.
bool selectAudioTarget(const std::vector<AudioDevice> &devices,
                       AudioDirection dir,
                       uint32_t *outDeviceId,
                       AudioSpec *outSpec);

class AudioEngine {
public:
    AudioEngine();
    ~AudioEngine();
    AudioEngine(const AudioEngine &) = delete;
    AudioEngine &operator=(const AudioEngine &) = delete;

    // Start the PipeWire thread-loop and register virtual devices. Idempotent.
    bool start();
    void stop();
    bool started() const;

    // Update the advertised PipeWire format in-place (keeps nodes alive).
    void configureFormat(AudioDirection dir, const AudioSpec &spec);

    // Take ownership of a ready SOCK_STREAM PCM fd (non-blocking).
    // For Input streams, installs the SPA_IO_IN reader before returning true so
    // the caller can safely invoke start_stream() immediately afterwards.
    bool attachFd(AudioDirection dir, int fd, const AudioSpec &spec);

    // Detach and close the socket fd for dir (output drops PCM, input emits silence).
    void detachFd(AudioDirection dir);

    bool isStreaming(AudioDirection dir) const;

    // Invoked on the PipeWire loop thread. Callers must marshal to the Wayland thread.
    std::function<void(AudioDirection dir, bool streaming)> onStreamDemandChanged;
    std::function<void(AudioDirection dir)> onStreamDisconnected;

    struct Impl;

private:
    std::unique_ptr<Impl> m_impl;
};

} // namespace anland

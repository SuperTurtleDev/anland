#pragma once

#include <aquamarine/backend/Backend.hpp>
#include <aquamarine/output/Output.hpp>
#include <map>
#include <set>
#include <string>
#include <sys/types.h>
#include <vector>

struct anland_device_input;
struct anland_tablet_sample;

namespace Aquamarine {
    class CAnlandAllocator;
    class CAnlandOutput;
    class CAnlandPointer;
    class CAnlandKeyboard;
    class CAnlandTouch;
    class CAnlandTablet;
    class CAnlandTabletTool;

    // Owns the primary desktop output and independent direct Anland outputs.
    class CAnlandBackend : public IBackendImplementation {
      public:
        explicit CAnlandBackend(Hyprutils::Memory::CSharedPointer<CBackend> backend);
        ~CAnlandBackend() override;
        eBackendType type() override;
        bool start() override;
        std::vector<Hyprutils::Memory::CSharedPointer<SPollFD>> pollFDs() override;
        int drmFD() override;
        int drmRenderNodeFD() override;
        bool dispatchEvents() override;
        uint32_t capabilities() override;
        void onReady() override;
        std::vector<SDRMFormat> getRenderFormats() override;
        std::vector<SDRMFormat> getCursorFormats() override;
        bool createOutput(const std::string& name = "") override;
        Hyprutils::Memory::CSharedPointer<IAllocator> preferredAllocator() override;
        std::vector<Hyprutils::Memory::CSharedPointer<IAllocator>> getAllocators() override;
        Hyprutils::Memory::CWeakPointer<IBackendImplementation> getPrimary() override;
        bool inFallback() const;
        bool (*queueTextKey)(uint32_t, bool, uint32_t) = nullptr;
        void (*onInputReset)() = nullptr;
        void cancelTextQueuedKeys();
        void deliverTextQueuedKey(uint32_t key, bool pressed, uint32_t time);
        size_t renderBufferCount(const IOutput* output) const;
        bool hdrEnabled(const IOutput* output) const;
        float hdrSdrWhiteNits(const IOutput* output) const;
        float hdrContentGain(const IOutput* output) const;
        static std::string inputOutput(const ITouch* device);
        static std::string inputOutput(const ITablet* device);
        static float hdrPeakNits();
        bool sendClipboardToConsumer(const std::string& text);
        void updateMouseCapture(bool active);
        bool (*queryMouseCapture)() = nullptr;
        void updateActiveScheduling(pid_t pid);
        void resendScheduling();
        // Called on AQ's dispatch thread. Ignore failures belonging to old images.
        // Transport teardown is deferred to service(), never reentered from rendering.
        bool notifyRenderImportFailure(IOutput* output, Hyprutils::Memory::CSharedPointer<IBuffer> buffer);
        void (*onClipboardFromConsumer)(const char*, size_t, void*) = nullptr;
        void* m_clipboardFromConsumerUserdata = nullptr;
        void (*onTextFromConsumer)(const char*, size_t, void*) = nullptr;
        void* m_textFromConsumerUserdata = nullptr;
        Hyprutils::Memory::CWeakPointer<CAnlandBackend> self;

      private:
        friend class CAnlandOutput;
        friend class CAnlandAllocator;
        const CAnlandOutput* findOutput(const IOutput* output) const;
        void service();
        void dispatchScene(CAnlandOutput& output);
        void publishOutput(CAnlandOutput& output);
        void handleDisplayEvent(const anland_device_input& event);
        void handleDisplayResources(const anland_device_input& event, const int* fds, int count);
        void removeSecondary(uint32_t id);
        void onInputReadable(CAnlandOutput& output);
        void resetInput(CAnlandOutput& output);
        void tabletFrame(CAnlandOutput& output, const anland_tablet_sample& previous, const anland_tablet_sample& sample);
        bool heldByOtherOutput(const CAnlandOutput& output, uint32_t code, std::set<uint32_t> CAnlandOutput::*held) const;
        void deliverKey(CAnlandOutput& output, uint32_t key, bool pressed, uint32_t time);
        void syncWatchers();
        void loseSession();
        void syncMouseCapture();
        bool effectiveMouseCapture() const;
        Hyprutils::Memory::CWeakPointer<CBackend> m_backend;
        Hyprutils::Memory::CSharedPointer<CAnlandOutput> m_output;
        std::map<uint32_t, Hyprutils::Memory::CSharedPointer<CAnlandOutput>> m_secondary;
        Hyprutils::Memory::CSharedPointer<CAnlandPointer> m_pointer;
        Hyprutils::Memory::CSharedPointer<CAnlandKeyboard> m_keyboard;
        std::vector<Hyprutils::Memory::CSharedPointer<SPollFD>> m_watchers;
        Hyprutils::Memory::CSharedPointer<std::function<void()>> m_readyIdle;

        int m_renderFD = -1, m_timerFD = -1;
        bool m_ready = false, m_capture = false, m_servicing = false, m_watchersDirty = false;
        bool m_captureKnown = false, m_captureSent = false;
        pid_t m_activeSchedPid = 0;
        uint32_t m_displaySerial = 0;
    };
}

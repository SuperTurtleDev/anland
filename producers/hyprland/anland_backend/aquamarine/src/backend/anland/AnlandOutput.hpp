#pragma once
#include "AnlandAllocator.hpp"
#include "AnlandInput.hpp"
#include <chrono>
#include <map>

namespace Aquamarine {
    class CAnlandOutput : public IOutput {
      public:
        CAnlandOutput(Hyprutils::Memory::CWeakPointer<CAnlandBackend> backend, uint32_t connector);
        ~CAnlandOutput() override;
        bool commit() override;
        bool test() override;
        Hyprutils::Memory::CSharedPointer<IBackendImplementation> getBackend() override;
        std::vector<SDRMFormat> getRenderFormats() override;
        bool pendingPageFlip() override { return m_commitID != 0; }
        bool pendingIdleFrame() override { return m_rendering; }
        void scheduleFrame(scheduleFrameReason reason = AQ_SCHEDULE_UNKNOWN) override;
        bool destroy() override;
      private:
        friend class CAnlandBackend;
        friend class CAnlandAllocator;
        bool attach(anland_de_backend* transport);
        void detach();
        void onEvent(const anland_scene_event_t& event);
        void updateMode(bool forceNotification = false);
        bool resetForSession();
        void retryReleases();
        std::vector<int> releaseFDs() const;
        bool hdrEnabled() const;
        void cancelFrame();
        Hyprutils::Memory::CWeakPointer<CAnlandOutput> m_self;
        Hyprutils::Memory::CWeakPointer<CAnlandBackend> m_backend;
        Hyprutils::Memory::CSharedPointer<CAnlandAllocator> m_allocator;
        Hyprutils::Memory::CSharedPointer<CAnlandTouch> m_touch;
        Hyprutils::Memory::CSharedPointer<CAnlandTablet> m_tablet;
        anland_de_backend* m_public = nullptr;
        anland_de_target_t m_renderTarget = {};
        bool m_rendering = false, m_repaint = true, m_lost = false, m_published = false, m_retired = false;
        uint32_t m_width = 0, m_height = 0, m_refresh = 60000;
        uint32_t m_connector, m_displayId = 0, m_serial = 0, m_announcedFormat = 0;
        uint16_t m_announcement = 0;
        uint64_t m_generation = 0;
        anland_device_input_t m_pendingInput = {};
        std::string m_payload;
        std::chrono::steady_clock::time_point m_payloadDeadline, m_connectDeadline;
        std::set<uint32_t> m_keys, m_buttons;
        std::set<int32_t> m_touches;
        uint64_t m_layer = 0, m_commitID = 0;
        uint32_t m_sequence = 0;
        std::map<uint64_t, Hyprutils::Memory::CSharedPointer<CAnlandBuffer>> m_pinned;
        void applyEnabled(bool value);
        bool targetAvailable(const anland_de_target_t& target) const;
        struct SRelease {
            int fd;
            Hyprutils::Memory::CSharedPointer<CAnlandBuffer> buffer;
            std::chrono::steady_clock::time_point deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
            bool failed = false;
        };
        // A failed sync object cannot prove completion. Keep its buffer quarantined
        // until output teardown and fail closed; reconnect must not reuse it.
        bool m_releaseFault = false;
        std::vector<SRelease> m_releases;
        Hyprutils::Memory::CSharedPointer<std::function<void()>> m_idle;
    };
}

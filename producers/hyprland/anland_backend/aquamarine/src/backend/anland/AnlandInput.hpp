#pragma once
#include <aquamarine/input/Input.hpp>
#include <string>
#include <map>
#include "anland_tablet.h"
namespace Aquamarine {
    class CAnlandPointer : public IPointer {
      public:
        const std::string& getName() override { return m_name; }
      private:
        std::string m_name = "anland-pointer";
    };
    class CAnlandKeyboard : public IKeyboard {
      public:
        const std::string& getName() override { return m_name; }
      private:
        std::string m_name = "anland-keyboard";
    };
    class CAnlandTouch : public ITouch {
      public:
        CAnlandTouch(const std::string& output, uint32_t connector)
            : outputName(output), m_name(connector == 1 ? "anland-touch" : "anland-touch-" + std::to_string(connector)) {}
        const std::string& getName() override { return m_name; }
        const std::string outputName;
      private:
        std::string m_name;
    };

    class CAnlandTabletTool;
    class CAnlandTablet : public ITablet {
      public:
        CAnlandTablet(const std::string& output, uint32_t connector)
            : outputName(output), m_name(connector == 1 ? "anland-tablet" : "anland-tablet-" + std::to_string(connector)) {}
        const std::string& getName() override { return m_name; }
        const std::string outputName;
        anland_tablet state{};
        std::map<uint32_t, Hyprutils::Memory::CSharedPointer<CAnlandTabletTool>> tools;
      private:
        std::string m_name;
    };
    class CAnlandTabletTool : public ITabletTool {
      public:
        const std::string& getName() override { return m_name; }
      private:
        std::string m_name = "anland-pen";
    };

}

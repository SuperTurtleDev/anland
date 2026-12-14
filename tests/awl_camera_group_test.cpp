#include "awl_camera_group.hpp"
#include <cassert>
#include <string>

static std::string events;
struct Device {
    char name;
    int failures;
    bool active = false;
    void suspend() { active = false; events += 's'; events += name; }
    void openDevice(int) { events += 'o'; events += name; }
    void configure() {
        events += 'c'; events += name;
        if (failures > 0) { --failures; throw 5; }
    }
    void launch() { active = true; events += 'l'; events += name; }
    void stop(int reason) { assert(reason == 2); active = false; events += 'e'; events += name; }
};

int main() {
    Device a{'A',0}, b{'B',0}, c{'C',1};
    awl_camera_add(0, {}, &a);
    assert(events == "oAcAlA");
    events.clear();
    awl_camera_add(0, {&a}, &b);
    assert(events == "sAoAoBcAcBlAlB");
    events.clear();
    try { awl_camera_add(0, {&a,&b}, &c); assert(false); }
    catch (int status) { assert(status == 5); }
    assert(a.active && b.active && !c.active);
    assert(events == "sAsBoAoBoCcAcBcCsAsBsCoAoBcAcBlAlB");
    events.clear();
    a.failures = 2;
    try { awl_camera_add(0, {&a,&b}, &c); assert(false); }
    catch (int status) { assert(status == 5); }
    assert(!a.active && !b.active && !c.active);
    assert(events == "sAsBoAoBoCcAsAsBsCoAoBcAeAeB");
}

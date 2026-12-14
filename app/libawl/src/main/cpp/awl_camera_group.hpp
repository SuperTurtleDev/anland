#pragma once
#include <vector>

// Camera2 requires all devices to be open before configuring the first session.
// The caller serializes requests, so quiesced streams retain their poll fd.
template<class Stream, class Manager>
void awl_camera_add(Manager manager, std::vector<Stream*> group, Stream *candidate) {
    auto start = [&] {
        for (auto *s : group) s->openDevice(manager);
        for (auto *s : group) s->configure();
        for (auto *s : group) s->launch();
    };
    group.push_back(candidate);
    for (auto *s : group) if (s != candidate) s->suspend();
    try {
        start();
    } catch (...) {
        for (auto *s : group) s->suspend();
        group.pop_back();
        try { start(); }
        catch (...) { for (auto *s : group) s->stop(2); }
        throw;
    }
}

#include "internal.h"
#ifdef HAVE_ANLAND
#include <stdio.h>

static void remove_consumer_sources(struct anland_output *output) {
    if (output->data_source) wl_event_source_remove(output->data_source);
    if (output->ready_source) wl_event_source_remove(output->ready_source);
    if (output->fence_source) wl_event_source_remove(output->fence_source);
    output->data_source = output->ready_source = output->fence_source = NULL;
}

/* Detach borrowed descriptors before the transport closes them. The owner
 * drains scene events and removes outputs after the current callback returns. */
static void producer_pre_release(void *data) {
    struct anland_output *output = data;
    struct anland_backend *backend = output->backend;
    output->session_lost = true;
    remove_consumer_sources(output);
    mango_private_clear_input_payload(output);
    if (output->frame_timer) wl_event_source_timer_update(output->frame_timer, 0);
    if (output->pump_timer) wl_event_source_timer_update(output->pump_timer, 0);
    if (output->lifecycle_timer && !backend->destroying)
        wl_event_source_timer_update(output->lifecycle_timer, output->id ? 1 : RECONNECT_MS);
    if (output->id) return;

    mango_private_cancel_clipboard_read(backend);
    mango_private_clear_clipboard_writes(backend);
    mango_private_clear_output_messages(backend);
    mango_anland_text_reset(backend->text);
    anland_audio_set_fd(-1);
    anland_camera_clear();
    backend->capture_mouse_known = false;
}

void mango_private_drop_session(struct anland_output *output) {
    producer_pre_release(output);
    /* A secondary may lose its session from inside wlr_output_commit_state().
     * Its timer destroys the output only after that stack has unwound. */
    if (output->id) return;
    struct anland_output *other;
    wl_list_for_each(other, &output->backend->outputs, link) {
        if (other->id && !other->session_lost) producer_pre_release(other);
    }
    anland_de_backend_drop_session(output->de);
    mango_private_dispatch_scene(output);
    mango_private_reset_input(output);
    mango_private_drop_buffers(output);
}

void mango_private_arm_frame(struct anland_output *output) {
    if (!output->backend->destroying && !output->session_lost && output->frame_timer)
        wl_event_source_timer_update(output->frame_timer, 1);
}

static int frame_tick(void *data) {
    struct anland_output *output = data;
    anland_de_target_t target;
    if (output->backend->destroying || output->session_lost || !output->swapchain ||
        anland_de_backend_get_writable_target(output->de, &target) != 0 ||
        target.generation != output->generation || target.count != output->buffer_count ||
        target.index >= target.count || output->active_commit ||
        output->buffers[target.index]->submitted) return 0;
    /* Includes static desktops: each requested target needs rendered content. */
    wlr_output_update_needs_frame(&output->base);
    wlr_output_send_frame(&output->base);
    return 0;
}

void mango_private_retry_pump(struct anland_output *output) {
    if (!output->backend->destroying && !output->session_lost && output->pump_timer)
        wl_event_source_timer_update(output->pump_timer, 1);
}

static int pump_tick(void *data) {
    return mango_private_handle_ready(-1, 0, data);
}

static void poll_partial_input(struct anland_output *output) {
    if (output->device && !output->session_lost && (output->input_payload ||
            output->input_resource.resource.fdnum ||
            anland_device_input_header_pending(output->device)))
        mango_private_handle_input(-1, 0, output);
}

static int controls_tick(void *data) {
    struct anland_backend *backend = data;
    if (backend->destroying) return 0;
    /* Only the primary stream can add or remove entries from this list. */
    poll_partial_input(&backend->primary);
    struct anland_output *output;
    wl_list_for_each(output, &backend->outputs, link)
        if (output->id) poll_partial_input(output);
    mango_private_sync_scheduling(backend, false);
    mango_private_sync_consumer_var(backend, false);
    wl_event_source_timer_update(backend->controls_timer, 16);
    return 0;
}

static bool attach_consumer_sources(struct anland_output *output) {
    struct wl_event_loop *loop = output->backend->loop;
    int data_fd = anland_device_data_fd(output->device);
    int flags = fcntl(data_fd, F_GETFL);
    if (flags < 0 || fcntl(data_fd, F_SETFL, flags | O_NONBLOCK) < 0) return false;
    output->data_source = wl_event_loop_add_fd(loop, data_fd, WL_EVENT_READABLE,
        mango_private_handle_input, output);
    output->ready_source = wl_event_loop_add_fd(loop, anland_device_buffer_ready_fd(output->device),
        output->id ? 0 : WL_EVENT_READABLE, mango_private_handle_ready, output);
    if (output->id) {
        /* Only hangup and error are needed on this producer-to-consumer fd. */
        output->fence_source = wl_event_loop_add_fd(loop, anland_device_direct_fence_fd(output->device),
            0, mango_private_handle_ready, output);
    }
    return output->data_source && output->ready_source &&
        (!output->id || output->fence_source);
}

static bool attach_presentation_sources(struct anland_output *output) {
    struct wl_event_loop *loop = output->backend->loop;
    output->device = anland_de_backend_device(output->de);
    const anland_layer_desc_t layer = {
        .kind = ANLAND_LAYER_NORMAL, .name = "Mango complete desktop",
        .opacity = 1, .visible = true,
    };
    if (anland_de_backend_add_window_desc(output->de, 1, &layer,
            &output->output_layer) != 0) return false;
    output->frame_timer = wl_event_loop_add_timer(loop, frame_tick, output);
    output->pump_timer = wl_event_loop_add_timer(loop, pump_tick, output);
    output->scene_source = wl_event_loop_add_fd(loop,
        anland_scene_event_fd(anland_de_backend_scene(output->de)), WL_EVENT_READABLE,
        mango_private_handle_scene, output);
    if (!output->frame_timer || !output->pump_timer || !output->scene_source) return false;
    anland_device_set_pre_release_cb(output->device, producer_pre_release, output);
    return true;
}

static void init_output(struct anland_output *output) {
    struct anland_backend *backend = output->backend;
    struct wlr_output_state state;
    wlr_output_state_init(&state);
    if (output->mode.width && output->mode.height)
        wlr_output_state_set_custom_mode(&state, output->mode.width,
            output->mode.height, output->mode.refresh);
    if (output->id) wlr_output_state_set_enabled(&state, true);
    wlr_output_init(&output->base, &backend->base, &mango_private_output_impl,
        backend->loop, &state);
    wlr_output_state_finish(&state);
    char name[32];
    snprintf(name, sizeof(name), "ANLAND-%" PRIu32, output->connector);
    wlr_output_set_name(&output->base, name);
    wlr_output_set_description(&output->base, "Anland 5 display");
    wlr_pointer_init(&output->pointer, &mango_private_pointer_impl, "Anland pointer");
    wlr_touch_init(&output->touch, &mango_private_touch_impl, "Anland touch");
    wlr_tablet_init(&output->tablet, &mango_private_tablet_impl, "Anland tablet");
    output->initialized = true;
}

static void announce_devices(struct anland_output *output) {
    if (output->announced) return;
    struct anland_backend *backend = output->backend;
    output->announced = true;
    wl_signal_emit_mutable(&backend->base.events.new_output, &output->base);
    if (!output->id)
        wl_signal_emit_mutable(&backend->base.events.new_input, &backend->keyboard.base);
    wl_signal_emit_mutable(&backend->base.events.new_input, &output->pointer.base);
    wl_signal_emit_mutable(&backend->base.events.new_input, &output->touch.base);
    wl_signal_emit_mutable(&backend->base.events.new_input, &output->tablet.base);
    mango_private_replay_tablets(output);
}

void mango_private_cleanup_output(struct anland_output *output) {
    output->session_lost = true;
    remove_consumer_sources(output);
    if (output->lifecycle_timer) wl_event_source_remove(output->lifecycle_timer);
    if (output->scene_source) wl_event_source_remove(output->scene_source);
    if (output->frame_timer) wl_event_source_remove(output->frame_timer);
    if (output->pump_timer) wl_event_source_remove(output->pump_timer);
    output->lifecycle_timer = output->scene_source = NULL;
    output->frame_timer = output->pump_timer = NULL;
    mango_private_clear_input_payload(output);
    if (output->device) anland_device_set_pre_release_cb(output->device, NULL, NULL);
    if (output->de) {
        anland_de_backend_drop_session(output->de);
        mango_private_dispatch_scene(output);
    }
    mango_private_reset_input(output);
    mango_private_drop_buffers(output);
    if (output->initialized) {
        wlr_pointer_finish(&output->pointer);
        wlr_touch_finish(&output->touch);
        wlr_tablet_finish(&output->tablet);
        output->initialized = false;
    }
    anland_de_backend_destroy(output->de);
    output->device = NULL;
    output->de = NULL;
    wl_list_remove(&output->link);
    wl_list_init(&output->link);
}

static void destroy_output(struct anland_output *output) {
    if (output->initialized)
        wlr_output_destroy(&output->base);
    else {
        mango_private_cleanup_output(output);
        if (output->id) free(output);
    }
}

static struct anland_output *find_secondary(struct anland_backend *backend, uint32_t id) {
    struct anland_output *output;
    wl_list_for_each(output, &backend->outputs, link) {
        if (output->id == id) return output;
    }
    return NULL;
}

static uint32_t next_connector(struct anland_backend *backend) {
    /* Each connector owns INPUT_PRESSED_MAX signed wl_touch IDs. */
    for (uint32_t connector = 2; connector <= INT32_MAX / INPUT_PRESSED_MAX; ++connector) {
        struct anland_output *output;
        bool used = false;
        wl_list_for_each(output, &backend->outputs, link) {
            used |= output->connector == connector;
        }
        if (!used) return connector;
    }
    return 0;
}

static int secondary_timeout(void *data) {
    struct anland_output *output = data;
    destroy_output(output);
    return 0;
}

void mango_private_handle_display_event(struct anland_backend *backend,
        const anland_device_input_t *event) {
    const typeof(event->display_event) *display = &event->display_event;
    if (!display->id) return;
    struct anland_output *output = find_secondary(backend, display->id);
    switch (display->action) {
    case ANLAND_DEVICE_DISPLAY_EVENT_REMOVE:
        if (output && output->announcement == display->announcement) destroy_output(output);
        return;
    case ANLAND_DEVICE_DISPLAY_EVENT_UPDATE:
        if (output && !output->session_lost && output->announcement == display->announcement)
            mango_private_set_refresh(output, display->refresh_mhz);
        return;
    case ANLAND_DEVICE_DISPLAY_EVENT_ADD:
        break;
    default:
        return;
    }
    /* SceneFX can compose into the consumer's 8-bit SDR buffers. */
    bool sdr_format = display->format == 1 || display->format == 2 || display->format == 5;
    if (!display->width || !display->height || !sdr_format ||
        display->refresh_mhz > INT32_MAX) return;
    if (output && !output->session_lost && output->announcement == display->announcement) return;
    if (output) destroy_output(output);

    uint32_t connector = next_connector(backend);
    if (!connector) return;
    output = calloc(1, sizeof(*output));
    if (!output) return;
    output->backend = backend;
    output->id = display->id;
    if (++backend->display_serial == 0) ++backend->display_serial;
    output->serial = backend->display_serial;
    output->connector = connector;
    output->announcement = display->announcement;
    output->mode = (struct screen_info) {
        display->width, display->height, display->format, display->refresh_mhz,
    };
    wl_list_insert(backend->outputs.prev, &output->link);
    output->lifecycle_timer = wl_event_loop_add_timer(backend->loop, secondary_timeout, output);
    if (!output->lifecycle_timer) {
        destroy_output(output);
        return;
    }
    wl_event_source_timer_update(output->lifecycle_timer, DISPLAY_HANDSHAKE_MS);
    const uint32_t args[] = {output->id, output->serial, display->announcement};
    if (anland_device_request_resources(backend->primary.device,
            ANLAND_DEVICE_SERVICE_DISPLAY, args) != 0)
        mango_private_drop_session(&backend->primary);
}

/* The data fd can start receiving the pool before the first ready eventfd
 * notification. Keep both watchers while the partial handshake completes. */
bool mango_private_activate_secondary(struct anland_output *output) {
    if (output->session_lost) return false;
    int rc;
    if (anland_device_is_connected(output->device))
        rc = anland_de_backend_pump(output->de, 0);
    else
        rc = anland_de_backend_reconnect(output->de);
    mango_private_dispatch_scene(output);
    if (output->session_lost) return false;
    if (!anland_device_is_connected(output->device)) {
        if (anland_device_data_fd(output->device) < 0) mango_private_drop_session(output);
        return false;
    }
    if (wl_event_source_fd_update(output->ready_source, WL_EVENT_READABLE) != 0) {
        mango_private_drop_session(output);
        return false;
    }
    if (rc != 0) {
        mango_private_retry_pump(output);
        return true;
    }
    anland_de_target_t target;
    if (anland_de_backend_get_writable_target(output->de, &target) != 0) return true;
    if (!mango_private_import_buffers(output)) {
        mango_private_drop_session(output);
        return false;
    }
    wl_event_source_timer_update(output->lifecycle_timer, 0);
    init_output(output);
    announce_devices(output);
    mango_private_arm_frame(output);
    wlr_log(WLR_INFO, "anland: external output %s connected", output->base.name);
    return !output->session_lost;
}

void mango_private_handle_display_resource(struct anland_backend *backend,
        const anland_device_input_t *event, int *fds, int count) {
    struct anland_output *output = event->resource.id ?
        find_secondary(backend, event->resource.id) : NULL;
    if (!output || output->serial != event->resource.serial || output->session_lost ||
            output->de || event->type != ANLAND_DEVICE_IN_RESOURCE ||
            count != ANLAND_DEVICE_DISPLAY_DIRECT_FDS) {
        for (int i = 0; i < count; ++i) close(fds[i]);
        if (output && output->serial == event->resource.serial &&
                (!output->de || event->type == ANLAND_DEVICE_IN_RESOURCE_INVALID))
            destroy_output(output);
        return;
    }

    char name[32];
    snprintf(name, sizeof(name), "ANLAND-%" PRIu32, output->connector);
    output->de = anland_de_backend_create_from_fds(fds, &output->mode, name);
    if (!output->de || !attach_presentation_sources(output) ||
            !attach_consumer_sources(output)) {
        destroy_output(output);
        return;
    }
    mango_private_activate_secondary(output);
}

static int reconnect(void *data) {
    struct anland_output *output = data;
    struct anland_backend *backend = output->backend;
    if (backend->destroying) return 0;
    if (!output->session_lost && anland_device_is_connected(output->device)) return 0;
    /* Retire any imported session once. Reconnect preserves partial replies
     * and borrowed fds for the next timer invocation. */
    if (!output->session_lost || output->swapchain)
        mango_private_drop_session(output);
    if (!anland_device_is_daemon_alive(output->device) &&
        anland_de_backend_reopen(output->de, backend->socket_path) != 0) goto retry;
    if (anland_de_backend_reconnect(output->de) != 0) {
        mango_private_dispatch_scene(output);
        goto retry;
    }
    mango_private_dispatch_scene(output);
    anland_device_output_t info;
    if (anland_de_backend_get_output(output->de, &info) != 0) goto unusable;
    output->mode = (struct screen_info) {info.width, info.height, info.format, info.refresh_mhz};
    if (!output->ready_source && !attach_consumer_sources(output)) goto unusable;
    anland_de_target_t target;
    if (anland_de_backend_get_writable_target(output->de, &target) != 0) goto retry;
    if (!mango_private_import_buffers(output)) goto unusable;

    output->session_lost = false;
    anland_audio_set_fd(anland_device_audio_fd(output->device));
    mango_private_sync_scheduling(backend, true);
    mango_private_sync_consumer_var(backend, true);
    if (backend->camera_started && anland_device_request_resources(output->device,
            ANLAND_DEVICE_SERVICE_CAMERA, NULL) != 0)
        goto unusable;
    if (output->session_lost || !anland_device_is_connected(output->device)) goto unusable;
    struct wlr_output_state state;
    wlr_output_state_init(&state);
    wlr_output_state_set_custom_mode(&state, info.width, info.height, info.refresh_mhz);
    if (output->announced)
        wlr_output_send_request_state(&output->base, &state);
    else {
        /* Deferred discovery starts disabled. Commit the first mode and
         * enable together before Mango initializes its renderer. */
        wlr_output_state_set_enabled(&state, true);
        if (!wlr_output_commit_state(&output->base, &state)) {
            wlr_output_state_finish(&state);
            goto unusable;
        }
    }
    wlr_output_state_finish(&state);
    announce_devices(output);
    if (anland_device_set_consumer_var(output->device, ANLAND_DEVICE_VAR_EXTENDED_DISPLAY,
            ANLAND_DEVICE_EXTENDED_DISPLAY_AVAILABLE) != 0) goto unusable;
    mango_private_arm_frame(output);
    return 0;
unusable:
    mango_private_drop_session(output);
retry:
    wl_event_source_timer_update(output->lifecycle_timer, RECONNECT_MS);
    return 0;
}

static bool backend_start(struct wlr_backend *base) {
    struct anland_backend *backend = wl_container_of(base, backend, base);
    if (anland_audio_start() == 0) backend->audio_started = true;
    if (anland_camera_start() == 0)
        backend->camera_started = true;
    else
        wlr_log(WLR_ERROR, "anland: failed to start camera engine");
    if (server.seat && !backend->selection_listener_set) {
        backend->selection_listener.notify = mango_private_handle_seat_set_selection;
        wl_signal_add(&server.seat->events.set_selection, &backend->selection_listener);
        backend->selection_listener_set = true;
    }
    if (server.seat && !backend->focus_listener_set) {
        backend->focus_change.notify = mango_private_handle_focus_change;
        wl_signal_add(&server.seat->keyboard_state.events.focus_change, &backend->focus_change);
        backend->focus_listener_set = true;
    }
    if (!backend->text) {
        backend->text = mango_anland_text_create(backend->loop, server.seat);
        if (!backend->text) return false;
        mango_anland_text_set_ime_grab(backend->text, backend->ime_grabbed);
    }
    wl_event_source_timer_update(backend->controls_timer, 16);
    reconnect(&backend->primary);
    return true;
}

static void backend_destroy(struct wlr_backend *base) {
    struct anland_backend *backend = wl_container_of(base, backend, base);
    backend->destroying = true;
    if (backend->selection_listener_set) wl_list_remove(&backend->selection_listener.link);
    if (backend->focus_listener_set) wl_list_remove(&backend->focus_change.link);
    if (backend->controls_timer) wl_event_source_remove(backend->controls_timer);
    if (backend->primary.de) mango_private_drop_session(&backend->primary);
    struct anland_output *output, *next;
    wl_list_for_each_reverse_safe(output, next, &backend->outputs, link)
        destroy_output(output);
    mango_anland_text_destroy(backend->text);
    if (backend->audio_started) anland_audio_stop();
    if (backend->camera_started) anland_camera_stop();
    if (backend->drm_fd >= 0) close(backend->drm_fd);
    wlr_keyboard_finish(&backend->keyboard);
    wlr_backend_finish(base);
    free(backend->socket_path);
    free(backend);
}

static int backend_get_drm_fd(struct wlr_backend *base) {
    struct anland_backend *backend = wl_container_of(base, backend, base);
    return backend->drm_fd;
}

static const struct wlr_backend_impl backend_impl = {
    .start = backend_start, .destroy = backend_destroy, .get_drm_fd = backend_get_drm_fd,
};

void mango_anland_set_ime_grab(struct wlr_backend *base, bool grabbed) {
    if (!base || base->impl != &backend_impl) return;
    struct anland_backend *backend = wl_container_of(base, backend, base);
    backend->ime_grabbed = grabbed;
    mango_anland_text_set_ime_grab(backend->text, grabbed);
}

struct wlr_backend *mango_anland_backend_create(struct wl_event_loop *loop,
        const char *socket_path) {
    struct anland_backend *backend = calloc(1, sizeof(*backend));
    if (!backend) return NULL;
    backend->socket_path = strdup(socket_path ? socket_path : "");
    if (!backend->socket_path) {
        free(backend);
        return NULL;
    }
    backend->loop = loop;
    backend->drm_fd = -1;
    wl_list_init(&backend->clipboard_writes);
    wl_list_init(&backend->outputs);
    const char *drm_path = getenv("ANLAND_DRM_DEVICE");
    if (!drm_path || !*drm_path) drm_path = getenv("WLR_RENDER_DRM_DEVICE");
    if (drm_path && *drm_path) {
        backend->drm_fd = open(drm_path, O_RDWR | O_CLOEXEC);
        if (backend->drm_fd < 0) {
            wlr_log_errno(WLR_ERROR, "anland: cannot open DRM device %s", drm_path);
            goto fail;
        }
    }
    const anland_de_backend_config_t config = {
        .present = {.endpoint = socket_path, .defer_connector = true}, .name = "mango",
    };
    struct anland_output *output = &backend->primary;
    output->de = anland_de_backend_create(&config);
    if (!output->de) {
        wlr_log_errno(WLR_ERROR, "anland: shared device handshake failed at %s", backend->socket_path);
        goto fail;
    }
    output->backend = backend;
    output->connector = 1;
    output->session_lost = true;
    wl_list_insert(&backend->outputs, &output->link);
    wlr_backend_init(&backend->base, &backend_impl);
    backend->base.buffer_caps = WLR_BUFFER_CAP_DMABUF;
    wlr_keyboard_init(&backend->keyboard, &mango_private_keyboard_impl, "Anland keyboard");
    output->lifecycle_timer = wl_event_loop_add_timer(loop, reconnect, output);
    backend->controls_timer = wl_event_loop_add_timer(loop, controls_tick, backend);
    if (!output->lifecycle_timer || !backend->controls_timer ||
            !attach_presentation_sources(output)) goto fail_initialized;
    anland_device_output_t info;
    if (anland_device_get_outputs(output->device, &info, 1) != 1) goto fail_initialized;
    output->mode = (struct screen_info) {info.width, info.height, info.format, info.refresh_mhz};
    init_output(output);
    return &backend->base;
fail_initialized:
    backend_destroy(&backend->base);
    return NULL;
fail:
    if (backend->drm_fd >= 0) close(backend->drm_fd);
    free(backend->socket_path);
    free(backend);
    return NULL;
}
#endif

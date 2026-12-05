#include "internal.h"
#ifdef HAVE_ANLAND
#include <math.h>

const struct wlr_keyboard_impl mango_private_keyboard_impl = {.name = "anland-keyboard"};
const struct wlr_pointer_impl mango_private_pointer_impl = {.name = "anland-pointer"};
const struct wlr_touch_impl mango_private_touch_impl = {.name = "anland-touch"};
const struct wlr_tablet_impl mango_private_tablet_impl = {.name = "anland-tablet"};
bool mango_anland_tablet_is(struct wlr_tablet *tablet) {
    return tablet && tablet->impl == &mango_private_tablet_impl;
}

uint32_t mango_private_now_msec(void) {
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint32_t)(ts.tv_sec * 1000ULL + ts.tv_nsec / 1000000ULL);
}
static double normalized(float value, uint32_t extent) {
	if (extent == 0 || isnan(value) || value <= 0) return 0;
	if (value >= extent) return (double)(extent - 1) / extent;
	return value / extent;
}
static void emit_pointer_frame(struct anland_output *output) {
	wl_signal_emit_mutable(&output->pointer.events.frame, &output->pointer);
}
static void emit_tablet_frame(struct anland_output *output,
        const anland_tablet_sample *previous, const anland_tablet_sample *sample) {
    struct wlr_tablet_tool *tool = NULL;
    unsigned index;
    for (index = 0; index < ANLAND_TABLET_MAX_TOOLS; ++index)
        if (output->tablet_tool_ids[index] == sample->tool_id) { tool = &output->tablet_tools[index]; break; }
    if (!tool) for (index = 0; index < ANLAND_TABLET_MAX_TOOLS; ++index) {
        if (!output->tablet_tool_ids[index]) {
            tool = &output->tablet_tools[index];
            output->tablet_tool_ids[index] = sample->tool_id;
            tool->type = sample->tool_type == TABLET_TOOL_ERASER ? WLR_TABLET_TOOL_TYPE_ERASER : WLR_TABLET_TOOL_TYPE_PEN;
            tool->hardware_serial = ((uint64_t)sample->device_id << 32) | sample->tool_id;
            tool->pressure = sample->capabilities & TABLET_CAP_PRESSURE;
            tool->tilt = sample->capabilities & TABLET_CAP_TILT;
            tool->distance = sample->capabilities & TABLET_CAP_DISTANCE;
            wl_signal_init(&tool->events.destroy);
            break;
        }
    }
    if (!tool) return;
    bool in = sample->flags & TABLET_FLAG_PROXIMITY, was_in = previous->flags & TABLET_FLAG_PROXIMITY;
    bool down = sample->flags & TABLET_FLAG_TIP_DOWN, was_down = previous->flags & TABLET_FLAG_TIP_DOWN;
    double x = normalized(sample->x, output->mode.width), y = normalized(sample->y, output->mode.height);
    if (in && !was_in) {
        struct wlr_tablet_tool_proximity_event e = {.tablet=&output->tablet,.tool=tool,.time_msec=sample->time_msec,
            .x=x,.y=y,.state=WLR_TABLET_TOOL_PROXIMITY_IN};
        wl_signal_emit_mutable(&output->tablet.events.proximity, &e);
    }
    if (was_down && !down) {
        struct wlr_tablet_tool_tip_event e = {.tablet=&output->tablet,.tool=tool,.time_msec=sample->time_msec,
            .x=x,.y=y,.state=WLR_TABLET_TOOL_TIP_UP};
        wl_signal_emit_mutable(&output->tablet.events.tip, &e);
    }
    if (in) {
        uint32_t axes = WLR_TABLET_TOOL_AXIS_X | WLR_TABLET_TOOL_AXIS_Y;
        if (tool->pressure) axes |= WLR_TABLET_TOOL_AXIS_PRESSURE;
        if (tool->tilt) axes |= WLR_TABLET_TOOL_AXIS_TILT_X | WLR_TABLET_TOOL_AXIS_TILT_Y;
        if (tool->distance) axes |= WLR_TABLET_TOOL_AXIS_DISTANCE;
        struct wlr_tablet_tool_axis_event e = {.tablet=&output->tablet,.tool=tool,.time_msec=sample->time_msec,
            .updated_axes=axes,.x=x,.y=y,
            .dx=was_in ? x-normalized(previous->x,output->mode.width) : 0,
            .dy=was_in ? y-normalized(previous->y,output->mode.height) : 0,
            .pressure=sample->pressure,.distance=sample->distance,.tilt_x=sample->tilt_x,.tilt_y=sample->tilt_y};
        wl_signal_emit_mutable(&output->tablet.events.axis, &e);
    }
    if (down && !was_down) {
        struct wlr_tablet_tool_tip_event e = {.tablet=&output->tablet,.tool=tool,.time_msec=sample->time_msec,
            .x=x,.y=y,.state=WLR_TABLET_TOOL_TIP_DOWN};
        wl_signal_emit_mutable(&output->tablet.events.tip, &e);
    }
    for (unsigned bit=0;bit<2;++bit) if ((previous->buttons ^ sample->buttons) & (1u<<bit)) {
        struct wlr_tablet_tool_button_event e = {.tablet=&output->tablet,.tool=tool,.time_msec=sample->time_msec,
            .button=0x14bu+bit,.state=(sample->buttons & (1u<<bit)) ? WLR_BUTTON_PRESSED : WLR_BUTTON_RELEASED};
        wl_signal_emit_mutable(&output->tablet.events.button, &e);
    }
    if (!in && was_in) {
        struct wlr_tablet_tool_proximity_event e = {.tablet=&output->tablet,.tool=tool,.time_msec=sample->time_msec,
            .x=x,.y=y,.state=WLR_TABLET_TOOL_PROXIMITY_OUT};
        wl_signal_emit_mutable(&output->tablet.events.proximity, &e);
    }
}
void mango_private_clear_input_payload(struct anland_output *output) {
    free(output->input_payload);
    output->input_payload = NULL;
    output->input_payload_size = 0;
    output->input_payload_type = 0;
    output->input_resource = (anland_device_input_t){0};
}

static uint32_t pressed_index(const uint32_t *ids, uint32_t count, uint32_t id) {
    for (uint32_t i = 0; i < count; ++i) {
        if (ids[i] == id) return i;
    }
    return count;
}

static int update_pressed(uint32_t *ids, uint32_t *count, uint32_t id, bool down) {
    uint32_t index = pressed_index(ids, *count, id);
    if (index < *count) {
        if (down) return 0;
        ids[index] = ids[--*count];
        return 1;
    }
    if (!down) return 0;
    if (*count == INPUT_PRESSED_MAX) return -1;
    ids[(*count)++] = id;
    return 1;
}

static bool pressed_elsewhere(const struct anland_output *output, uint32_t id, bool key) {
    struct anland_output *other;
    wl_list_for_each(other, &output->backend->outputs, link) {
        if (other == output) continue;
        const uint32_t *ids = key ? other->pressed_keys : other->pressed_buttons;
        uint32_t count = key ? other->key_count : other->button_count;
        if (pressed_index(ids, count, id) < count) return true;
    }
    return false;
}

static bool clear_pressed_across_outputs(struct anland_backend *backend, uint32_t id, bool key) {
    /* The consumer can send the release through a different output after focus moves. */
    bool was_pressed = false;
    struct anland_output *output;
    wl_list_for_each(output, &backend->outputs, link) {
        uint32_t *ids = key ? output->pressed_keys : output->pressed_buttons;
        uint32_t *count = key ? &output->key_count : &output->button_count;
        was_pressed |= update_pressed(ids, count, id, false) > 0;
    }
    return was_pressed;
}

static bool emit_key(struct anland_output *output, uint32_t time, uint32_t key, bool down) {
    struct anland_backend *backend = output->backend;
    struct wlr_keyboard_key_event event = {
        .time_msec = time, .keycode = key, .update_state = true,
        .state = down ? WL_KEYBOARD_KEY_STATE_PRESSED : WL_KEYBOARD_KEY_STATE_RELEASED,
    };
    return mango_anland_text_handle_key(backend->text, &backend->keyboard, &event);
}

static void release_key(struct anland_output *output, uint32_t time, uint32_t key) {
    if (emit_key(output, time, key, false)) return;
    struct anland_backend *backend = output->backend;
    mango_anland_text_reset(backend->text);
    struct wlr_keyboard_key_event event = {
        .time_msec = time, .keycode = key, .update_state = true,
        .state = WL_KEYBOARD_KEY_STATE_RELEASED,
    };
    wlr_keyboard_notify_key(&backend->keyboard, &event);
}

static void emit_button(struct anland_output *output, uint32_t time, uint32_t button, bool down) {
    /* wlroots releases buttons when their pointer is destroyed. Keep
     * seat-wide button state on the pointer that survives secondary removal. */
    struct anland_output *primary = &output->backend->primary;
    struct wlr_pointer_button_event event = {
        .pointer = &primary->pointer, .time_msec = time, .button = button,
        .state = down ? WL_POINTER_BUTTON_STATE_PRESSED : WL_POINTER_BUTTON_STATE_RELEASED,
    };
    wlr_pointer_notify_button(&primary->pointer, &event);
    emit_pointer_frame(primary);
}

static pid_t focused_client_pid(void) {
	struct wlr_surface *surface = server.seat ?
		server.seat->keyboard_state.focused_surface : NULL;
	pid_t pid = 0;
	uid_t uid = 0;
	gid_t gid = 0;
	if (surface && surface->resource) {
		struct wl_client *client = wl_resource_get_client(surface->resource);
		if (client)
			wl_client_get_credentials(client, &pid, &uid, &gid);
	}
	return pid > 0 ? pid : getpid();
}

void mango_private_sync_scheduling(struct anland_backend *backend, bool force) {
	if (!backend || !backend->primary.device) return;
	pid_t wanted = focused_client_pid();
	if (!force && wanted == backend->active_scheduling_pid) return;
	if (!force && !backend->primary.session_lost &&
			anland_device_is_connected(backend->primary.device) &&
			backend->active_scheduling_pid > 0) {
		if (anland_device_scheduling(backend->primary.device,
				backend->active_scheduling_pid,
				ANLAND_DEVICE_SCHED_FLAG_SETTREE) != 0) {
			wlr_log(WLR_ERROR, "anland: failed to restore previous scheduling target");
			return;
		}
	}
	if (!backend->primary.session_lost && anland_device_is_connected(backend->primary.device) &&
			anland_device_scheduling(backend->primary.device, wanted,
			ANLAND_DEVICE_SCHED_FLAG_SETTREE | ANLAND_DEVICE_SCHED_FLAG_ON) != 0) {
		backend->active_scheduling_pid = 0;
		wlr_log(WLR_ERROR, "anland: failed to promote focused process");
		return;
	}
	if (!backend->primary.session_lost && anland_device_is_connected(backend->primary.device))
		backend->active_scheduling_pid = wanted;
}

void mango_private_sync_consumer_var(struct anland_backend *backend, bool force) {
	if (!backend || !backend->primary.device || backend->primary.session_lost ||
			!anland_device_is_connected(backend->primary.device)) {
		if (backend) backend->capture_mouse_known = false;
		return;
	}
	bool capture = server.active_constraint != NULL;
	if (!force && backend->capture_mouse_known &&
			backend->capture_mouse_sent == capture) return;
	if (anland_device_set_consumer_var(backend->primary.device,
			ANLAND_DEVICE_VAR_CAPTURE_MOUSE, capture ? 1 : 0) == 0) {
		backend->capture_mouse_sent = capture;
		backend->capture_mouse_known = true;
	} else {
		backend->capture_mouse_known = false;
		wlr_log(WLR_ERROR, "anland: failed to update pointer capture state");
	}
}

void mango_private_handle_focus_change(struct wl_listener *listener, void *data) {
	(void)data;
	struct anland_backend *backend = wl_container_of(listener, backend, focus_change);
	mango_private_sync_scheduling(backend, false);
	mango_private_sync_consumer_var(backend, false);
}

void mango_private_replay_tablets(struct anland_output *output) {
    /* Input can arrive after fd attachment but before the first output target.
     * Register the native device before publishing any cached proximity/tip. */
    for (unsigned i=0;i<ANLAND_TABLET_MAX_TOOLS;++i) {
        const anland_tablet_slot *slot = &output->tablet_state.tools[i];
        if (!slot->occupied || !(slot->current.flags & TABLET_FLAG_PROXIMITY)) continue;
        anland_tablet_sample previous = slot->current;
        previous.flags = previous.buttons = 0;
        previous.pressure = 0;
        emit_tablet_frame(output, &previous, &slot->current);
    }
}

void mango_private_reset_input(struct anland_output *output) {
    if (!output->announced) {
        memset(&output->tablet_state, 0, sizeof(output->tablet_state));
        return;
    }
    uint32_t time = mango_private_now_msec();
    unsigned cursor = 0;
    anland_tablet_sample previous, sample;
    while (anland_tablet_release_next(&output->tablet_state, &cursor, &previous, &sample)) {
        sample.time_msec = time;
        emit_tablet_frame(output, &previous, &sample);
    }
    for (unsigned i = 0; i < ANLAND_TABLET_MAX_TOOLS; ++i) {
        if (!output->tablet_tool_ids[i]) continue;
        wl_signal_emit_mutable(&output->tablet_tools[i].events.destroy, &output->tablet_tools[i]);
        memset(&output->tablet_tools[i], 0, sizeof(output->tablet_tools[i]));
        output->tablet_tool_ids[i] = 0;
    }
    while (output->key_count) {
        uint32_t id = output->pressed_keys[--output->key_count];
        if (!pressed_elsewhere(output, id, true)) release_key(output, time, id);
    }
    while (output->button_count) {
        uint32_t id = output->pressed_buttons[--output->button_count];
        if (!pressed_elsewhere(output, id, false)) emit_button(output, time, id, false);
    }
    bool touches = output->touch_count != 0;
    for (uint32_t slot = 0; slot < INPUT_PRESSED_MAX; ++slot) {
        if (!output->touches[slot].active) continue;
        struct wlr_touch_cancel_event event = {
            .touch = &output->touch, .time_msec = time,
            .touch_id = output->touches[slot].local_id,
        };
        wl_signal_emit_mutable(&output->touch.events.cancel, &event);
        output->touches[slot].active = false;
    }
    output->touch_count = 0;
    if (touches) wl_signal_emit_mutable(&output->touch.events.frame, &output->touch);
}

static bool handle_touch(struct anland_output *output, const anland_device_input_t *event,
        uint32_t time) {
    uint32_t id = (uint32_t)event->touch.pointer_id;
    struct anland_touch_point *point = NULL, *available = NULL;
    for (uint32_t i = 0; i < INPUT_PRESSED_MAX; ++i) {
        struct anland_touch_point *candidate = &output->touches[i];
        if (candidate->active && candidate->remote_id == id) {
            point = candidate;
            break;
        }
        if (!candidate->active && !available) available = candidate;
    }
    double x = normalized(event->touch.x, output->mode.width);
    double y = normalized(event->touch.y, output->mode.height);
    switch (event->touch.action) {
    case ANLAND_DEVICE_ACTION_DOWN: {
        if (point) return true;
        if (!available) return false;
        ptrdiff_t slot = available - output->touches;
        /* Mango and wl_touch use one touch-id namespace per seat. Preserve the
         * contact identity throughout the lifetime of each down/up pair. */
        *available = (struct anland_touch_point) {
            .active = true, .remote_id = id,
            .local_id = (output->connector - 1) * INPUT_PRESSED_MAX + slot,
        };
        ++output->touch_count;
        struct wlr_touch_down_event e = {
            .touch = &output->touch, .time_msec = time, .touch_id = available->local_id,
            .x = x, .y = y,
        };
        wl_signal_emit_mutable(&output->touch.events.down, &e);
        break;
    }
    case ANLAND_DEVICE_ACTION_MOVE: {
        if (!point) return true;
        struct wlr_touch_motion_event e = {
            .touch = &output->touch, .time_msec = time, .touch_id = point->local_id,
            .x = x, .y = y,
        };
        wl_signal_emit_mutable(&output->touch.events.motion, &e);
        break;
    }
    case ANLAND_DEVICE_ACTION_UP: {
        if (!point) return true;
        struct wlr_touch_up_event e = {
            .touch = &output->touch, .time_msec = time, .touch_id = point->local_id,
        };
        point->active = false;
        --output->touch_count;
        wl_signal_emit_mutable(&output->touch.events.up, &e);
        break;
    }
    }
    return true;
}

/* The public library owns partial socket reads, framing checks and deadlines.
 * This adapter owns the completed payload and its wlroots translation. */
static bool drain_input_payload(struct anland_output *output) {
    int rc = anland_device_read_input(output->device, output->input_payload,
        output->input_payload_size, 0);
    if (rc < 0) mango_private_drop_session(output);
    if (rc <= 0) return false;
    struct anland_backend *backend = output->backend;
    output->input_payload[output->input_payload_size] = '\0';
    if (output->input_payload_type == ANLAND_DEVICE_IN_TEXT_INPUT) {
        if (!mango_anland_text_submit(backend->text, server.input_method_relay,
                output->input_payload, output->input_payload_size))
            wlr_log(WLR_ERROR, "Anland text input not queued (%zu bytes): check focus, UTF-8, v3 size or local keyboard queue",
                output->input_payload_size);
    } else {
        mango_private_set_clipboard_from_consumer(backend, output->input_payload,
            output->input_payload_size);
    }
    mango_private_clear_input_payload(output);
    return true;
}

/* Consume every ancillary message, including invalidated/unsupported resources,
 * before polling the next input header. The recipient adopts valid fds. */
static bool drain_input_fds(struct anland_output *output) {
    const anland_device_input_t event = output->input_resource;
    int fds[64], count = 0;
    if (event.resource.fdnum) {
        int rc = anland_device_read_fds(output->device, fds, 64, &count, 0);
        if (rc < 0) mango_private_drop_session(output);
        if (rc <= 0) return false;
    }
    output->input_resource = (anland_device_input_t){0};
    struct anland_backend *backend = output->backend;
    bool valid = (uint32_t)count == event.resource.fdnum;
    if (!output->id && valid && event.resource.type == ANLAND_DEVICE_SERVICE_DISPLAY) {
        mango_private_handle_display_resource(backend, &event, fds, count);
    } else if (!output->id && valid && event.type == ANLAND_DEVICE_IN_RESOURCE &&
            event.resource.type == ANLAND_DEVICE_SERVICE_CAMERA && backend->camera_started && count >= 2) {
        anland_camera_set_resources(fds[0], &fds[1], count - 1);
    } else {
        for (int i = 0; i < count; ++i) close(fds[i]);
        if (!output->id && valid && event.resource.type == ANLAND_DEVICE_SERVICE_CAMERA)
            anland_camera_clear();
    }
    if (!valid) mango_private_drop_session(output);
    return valid && !output->session_lost;
}

static void handle_pointer_motion(struct anland_output *output,
        const anland_device_input_t *event, uint32_t time) {
    if (event->type == ANLAND_DEVICE_IN_POINTER_RELATIVE ||
            (server.active_constraint &&
            server.active_constraint->type == WLR_POINTER_CONSTRAINT_V1_LOCKED)) {
        struct wlr_pointer_motion_event e = {
            .pointer = &output->pointer, .time_msec = time,
            .delta_x = event->pointer_motion.dx, .delta_y = event->pointer_motion.dy,
            .unaccel_dx = event->pointer_motion.dx, .unaccel_dy = event->pointer_motion.dy,
        };
        wl_signal_emit_mutable(&output->pointer.events.motion, &e);
    } else {
        struct wlr_pointer_motion_absolute_event e = {
            .pointer = &output->pointer, .time_msec = time,
            .x = normalized(event->pointer_motion.x, output->mode.width),
            .y = normalized(event->pointer_motion.y, output->mode.height),
        };
        wl_signal_emit_mutable(&output->pointer.events.motion_absolute, &e);
    }
    emit_pointer_frame(output);
}

int mango_private_handle_input(int fd, uint32_t mask, void *data) {
    (void)fd;
    struct anland_output *output = data;
    if (mask & (WL_EVENT_ERROR | WL_EVENT_HANGUP)) goto lost;
    if (output->id && !output->announced && !mango_private_activate_secondary(output))
        return 0;
    if (output->id && output->session_lost) return 0;
    if (output->input_payload && !drain_input_payload(output)) return 0;
    if (output->input_resource.resource.fdnum && !drain_input_fds(output)) return 0;

    anland_device_input_t ev;
    int ret;
    while ((ret = anland_device_poll_input(output->device, &ev, 0)) > 0) {
        uint32_t time = mango_private_now_msec();
        if (anland_tablet_is_event(ev.type)) {
            anland_tablet_sample previous, sample;
            int status = anland_tablet_feed(&output->tablet_state, &ev, &previous, &sample);
            if (status < 0) goto lost;
            if (status > 0 && output->announced) emit_tablet_frame(output, &previous, &sample);
            continue;
        }
        switch (ev.type) {
        case ANLAND_DEVICE_IN_KEY: {
            if (!output->announced) break;
            uint32_t key = ev.key.keycode;
            if (ev.key.action == ANLAND_DEVICE_ACTION_DOWN) {
                if (update_pressed(output->pressed_keys, &output->key_count, key, true) < 0)
                    goto lost;
                if (!pressed_elsewhere(output, key, true) && !emit_key(output, time, key, true))
                    goto lost;
            } else if (clear_pressed_across_outputs(output->backend, key, true)) {
                release_key(output, time, key);
            }
            break;
        }
        case ANLAND_DEVICE_IN_PTR_MOTION:
        case ANLAND_DEVICE_IN_POINTER_RELATIVE:
            if (output->announced) handle_pointer_motion(output, &ev, time);
            break;
        case ANLAND_DEVICE_IN_PTR_BUTTON: {
            if (!output->announced) break;
            uint32_t button = ev.pointer_button.button;
            if (ev.pointer_button.pressed) {
                int changed = update_pressed(output->pressed_buttons, &output->button_count, button, true);
                if (changed < 0) goto lost;
                if (changed && !pressed_elsewhere(output, button, false))
                    emit_button(output, time, button, true);
            } else if (clear_pressed_across_outputs(output->backend, button, false)) {
                emit_button(output, time, button, false);
            }
            break;
        }
        case ANLAND_DEVICE_IN_PTR_AXIS: {
            if (!output->announced) break;
            struct wlr_pointer_axis_event e = {
                .pointer = &output->pointer, .time_msec = time, .source = WL_POINTER_AXIS_SOURCE_WHEEL,
                .orientation = ev.pointer_axis.axis == 0 ?
                    WL_POINTER_AXIS_VERTICAL_SCROLL : WL_POINTER_AXIS_HORIZONTAL_SCROLL,
                .relative_direction = WL_POINTER_AXIS_RELATIVE_DIRECTION_IDENTICAL,
                .delta = ev.pointer_axis.value,
                .delta_discrete = ev.pointer_axis.discrete * WLR_POINTER_AXIS_DISCRETE_STEP,
            };
            wl_signal_emit_mutable(&output->pointer.events.axis, &e);
            emit_pointer_frame(output);
            break;
        }
        case ANLAND_DEVICE_IN_TOUCH:
            if (output->announced && !handle_touch(output, &ev, time)) goto lost;
            break;
        case ANLAND_DEVICE_IN_TOUCH_FRAME:
            if (output->announced) wl_signal_emit_mutable(&output->touch.events.frame, &output->touch);
            break;
        case ANLAND_DEVICE_IN_DISPLAY_REFRESH:
            mango_private_set_refresh(output, ev.display.refresh_mhz);
            break;
        case ANLAND_DEVICE_IN_DISPLAY_EVENT:
            if (output->id) goto lost;
            if (output->announced && !output->session_lost)
                mango_private_handle_display_event(output->backend, &ev);
            break;
        case ANLAND_DEVICE_IN_CLIPBOARD:
        case ANLAND_DEVICE_IN_TEXT_INPUT: {
            if (output->id) goto lost;
            size_t size = ev.type == ANLAND_DEVICE_IN_CLIPBOARD ? ev.clipboard.size : ev.text_input.size;
            if (size > INPUT_PAYLOAD_MAX) goto lost;
            if (!size) break;
            output->input_payload = malloc(size + 1);
            if (!output->input_payload) goto lost;
            output->input_payload_size = size;
            output->input_payload_type = ev.type;
            if (!drain_input_payload(output)) return 0;
            break;
        }
        case ANLAND_DEVICE_IN_RESOURCE:
        case ANLAND_DEVICE_IN_RESOURCE_INVALID:
            if (output->id || ev.resource.fdnum > 64) goto lost;
            output->input_resource = ev;
            if (!drain_input_fds(output)) return 0;
            break;
        default:
            break;
        }
        if (!anland_device_is_connected(output->device)) goto lost;
    }
    if (ret >= 0) return 0;
lost:
    mango_private_drop_session(output);
    return 0;
}

bool mango_anland_touch_is(struct wlr_touch *touch) {
    return touch && touch->impl == &mango_private_touch_impl;
}

struct wlr_output *mango_anland_input_output(struct wlr_input_device *device) {
    struct anland_output *output;
    switch (device->type) {
    case WLR_INPUT_DEVICE_POINTER: {
        struct wlr_pointer *pointer = wlr_pointer_from_input_device(device);
        if (pointer->impl != &mango_private_pointer_impl) return NULL;
        output = wl_container_of(pointer, output, pointer);
        break;
    }
    case WLR_INPUT_DEVICE_TOUCH: {
        struct wlr_touch *touch = wlr_touch_from_input_device(device);
        if (!mango_anland_touch_is(touch)) return NULL;
        output = wl_container_of(touch, output, touch);
        break;
    }
    case WLR_INPUT_DEVICE_TABLET: {
        struct wlr_tablet *tablet = wlr_tablet_from_input_device(device);
        if (!mango_anland_tablet_is(tablet)) return NULL;
        output = wl_container_of(tablet, output, tablet);
        break;
    }
    default:
        return NULL;
    }
    return &output->base;
}
#endif

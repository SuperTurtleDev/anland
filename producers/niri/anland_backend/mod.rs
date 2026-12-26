//! Anland backend: renders niri directly into the Android consumer's dmabufs.
//!
//! The anland transport is a buffer-sharing protocol: the Android consumer owns a
//! set of dmabufs (plus a "buffer ready" eventfd, a data socket and a fence
//! socket). We render niri's scene into the consumer-selected dmabuf with EGL,
//! hand over a native fence and `trigger_refresh()`, then wait for the consumer's
//! buffer-ready signal before completing the frame.

pub mod client;
pub use client::ffi;
mod clipboard;
pub mod frame_state;
pub mod input;
mod text_keyboard;
use smithay::wayland::input_method::InputMethodSeat;
use smithay::wayland::text_input::TextInputSeat;
use text_keyboard::TextKeyboard;

use std::collections::{BTreeMap, VecDeque};
use std::mem;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use anyhow::Context as _;
use niri_config::OutputName;
use smithay::backend::allocator::dmabuf::{Dmabuf, DmabufFlags};
use smithay::backend::allocator::{Fourcc, Modifier};
use smithay::backend::egl::native::EGLSurfacelessDisplay;
use smithay::backend::egl::{EGLContext, EGLDevice, EGLDisplay};
use smithay::backend::input::InputEvent as SeatInputEvent;
use smithay::backend::renderer::damage::{OutputDamageTracker, RenderOutputResult};
use smithay::backend::renderer::gles::GlesRenderer;
use smithay::backend::renderer::{Bind, Color32F, ImportDma};
use smithay::desktop::utils::OutputPresentationFeedback;
use smithay::output::{Mode, Output, PhysicalProperties, Subpixel};
use smithay::reexports::calloop::timer::{TimeoutAction, Timer};
use smithay::reexports::wayland_protocols::wp::presentation_time::server::wp_presentation_feedback;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::Resource;
use smithay::utils::Serial;
use smithay::utils::Size;
use smithay::wayland::dmabuf::{DmabufFeedbackBuilder, DmabufGlobal};
use smithay::wayland::pointer_constraints::with_pointer_constraint;
use smithay::wayland::presentation::Refresh;
use smithay::wayland::seat::WaylandFocus;

use super::{IpcOutputMap, OutputId, RenderResult};
use crate::niri::{Niri, RedrawState, State};
use crate::render_helpers::{resources, shaders, RenderCtx, RenderTarget};
use crate::utils::get_monotonic_time;

/// Keep the original input and buffer-ready cadence while connected.
const POLL_INTERVAL: Duration = Duration::from_millis(1);
const MAX_RECONNECT_INTERVAL: Duration = Duration::from_millis(64);

/// A detached consumer has no frames to present. Retry quickly on brief
/// surface changes, then back off until the Android window returns.
fn next_poll_interval(current: Duration, busy: bool) -> Duration {
    if busy {
        POLL_INTERVAL
    } else {
        current.saturating_mul(2).min(MAX_RECONNECT_INTERVAL)
    }
}

const DISPLAY_CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
const INPUT_BATCH: usize = 64;

#[derive(PartialEq, Eq)]
struct TextFocus {
    surface: WlSurface,
    entered: Serial,
}

impl TextFocus {
    fn current(niri: &Niri) -> Option<Self> {
        let keyboard = niri.seat.get_keyboard()?;
        if niri.is_locked()
            || keyboard.is_grabbed()
            || niri.seat.input_method().keyboard_grabbed()
            || !keyboard.pressed_keys().is_empty()
        {
            return None;
        }
        let surface = keyboard.current_focus()?;
        surface.is_alive().then_some(Self {
            surface,
            entered: keyboard.last_enter()?,
        })
    }
}

/// How long a new consumer buffer size must remain unchanged before it becomes
/// the output mode. Android can briefly alternate portrait and landscape
/// buffers during rotation, so changing the mode on the first frame causes the
/// compositor geometry to flap with it.
const SIZE_STABILITY_DURATION: Duration = Duration::from_millis(500);

/// Minimum interval between two output mode changes. This keeps a late buffer
/// from immediately undoing a size that just passed the stability window.
const SIZE_ADAPT_COOLDOWN: Duration = Duration::from_millis(500);

/// Converts the anland protocol pixel format into a DRM fourcc.
fn protocol_format_to_fourcc(format: u32) -> Option<Fourcc> {
    // This renderer has no HDR content color management. Never interpret the
    // app's RGB10/PQ buffers as an 8-bit SDR layout.
    match format {
        1 => Some(Fourcc::Abgr8888),
        2 => Some(Fourcc::Xbgr8888),
        5 => Some(Fourcc::Argb8888),
        _ => None,
    }
}

fn egl_device_for_env() -> Option<EGLDevice> {
    let env = std::env::var_os("ANLAND_DRM_DEVICE")
        .map(|p| p.to_string_lossy().into_owned())
        .filter(|p| !p.is_empty());

    if let Ok(devices) = EGLDevice::enumerate() {
        for dev in devices {
            let matches = if let Some(ref desired) = env {
                let drm_matches = dev
                    .drm_device_path()
                    .map(|p| p.to_string_lossy().into_owned() == *desired)
                    .unwrap_or(false);
                let render_matches = dev
                    .render_device_path()
                    .map(|p| p.to_string_lossy().into_owned() == *desired)
                    .unwrap_or(false);
                drm_matches || render_matches
            } else {
                true
            };
            if matches {
                return Some(dev);
            }
        }
    }

    None
}

fn create_egl_display() -> anyhow::Result<EGLDisplay> {
    if let Some(device) = egl_device_for_env() {
        match unsafe { EGLDisplay::new(device) } {
            Ok(display) => {
                info!("anland: created EGL display from a device");
                return Ok(display);
            }
            Err(err) => {
                warn!("anland: error creating EGL display from device, falling back: {err:?}");
            }
        }
    }
    let display = unsafe { EGLDisplay::new(EGLSurfacelessDisplay) }
        .context("error creating EGL display (surfaceless)")?;
    Ok(display)
}

fn duration_to_micros(duration: Duration) -> u64 {
    duration.as_micros().min(u128::from(u64::MAX)) as u64
}

fn focused_client_pid(niri: &Niri) -> i32 {
    let pid = niri.seat.get_keyboard().and_then(|keyboard| {
        let focus = keyboard.current_focus()?;
        let surface = focus.wl_surface()?;
        let client = surface.client()?;
        client
            .get_credentials(&niri.display_handle)
            .ok()
            .map(|credentials| credentials.pid)
    });
    pid.filter(|pid| *pid > 0)
        .unwrap_or_else(|| std::process::id() as i32)
}

fn pointer_capture_active(niri: &Niri) -> bool {
    let Some(pointer) = niri.seat.get_pointer() else {
        return false;
    };
    let Some(focus) = pointer.current_focus() else {
        return false;
    };
    let Some(surface) = focus.wl_surface() else {
        return false;
    };

    with_pointer_constraint(surface.as_ref(), &pointer, |constraint| {
        constraint.map_or(false, |constraint| constraint.is_active())
    })
}

/// Record an observed buffer size and report whether the same candidate has
/// remained stable for the requested duration.
fn pending_size_is_stable(
    pending: &mut Option<(i32, i32, u64)>,
    observed: (i32, i32),
    now_usec: u64,
    stability: Duration,
) -> bool {
    match pending {
        Some((width, height, since)) if (*width, *height) == observed => {
            now_usec.saturating_sub(*since) >= duration_to_micros(stability)
        }
        _ => {
            *pending = Some((observed.0, observed.1, now_usec));
            false
        }
    }
}

struct AnlandOutput {
    id: OutputId,
    client: client::Client,
    direct: bool,
    frame_state: frame_state::FrameState,
    session_generation: Option<u64>,
    screen_w: u32,
    screen_h: u32,
    screen_refresh: u32,
    output: Option<Output>,
    damage_tracker: Option<OutputDamageTracker>,
    input_backend: input::AnlandInputBackend,
    pending_input_releases: VecDeque<ffi::InputEvent>,
    pending_size: Option<(i32, i32, u64)>,
    size_adapt_cooldown_until: u64,
    pending_feedback: Option<OutputPresentationFeedback>,
    frame_seq: u64,
    buffer_last_rendered_frame: [u64; ffi::MAX_BUFS],
    // Keep imported EGL images alive across frames, one per consumer slot.
    consumer_dmabufs: [Option<Dmabuf>; ffi::MAX_BUFS],
}

struct ExternalDisplay {
    serial: u32,
    announcement: u16,
    connector: u32,
    mode: ffi::Output,
    deadline: Instant,
    session: Option<AnlandOutput>,
}

pub struct Anland {
    primary: AnlandOutput,
    external_displays: BTreeMap<u32, ExternalDisplay>,
    retiring: Vec<AnlandOutput>,
    display_serial: u32,
    display_response: Option<(ffi::InputEvent, Instant)>,
    seat_input: input::SeatInput,
    socket_path: String,
    sent_scheduling_pid: Option<i32>,
    sent_capture_mouse: Option<bool>,
    pending_text: Option<(TextFocus, String)>,
    text_keyboard: Option<(TextFocus, TextKeyboard)>,
    renderer: Option<GlesRenderer>,
    dmabuf_global: Option<DmabufGlobal>,
    ipc_outputs: Arc<Mutex<IpcOutputMap>>,
    /// Signalled by the selection handler when a client sets the clipboard; the
    /// poll timer reads the new selection and forwards it to the consumer.
    selection_tx: std::sync::mpsc::SyncSender<()>,
    selection_rx: std::sync::mpsc::Receiver<()>,
    /// Signalled by the clipboard reader thread with the compositor clipboard text.
    clipboard_tx: std::sync::mpsc::SyncSender<clipboard::ReadResult>,
    clipboard_rx: std::sync::mpsc::Receiver<clipboard::ReadResult>,
    selection_epoch: Arc<AtomicU64>,
    clipboard_worker_running: bool,
    clipboard_read_pending: bool,
    disposed: bool,
}

unsafe impl Send for Anland {}

impl Anland {
    pub fn new() -> anyhow::Result<Self> {
        // NOTE: we used to unset GALLIUM_DRIVER=kgsl here because the stock Arch
        // mesa (26.1.x) couldn't create a surfaceless DRI screen with the KGSL
        // backend, forcing the compositor onto llvmpipe. With the
        // lfdevs/mesa-for-android-container build (26.2.0+, "fix KGSL
        // initialization for surfaceless and Wayland") the KGSL backend works,
        // and /etc/environment already exports GALLIUM_DRIVER/MESA_LOADER_
        // DRIVER_OVERRIDE=kgsl + FD_FORCE_KGSL=1 for native Adreno GL. Do NOT
        // touch them here.

        let socket_path =
            std::env::var("ANLAND_SOCKET").unwrap_or_else(|_| "/run/display.sock".to_string());
        let mut client =
            client::Client::open(&socket_path).context("error opening common producer device")?;
        // Do not reconnect before the event loop exists. The first timer tick
        // establishes the session, records its generation, then dispatches
        // OUTPUT_CHANGED/RENDER_TARGET_READY without losing the first target.
        let initial = client
            .output()
            .context("no output description from daemon")?;
        let (width, height, refresh) = (
            initial.width.max(1),
            initial.height.max(1),
            initial.refresh_mhz.max(1),
        );
        info!("anland: common device output {width}x{height} {refresh} mHz");
        let ipc_outputs = Arc::new(Mutex::new(IpcOutputMap::new()));
        let (selection_tx, selection_rx) = std::sync::mpsc::sync_channel(1);
        let (clipboard_tx, clipboard_rx) = std::sync::mpsc::sync_channel(1);

        Ok(Self {
            primary: AnlandOutput::new(client, width, height, refresh, false),
            external_displays: BTreeMap::new(),
            retiring: Vec::new(),
            display_serial: 0,
            display_response: None,
            seat_input: input::SeatInput::default(),
            socket_path,
            sent_scheduling_pid: None,
            sent_capture_mouse: None,
            pending_text: None,
            text_keyboard: None,
            renderer: None,
            dmabuf_global: None,
            ipc_outputs,
            selection_tx,
            selection_rx,
            clipboard_tx,
            clipboard_rx,
            selection_epoch: Arc::new(AtomicU64::new(1)),
            clipboard_worker_running: false,
            clipboard_read_pending: false,
            disposed: false,
        })
    }

    /// Invalidate synchronously, including cleared and non-text selections.
    /// Coalesce notifications; at most one reader and one queued result exist.
    pub fn clipboard_selection_changed(&self) {
        self.selection_epoch.fetch_add(1, Ordering::AcqRel);
        let _ = self.selection_tx.try_send(());
    }

    pub fn init(&mut self, niri: &mut Niri) {
        if let Err(err) = self.create_renderer() {
            error!("anland: error initializing renderer: {err:#}");
            return;
        }

        niri.update_shaders();

        self.create_dmabuf_global(niri);
        self.primary
            .add_output(niri, &self.ipc_outputs, "anland-0", "0".to_owned());

        // The primary queue is drained before either output polls consumer input.
        self.primary.input_backend.queue_consumer_device_added();

        // Android already provides committed UTF-8 text. Act as an input method
        // for the focused text-input-v3 client even when no Wayland IME is bound.
        // Enable before focus is established so Smithay sends enter on focus.
        niri.seat.text_input().set_compositor_input_method(true);
        #[cfg(have_anland_audio)]
        if unsafe { ffi::anland_audio_start() } != 0 {
            warn!("anland: failed to start audio engine");
        }
        #[cfg(have_anland_audio)]
        if unsafe { ffi::anland_camera_start() } != 0 {
            warn!("anland: failed to start camera engine");
        }

        let mut interval = POLL_INTERVAL;
        let timer = Timer::from_duration(interval);
        niri.event_loop
            .insert_source(timer, move |_, _, state| {
                // Reconnect and buffer-ready handling.
                state.backend.anland().poll(&mut state.niri);
                Self::finish_removed_outputs(state);

                // Keep Backspace, Enter and following text in wire order while
                // the temporary map is published and held for the X11 client.
                let mut input_drained = false;
                if !Self::advance_text_keyboard(state) {
                    for _ in 0..INPUT_BATCH {
                        let Some(event) = state.backend.anland().poll_input(&mut state.niri) else {
                            input_drained = true;
                            break;
                        };
                        state.process_input_event(event);
                    }
                    Self::finish_removed_outputs(state);
                    Self::start_text_keyboard(state);
                    if state.backend.anland().text_keyboard.is_none() {
                        Self::dispatch_external_input(state);
                        Self::finish_removed_outputs(state);
                    }
                }
                state.refresh_and_flush_clients();

                // A full batch can leave translated tablet events queued even
                // after the consumer disconnects. Wait for an empty read.
                let backend = state.backend.anland();
                let busy = !input_drained
                    || backend.primary.client.connected()
                    || !backend.external_displays.is_empty()
                    || !backend.retiring.is_empty()
                    || !backend.primary.pending_input_releases.is_empty()
                    || backend.text_keyboard.is_some()
                    || backend.pending_text.is_some()
                    || backend.display_response.is_some();
                interval = next_poll_interval(interval, busy);
                TimeoutAction::ToDuration(interval)
            })
            .expect("failed to insert anland poll timer");
    }

    fn start_text_keyboard(state: &mut State) {
        let Some((focus, text)) = state.backend.anland().pending_text.take() else {
            return;
        };
        let Some(keyboard) = state.niri.seat.get_keyboard() else {
            return;
        };
        let Some(client) = focus.surface.client() else {
            return;
        };
        let mods = keyboard.modifier_state().serialized;
        let time_ms = get_monotonic_time().as_millis() as u32;
        let result = keyboard.with_xkb_state(state, |context| {
            let xkb = context.xkb().lock().unwrap();
            // All keymap access stays within the XKB mutex lifetime.
            TextKeyboard::start(
                keyboard.client_keyboards(&client).collect(),
                unsafe { xkb.keymap() },
                mods,
                &text,
                time_ms,
            )
        });
        match result {
            Ok(Some(injection)) => state.backend.anland().text_keyboard = Some((focus, injection)),
            Ok(None) => (),
            Err(error) => warn!(%error, "anland: cannot deliver committed text"),
        }
    }

    fn advance_text_keyboard(state: &mut State) -> bool {
        let Some((focus, mut injection)) = state.backend.anland().text_keyboard.take() else {
            return false;
        };
        let mut editor_activated = false;
        state.niri.seat.text_input().with_active_text_input(|_, _| {
            editor_activated = true;
        });
        let now = Instant::now();
        let valid = !editor_activated && TextFocus::current(&state.niri).as_ref() == Some(&focus);
        let busy = if !valid {
            injection.cancel(now)
        } else if now >= injection.deadline() {
            let time_ms = get_monotonic_time().as_millis() as u32;
            injection.advance(now, time_ms)
        } else {
            true
        };
        if busy {
            state.backend.anland().text_keyboard = Some((focus, injection));
        }
        busy
    }

    /// Advertises the DRM render node to wayland clients via the dmabuf
    /// feedback global, so that EGL clients (zink) can create a hardware
    /// DRI2 screen instead of falling back to llvmpipe.
    fn create_dmabuf_global(&mut self, niri: &mut Niri) {
        let Some(renderer) = self.renderer.as_mut() else {
            warn!("anland: no renderer, skipping dmabuf global");
            return;
        };

        let default_feedback = || {
            let display = renderer.egl_context().display();
            let device =
                EGLDevice::device_for_display(display).context("error getting EGL device")?;
            let node = device
                .try_get_render_node()
                .context("error getting EGL device render node")?
                .context("failed to query EGL device render node")?;

            let primary_formats = renderer.dmabuf_formats();
            DmabufFeedbackBuilder::new(node.dev_id(), primary_formats)
                .build()
                .context("error building dmabuf feedback")
        };

        let dmabuf_global = match default_feedback() {
            Ok(feedback) => niri
                .dmabuf_state
                .create_global_with_default_feedback::<crate::niri::State>(
                    &niri.display_handle,
                    &feedback,
                ),
            Err(err) => {
                warn!(
                    "anland: failed building default dmabuf feedback, falling back to v3: {err:?}"
                );
                let primary_formats = renderer.dmabuf_formats();
                niri.dmabuf_state
                    .create_global::<crate::niri::State>(&niri.display_handle, primary_formats)
            }
        };
        assert!(self.dmabuf_global.replace(dmabuf_global).is_none());
    }

    fn create_renderer(&mut self) -> anyhow::Result<()> {
        let display = create_egl_display()?;
        let context = EGLContext::new(&display).context("error creating EGL context")?;
        let mut renderer =
            unsafe { GlesRenderer::new(context) }.context("error creating GLES renderer")?;

        resources::init(&mut renderer);
        shaders::init(&mut renderer);

        self.renderer = Some(renderer);
        Ok(())
    }

    pub fn seat_name(&self) -> String {
        "anland".to_owned()
    }

    pub fn with_primary_renderer<T>(
        &mut self,
        f: impl FnOnce(&mut GlesRenderer) -> T,
    ) -> Option<T> {
        self.renderer.as_mut().map(f)
    }

    /// Polls the consumer: drains input events, checks buffer-ready, and attempts
    /// a reconnect if we fell back. Called from the poll timer.
    pub fn poll(&mut self, niri: &mut Niri) {
        if let Err(err) = self.primary.client.pump() {
            warn!("anland: presentation pump: {err}");
        }
        if !self.primary.client.connected() {
            self.on_session_lost(niri);
            if !self.primary.client.daemon_alive() {
                let _ = self.primary.client.reopen(&self.socket_path);
            }
            if self.primary.client.reconnect().is_ok() {
                self.on_reconnect();
            }
        }
        self.primary.dispatch_scene(niri, &self.ipc_outputs);
        self.poll_external_displays(niri);
        if self.selection_rx.try_recv().is_ok() {
            self.clipboard_read_pending = true;
        }
        if let Ok(result) = self.clipboard_rx.try_recv() {
            self.clipboard_worker_running = false;
            if self.primary.client.connected()
                && self.primary.session_generation == Some(result.session)
                && self.selection_epoch.load(Ordering::Acquire) == result.selection
            {
                if let Some(text) = result.text {
                    self.send_clipboard_to_consumer(&text);
                }
            }
        }
        if self.clipboard_read_pending
            && !self.clipboard_worker_running
            && self.primary.client.connected()
        {
            self.clipboard_read_pending = false;
            self.read_and_forward_clipboard(niri);
        }
        self.sync_control_state(niri);
    }

    fn sync_control_state(&mut self, niri: &Niri) {
        if !self.primary.client.connected() {
            return;
        }

        let wanted_pid = focused_client_pid(niri);
        if self.sent_scheduling_pid != Some(wanted_pid) {
            if let Some(previous_pid) = self.sent_scheduling_pid {
                if previous_pid != wanted_pid {
                    if let Err(err) = self
                        .primary
                        .client
                        .scheduling(previous_pid, ffi::SCHED_FLAG_SETTREE)
                    {
                        warn!("anland: scheduling restore: {err}");
                        self.sent_scheduling_pid = None;
                        return;
                    }
                }
            }
            let flags = ffi::SCHED_FLAG_SETTREE | ffi::SCHED_FLAG_ON;
            match self.primary.client.scheduling(wanted_pid, flags) {
                Ok(()) => self.sent_scheduling_pid = Some(wanted_pid),
                Err(err) => {
                    warn!("anland: scheduling promote: {err}");
                    self.sent_scheduling_pid = None;
                }
            }
        }

        let capture_mouse = pointer_capture_active(niri);
        if self.sent_capture_mouse != Some(capture_mouse) {
            match self.primary.client.set_consumer_var(
                ffi::DEVICE_VAR_CAPTURE_MOUSE,
                if capture_mouse { 1 } else { 0 },
            ) {
                Ok(()) => self.sent_capture_mouse = Some(capture_mouse),
                Err(err) => {
                    warn!("anland: pointer capture update: {err}");
                    self.sent_capture_mouse = None;
                }
            }
        }
    }

    fn on_session_lost(&mut self, niri: &mut Niri) {
        self.sent_scheduling_pid = None;
        self.sent_capture_mouse = None;
        self.display_response = None;
        if self.primary.session_generation.take().is_none() {
            return;
        }
        let releases = self.seat_input.take_releases(self.primary.id);
        self.primary.queue_input_releases(releases);
        for display in mem::take(&mut self.external_displays).into_values() {
            if let Some(session) = display.session {
                self.retiring.push(session);
            }
        }
        self.selection_epoch.fetch_add(1, Ordering::AcqRel);
        self.clipboard_read_pending = false;
        let _ = self.selection_rx.try_recv();
        #[cfg(have_anland_audio)]
        unsafe {
            ffi::anland_audio_set_fd(-1);
            ffi::anland_camera_clear();
        }
        self.primary.frame_state.reset(0);
        self.pending_text = None;
        self.text_keyboard = None;
        self.primary.pending_size = None;
        self.primary.size_adapt_cooldown_until = 0;
        self.primary.pending_feedback = None; // discarded: no false presentation
        self.primary.consumer_dmabufs = [const { None }; ffi::MAX_BUFS];
        self.primary.buffer_last_rendered_frame = [u64::MAX; ffi::MAX_BUFS];
        if let Some(output) = self.primary.output.as_ref() {
            if let Some(state) = niri.output_state.get_mut(output) {
                if matches!(state.redraw_state, RedrawState::WaitingForVBlank { .. }) {
                    state.redraw_state = RedrawState::Idle;
                }
            }
        }
    }

    /// Ask the client that owns the current clipboard selection for its text/plain
    /// content and forward it to the consumer once it arrives.
    fn read_and_forward_clipboard(&mut self, niri: &mut Niri) {
        use smithay::wayland::selection::data_device::request_data_device_client_selection;

        let Some(session) = self.primary.session_generation else {
            return;
        };
        let selection = self.selection_epoch.load(Ordering::Acquire);
        let mut fds = [0; 2];
        if unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
            return;
        }
        let read_fd = unsafe { OwnedFd::from_raw_fd(fds[0]) };
        let write_fd = unsafe { OwnedFd::from_raw_fd(fds[1]) };
        let flags = unsafe { libc::fcntl(read_fd.as_raw_fd(), libc::F_GETFL) };
        if flags < 0
            || unsafe { libc::fcntl(read_fd.as_raw_fd(), libc::F_SETFL, flags | libc::O_NONBLOCK) }
                < 0
        {
            return;
        }
        if request_data_device_client_selection(&niri.seat, "text/plain".to_string(), write_fd)
            .is_err()
        {
            return;
        }

        let tx = self.clipboard_tx.clone();
        let epoch = self.selection_epoch.clone();
        match std::thread::Builder::new()
            .name("anland-clipboard".into())
            .spawn(move || {
                let text = clipboard::read_selection(read_fd, &epoch, selection);
                let _ = tx.try_send(clipboard::ReadResult {
                    selection,
                    session,
                    text,
                });
            }) {
            Ok(_) => self.clipboard_worker_running = true,
            Err(err) => warn!("anland: cannot start clipboard reader: {err}"),
        }
    }

    /// Send a clipboard text to the consumer as an OUTPUT_TYPE_CLIPBOARD event.
    fn send_clipboard_to_consumer(&mut self, text: &str) {
        let _ = self.primary.client.send_clipboard(text.as_bytes());
    }

    fn on_reconnect(&mut self) {
        let generation = self.primary.client.generation();
        if generation == 0 {
            self.primary.client.drop_session();
            return;
        }
        if let Err(err) = self.primary.client.set_consumer_var(
            ffi::DEVICE_VAR_EXTENDED_DISPLAY,
            ffi::EXTENDED_DISPLAY_AVAILABLE,
        ) {
            warn!("anland: cannot advertise extended displays: {err}");
            self.primary.client.drop_session();
            return;
        }
        info!("anland: consumer session generation {generation}");
        self.primary.session_generation = Some(generation);
        self.primary.frame_state.reset(generation);
        self.pending_text = None;
        self.text_keyboard = None;
        self.primary.buffer_last_rendered_frame = [u64::MAX; ffi::MAX_BUFS];
        self.primary.consumer_dmabufs = [const { None }; ffi::MAX_BUFS];
        self.primary.pending_size = None;
        self.primary.size_adapt_cooldown_until = 0;
        #[cfg(have_anland_audio)]
        unsafe {
            ffi::anland_audio_set_fd(self.primary.client.audio_fd());
        }
        #[cfg(have_anland_audio)]
        {
            let _ = self
                .primary
                .client
                .request_resources(ffi::SERVICE_TYPE_CAMERA, None);
        }
    }

    /// Polls one input event from the consumer.
    fn poll_input(&mut self, niri: &mut Niri) -> Option<SeatInputEvent<input::AnlandInputBackend>> {
        if let Some(event) = self.primary.pending_input() {
            return Some(event);
        }
        if !self.primary.client.connected() {
            return None;
        }
        if self.display_response.is_some() && !self.read_display_response() {
            return None;
        }
        let raw = match self.primary.client.poll_input() {
            Ok(Some(event)) => event,
            Ok(None) => return None,
            Err(err) => {
                warn!("anland: input: {err}");
                self.primary.client.drop_session();
                return None;
            }
        };
        match raw.type_ {
            ffi::INPUT_TYPE_DISPLAY_REFRESH => {
                self.primary
                    .set_refresh(niri, &self.ipc_outputs, raw.refresh_mhz);
            }
            ffi::INPUT_TYPE_DISPLAY_EVENT => self.handle_display_event(niri, raw.display),
            ffi::INPUT_TYPE_CLIPBOARD | ffi::INPUT_TYPE_TEXT_INPUT => {
                match self.primary.client.read_payload(raw.payload_size as usize) {
                    Ok(bytes) if raw.type_ == ffi::INPUT_TYPE_CLIPBOARD => {
                        if let Ok(text) = String::from_utf8(bytes) {
                            self.set_compositor_clipboard(niri, text);
                        }
                    }
                    Ok(bytes) if raw.type_ == ffi::INPUT_TYPE_TEXT_INPUT => {
                        if let Ok(text) = String::from_utf8(bytes) {
                            self.commit_android_text(niri, &text);
                        } else {
                            warn!("anland: invalid UTF-8 in text input");
                        }
                    }
                    Err(err) => {
                        warn!("anland: input payload: {err}");
                        self.primary.client.drop_session();
                    }
                    _ => {}
                }
            }
            ffi::INPUT_TYPE_RESOURCE | ffi::INPUT_TYPE_RESOURCE_INVALID => {
                if raw.resource_type == ffi::SERVICE_TYPE_DISPLAY {
                    self.display_response = Some((raw, Instant::now() + DISPLAY_CONNECT_TIMEOUT));
                    self.read_display_response();
                    return None;
                }
                if raw.fd_count == 0 {
                    #[cfg(have_anland_audio)]
                    if raw.resource_type == ffi::SERVICE_TYPE_CAMERA {
                        unsafe { ffi::anland_camera_clear() };
                    }
                } else if raw.fd_count as usize > 9 {
                    warn!("anland: invalid resource fd count: {}", raw.fd_count);
                    #[cfg(have_anland_audio)]
                    if raw.resource_type == ffi::SERVICE_TYPE_CAMERA {
                        unsafe { ffi::anland_camera_clear() };
                    }
                    self.primary.client.drop_session();
                    return None;
                } else {
                    match self.primary.client.read_fds(100) {
                        Ok(Some(fds)) if fds.len() == raw.fd_count as usize => {
                            #[cfg(have_anland_audio)]
                            if raw.resource_type == ffi::SERVICE_TYPE_CAMERA {
                                if raw.type_ == ffi::INPUT_TYPE_RESOURCE && fds.len() >= 2 {
                                    use std::os::fd::IntoRawFd;
                                    let mut fds = fds
                                        .into_iter()
                                        .map(|fd| fd.into_raw_fd())
                                        .collect::<Vec<_>>();
                                    unsafe {
                                        ffi::anland_camera_set_resources(
                                            fds[0],
                                            fds.as_ptr().add(1),
                                            (fds.len() - 1) as i32,
                                        )
                                    };
                                    fds.clear(); // camera engine now owns all descriptors
                                } else {
                                    unsafe { ffi::anland_camera_clear() };
                                }
                            }
                        }
                        Ok(fds) => {
                            drop(fds);
                            warn!("anland: resource fd count does not match event header");
                            #[cfg(have_anland_audio)]
                            if raw.resource_type == ffi::SERVICE_TYPE_CAMERA {
                                unsafe { ffi::anland_camera_clear() };
                            }
                            self.primary.client.drop_session();
                        }
                        Err(err) => {
                            warn!("anland: resource fds: {err}");
                            self.primary.client.drop_session();
                        }
                    }
                }
            }
            _ => {
                return self
                    .primary
                    .translate_input(niri, &mut self.seat_input, &raw);
            }
        }
        None
    }

    fn handle_display_event(&mut self, niri: &mut Niri, event: ffi::DisplayEvent) {
        if event.id == 0 {
            return;
        }
        match event.action {
            ffi::DISPLAY_EVENT_REMOVE => {
                if self
                    .external_displays
                    .get(&event.id)
                    .is_some_and(|display| display.announcement == event.announcement)
                {
                    self.remove_external_display(event.id);
                }
            }
            ffi::DISPLAY_EVENT_UPDATE => {
                if let Some(display) = self.external_displays.get_mut(&event.id) {
                    if display.announcement == event.announcement
                        && (1..=i32::MAX as u32).contains(&event.refresh_mhz)
                    {
                        display.mode.refresh_mhz = event.refresh_mhz;
                        if let Some(session) = display.session.as_mut() {
                            session.set_refresh(niri, &self.ipc_outputs, event.refresh_mhz);
                        }
                    }
                }
            }
            ffi::DISPLAY_EVENT_ADD => {
                if event.width == 0
                    || event.height == 0
                    || protocol_format_to_fourcc(u32::from(event.format)).is_none()
                    || event.refresh_mhz > i32::MAX as u32
                {
                    return;
                }
                if self
                    .external_displays
                    .get(&event.id)
                    .is_some_and(|display| display.announcement == event.announcement)
                {
                    return;
                }
                self.remove_external_display(event.id);
                let connector = (2..)
                    .find(|id| {
                        self.external_displays
                            .values()
                            .all(|display| display.connector != *id)
                    })
                    .unwrap();
                self.display_serial = self.display_serial.wrapping_add(1).max(1);
                let args = [event.id, self.display_serial, u32::from(event.announcement)];
                if let Err(err) = self
                    .primary
                    .client
                    .request_resources(ffi::SERVICE_TYPE_DISPLAY, Some(args))
                {
                    warn!(
                        "anland: cannot request external display {}: {err}",
                        event.id
                    );
                    self.primary.client.drop_session();
                    return;
                }
                self.external_displays.insert(
                    event.id,
                    ExternalDisplay {
                        serial: self.display_serial,
                        announcement: event.announcement,
                        connector,
                        mode: ffi::Output {
                            width: u32::from(event.width),
                            height: u32::from(event.height),
                            format: u32::from(event.format),
                            refresh_mhz: if event.refresh_mhz == 0 {
                                60_000
                            } else {
                                event.refresh_mhz
                            },
                        },
                        deadline: Instant::now() + DISPLAY_CONNECT_TIMEOUT,
                        session: None,
                    },
                );
            }
            _ => {}
        }
    }

    /// The next input header follows the ancillary descriptor message.
    /// Defer reading that header while the descriptors are still in transit.
    fn read_display_response(&mut self) -> bool {
        let Some((response, deadline)) = self.display_response else {
            return true;
        };
        let fds = match response.fd_count {
            0 => Vec::new(),
            1..=9 => match self.primary.client.read_fds(0) {
                Ok(Some(fds)) if fds.len() == response.fd_count as usize => fds,
                Ok(None) if Instant::now() < deadline => return false,
                _ => {
                    self.primary.client.drop_session();
                    return false;
                }
            },
            _ => {
                self.primary.client.drop_session();
                return false;
            }
        };
        self.display_response = None;
        let id = response.resource_id;
        let Some(display) = self.external_displays.get_mut(&id).filter(|display| {
            display.serial == response.resource_serial && display.session.is_none()
        }) else {
            return true;
        };
        let fds = match fds.try_into() {
            Ok(fds) if response.type_ == ffi::INPUT_TYPE_RESOURCE => fds,
            _ => {
                self.external_displays.remove(&id);
                return true;
            }
        };
        let mode = display.mode;
        let name = format!("anland-{}", display.connector);
        match client::Client::open_direct(fds, mode, &name) {
            Ok(client) => {
                display.session = Some(AnlandOutput::new(
                    client,
                    mode.width,
                    mode.height,
                    mode.refresh_mhz,
                    true,
                ));
            }
            Err(err) => {
                warn!("anland: external display {id}: {err}");
                self.external_displays.remove(&id);
            }
        }
        true
    }

    fn poll_external_displays(&mut self, niri: &mut Niri) {
        let now = Instant::now();
        let mut removed = Vec::new();
        for (&id, display) in &mut self.external_displays {
            let Some(session) = display.session.as_mut() else {
                if now >= display.deadline {
                    removed.push(id);
                }
                continue;
            };
            if session.output.is_none() {
                if now >= display.deadline || !session.client.direct_peer_open() {
                    removed.push(id);
                    continue;
                }
                if session.client.reconnect().is_err() {
                    continue;
                }
                let mode = display.mode;
                let valid = session.client.output().is_ok_and(|actual| {
                    (actual.width, actual.height, actual.format)
                        == (mode.width, mode.height, mode.format)
                });
                let generation = session.client.generation();
                if !valid || generation == 0 {
                    removed.push(id);
                    continue;
                }
                session.session_generation = Some(generation);
                session.frame_state.reset(generation);
                session.screen_refresh = mode.refresh_mhz;
                let name = format!("anland-{}", display.connector);
                session.add_output(niri, &self.ipc_outputs, &name, id.to_string());
                info!("anland: external display {id} connected as {name}");
            }
            if let Err(err) = session.client.pump() {
                debug!("anland: external display {id} pump: {err}");
            }
            if session.client.connected() {
                session.dispatch_scene(niri, &self.ipc_outputs);
            } else {
                removed.push(id);
            }
        }
        for id in removed {
            self.remove_external_display(id);
        }
    }

    fn remove_external_display(&mut self, id: u32) {
        if let Some(session) = self
            .external_displays
            .remove(&id)
            .and_then(|display| display.session)
        {
            self.retiring.push(session);
        }
    }

    fn finish_removed_outputs(state: &mut State) {
        for mut session in mem::take(&mut state.backend.anland().retiring) {
            let releases = state.backend.anland().seat_input.take_releases(session.id);
            session.queue_input_releases(releases);
            while let Some(event) = session.pending_input() {
                state.process_input_event(event);
            }
            if let Some(output) = session.output.take() {
                state.niri.remove_output(&output);
                state
                    .backend
                    .anland()
                    .ipc_outputs
                    .lock()
                    .unwrap()
                    .remove(&session.id);
                state.niri.ipc_outputs_changed = true;
                info!(output = %output.name(), "anland: external display disconnected");
            }
        }
    }

    fn dispatch_external_input(state: &mut State) {
        let ids: Vec<_> = state
            .backend
            .anland()
            .external_displays
            .keys()
            .copied()
            .collect();
        for id in ids {
            for _ in 0..INPUT_BATCH {
                let Some(event) = state
                    .backend
                    .anland()
                    .poll_external_input(&mut state.niri, id)
                else {
                    break;
                };
                state.process_input_event(event);
            }
        }
    }

    fn poll_external_input(
        &mut self,
        niri: &mut Niri,
        id: u32,
    ) -> Option<SeatInputEvent<input::AnlandInputBackend>> {
        let session = self.external_displays.get_mut(&id)?.session.as_mut()?;
        if session.output.is_none() || !session.client.connected() {
            return None;
        }
        if let Some(event) = session.pending_input() {
            return Some(event);
        }
        let raw = match session.client.poll_input() {
            Ok(Some(event)) => event,
            Ok(None) => return None,
            Err(err) => {
                debug!("anland: external display {id} input: {err}");
                self.remove_external_display(id);
                return None;
            }
        };
        match raw.type_ {
            ffi::INPUT_TYPE_DISPLAY_REFRESH => {
                session.set_refresh(niri, &self.ipc_outputs, raw.refresh_mhz);
                None
            }
            ffi::INPUT_TYPE_CLIPBOARD
            | ffi::INPUT_TYPE_TEXT_INPUT
            | ffi::INPUT_TYPE_RESOURCE
            | ffi::INPUT_TYPE_RESOURCE_INVALID
            | ffi::INPUT_TYPE_DISPLAY_EVENT => {
                self.remove_external_display(id);
                None
            }
            _ => session.translate_input(niri, &mut self.seat_input, &raw),
        }
    }

    pub fn render(&mut self, niri: &mut Niri, output: &Output) -> RenderResult {
        let Some(renderer) = self.renderer.as_mut() else {
            return RenderResult::Skipped;
        };
        let session = std::iter::once(&mut self.primary)
            .chain(
                self.external_displays
                    .values_mut()
                    .filter_map(|display| display.session.as_mut()),
            )
            .find(|session| session.output.as_ref() == Some(output));
        match session {
            Some(session) => session.render(niri, output, renderer, &self.ipc_outputs),
            None => RenderResult::Skipped,
        }
    }

    /// Prefer the editor protocol, then use the focused client's keyboard.
    fn commit_android_text(&mut self, niri: &mut Niri, text: &str) {
        if text.is_empty()
            || text.len() > 4000
            || text.contains('\0')
            || self.primary.session_generation.is_none()
        {
            return;
        }
        let handle = niri.seat.text_input();
        let mut delivered = false;
        handle.with_active_text_input(|input, _surface| {
            input.commit_string(Some(text.to_owned()));
            delivered = true;
        });
        if delivered {
            handle.done(false);
        } else if let Some(focus) = TextFocus::current(niri) {
            self.pending_text = Some((focus, text.into()));
        }
    }

    /// Publish text pushed by the consumer as the compositor's clipboard selection.
    fn set_compositor_clipboard(&mut self, niri: &mut Niri, text: String) {
        use smithay::wayland::selection::data_device::set_data_device_selection;
        self.selection_epoch.fetch_add(1, Ordering::AcqRel);
        self.clipboard_read_pending = false;
        let _ = self.selection_rx.try_recv();
        if text.is_empty() {
            return;
        }
        set_data_device_selection(
            &niri.display_handle,
            &niri.seat,
            vec!["text/plain".to_string()],
            Arc::from(text.into_bytes()),
        );
    }

    pub fn import_dmabuf(&mut self, dmabuf: &Dmabuf) -> bool {
        // Import client dmabufs through the GL renderer so the compositor can
        // texture them. (Direct scanout is still not possible: the consumer owns
        // all the buffers.) Returning false here made every client dmabuf buffer
        // fail with a fatal protocol error, forcing clients onto SHM buffers.
        let Some(renderer) = self.renderer.as_mut() else {
            return false;
        };
        match renderer.import_dmabuf(dmabuf, None) {
            Ok(_texture) => true,
            Err(err) => {
                debug!("anland: error importing dmabuf: {err:?}");
                false
            }
        }
    }

    pub fn ipc_outputs(&self) -> Arc<Mutex<IpcOutputMap>> {
        self.ipc_outputs.clone()
    }
}

impl Drop for Anland {
    fn drop(&mut self) {
        if self.disposed {
            return;
        }
        self.disposed = true;
        self.selection_epoch.fetch_add(1, Ordering::AcqRel);
        #[cfg(have_anland_audio)]
        unsafe {
            ffi::anland_audio_stop();
        }
        #[cfg(have_anland_audio)]
        unsafe {
            ffi::anland_camera_stop();
        }
    }
}

fn refresh_interval(refresh_mhz: u32) -> Duration {
    Duration::from_nanos(1_000_000_000_000 / u64::from(refresh_mhz))
}

impl AnlandOutput {
    fn new(client: client::Client, width: u32, height: u32, refresh: u32, direct: bool) -> Self {
        let id = OutputId::next();
        let mut input_backend = input::AnlandInputBackend::new(width, height);
        input_backend.output_id = Some(id);
        Self {
            id,
            client,
            direct,
            frame_state: frame_state::FrameState::new(),
            session_generation: None,
            screen_w: width,
            screen_h: height,
            screen_refresh: refresh,
            output: None,
            damage_tracker: None,
            input_backend,
            pending_input_releases: VecDeque::new(),
            pending_size: None,
            size_adapt_cooldown_until: 0,
            pending_feedback: None,
            frame_seq: 0,
            buffer_last_rendered_frame: [u64::MAX; ffi::MAX_BUFS],
            consumer_dmabufs: [const { None }; ffi::MAX_BUFS],
        }
    }

    fn queue_input_releases(&mut self, releases: Vec<ffi::InputEvent>) {
        self.input_backend.queue_tablet_releases();
        self.client.reset_input();
        self.pending_input_releases.extend(releases);
        self.pending_input_releases
            .extend(self.input_backend.touch_releases());
    }

    fn translate_input(
        &mut self,
        niri: &Niri,
        seat_input: &mut input::SeatInput,
        raw: &ffi::InputEvent,
    ) -> Option<SeatInputEvent<input::AnlandInputBackend>> {
        if !seat_input.track(self.id, raw) {
            return None;
        }
        let pointer_constrained =
            raw.type_ == ffi::INPUT_TYPE_POINTER_MOTION && pointer_capture_active(niri);
        input::translate(&mut self.input_backend, raw, pointer_constrained)
    }

    fn pending_input(&mut self) -> Option<SeatInputEvent<input::AnlandInputBackend>> {
        if let Some(event) = self.input_backend.pop_pending() {
            return Some(event);
        }
        while let Some(release) = self.pending_input_releases.pop_front() {
            if let Some(event) = input::translate(&mut self.input_backend, &release, false) {
                return Some(event);
            }
        }
        None
    }

    fn add_output(
        &mut self,
        niri: &mut Niri,
        ipc_outputs: &Mutex<IpcOutputMap>,
        connector: &str,
        serial: String,
    ) {
        let connector = connector.to_owned();
        let make = "niri".to_string();
        let model = "anland".to_string();

        let output = Output::new(
            connector.clone(),
            PhysicalProperties {
                size: (0, 0).into(),
                subpixel: Subpixel::Unknown,
                make: make.clone(),
                model: model.clone(),
                serial_number: serial.clone(),
            },
        );

        let mode = Mode {
            size: Size::from((self.screen_w as i32, self.screen_h as i32)),
            refresh: self.screen_refresh as i32,
        };
        output.change_current_state(Some(mode), None, None, None);
        output.set_preferred(mode);

        output.user_data().insert_if_missing(|| OutputName {
            connector,
            make: Some(make),
            model: Some(model),
            serial: Some(serial),
        });

        output.user_data().insert_if_missing(|| self.id);
        let physical_properties = output.physical_properties();
        ipc_outputs.lock().unwrap().insert(
            self.id,
            niri_ipc::Output {
                name: output.name(),
                make: physical_properties.make,
                model: physical_properties.model,
                serial: None,
                physical_size: None,
                modes: vec![niri_ipc::Mode {
                    width: self.screen_w as u16,
                    height: self.screen_h as u16,
                    refresh_rate: self.screen_refresh,
                    is_preferred: true,
                }],
                current_mode: Some(0),
                is_custom_mode: true,
                vrr_supported: false,
                vrr_enabled: false,
                logical: None,
            },
        );

        self.output = Some(output.clone());
        self.damage_tracker = Some(OutputDamageTracker::from_output(&output));
        niri.add_output(
            output.clone(),
            Some(refresh_interval(self.screen_refresh)),
            false,
        );
        niri.ipc_outputs_changed = true;
        self.input_backend.scale = output.current_scale().fractional_scale();
    }

    fn set_refresh(&mut self, niri: &mut Niri, ipc_outputs: &Mutex<IpcOutputMap>, refresh: u32) {
        self.update_output_mode(
            niri,
            ipc_outputs,
            self.screen_w as i32,
            self.screen_h as i32,
            refresh,
        );
    }

    fn update_output_mode(
        &mut self,
        niri: &mut Niri,
        ipc_outputs: &Mutex<IpcOutputMap>,
        w: i32,
        h: i32,
        refresh: u32,
    ) {
        let Some(output) = self.output.clone() else {
            return;
        };
        if w <= 0 || h <= 0 {
            return;
        }
        let refresh = if refresh > 0 && refresh <= i32::MAX as u32 {
            refresh
        } else {
            self.screen_refresh
        };
        let size_changed = self.screen_w != w as u32 || self.screen_h != h as u32;
        let refresh_changed = self.screen_refresh != refresh;
        if !size_changed && !refresh_changed {
            return;
        }
        info!("anland: output changed to {w}x{h} @ {refresh} mHz");
        self.screen_w = w as u32;
        self.screen_h = h as u32;
        self.screen_refresh = refresh;
        self.input_backend.native_w = self.screen_w;
        self.input_backend.native_h = self.screen_h;

        let mode = Mode {
            size: Size::from((w, h)),
            refresh: self.screen_refresh as i32,
        };
        output.change_current_state(Some(mode), None, None, None);
        output.set_preferred(mode);
        self.input_backend.scale = output.current_scale().fractional_scale();

        {
            let mut ipc_outputs = ipc_outputs.lock().unwrap();
            if let Some(output) = ipc_outputs.get_mut(&self.id) {
                let mode = &mut output.modes[0];
                mode.width = w.clamp(0, u16::MAX as i32) as u16;
                mode.height = h.clamp(0, u16::MAX as i32) as u16;
                mode.refresh_rate = refresh;
            }
            niri.ipc_outputs_changed = true;
        }

        if refresh_changed {
            if let Some(state) = niri.output_state.get_mut(&output) {
                // Publishing a new wl_output mode does not repace the native
                // clock. Reset its fixed interval; Anland does not expose VRR.
                state.frame_clock =
                    crate::frame_clock::FrameClock::new(Some(refresh_interval(refresh)), false);
            }
        }
        if size_changed {
            self.damage_tracker = Some(OutputDamageTracker::from_output(&output));
            self.buffer_last_rendered_frame = [u64::MAX; ffi::MAX_BUFS];
            niri.output_resized(&output);
            niri.reposition_outputs(None);
        }
        niri.queue_redraw(&output);
    }

    fn dispatch_scene(&mut self, niri: &mut Niri, ipc_outputs: &Mutex<IpcOutputMap>) {
        let events = match self.client.events() {
            Ok(events) => events,
            Err(err) => {
                warn!("anland: scene events: {err}");
                return;
            }
        };
        for event in events {
            let e = event.data;
            match e.type_ {
                client::PRESENTED => {
                    if self.frame_state.presented(e.commit_id)
                        == frame_state::FrameAction::Complete(e.commit_id)
                    {
                        self.on_frame_presented(niri);
                    }
                }
                client::COMMIT_DROPPED => {
                    if self.frame_state.dropped(e.commit_id)
                        == frame_state::FrameAction::Cancel(e.commit_id)
                    {
                        self.pending_feedback = None;
                        if let Some(output) = self.output.as_ref() {
                            if let Some(state) = niri.output_state.get_mut(output) {
                                if matches!(
                                    state.redraw_state,
                                    RedrawState::WaitingForVBlank { .. }
                                ) {
                                    state.redraw_state = RedrawState::Idle;
                                }
                            }
                        }
                    }
                }
                client::RENDER_TARGET_READY => {
                    if self.session_generation == Some(e.generation)
                        && self
                            .frame_state
                            .target_ready(e.generation, e.index, e.count)
                            == frame_state::FrameAction::QueueRedraw
                    {
                        if let Some(output) = self.output.as_ref() {
                            niri.queue_redraw(output);
                        }
                    }
                }
                client::OUTPUT_CHANGED if self.session_generation.is_some() => {
                    let refresh = if self.direct {
                        self.screen_refresh
                    } else {
                        e.refresh_mhz
                    };
                    self.update_output_mode(
                        niri,
                        ipc_outputs,
                        e.width as i32,
                        e.height as i32,
                        refresh,
                    );
                }
                client::BUFFER_RELEASED => { /* Owned release fence closes on drop. */ }
                _ => {}
            }
        }
    }

    fn on_frame_presented(&mut self, niri: &mut Niri) {
        let Some(output) = self.output.as_ref() else {
            return;
        };
        let Some(state) = niri.output_state.get_mut(output) else {
            return;
        };
        if !matches!(state.redraw_state, RedrawState::WaitingForVBlank { .. }) {
            return;
        }
        state.redraw_state = RedrawState::Idle;
        let now = get_monotonic_time();
        if let Some(mut feedback) = self.pending_feedback.take() {
            let refresh = state
                .frame_clock
                .refresh_interval()
                .map(Refresh::Fixed)
                .unwrap_or(Refresh::Unknown);
            // Legacy acknowledgement does not prove physical scanout.
            feedback.presented::<_, smithay::utils::Monotonic>(
                now,
                refresh,
                self.frame_seq,
                wp_presentation_feedback::Kind::Vsync,
            );
        }
        state.frame_clock.presented(now);
    }
    fn render(
        &mut self,
        niri: &mut Niri,
        output: &Output,
        renderer: &mut GlesRenderer,
        ipc_outputs: &Mutex<IpcOutputMap>,
    ) -> RenderResult {
        let span = tracy_client::span!("Anland::render");

        let Some((generation, index)) = self.frame_state.target() else {
            return RenderResult::Skipped;
        };
        let target = match self.client.target() {
            Ok(target)
                if target.generation == generation
                    && target.index == index
                    && target.index < target.count
                    && (target.index as usize) < ffi::MAX_BUFS =>
            {
                target
            }
            _ => return RenderResult::Skipped,
        };
        let idx = target.index as i32;
        let info = &target;
        let Some(format) = protocol_format_to_fourcc(info.format) else {
            if info.format == 43 {
                error!("anland: niri has no native HDR content pipeline; disable 10-bit HDR in the app and reopen the desktop window");
            } else {
                error!(
                    format = info.format,
                    "anland: unsupported consumer pixel format"
                );
            }
            self.client.drop_session();
            return RenderResult::Skipped;
        };
        span.emit_text(&format!(
            "buffer {idx} {}x{} stride {}",
            info.width, info.height, info.stride
        ));

        // The consumer may briefly alternate portrait and landscape buffers
        // while rotating. Only adopt a size that remains stable, but keep
        // rendering during the wait: the consumer's lockstep protocol requires
        // one render completion for every selected buffer.
        let size = output
            .current_mode()
            .map(|m| m.size)
            .unwrap_or(Size::from((0, 0)));
        let buffer_size = (info.width as i32, info.height as i32);
        if (size.w, size.h) == buffer_size {
            self.pending_size = None;
        } else {
            let now_usec = get_monotonic_time().as_micros() as u64;
            let candidate_stable = pending_size_is_stable(
                &mut self.pending_size,
                buffer_size,
                now_usec,
                SIZE_STABILITY_DURATION,
            );
            if candidate_stable && now_usec >= self.size_adapt_cooldown_until {
                self.pending_size = None;
                self.size_adapt_cooldown_until =
                    now_usec.saturating_add(duration_to_micros(SIZE_ADAPT_COOLDOWN));
                self.update_output_mode(
                    niri,
                    ipc_outputs,
                    buffer_size.0,
                    buffer_size.1,
                    self.screen_refresh,
                );
            }
        }

        let render_start = get_monotonic_time();

        let mut dmabuf = match self.consumer_dmabufs[idx as usize].take() {
            Some(dmabuf) => dmabuf,
            None => {
                let dup = match target.fd.try_clone() {
                    Ok(fd) => fd,
                    Err(err) => {
                        warn!("anland: dup dmabuf fd: {err}");
                        if self.direct {
                            self.client.drop_session();
                        }
                        return RenderResult::Skipped;
                    }
                };
                let mut builder = Dmabuf::builder(
                    (info.width as i32, info.height as i32),
                    format,
                    Modifier::from(info.modifier),
                    DmabufFlags::empty(),
                );
                builder.add_plane(
                    dup,
                    0, // Smithay pinned by niri v26.04 requires an explicit plane index.
                    info.offset,
                    info.stride,
                );
                match builder.build() {
                    Some(dmabuf) => dmabuf,
                    None => {
                        error!("anland: failed to build dmabuf");
                        if self.direct {
                            self.client.drop_session();
                        }
                        return RenderResult::Skipped;
                    }
                }
            }
        };

        // Build the render elements for this output.
        let ctx = RenderCtx {
            renderer: &mut *renderer,
            target: RenderTarget::Output,
            xray: None,
        };
        let elements = niri.render_to_vec(ctx, output, true);

        // Buffer age for the damage tracker: how many consumer frames ago this
        // dmabuf was last rendered into. age 0 forces a full redraw (and a
        // re-read of every client buffer), which makes slow software (SHM)
        // clients flicker. A real age lets the damage tracker redraw only what
        // actually changed.
        let frame = self.frame_seq;
        let age = if self.buffer_last_rendered_frame[idx as usize] == u64::MAX {
            0
        } else {
            frame.wrapping_sub(self.buffer_last_rendered_frame[idx as usize]) as usize
        };
        // Do not advance the buffer age until a frame is actually submitted.
        // Failed binds/renders must not make the old pixels look fresh.

        // Render them into the consumer's dmabuf.
        let damage_tracker = self.damage_tracker.as_mut().unwrap();
        let mut target = match renderer.bind(&mut dmabuf) {
            Ok(target) => target,
            Err(err) => {
                warn!("anland: error binding dmabuf: {err}");
                // The bind result still borrows dmabuf in this match arm.
                // A later attempt must reconstruct the import from the owned fd.
                if self.direct {
                    self.client.drop_session();
                }
                return RenderResult::Skipped;
            }
        };
        let res = match damage_tracker.render_output(
            renderer,
            &mut target,
            age,
            &elements,
            Color32F::TRANSPARENT,
        ) {
            Ok(res) => res,
            Err(err) => {
                warn!("anland: error rendering to dmabuf: {err}");
                self.buffer_last_rendered_frame[idx as usize] = u64::MAX;
                drop(target);
                self.consumer_dmabufs[idx as usize] = Some(dmabuf);
                if self.direct {
                    self.client.drop_session();
                }
                return RenderResult::Skipped;
            }
        };
        let RenderOutputResult { sync, states, .. } = res;

        // The target borrows `dmabuf`; drop it now so we can store the dmabuf
        // back into the cache below.
        drop(target);

        let render_dur = get_monotonic_time().saturating_sub(render_start);
        if render_dur > Duration::from_millis(30) {
            info!("anland: SLOW render took {render_dur:?}");
        }

        niri.update_primary_scanout_output(output, &states);

        // Hand a native fence to the consumer so it can wait on the render
        // GPU-side. freedreno/KGSL advertises EGL_ANDROID_native_fence_sync but
        // eglDupNativeFenceFDANDROID fails at runtime (EGL_BAD_PARAMETER), so
        // export() comes up empty even when is_exportable() is true. Without a
        // real fence the consumer presents a half-rendered buffer → flicker /
        // corruption under complex composites. Work around it by blocking on the
        // render fence CPU-side before handing the buffer over.
        let fence = if sync.is_exportable() {
            sync.export()
        } else {
            None
        };
        if fence.is_none() {
            if let Err(err) = sync.wait() {
                warn!("anland: render fence wait failed: {err}");
                self.buffer_last_rendered_frame[idx as usize] = u64::MAX;
                self.consumer_dmabufs[idx as usize] = Some(dmabuf);
                if self.direct {
                    self.client.drop_session();
                }
                return RenderResult::Skipped;
            }
        }
        let commit_id = match self.client.submit(generation, index, fence.as_ref()) {
            Ok(id) => id,
            Err(err) => {
                warn!("anland: frame submit: {err}");
                self.client.drop_session();
                return RenderResult::Skipped;
            }
        };
        if !self.frame_state.submitted(generation, index, commit_id) {
            self.client.drop_session();
            return RenderResult::Skipped;
        }
        // Collect presentation feedback and complete it when the consumer signals
        // buffer-ready.
        self.pending_feedback = Some(niri.take_presentation_feedbacks(output, &states));

        // Mark the frame as in flight. Buffer-ready completes it.
        let output_state = niri.output_state.get_mut(output).unwrap();
        match mem::replace(
            &mut output_state.redraw_state,
            RedrawState::WaitingForVBlank {
                redraw_needed: false,
            },
        ) {
            RedrawState::Idle => unreachable!(),
            RedrawState::Queued => (),
            RedrawState::WaitingForVBlank { .. } => unreachable!(),
            RedrawState::WaitingForEstimatedVBlank(_) => unreachable!(),
            RedrawState::WaitingForEstimatedVBlankAndQueued(token) => {
                niri.event_loop.remove(token);
            }
        }
        output_state.frame_callback_sequence = output_state.frame_callback_sequence.wrapping_add(1);
        self.frame_seq = self.frame_seq.wrapping_add(1);

        self.buffer_last_rendered_frame[idx as usize] = frame;
        // Keep the dmabuf (and thus the renderer's cached EGL image / texture /
        // renderbuffer for it) alive for the next time this buffer index is
        // selected, so we don't recreate EGL images every frame.
        self.consumer_dmabufs[idx as usize] = Some(dmabuf);

        RenderResult::Submitted
    }
}

#[cfg(test)]
mod poll_tests {
    use super::*;

    #[test]
    fn detached_backoff_resets_on_the_first_busy_tick() {
        let mut interval = POLL_INTERVAL;
        for ms in [2, 4, 8, 16, 32, 64, 64, 64] {
            interval = next_poll_interval(interval, false);
            assert_eq!(interval, Duration::from_millis(ms));
        }
        for _ in 0..3 {
            interval = next_poll_interval(interval, true);
            assert_eq!(interval, Duration::from_millis(1));
        }
        assert_eq!(
            next_poll_interval(interval, false),
            Duration::from_millis(2)
        );
    }
}

use crate::models::{now_ms, RunwayTimerState};
use crate::storage::{get_meta, load_state, open_db, query_data_version, save_state, set_meta};
use std::fs::{self, File, OpenOptions};
use std::io::{Seek, SeekFrom, Write};
use std::os::unix::io::AsFd;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};
use wayland_client::protocol::{
    wl_buffer, wl_compositor, wl_registry, wl_region, wl_shm, wl_shm_pool, wl_surface,
};
use wayland_client::{delegate_noop, Connection, Dispatch, QueueHandle};
use wayland_protocols_wlr::layer_shell::v1::client::{zwlr_layer_shell_v1, zwlr_layer_surface_v1};

const META_TBAR_ENABLED: &str = "tbar_enabled";
const PID_FILE_NAME: &str = "tbar.pid";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum BarColor {
    Green,
    Amber,
    Red,
}

impl BarColor {
    fn rgb(self) -> (u8, u8, u8) {
        match self {
            BarColor::Green => (0x4a, 0xde, 0x80),
            BarColor::Amber => (0xfa, 0xcc, 0x15),
            BarColor::Red => (0xf8, 0x71, 0x71),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct RenderKey {
    blocks: u32,
    filled: u32,
    color: BarColor,
    is_running: bool,
    is_completed: bool,
}

fn compute_render_key(timer: &RunwayTimerState, current_ms: i64) -> RenderKey {
    let total_secs = timer.total_seconds().max(60);
    let rem_secs = timer.effective_remaining_seconds(current_ms);
    let blocks = timer.duration_minutes.max(1);
    let is_completed = timer.is_completed(current_ms);

    let filled = if is_completed {
        blocks
    } else {
        ((rem_secs + 59) / 60).min(blocks)
    };

    let pct = (rem_secs as u64 * 100) / (total_secs as u64);
    let color = if is_completed || pct <= 20 {
        BarColor::Red
    } else if pct <= 50 {
        BarColor::Amber
    } else {
        BarColor::Green
    };

    RenderKey {
        blocks,
        filled,
        color,
        is_running: timer.is_running,
        is_completed,
    }
}

fn bar_dimensions(blocks: u32) -> (u32, u32, u32, u32, u32, u32, u32) {
    let block_h = 8u32;
    let slant = 4u32;
    let pad_x = 4u32;
    let pad_y = 2u32;

    // Fit up to ~900px wide even for long timers (e.g. 90-120 mins)
    let (block_w, gap) = if blocks <= 60 {
        (11u32, 3u32)
    } else if blocks <= 90 {
        (8u32, 2u32)
    } else {
        (5u32, 2u32)
    };

    let content_w = blocks * block_w + blocks.saturating_sub(1) * gap + slant;
    let width = pad_x * 2 + content_w;
    let height = pad_y * 2 + block_h;
    (width, height, block_w, block_h, gap, slant, pad_x)
}

/// Renders slanted parallelogram blocks into a premultiplied ARGB8888 pixel buffer.
fn render_tbar_argb8888(key: RenderKey) -> (u32, u32, Vec<u8>) {
    let (width, height, block_w, block_h, gap, slant, pad_x) = bar_dimensions(key.blocks);
    let pad_y = 2u32;
    let mut buf = vec![0u8; (width * height * 4) as usize];

    let (r, g, b) = key.color.rgb();
    let filled_alpha: f32 = if key.is_completed {
        0.92
    } else if key.is_running {
        0.95
    } else {
        0.52
    };
    let empty_alpha: f32 = 0.18;

    let step = block_w + gap;
    let sub_samples = 4u32;
    let inv_samples = 1.0f32 / (sub_samples * sub_samples) as f32;

    for i in 0..key.blocks {
        let is_filled = i < key.filled;
        let base_alpha = if is_filled { filled_alpha } else { empty_alpha };
        let (cr, cg, cb) = if is_filled {
            (r as f32, g as f32, b as f32)
        } else {
            (255.0, 255.0, 255.0)
        };

        let x0 = pad_x + i * step;
        let x_max = (x0 + block_w + slant + 1).min(width);
        let y0 = pad_y;
        let y_max = (y0 + block_h + 1).min(height);

        for py in y0..y_max {
            for px in x0..x_max {
                let mut hits = 0u32;
                for sy in 0..sub_samples {
                    let fy = (py as f32) + (sy as f32 + 0.5) / (sub_samples as f32);
                    if fy < y0 as f32 || fy > (y0 + block_h) as f32 {
                        continue;
                    }
                    // Slant leans right at the top, left at the bottom (matching ▰)
                    let t = (fy - y0 as f32) / (block_h as f32);
                    let left_edge = x0 as f32 + (1.0 - t) * (slant as f32);
                    let right_edge = left_edge + block_w as f32;

                    for sx in 0..sub_samples {
                        let fx = (px as f32) + (sx as f32 + 0.5) / (sub_samples as f32);
                        if fx >= left_edge && fx <= right_edge {
                            hits += 1;
                        }
                    }
                }

                if hits > 0 {
                    let cov = (hits as f32) * inv_samples * base_alpha;
                    let idx = ((py * width + px) * 4) as usize;
                    // Premultiplied ARGB8888 (little-endian: B, G, R, A)
                    let a_u8 = (cov * 255.0).round().clamp(0.0, 255.0) as u8;
                    let r_u8 = (cr * cov).round().clamp(0.0, 255.0) as u8;
                    let g_u8 = (cg * cov).round().clamp(0.0, 255.0) as u8;
                    let b_u8 = (cb * cov).round().clamp(0.0, 255.0) as u8;
                    buf[idx] = b_u8;
                    buf[idx + 1] = g_u8;
                    buf[idx + 2] = r_u8;
                    buf[idx + 3] = a_u8;
                }
            }
        }
    }

    (width, height, buf)
}

pub fn is_tbar_enabled(data_dir: &Path) -> bool {
    match get_meta(data_dir, META_TBAR_ENABLED).as_deref() {
        Some("0") | Some("false") => false,
        _ => true,
    }
}

pub fn set_tbar_enabled(data_dir: &Path, enabled: bool) {
    set_meta(data_dir, META_TBAR_ENABLED, if enabled { "1" } else { "0" });
}

fn pid_file_path(data_dir: &Path) -> PathBuf {
    data_dir.join(PID_FILE_NAME)
}

fn read_live_tbar_pid(data_dir: &Path) -> Option<u32> {
    let content = fs::read_to_string(pid_file_path(data_dir)).ok()?;
    let pid: u32 = content.trim().parse().ok()?;
    if Path::new(&format!("/proc/{pid}")).exists() {
        Some(pid)
    } else {
        let _ = fs::remove_file(pid_file_path(data_dir));
        None
    }
}

pub fn stop_tbar_process(data_dir: &Path) {
    if let Some(pid) = read_live_tbar_pid(data_dir) {
        let _ = Command::new("kill")
            .args(["-TERM", &pid.to_string()])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    }
    let _ = fs::remove_file(pid_file_path(data_dir));
}

pub fn sync_tbar_process(data_dir: &Path, timer: &RunwayTimerState) {
    let should_run = is_tbar_enabled(data_dir) && (timer.is_running || timer.has_started);
    if !should_run {
        stop_tbar_process(data_dir);
        return;
    }

    if read_live_tbar_pid(data_dir).is_some() {
        return;
    }

    if let Ok(exe) = std::env::current_exe() {
        let _ = Command::new(exe)
            .arg("--tbar-overlay")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }
}

pub fn handle_tbar_cli(data_dir: &Path, arg: Option<&str>) {
    if arg == Some("stop") {
        let mut st = load_state(data_dir);
        st.timer = st.timer.reset(None);
        let _ = save_state(data_dir, &st);
        stop_tbar_process(data_dir);
        return;
    }

    let mins = arg
        .and_then(|s| s.parse::<u32>().ok())
        .filter(|&m| m > 0)
        .unwrap_or(60);

    let current_ms = now_ms();
    let mut st = load_state(data_dir);
    st.timer = st.timer.reset_at(Some(mins), current_ms).start(current_ms);
    let _ = save_state(data_dir, &st);
    set_tbar_enabled(data_dir, true);

    stop_tbar_process(data_dir);
    sync_tbar_process(data_dir, &st.timer);
}

struct OverlayApp {
    compositor: Option<wl_compositor::WlCompositor>,
    shm: Option<wl_shm::WlShm>,
    layer_shell: Option<zwlr_layer_shell_v1::ZwlrLayerShellV1>,
    configured: bool,
    closed: bool,
}

impl Dispatch<wl_registry::WlRegistry, ()> for OverlayApp {
    fn event(
        state: &mut Self,
        registry: &wl_registry::WlRegistry,
        event: wl_registry::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_registry::Event::Global {
            name,
            interface,
            version,
        } = event
        {
            match interface.as_str() {
                "wl_compositor" => {
                    state.compositor =
                        Some(registry.bind::<wl_compositor::WlCompositor, _, _>(
                            name,
                            version.min(6),
                            qh,
                            (),
                        ));
                }
                "wl_shm" => {
                    state.shm =
                        Some(registry.bind::<wl_shm::WlShm, _, _>(name, version.min(1), qh, ()));
                }
                "zwlr_layer_shell_v1" => {
                    state.layer_shell = Some(
                        registry.bind::<zwlr_layer_shell_v1::ZwlrLayerShellV1, _, _>(
                            name,
                            version.min(4),
                            qh,
                            (),
                        ),
                    );
                }
                _ => {}
            }
        }
    }
}

impl Dispatch<zwlr_layer_surface_v1::ZwlrLayerSurfaceV1, ()> for OverlayApp {
    fn event(
        state: &mut Self,
        layer_surface: &zwlr_layer_surface_v1::ZwlrLayerSurfaceV1,
        event: zwlr_layer_surface_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match event {
            zwlr_layer_surface_v1::Event::Configure { serial, .. } => {
                layer_surface.ack_configure(serial);
                state.configured = true;
            }
            zwlr_layer_surface_v1::Event::Closed => {
                state.closed = true;
            }
            _ => {}
        }
    }
}

delegate_noop!(OverlayApp: ignore wl_compositor::WlCompositor);
delegate_noop!(OverlayApp: ignore wl_surface::WlSurface);
delegate_noop!(OverlayApp: ignore wl_region::WlRegion);
delegate_noop!(OverlayApp: ignore wl_shm::WlShm);
delegate_noop!(OverlayApp: ignore wl_shm_pool::WlShmPool);
delegate_noop!(OverlayApp: ignore wl_buffer::WlBuffer);
delegate_noop!(OverlayApp: ignore zwlr_layer_shell_v1::ZwlrLayerShellV1);

fn create_shm_file(size: usize) -> std::io::Result<File> {
    let dir = std::env::var_os("XDG_RUNTIME_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/dev/shm"));
    let path = dir.join(format!("ram-notes-tbar-{}.shm", std::process::id()));
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(true)
        .open(&path)?;
    let _ = fs::remove_file(&path);
    file.set_len(size as u64)?;
    Ok(file)
}

pub fn run_overlay(data_dir: &Path) {
    let _ = fs::create_dir_all(data_dir);
    let pid_path = pid_file_path(data_dir);
    let _ = fs::write(&pid_path, std::process::id().to_string());

    let conn = match Connection::connect_to_env() {
        Ok(c) => c,
        Err(e) => {
            eprintln!("tbar overlay: failed to connect to Wayland: {e}");
            let _ = fs::remove_file(&pid_path);
            return;
        }
    };

    let mut event_queue = conn.new_event_queue::<OverlayApp>();
    let qh = event_queue.handle();
    let display = conn.display();
    let _registry = display.get_registry(&qh, ());

    let mut app = OverlayApp {
        compositor: None,
        shm: None,
        layer_shell: None,
        configured: false,
        closed: false,
    };

    if event_queue.roundtrip(&mut app).is_err() {
        let _ = fs::remove_file(&pid_path);
        return;
    }

    let (Some(compositor), Some(shm), Some(layer_shell)) =
        (app.compositor.clone(), app.shm.clone(), app.layer_shell.clone())
    else {
        eprintln!("tbar overlay: compositor does not support zwlr_layer_shell_v1 or wl_shm");
        let _ = fs::remove_file(&pid_path);
        return;
    };

    let mut st = load_state(data_dir);
    if !is_tbar_enabled(data_dir) || (!st.timer.is_running && !st.timer.has_started) {
        let _ = fs::remove_file(&pid_path);
        return;
    }

    let initial_key = compute_render_key(&st.timer, now_ms());
    let (init_w, init_h, _, _, _, _, _) = bar_dimensions(initial_key.blocks);

    let surface = compositor.create_surface(&qh, ());
    let empty_region = compositor.create_region(&qh, ());
    surface.set_input_region(Some(&empty_region));
    empty_region.destroy();

    let layer_surface = layer_shell.get_layer_surface(
        &surface,
        None,
        zwlr_layer_shell_v1::Layer::Overlay,
        "ram-notes-tbar".to_string(),
        &qh,
        (),
    );
    layer_surface.set_anchor(zwlr_layer_surface_v1::Anchor::Top);
    layer_surface.set_exclusive_zone(0);
    layer_surface.set_keyboard_interactivity(zwlr_layer_surface_v1::KeyboardInteractivity::None);
    layer_surface.set_margin(4, 0, 0, 0);
    layer_surface.set_size(init_w, init_h);
    surface.commit();

    while !app.configured && !app.closed {
        if event_queue.blocking_dispatch(&mut app).is_err() {
            let _ = fs::remove_file(&pid_path);
            return;
        }
    }

    let watch_conn = open_db(data_dir).ok();
    let mut last_ver = watch_conn.as_ref().map(query_data_version).unwrap_or(0);
    let mut last_key: Option<RenderKey> = None;
    let mut last_size: (u32, u32) = (init_w, init_h);
    let mut active_pool: Option<wl_shm_pool::WlShmPool> = None;
    let mut active_buffer: Option<wl_buffer::WlBuffer> = None;
    let mut shm_file: Option<File> = None;
    let mut notified_completion = initial_key.is_completed;
    let mut last_tick = Instant::now() - Duration::from_secs(2);

    while !app.closed {
        if let Some(conn_db) = &watch_conn {
            let ver = query_data_version(conn_db);
            if ver != last_ver {
                last_ver = ver;
                st = load_state(data_dir);
                if !st.timer.is_completed(now_ms()) {
                    notified_completion = false;
                }
            }
        }

        if !is_tbar_enabled(data_dir) || (!st.timer.is_running && !st.timer.has_started) {
            break;
        }

        let current_ms = now_ms();
        if st.timer.is_running && st.timer.effective_remaining_seconds(current_ms) == 0 {
            st.timer = st.timer.pause(current_ms);
            let _ = save_state(data_dir, &st);
            if !notified_completion {
                notified_completion = true;
                let _ = Command::new("notify-send")
                    .args(["-u", "critical", "Time's Up", "Runway timer finished."])
                    .spawn();
            }
        }

        if last_tick.elapsed() >= Duration::from_millis(500) {
            last_tick = Instant::now();
            let key = compute_render_key(&st.timer, current_ms);
            if last_key != Some(key) {
                let (w, h, pixels) = render_tbar_argb8888(key);
                if (w, h) != last_size {
                    layer_surface.set_size(w, h);
                    last_size = (w, h);
                }

                if let Ok(mut file) = create_shm_file(pixels.len()) {
                    if file.seek(SeekFrom::Start(0)).is_ok() && file.write_all(&pixels).is_ok() {
                        if let Some(old_buf) = active_buffer.take() {
                            old_buf.destroy();
                        }
                        if let Some(old_pool) = active_pool.take() {
                            old_pool.destroy();
                        }
                        let pool = shm.create_pool(file.as_fd(), pixels.len() as i32, &qh, ());
                        let buffer = pool.create_buffer(
                            0,
                            w as i32,
                            h as i32,
                            (w * 4) as i32,
                            wl_shm::Format::Argb8888,
                            &qh,
                            (),
                        );
                        surface.attach(Some(&buffer), 0, 0);
                        surface.damage_buffer(0, 0, w as i32, h as i32);
                        surface.commit();
                        active_pool = Some(pool);
                        active_buffer = Some(buffer);
                        shm_file = Some(file);
                        last_key = Some(key);
                    }
                }
            }
        }

        let _ = conn.flush();
        if let Some(guard) = conn.prepare_read() {
            let _ = guard.read();
        }
        if event_queue.dispatch_pending(&mut app).is_err() {
            break;
        }
        std::thread::sleep(Duration::from_millis(250));
    }

    drop(shm_file);
    if let Some(buf) = active_buffer.take() {
        buf.destroy();
    }
    if let Some(pool) = active_pool.take() {
        pool.destroy();
    }
    layer_surface.destroy();
    surface.destroy();
    let _ = conn.flush();
    let _ = fs::remove_file(&pid_path);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn render_key_tracks_color_and_blocks() {
        let now = 1_000_000_000i64;
        let timer = RunwayTimerState::default().reset_at(Some(60), now).start(now);
        let key = compute_render_key(&timer, now + 1_000);
        assert_eq!(key.blocks, 60);
        assert_eq!(key.filled, 60);
        assert_eq!(key.color, BarColor::Green);

        // 45% remaining -> Amber
        let key_amber = compute_render_key(&timer, now + 33 * 60 * 1000);
        assert_eq!(key_amber.color, BarColor::Amber);

        // 15% remaining -> Red
        let key_red = compute_render_key(&timer, now + 51 * 60 * 1000);
        assert_eq!(key_red.color, BarColor::Red);
    }

    #[test]
    fn render_tbar_produces_valid_argb_buffer() {
        let key = RenderKey {
            blocks: 10,
            filled: 5,
            color: BarColor::Green,
            is_running: true,
            is_completed: false,
        };
        let (w, h, buf) = render_tbar_argb8888(key);
        assert!(w > 0 && h > 0);
        assert_eq!(buf.len(), (w * h * 4) as usize);
        assert!(buf.iter().any(|&b| b > 0));
    }
}

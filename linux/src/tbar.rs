use crate::models::{now_ms, RunwayTimerState, ThemePreference};
use crate::storage::{
    get_meta, load_state, open_db, query_data_version, save_timer_state, set_meta,
};
use gtk4::cairo;
use gtk4::glib::translate::{FromGlibPtrFull, ToGlibPtr};
use gtk4::pango;
use std::f64::consts::PI;
use std::fs::{self, File, OpenOptions};
use std::io::{Seek, SeekFrom, Write};
use std::os::unix::io::AsFd;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};
use wayland_client::protocol::{
    wl_buffer, wl_callback, wl_compositor, wl_output, wl_pointer, wl_registry, wl_seat, wl_shm,
    wl_shm_pool, wl_surface,
};
use wayland_client::{delegate_noop, Connection, Dispatch, Proxy, QueueHandle, WEnum};
use wayland_protocols::xdg::xdg_output::zv1::client::{zxdg_output_manager_v1, zxdg_output_v1};
use wayland_protocols_wlr::layer_shell::v1::client::{zwlr_layer_shell_v1, zwlr_layer_surface_v1};

const META_TBAR_ENABLED: &str = "tbar_enabled";
const META_TBAR_X: &str = "tbar_x";
const META_TBAR_Y: &str = "tbar_y";
const PID_FILE_NAME: &str = "tbar.pid";
const MAX_SCREEN_COORD: i32 = 16_384;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TbarPosition {
    pub x: i32,
    pub y: i32,
}

impl Default for TbarPosition {
    fn default() -> Self {
        Self { x: 14, y: 14 }
    }
}

const TBAR_WIDTH: u32 = 368;
const TBAR_HEIGHT: u32 = 64;
const BTN_LEFT: u32 = 272;
const WAVE_QUANTIZE_STEPS: u32 = 120;

#[link(name = "pangocairo-1.0")]
extern "C" {
    fn pango_cairo_create_layout(cr: *mut cairo::ffi::cairo_t) -> *mut pango::ffi::PangoLayout;
    fn pango_cairo_show_layout(cr: *mut cairo::ffi::cairo_t, layout: *mut pango::ffi::PangoLayout);
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct RenderKey {
    duration_minutes: u32,
    rem_secs: u32,
    wave_step: u32,
    is_running: bool,
    is_completed: bool,
    is_dark: bool,
    hovered_btn: Option<usize>,
    is_dragging: bool,
}

fn color_for_remaining_fraction(frac: f64) -> (f64, f64, f64) {
    // Matches Android TimerColorWave.kt exactly:
    // 0% Red (#EF4444) -> 10% Orange (#F97316) -> 28% Amber (#FACC15) ->
    // 52% Green (#22C55E) -> 76% Teal (#14B8A6) -> 100% Blue (#3B82F6)
    const STOPS: &[(f64, (f64, f64, f64))] = &[
        (0.00, (0xEF as f64 / 255.0, 0x44 as f64 / 255.0, 0x44 as f64 / 255.0)),
        (0.10, (0xF9 as f64 / 255.0, 0x73 as f64 / 255.0, 0x16 as f64 / 255.0)),
        (0.28, (0xFA as f64 / 255.0, 0xCC as f64 / 255.0, 0x15 as f64 / 255.0)),
        (0.52, (0x22 as f64 / 255.0, 0xC5 as f64 / 255.0, 0x5E as f64 / 255.0)),
        (0.76, (0x14 as f64 / 255.0, 0xB8 as f64 / 255.0, 0xA6 as f64 / 255.0)),
        (1.00, (0x3B as f64 / 255.0, 0x82 as f64 / 255.0, 0xF6 as f64 / 255.0)),
    ];
    let f = frac.clamp(0.0, 1.0);
    if f <= STOPS[0].0 {
        return STOPS[0].1;
    }
    for w in STOPS.windows(2) {
        let (p_f, (pr, pg, pb)) = w[0];
        let (c_f, (cr, cg, cb)) = w[1];
        if f <= c_f {
            let t = (f - p_f) / (c_f - p_f);
            return (
                pr + (cr - pr) * t,
                pg + (cg - pg) * t,
                pb + (cb - pb) * t,
            );
        }
    }
    STOPS[STOPS.len() - 1].1
}

fn compute_remaining_frac(timer: &RunwayTimerState, current_ms: i64) -> f64 {
    let total_ms = (timer.total_seconds() as f64) * 1000.0;
    if total_ms <= 0.0 {
        return 0.0;
    }
    let rem_ms = if timer.is_running {
        timer
            .ends_at_ms
            .map(|e| (e - current_ms).max(0) as f64)
            .unwrap_or_else(|| (timer.effective_remaining_seconds(current_ms) as f64) * 1000.0)
    } else {
        (timer.effective_remaining_seconds(current_ms) as f64) * 1000.0
    };
    (rem_ms / total_ms).clamp(0.0, 1.0)
}

fn compute_render_key(
    timer: &RunwayTimerState,
    theme: ThemePreference,
    current_ms: i64,
    hovered_btn: Option<usize>,
    is_dragging: bool,
) -> RenderKey {
    let rem_secs = timer.effective_remaining_seconds(current_ms);
    let is_completed = timer.is_completed(current_ms);
    let frac = if is_completed {
        0.0
    } else {
        compute_remaining_frac(timer, current_ms)
    };
    RenderKey {
        duration_minutes: timer.duration_minutes.max(1),
        rem_secs,
        wave_step: (frac * WAVE_QUANTIZE_STEPS as f64).round() as u32,
        is_running: timer.is_running && !is_completed,
        is_completed,
        is_dark: matches!(theme, ThemePreference::Ink),
        hovered_btn,
        is_dragging,
    }
}

#[derive(Clone, Copy)]
struct ButtonRect {
    x: f64,
    y: f64,
    w: f64,
    h: f64,
}

fn button_rects() -> [ButtonRect; 4] {
    let weights = [1.15f64, 1.10, 0.85, 0.85];
    let total_w: f64 = weights.iter().sum();
    let pad_x = 6.0;
    let gap = 6.0;
    let avail = (TBAR_WIDTH as f64) - pad_x * 2.0 - gap * 3.0;
    let y = (TBAR_HEIGHT as f64) - 4.0 - 33.0;
    let h = 33.0;
    let mut x = pad_x;
    let mut out = [ButtonRect { x: 0.0, y: 0.0, w: 0.0, h: 0.0 }; 4];
    for (idx, weight) in weights.iter().enumerate() {
        let w = avail * (weight / total_w);
        out[idx] = ButtonRect { x, y, w, h };
        x += w + gap;
    }
    out
}

fn hit_test_button(px: f64, py: f64) -> Option<usize> {
    for (idx, r) in button_rects().iter().enumerate() {
        if px >= r.x && px <= r.x + r.w && py >= r.y && py <= r.y + r.h {
            return Some(idx);
        }
    }
    None
}

fn rounded_rect_path(cr: &cairo::Context, x: f64, y: f64, w: f64, h: f64, r: f64) {
    let r = r.min(w * 0.5).min(h * 0.5);
    cr.new_sub_path();
    cr.arc(x + w - r, y + r, r, -PI * 0.5, 0.0);
    cr.arc(x + w - r, y + h - r, r, 0.0, PI * 0.5);
    cr.arc(x + r, y + h - r, r, PI * 0.5, PI);
    cr.arc(x + r, y + r, r, PI, PI * 1.5);
    cr.close_path();
}

fn add_rtl_spectrum_stops(grad: &cairo::LinearGradient, alpha: f64) {
    grad.add_color_stop_rgba(0.00, 0xEF as f64 / 255.0, 0x44 as f64 / 255.0, 0x44 as f64 / 255.0, alpha);
    grad.add_color_stop_rgba(0.10, 0xF9 as f64 / 255.0, 0x73 as f64 / 255.0, 0x16 as f64 / 255.0, alpha);
    grad.add_color_stop_rgba(0.28, 0xFA as f64 / 255.0, 0xCC as f64 / 255.0, 0x15 as f64 / 255.0, alpha);
    grad.add_color_stop_rgba(0.52, 0x22 as f64 / 255.0, 0xC5 as f64 / 255.0, 0x5E as f64 / 255.0, alpha);
    grad.add_color_stop_rgba(0.76, 0x14 as f64 / 255.0, 0xB8 as f64 / 255.0, 0xA6 as f64 / 255.0, alpha);
    grad.add_color_stop_rgba(1.00, 0x3B as f64 / 255.0, 0x82 as f64 / 255.0, 0xF6 as f64 / 255.0, alpha);
}

fn draw_wave_wash(cr: &cairo::Context, w: f64, h: f64, frac: f64, duration_minutes: u32, is_dark: bool) {
    let waves = ((duration_minutes.max(1) as f64) / 2.0).max(0.5);
    let pad_y = h * 0.16;
    let mid_y = h * 0.45;
    let amp = (h * 0.5 - pad_y).max(4.0);
    let steps = (w as usize).max(160);

    let wave_y = |t: f64| -> f64 {
        let theta = t * waves * 2.0 * PI;
        mid_y - amp * 0.85 * theta.sin()
    };

    // Ghost wave path across full width
    cr.new_path();
    for s in 0..=steps {
        let t = (s as f64) / (steps as f64);
        let px = t * w;
        let py = wave_y(t);
        if s == 0 {
            cr.move_to(px, py);
        } else {
            cr.line_to(px, py);
        }
    }
    if is_dark {
        cr.set_source_rgba(0.58, 0.64, 0.72, 0.18);
    } else {
        cr.set_source_rgba(0.39, 0.45, 0.55, 0.22);
    }
    cr.set_line_width(2.0);
    let _ = cr.stroke();

    if frac <= 0.002 {
        return;
    }

    let fill_right = frac * w;
    let _ = cr.save();
    cr.rectangle(0.0, 0.0, fill_right, h);
    cr.clip();

    // Area fill beneath wave curve
    cr.new_path();
    cr.move_to(0.0, h);
    for s in 0..=steps {
        let t = (s as f64) / (steps as f64);
        cr.line_to(t * w, wave_y(t));
    }
    cr.line_to(w, h);
    cr.close_path();

    let area_grad = cairo::LinearGradient::new(0.0, 0.0, w, 0.0);
    add_rtl_spectrum_stops(&area_grad, if is_dark { 0.34 } else { 0.25 });
    let _ = cr.set_source(&area_grad);
    let _ = cr.fill();

    // Outer glow under wave crest
    cr.new_path();
    for s in 0..=steps {
        let t = (s as f64) / (steps as f64);
        let px = t * w;
        let py = wave_y(t);
        if s == 0 {
            cr.move_to(px, py);
        } else {
            cr.line_to(px, py);
        }
    }
    let glow_grad = cairo::LinearGradient::new(0.0, 0.0, w, 0.0);
    add_rtl_spectrum_stops(&glow_grad, if is_dark { 0.22 } else { 0.14 });
    let _ = cr.set_source(&glow_grad);
    cr.set_line_width(5.2);
    cr.set_line_cap(cairo::LineCap::Round);
    cr.set_line_join(cairo::LineJoin::Round);
    let _ = cr.stroke_preserve();

    // Crisp glowing wave crest stroke
    let crest_grad = cairo::LinearGradient::new(0.0, 0.0, w, 0.0);
    add_rtl_spectrum_stops(&crest_grad, 0.96);
    let _ = cr.set_source(&crest_grad);
    cr.set_line_width(2.5);
    let _ = cr.stroke();

    let _ = cr.restore();

    // Draining vertical edge bar in live remaining-% color
    let (er, eg, eb) = color_for_remaining_fraction(frac);
    let edge_w = 3.5;
    cr.set_source_rgba(er, eg, eb, 0.96);
    cr.rectangle((fill_right - edge_w).max(0.0), 0.0, edge_w, h);
    let _ = cr.fill();
}

fn draw_pango_text(
    cr: &cairo::Context,
    text: &str,
    x: f64,
    y: f64,
    px: f64,
    bold: bool,
    rgba: (f64, f64, f64, f64),
) -> (i32, i32) {
    let layout = unsafe {
        let raw = pango_cairo_create_layout(cr.to_raw_none());
        pango::Layout::from_glib_full(raw)
    };
    let mut fd = pango::FontDescription::from_string("Sans");
    fd.set_weight(if bold {
        pango::Weight::Bold
    } else {
        pango::Weight::Normal
    });
    fd.set_absolute_size(px * (pango::SCALE as f64));
    layout.set_font_description(Some(&fd));
    layout.set_text(text);
    let (tw, th) = layout.pixel_size();
    let _ = cr.save();
    cr.move_to(x, y);
    cr.set_source_rgba(rgba.0, rgba.1, rgba.2, rgba.3);
    unsafe {
        pango_cairo_show_layout(cr.to_raw_none(), layout.to_glib_none().0);
    }
    let _ = cr.restore();
    (tw, th)
}

fn measure_pango_text(cr: &cairo::Context, text: &str, px: f64, bold: bool) -> (i32, i32) {
    let layout = unsafe {
        let raw = pango_cairo_create_layout(cr.to_raw_none());
        pango::Layout::from_glib_full(raw)
    };
    let mut fd = pango::FontDescription::from_string("Sans");
    fd.set_weight(if bold {
        pango::Weight::Bold
    } else {
        pango::Weight::Normal
    });
    fd.set_absolute_size(px * (pango::SCALE as f64));
    layout.set_font_description(Some(&fd));
    layout.set_text(text);
    layout.pixel_size()
}

/// Renders the Linux notification-style timer bar mirroring Android's `TimerNotificationHelper`
/// (`64dp` wave wash + corner time/state micro-badges + Pause/Play/Restart, Terminate, +5m, Set pills).
fn render_tbar_argb8888(key: RenderKey) -> (u32, u32, Vec<u8>) {
    let width = TBAR_WIDTH;
    let height = TBAR_HEIGHT;
    let mut surface =
        cairo::ImageSurface::create(cairo::Format::ARgb32, width as i32, height as i32)
            .expect("cairo surface");
    let cr = cairo::Context::new(&surface).expect("cairo context");

    let wf = width as f64;
    let hf = height as f64;
    let radius = 14.0;

    // Clear transparent
    cr.set_operator(cairo::Operator::Clear);
    let _ = cr.paint();
    cr.set_operator(cairo::Operator::Over);

    // Clip whole card to rounded rectangle
    rounded_rect_path(&cr, 0.5, 0.5, wf - 1.0, hf - 1.0, radius);
    if key.is_dark {
        cr.set_source_rgba(0x0F as f64 / 255.0, 0x17 as f64 / 255.0, 0x2A as f64 / 255.0, 0.94);
    } else {
        cr.set_source_rgba(0xF8 as f64 / 255.0, 0xFA as f64 / 255.0, 0xFC as f64 / 255.0, 0.95);
    }
    let _ = cr.fill_preserve();
    cr.clip();

    // Wavy area wash + glowing crest
    let frac = if key.is_completed {
        0.0
    } else {
        (key.wave_step as f64 / WAVE_QUANTIZE_STEPS as f64).clamp(0.0, 1.0)
    };
    draw_wave_wash(&cr, wf, hf, frac, key.duration_minutes, key.is_dark);

    // Outer subtle card border (highlighted while dragging)
    cr.reset_clip();
    rounded_rect_path(&cr, 0.5, 0.5, wf - 1.0, hf - 1.0, radius);
    if key.is_dragging {
        cr.set_source_rgba(0x38 as f64 / 255.0, 0xBD as f64 / 255.0, 0xF8 as f64 / 255.0, 0.92);
        cr.set_line_width(1.6);
    } else if key.is_dark {
        cr.set_source_rgba(0.28, 0.36, 0.52, 0.72);
        cr.set_line_width(1.0);
    } else {
        cr.set_source_rgba(0.60, 0.67, 0.76, 0.68);
        cr.set_line_width(1.0);
    }
    let _ = cr.stroke();

    // Top-left: live digital remaining time micro-badge (#7DD3FC Sky Cyan)
    let rem_text = if key.is_completed {
        "00:00".to_string()
    } else {
        let h = key.rem_secs / 3600;
        let m = (key.rem_secs % 3600) / 60;
        let s = key.rem_secs % 60;
        if h > 0 {
            format!("{h}:{m:02}:{s:02}")
        } else {
            format!("{m:02}:{s:02}")
        }
    };
    let (time_tw, time_th) = measure_pango_text(&cr, &rem_text, 10.5, true);
    let badge_h = (time_th as f64 + 4.0).max(16.0);
    let time_bw = (time_tw as f64) + 12.0;
    rounded_rect_path(&cr, 8.0, 4.0, time_bw, badge_h, 7.0);
    cr.set_source_rgba(0x0B as f64 / 255.0, 0x12 as f64 / 255.0, 0x20 as f64 / 255.0, 0.82);
    let _ = cr.fill();
    draw_pango_text(
        &cr,
        &rem_text,
        14.0,
        4.0 + (badge_h - time_th as f64) * 0.5,
        10.5,
        true,
        (0x7D as f64 / 255.0, 0xD3 as f64 / 255.0, 0xFC as f64 / 255.0, 1.0),
    );

    // Top-right: timer state micro-badge (Running / Stopped / Done)
    let (state_label, state_rgba) = if key.is_completed {
        ("● Done", (0xF8 as f64 / 255.0, 0x71 as f64 / 255.0, 0x71 as f64 / 255.0, 1.0))
    } else if key.is_running {
        ("● Running", (0x4A as f64 / 255.0, 0xDE as f64 / 255.0, 0x80 as f64 / 255.0, 1.0))
    } else {
        ("● Stopped", (0xFB as f64 / 255.0, 0x92 as f64 / 255.0, 0x3C as f64 / 255.0, 1.0))
    };
    let (st_tw, st_th) = measure_pango_text(&cr, state_label, 10.0, true);
    let st_bw = (st_tw as f64) + 12.0;
    let st_x = wf - 8.0 - st_bw;
    rounded_rect_path(&cr, st_x, 4.0, st_bw, badge_h, 7.0);
    cr.set_source_rgba(0x0B as f64 / 255.0, 0x12 as f64 / 255.0, 0x20 as f64 / 255.0, 0.82);
    let _ = cr.fill();
    draw_pango_text(
        &cr,
        state_label,
        st_x + 6.0,
        4.0 + (badge_h - st_th as f64) * 0.5,
        10.0,
        true,
        state_rgba,
    );

    // Bottom tactile action pills: [Pause/Play/Restart, Terminate, +5m, Set]
    let rects = button_rects();
    let play_pause_label = if key.is_completed {
        "Restart"
    } else if key.is_running {
        "Pause"
    } else {
        "Play"
    };
    let labels = [play_pause_label, "Terminate", "+5m", "Set"];

    for (idx, rect) in rects.iter().enumerate() {
        let hovered = key.hovered_btn == Some(idx);
        let (fill, stroke, text_col) = match idx {
            0 if key.is_running => {
                // Pause -> Red matching TimerNotificationHelper
                let boost = if hovered { 0.12 } else { 0.0 };
                (
                    (0.86, 0.15, 0.15, if key.is_dark { 0.28 + boost } else { 0.18 + boost }),
                    (0.97, 0.44, 0.44, 0.85),
                    if key.is_dark {
                        (0xF8 as f64 / 255.0, 0x71 as f64 / 255.0, 0x71 as f64 / 255.0, 1.0)
                    } else {
                        (0xDC as f64 / 255.0, 0x26 as f64 / 255.0, 0x26 as f64 / 255.0, 1.0)
                    },
                )
            }
            0 => {
                // Play / Restart -> Blue matching TimerNotificationHelper
                let boost = if hovered { 0.12 } else { 0.0 };
                (
                    (0.15, 0.39, 0.92, if key.is_dark { 0.30 + boost } else { 0.20 + boost }),
                    (0.38, 0.65, 0.98, 0.85),
                    if key.is_dark {
                        (0x60 as f64 / 255.0, 0xA5 as f64 / 255.0, 0xFA as f64 / 255.0, 1.0)
                    } else {
                        (0x25 as f64 / 255.0, 0x63 as f64 / 255.0, 0xEB as f64 / 255.0, 1.0)
                    },
                )
            }
            3 => {
                // Set -> Popup action blue-tinted pill
                let boost = if hovered { 0.12 } else { 0.0 };
                (
                    (0.23, 0.51, 0.96, if key.is_dark { 0.24 + boost } else { 0.16 + boost }),
                    (0.38, 0.65, 0.98, 0.65),
                    if key.is_dark {
                        (0xE2 as f64 / 255.0, 0xE8 as f64 / 255.0, 0xF0 as f64 / 255.0, 1.0)
                    } else {
                        (0x1E as f64 / 255.0, 0x3A as f64 / 255.0, 0x8A as f64 / 255.0, 1.0)
                    },
                )
            }
            _ => {
                // Terminate / +5m -> Neutral tactile dark/light pills
                let boost: f64 = if hovered { 0.12 } else { 0.0 };
                if key.is_dark {
                    (
                        (0.06, 0.09, 0.16, 0.78 + boost),
                        (0.58, 0.64, 0.72, 0.40),
                        (0xF1 as f64 / 255.0, 0xF5 as f64 / 255.0, 0xF9 as f64 / 255.0, 1.0),
                    )
                } else {
                    (
                        (1.0, 1.0, 1.0, 0.85 + boost.min(0.14)),
                        (0.28, 0.36, 0.52, 0.35),
                        (0x0F as f64 / 255.0, 0x17 as f64 / 255.0, 0x2A as f64 / 255.0, 1.0),
                    )
                }
            }
        };

        rounded_rect_path(&cr, rect.x, rect.y, rect.w, rect.h, 9.0);
        cr.set_source_rgba(fill.0, fill.1, fill.2, fill.3);
        let _ = cr.fill_preserve();
        cr.set_source_rgba(stroke.0, stroke.1, stroke.2, stroke.3);
        cr.set_line_width(1.1);
        let _ = cr.stroke();

        let (tw, th) = measure_pango_text(&cr, labels[idx], 12.0, true);
        draw_pango_text(
            &cr,
            labels[idx],
            rect.x + (rect.w - tw as f64) * 0.5,
            rect.y + (rect.h - th as f64) * 0.5,
            12.0,
            true,
            text_col,
        );
    }

    drop(cr);
    surface.flush();
    let stride = surface.stride() as usize;
    let raw = surface.data().expect("cairo image data");
    let row_bytes = (width * 4) as usize;
    let pixels = if stride == row_bytes {
        raw.to_vec()
    } else {
        let mut out = Vec::with_capacity(row_bytes * (height as usize));
        for row in 0..(height as usize) {
            let start = row * stride;
            out.extend_from_slice(&raw[start..start + row_bytes]);
        }
        out
    };
    (width, height, pixels)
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

pub fn load_saved_tbar_position(data_dir: &Path) -> Option<TbarPosition> {
    let x = get_meta(data_dir, META_TBAR_X)?.parse::<i32>().ok()?;
    let y = get_meta(data_dir, META_TBAR_Y)?.parse::<i32>().ok()?;
    Some(TbarPosition {
        x: x.clamp(0, MAX_SCREEN_COORD),
        y: y.clamp(0, MAX_SCREEN_COORD),
    })
}

pub fn default_tbar_position(screen_size: Option<(i32, i32)>) -> TbarPosition {
    match screen_size {
        Some((w, _)) => TbarPosition {
            x: (w - TBAR_WIDTH as i32 - 14).max(0),
            y: 14,
        },
        None => TbarPosition::default(),
    }
}

pub fn clamp_tbar_position(pos: TbarPosition, screen_size: Option<(i32, i32)>) -> TbarPosition {
    let max_x = screen_size
        .map(|(w, _)| (w - TBAR_WIDTH as i32).max(0))
        .unwrap_or(MAX_SCREEN_COORD);
    let max_y = screen_size
        .map(|(_, h)| (h - TBAR_HEIGHT as i32).max(0))
        .unwrap_or(MAX_SCREEN_COORD);
    TbarPosition {
        x: pos.x.clamp(0, max_x),
        y: pos.y.clamp(0, max_y),
    }
}

pub fn set_tbar_position(data_dir: &Path, pos: TbarPosition) {
    set_meta(data_dir, META_TBAR_X, &pos.x.clamp(0, MAX_SCREEN_COORD).to_string());
    set_meta(data_dir, META_TBAR_Y, &pos.y.clamp(0, MAX_SCREEN_COORD).to_string());
}

fn apply_layer_position(
    layer_surface: &zwlr_layer_surface_v1::ZwlrLayerSurfaceV1,
    surface: &wl_surface::WlSurface,
    pos: TbarPosition,
) {
    layer_surface.set_anchor(
        zwlr_layer_surface_v1::Anchor::Top | zwlr_layer_surface_v1::Anchor::Left,
    );
    layer_surface.set_exclusive_zone(-1);
    layer_surface.set_margin(pos.y, 0, 0, pos.x);
    surface.commit();
}

fn apply_layer_margin(
    layer_surface: &zwlr_layer_surface_v1::ZwlrLayerSurfaceV1,
    pos: TbarPosition,
) {
    layer_surface.set_margin(pos.y, 0, 0, pos.x);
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
        let timer = load_state(data_dir).timer.reset(None);
        let _ = save_timer_state(data_dir, &timer);
        stop_tbar_process(data_dir);
        return;
    }

    let mins = arg
        .and_then(|s| s.parse::<u32>().ok())
        .filter(|&m| m > 0)
        .unwrap_or(60);

    let current_ms = now_ms();
    let timer = load_state(data_dir).timer.reset_at(Some(mins), current_ms).start(current_ms);
    let _ = save_timer_state(data_dir, &timer);
    set_tbar_enabled(data_dir, true);

    stop_tbar_process(data_dir);
    sync_tbar_process(data_dir, &timer);
}

struct OutputInfo {
    global_name: u32,
    wl_output: wl_output::WlOutput,
    xdg_output: Option<zxdg_output_v1::ZxdgOutputV1>,
    logical_w: Option<i32>,
    logical_h: Option<i32>,
    mode_w: Option<i32>,
    mode_h: Option<i32>,
    scale: i32,
}

impl OutputInfo {
    fn logical_size(&self) -> Option<(i32, i32)> {
        if let (Some(w), Some(h)) = (self.logical_w, self.logical_h) {
            if w > 0 && h > 0 {
                return Some((w, h));
            }
        }
        if let (Some(w), Some(h)) = (self.mode_w, self.mode_h) {
            let s = self.scale.max(1);
            let lw = w / s;
            let lh = h / s;
            if lw > 0 && lh > 0 {
                return Some((lw, lh));
            }
        }
        None
    }
}

struct OverlayApp {
    compositor: Option<wl_compositor::WlCompositor>,
    shm: Option<wl_shm::WlShm>,
    layer_shell: Option<zwlr_layer_shell_v1::ZwlrLayerShellV1>,
    xdg_output_manager: Option<zxdg_output_manager_v1::ZxdgOutputManagerV1>,
    outputs: Vec<OutputInfo>,
    active_output: Option<wl_output::WlOutput>,
    seat: Option<wl_seat::WlSeat>,
    pointer: Option<wl_pointer::WlPointer>,
    pointer_pos: Option<(f64, f64)>,
    hovered_btn: Option<usize>,
    pressed_btn: Option<usize>,
    clicked_btn: Option<usize>,
    pointer_down: bool,
    press_pos: Option<(f64, f64)>,
    is_dragging: bool,
    drag_grab_offset: (f64, f64),
    cur_pos: TbarPosition,
    awaiting_move_frame: Option<Instant>,
    drag_just_finished: bool,
    configured: bool,
    closed: bool,
}

impl OverlayApp {
    fn current_screen_size(&self) -> Option<(i32, i32)> {
        if let Some(active) = &self.active_output {
            if let Some(out) = self.outputs.iter().find(|o| o.wl_output.id() == active.id()) {
                if let Some(sz) = out.logical_size() {
                    return Some(sz);
                }
            }
        }
        self.outputs.iter().find_map(|o| o.logical_size())
    }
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
        match event {
            wl_registry::Event::Global {
                name,
                interface,
                version,
            } => match interface.as_str() {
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
                "zxdg_output_manager_v1" => {
                    if state.xdg_output_manager.is_none() {
                        state.xdg_output_manager = Some(
                            registry.bind::<zxdg_output_manager_v1::ZxdgOutputManagerV1, _, _>(
                                name,
                                version.min(3),
                                qh,
                                (),
                            ),
                        );
                    }
                }
                "wl_output" => {
                    let wl_out = registry.bind::<wl_output::WlOutput, _, _>(
                        name,
                        version.min(4),
                        qh,
                        name,
                    );
                    let xdg_out = state
                        .xdg_output_manager
                        .as_ref()
                        .map(|mgr| mgr.get_xdg_output(&wl_out, qh, name));
                    state.outputs.push(OutputInfo {
                        global_name: name,
                        wl_output: wl_out,
                        xdg_output: xdg_out,
                        logical_w: None,
                        logical_h: None,
                        mode_w: None,
                        mode_h: None,
                        scale: 1,
                    });
                }
                "wl_seat" => {
                    if state.seat.is_none() {
                        state.seat = Some(registry.bind::<wl_seat::WlSeat, _, _>(
                            name,
                            version.min(7),
                            qh,
                            (),
                        ));
                    }
                }
                _ => {}
            },
            wl_registry::Event::GlobalRemove { name } => {
                state.outputs.retain(|o| o.global_name != name);
            }
            _ => {}
        }
    }
}

impl Dispatch<wl_output::WlOutput, u32> for OverlayApp {
    fn event(
        state: &mut Self,
        _: &wl_output::WlOutput,
        event: wl_output::Event,
        global_name: &u32,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Some(out) = state.outputs.iter_mut().find(|o| o.global_name == *global_name) else {
            return;
        };
        match event {
            wl_output::Event::Mode {
                flags: WEnum::Value(flags),
                width,
                height,
                ..
            } => {
                if flags.contains(wl_output::Mode::Current) {
                    out.mode_w = Some(width);
                    out.mode_h = Some(height);
                }
            }
            wl_output::Event::Scale { factor } => {
                out.scale = factor.max(1);
            }
            _ => {}
        }
    }
}

impl Dispatch<zxdg_output_v1::ZxdgOutputV1, u32> for OverlayApp {
    fn event(
        state: &mut Self,
        _: &zxdg_output_v1::ZxdgOutputV1,
        event: zxdg_output_v1::Event,
        global_name: &u32,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let zxdg_output_v1::Event::LogicalSize { width, height } = event {
            if let Some(out) = state.outputs.iter_mut().find(|o| o.global_name == *global_name) {
                out.logical_w = Some(width);
                out.logical_h = Some(height);
            }
        }
    }
}

impl Dispatch<wl_surface::WlSurface, ()> for OverlayApp {
    fn event(
        state: &mut Self,
        _: &wl_surface::WlSurface,
        event: wl_surface::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let wl_surface::Event::Enter { output } = event {
            state.active_output = Some(output);
        }
    }
}

impl Dispatch<wl_callback::WlCallback, ()> for OverlayApp {
    fn event(
        state: &mut Self,
        _: &wl_callback::WlCallback,
        event: wl_callback::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let wl_callback::Event::Done { .. } = event {
            state.awaiting_move_frame = None;
        }
    }
}

impl Dispatch<wl_seat::WlSeat, ()> for OverlayApp {
    fn event(
        state: &mut Self,
        seat: &wl_seat::WlSeat,
        event: wl_seat::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_seat::Event::Capabilities {
            capabilities: WEnum::Value(caps),
        } = event
        {
            if caps.contains(wl_seat::Capability::Pointer) && state.pointer.is_none() {
                state.pointer = Some(seat.get_pointer(qh, ()));
            }
        }
    }
}

impl Dispatch<wl_pointer::WlPointer, ()> for OverlayApp {
    fn event(
        state: &mut Self,
        _: &wl_pointer::WlPointer,
        event: wl_pointer::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match event {
            wl_pointer::Event::Enter {
                surface_x,
                surface_y,
                ..
            } => {
                state.pointer_pos = Some((surface_x, surface_y));
                if !state.is_dragging {
                    state.hovered_btn = hit_test_button(surface_x, surface_y);
                }
            }
            wl_pointer::Event::Motion {
                surface_x,
                surface_y,
                ..
            } => {
                state.pointer_pos = Some((surface_x, surface_y));
                if state.pointer_down && !state.is_dragging {
                    let (px0, py0) = state.press_pos.unwrap_or((surface_x, surface_y));
                    let dx = surface_x - px0;
                    let dy = surface_y - py0;
                    let threshold_sq = if state.pressed_btn.is_some() { 36.0 } else { 4.0 };
                    if dx * dx + dy * dy >= threshold_sq {
                        state.is_dragging = true;
                        state.pressed_btn = None;
                        state.hovered_btn = None;
                        state.drag_grab_offset = (px0, py0);
                    }
                }
                if !state.is_dragging {
                    state.hovered_btn = hit_test_button(surface_x, surface_y);
                }
            }
            wl_pointer::Event::Leave { .. } => {
                if state.is_dragging {
                    state.is_dragging = false;
                    state.awaiting_move_frame = None;
                    state.drag_just_finished = true;
                }
                state.pointer_down = false;
                state.press_pos = None;
                state.pointer_pos = None;
                state.hovered_btn = None;
                state.pressed_btn = None;
            }
            wl_pointer::Event::Button {
                button,
                state: WEnum::Value(btn_state),
                ..
            } => {
                if button == BTN_LEFT {
                    match btn_state {
                        wl_pointer::ButtonState::Pressed => {
                            if let Some((px, py)) = state.pointer_pos {
                                state.pointer_down = true;
                                state.press_pos = Some((px, py));
                                state.is_dragging = false;
                                state.pressed_btn = hit_test_button(px, py);
                                state.drag_grab_offset = (px, py);
                            }
                        }
                        wl_pointer::ButtonState::Released => {
                            if state.is_dragging {
                                state.is_dragging = false;
                                state.awaiting_move_frame = None;
                                state.drag_just_finished = true;
                                state.hovered_btn = state
                                    .pointer_pos
                                    .and_then(|(x, y)| hit_test_button(x, y));
                            } else {
                                let hit = state
                                    .pointer_pos
                                    .and_then(|(x, y)| hit_test_button(x, y));
                                if hit.is_some() && hit == state.pressed_btn {
                                    state.clicked_btn = hit;
                                }
                            }
                            state.pointer_down = false;
                            state.press_pos = None;
                            state.pressed_btn = None;
                        }
                        _ => {}
                    }
                }
            }
            _ => {}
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
delegate_noop!(OverlayApp: ignore wl_shm::WlShm);
delegate_noop!(OverlayApp: ignore wl_shm_pool::WlShmPool);
delegate_noop!(OverlayApp: ignore wl_buffer::WlBuffer);
delegate_noop!(OverlayApp: ignore zwlr_layer_shell_v1::ZwlrLayerShellV1);
delegate_noop!(OverlayApp: ignore zxdg_output_manager_v1::ZxdgOutputManagerV1);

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
        xdg_output_manager: None,
        outputs: Vec::new(),
        active_output: None,
        seat: None,
        pointer: None,
        pointer_pos: None,
        hovered_btn: None,
        pressed_btn: None,
        clicked_btn: None,
        pointer_down: false,
        press_pos: None,
        is_dragging: false,
        drag_grab_offset: (0.0, 0.0),
        cur_pos: TbarPosition::default(),
        awaiting_move_frame: None,
        drag_just_finished: false,
        configured: false,
        closed: false,
    };

    if event_queue.roundtrip(&mut app).is_err() {
        let _ = fs::remove_file(&pid_path);
        return;
    }

    if let Some(mgr) = app.xdg_output_manager.clone() {
        for out in &mut app.outputs {
            if out.xdg_output.is_none() {
                out.xdg_output = Some(mgr.get_xdg_output(&out.wl_output, &qh, out.global_name));
            }
        }
    }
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

    let saved_pos = load_saved_tbar_position(data_dir);
    let initial_screen = app.current_screen_size();
    app.cur_pos = clamp_tbar_position(
        saved_pos.unwrap_or_else(|| default_tbar_position(initial_screen)),
        initial_screen,
    );
    let surface = compositor.create_surface(&qh, ());
    let layer_surface = layer_shell.get_layer_surface(
        &surface,
        None,
        zwlr_layer_shell_v1::Layer::Overlay,
        "ram-notes-tbar".to_string(),
        &qh,
        (),
    );
    layer_surface.set_keyboard_interactivity(zwlr_layer_surface_v1::KeyboardInteractivity::None);
    layer_surface.set_size(TBAR_WIDTH, TBAR_HEIGHT);
    apply_layer_position(&layer_surface, &surface, app.cur_pos);

    while !app.configured && !app.closed {
        if event_queue.blocking_dispatch(&mut app).is_err() {
            let _ = fs::remove_file(&pid_path);
            return;
        }
    }

    let active_screen = app.current_screen_size();
    let adjusted_pos = clamp_tbar_position(
        if saved_pos.is_none() && active_screen != initial_screen {
            default_tbar_position(active_screen)
        } else {
            app.cur_pos
        },
        active_screen,
    );
    if adjusted_pos != app.cur_pos {
        app.cur_pos = adjusted_pos;
        apply_layer_margin(&layer_surface, app.cur_pos);
        surface.commit();
    }

    let watch_conn = open_db(data_dir).ok();
    let mut last_ver = watch_conn.as_ref().map(query_data_version).unwrap_or(0);
    let mut last_key: Option<RenderKey> = None;
    let mut active_pool: Option<wl_shm_pool::WlShmPool> = None;
    let mut active_buffer: Option<wl_buffer::WlBuffer> = None;
    let mut shm_file: Option<File> = None;
    let mut notified_completion = st.timer.is_completed(now_ms());
    let mut last_tick = Instant::now() - Duration::from_secs(2);
    let mut last_db_check = Instant::now();

    while !app.closed {
        let current_ms = now_ms();

        // Handle interactive notification button clicks immediately
        if let Some(btn_idx) = app.clicked_btn.take() {
            match btn_idx {
                0 => {
                    // Play / Pause / Restart
                    if st.timer.is_completed(current_ms) {
                        st.timer = st.timer.reset_at(None, current_ms).start(current_ms);
                        notified_completion = false;
                    } else if st.timer.is_running {
                        st.timer = st.timer.pause(current_ms);
                    } else {
                        st.timer = st.timer.start(current_ms);
                    }
                    let _ = save_timer_state(data_dir, &st.timer);
                    last_key = None;
                }
                1 => {
                    // Terminate
                    st.timer = st.timer.reset_at(None, current_ms);
                    let _ = save_timer_state(data_dir, &st.timer);
                    break;
                }
                2 => {
                    // +5m
                    st.timer = st.timer.extend_by_minutes(5, current_ms);
                    notified_completion = false;
                    let _ = save_timer_state(data_dir, &st.timer);
                    last_key = None;
                }
                3 => {
                    // Set -> launch floating Timer Setter window
                    if let Ok(exe) = std::env::current_exe() {
                        let _ = Command::new(exe)
                            .arg("--timer")
                            .stdin(Stdio::null())
                            .stdout(Stdio::null())
                            .stderr(Stdio::null())
                            .spawn();
                    }
                }
                _ => {}
            }
        }

        let db_poll_interval = if st.timer.is_running {
            Duration::from_millis(250)
        } else {
            Duration::from_millis(500)
        };
        if last_db_check.elapsed() >= db_poll_interval {
            last_db_check = Instant::now();
            if let Some(conn_db) = &watch_conn {
                let ver = query_data_version(conn_db);
                if ver != last_ver {
                    last_ver = ver;
                    st = load_state(data_dir);
                    if !st.timer.is_completed(current_ms) {
                        notified_completion = false;
                    }
                    if !app.is_dragging {
                        if let Some(next_pos) = load_saved_tbar_position(data_dir) {
                            let clamped = clamp_tbar_position(next_pos, app.current_screen_size());
                            if clamped != app.cur_pos {
                                app.cur_pos = clamped;
                                apply_layer_margin(&layer_surface, app.cur_pos);
                                surface.commit();
                            }
                        }
                    }
                    last_key = None;
                }
            }
        }

        if !is_tbar_enabled(data_dir) || (!st.timer.is_running && !st.timer.has_started) {
            break;
        }

        if st.timer.is_running && st.timer.effective_remaining_seconds(current_ms) == 0 {
            st.timer = st.timer.pause(current_ms);
            let _ = save_timer_state(data_dir, &st.timer);
            last_key = None;
            if !notified_completion {
                notified_completion = true;
                let _ = Command::new("notify-send")
                    .args(["-u", "critical", "Time's Up", "Runway timer finished."])
                    .spawn();
            }
        }

        let key = compute_render_key(
            &st.timer,
            st.theme,
            current_ms,
            app.hovered_btn,
            app.is_dragging,
        );
        let needs_immediate = last_key
            .map(|k| k.hovered_btn != key.hovered_btn || k.is_dragging != key.is_dragging)
            .unwrap_or(true);
        if needs_immediate || (last_tick.elapsed() >= Duration::from_millis(250) && last_key != Some(key)) {
            last_tick = Instant::now();
            if last_key != Some(key) {
                let (w, h, pixels) = render_tbar_argb8888(key);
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

        if let Some(started) = app.awaiting_move_frame {
            if started.elapsed() >= Duration::from_millis(25) {
                app.awaiting_move_frame = None;
            }
        }
        if app.is_dragging && app.awaiting_move_frame.is_none() {
            if let Some((px, py)) = app.pointer_pos {
                let dx = (px - app.drag_grab_offset.0).round() as i32;
                let dy = (py - app.drag_grab_offset.1).round() as i32;
                if dx != 0 || dy != 0 {
                    let next = clamp_tbar_position(
                        TbarPosition {
                            x: app.cur_pos.x + dx,
                            y: app.cur_pos.y + dy,
                        },
                        app.current_screen_size(),
                    );
                    if next != app.cur_pos {
                        app.cur_pos = next;
                        apply_layer_margin(&layer_surface, app.cur_pos);
                        surface.frame(&qh, ());
                        surface.commit();
                        let _ = conn.flush();
                        app.awaiting_move_frame = Some(Instant::now());
                    }
                }
            }
        }
        if app.drag_just_finished {
            app.drag_just_finished = false;
            app.cur_pos = clamp_tbar_position(app.cur_pos, app.current_screen_size());
            apply_layer_margin(&layer_surface, app.cur_pos);
            surface.commit();
            set_tbar_position(data_dir, app.cur_pos);
        }

        let sleep_ms = if app.is_dragging || app.pointer_down {
            4
        } else if st.timer.is_running || app.hovered_btn.is_some() {
            100
        } else {
            350
        };
        std::thread::sleep(Duration::from_millis(sleep_ms));
    }

    if app.is_dragging || app.drag_just_finished {
        app.cur_pos = clamp_tbar_position(app.cur_pos, app.current_screen_size());
        set_tbar_position(data_dir, app.cur_pos);
    }
    drop(shm_file);
    if let Some(buf) = active_buffer.take() {
        buf.destroy();
    }
    if let Some(pool) = active_pool.take() {
        pool.destroy();
    }
    if let Some(ptr) = app.pointer.take() {
        ptr.release();
    }
    for out in app.outputs.drain(..) {
        if let Some(xdg) = out.xdg_output {
            xdg.destroy();
        }
        if out.wl_output.version() >= 3 {
            out.wl_output.release();
        }
    }
    if let Some(mgr) = app.xdg_output_manager.take() {
        mgr.destroy();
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
    fn render_key_and_spectrum_track_remaining_fraction() {
        let now = 1_000_000_000i64;
        let timer = RunwayTimerState::default().reset_at(Some(60), now).start(now);
        let key_full = compute_render_key(&timer, ThemePreference::Ink, now + 1_000, None, false);
        assert!(key_full.is_running);
        assert!(!key_full.is_completed);
        assert!(key_full.wave_step >= WAVE_QUANTIZE_STEPS - 2);

        let key_done =
            compute_render_key(&timer, ThemePreference::Paper, now + 61 * 60 * 1000, None, false);
        assert!(key_done.is_completed);
        assert_eq!(key_done.wave_step, 0);

        let (r0, _, b0) = color_for_remaining_fraction(0.0);
        let (r1, _, b1) = color_for_remaining_fraction(1.0);
        assert!(r0 > b0);
        assert!(b1 > r1);
    }

    #[test]
    fn notification_tbar_renders_valid_argb_and_button_hit_tests() {
        let key = RenderKey {
            duration_minutes: 25,
            rem_secs: 1500,
            wave_step: WAVE_QUANTIZE_STEPS,
            is_running: true,
            is_completed: false,
            is_dark: true,
            hovered_btn: Some(0),
            is_dragging: false,
        };
        let (w, h, buf) = render_tbar_argb8888(key);
        assert_eq!((w, h), (TBAR_WIDTH, TBAR_HEIGHT));
        assert_eq!(buf.len(), (w * h * 4) as usize);
        assert!(buf.iter().any(|&b| b > 0));

        let rects = button_rects();
        assert_eq!(hit_test_button(rects[0].x + 5.0, rects[0].y + 5.0), Some(0));
        assert_eq!(hit_test_button(rects[3].x + 5.0, rects[3].y + 5.0), Some(3));
        assert_eq!(hit_test_button(2.0, 2.0), None);
    }

    #[test]
    fn tbar_position_persists_and_clamps_to_screen_bounds() {
        let dir = std::env::temp_dir().join(format!("ram_notes_tbar_pos_{}", now_ms()));
        let _ = fs::remove_dir_all(&dir);
        assert_eq!(load_saved_tbar_position(&dir), None);

        set_tbar_position(&dir, TbarPosition { x: -40, y: 420 });
        let loaded = load_saved_tbar_position(&dir);
        assert_eq!(loaded, Some(TbarPosition { x: 0, y: 420 }));

        let clamped = clamp_tbar_position(
            TbarPosition { x: 5000, y: 5000 },
            Some((1920, 1080)),
        );
        assert_eq!(
            clamped,
            TbarPosition {
                x: 1920 - TBAR_WIDTH as i32,
                y: 1080 - TBAR_HEIGHT as i32,
            }
        );

        let _ = fs::remove_dir_all(&dir);
    }
}

use crate::models::{now_ms, HotState, SubTask, TaskBucket, TaskNote};
use crate::storage::{get_meta, load_state, set_meta};
use gtk4::cairo;
use gtk4::gdk_pixbuf;
use gtk4::gio;
use gtk4::glib;
use gtk4::glib::translate::{FromGlibPtrFull, ToGlibPtr};
use gtk4::pango;
use std::f64::consts::FRAC_PI_2;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const WALLPAPER_ENABLED_KEY: &str = "wallpaper_enabled";

#[link(name = "pangocairo-1.0")]
extern "C" {
    fn pango_cairo_create_layout(cr: *mut cairo::ffi::cairo_t) -> *mut pango::ffi::PangoLayout;
    fn pango_cairo_show_layout(cr: *mut cairo::ffi::cairo_t, layout: *mut pango::ffi::PangoLayout);
}

#[link(name = "cairo")]
extern "C" {
    fn cairo_surface_write_to_png(
        surface: *mut cairo::ffi::cairo_surface_t,
        filename: *const std::ffi::c_char,
    ) -> i32;
}

fn write_surface_to_png(surface: &cairo::ImageSurface, dest: &Path) -> Result<(), String> {
    let c_path = std::ffi::CString::new(dest.to_string_lossy().as_bytes())
        .map_err(|_| format!("Invalid NUL byte in path: {}", dest.display()))?;
    surface.flush();
    let status = unsafe { cairo_surface_write_to_png(surface.to_raw_none(), c_path.as_ptr()) };
    if status != 0 {
        return Err(format!(
            "cairo_surface_write_to_png failed for {} (status {status})",
            dest.display()
        ));
    }
    Ok(())
}

fn create_pango_layout(cr: &cairo::Context) -> pango::Layout {
    unsafe {
        let ptr = pango_cairo_create_layout(cr.to_glib_none().0);
        pango::Layout::from_glib_full(ptr)
    }
}

fn show_pango_layout(cr: &cairo::Context, layout: &pango::Layout) {
    unsafe {
        pango_cairo_show_layout(cr.to_glib_none().0, layout.to_glib_none().0);
    }
}

#[derive(Debug, Clone)]
pub struct WallpaperPaths {
    pub target_dir: PathBuf,
    pub sticky_png: PathBuf,
    pub current_bg_file: PathBuf,
    pub slideshow_dirs: Vec<PathBuf>,
    pub cosmic_base_dir: PathBuf,
    pub cosmic_dark_dir: PathBuf,
    pub cosmic_light_dir: PathBuf,
    pub cosmic_mode_is_dark: PathBuf,
}

impl WallpaperPaths {
    pub fn discover(data_dir: &Path) -> Self {
        let home = std::env::var("HOME")
            .map(PathBuf::from)
            .unwrap_or_else(|_| PathBuf::from("."));
        let config_dir = std::env::var("XDG_CONFIG_HOME")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| home.join(".config"));

        let target_dir = data_dir.join("wallpapers").join("Target");
        let sticky_png = target_dir.join("Sticky.png");
        let current_bg_file = target_dir.join(".current_bg");

        let slideshow_dirs = vec![
            data_dir.join("wallpapers").join("Slideshow"),
            home.join("sticky").join("wallpapers").join("Slideshow"),
        ];

        let cosmic_root = config_dir.join("cosmic");
        Self {
            target_dir,
            sticky_png,
            current_bg_file,
            slideshow_dirs,
            cosmic_base_dir: cosmic_root.join("com.system76.CosmicBackground").join("v1"),
            cosmic_dark_dir: cosmic_root
                .join("com.system76.CosmicBackground.Dark")
                .join("v1"),
            cosmic_light_dir: cosmic_root
                .join("com.system76.CosmicBackground.Light")
                .join("v1"),
            cosmic_mode_is_dark: cosmic_root
                .join("com.system76.CosmicTheme.Mode")
                .join("v1")
                .join("is_dark"),
        }
    }

    fn active_cosmic_conf(&self) -> PathBuf {
        if let Ok(raw) = fs::read_to_string(&self.cosmic_mode_is_dark) {
            if raw.trim().to_ascii_lowercase().starts_with("true") {
                return self.cosmic_dark_dir.join("all");
            }
            return self.cosmic_light_dir.join("all");
        }
        self.cosmic_base_dir.join("all")
    }
}

pub fn is_wallpaper_enabled(data_dir: &Path) -> bool {
    !matches!(
        get_meta(data_dir, WALLPAPER_ENABLED_KEY).as_deref(),
        Some("false")
    )
}

pub fn set_wallpaper_enabled(data_dir: &Path, enabled: bool) {
    set_meta(
        data_dir,
        WALLPAPER_ENABLED_KEY,
        if enabled { "true" } else { "false" },
    );
}

fn is_supported_image(path: &Path) -> bool {
    let Some(ext) = path.extension().and_then(|e| e.to_str()) else {
        return false;
    };
    matches!(
        ext.to_ascii_lowercase().as_str(),
        "jpg" | "jpeg" | "png" | "webp"
    )
}

fn list_slideshow_images(paths: &WallpaperPaths) -> Vec<PathBuf> {
    for dir in &paths.slideshow_dirs {
        let Ok(entries) = fs::read_dir(dir) else {
            continue;
        };
        let mut imgs: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.is_file() && is_supported_image(p))
            .collect();
        imgs.sort();
        if !imgs.is_empty() {
            return imgs;
        }
    }
    Vec::new()
}

fn random_index(len: usize) -> usize {
    if len <= 1 {
        return 0;
    }
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.subsec_nanos() as u64 ^ d.as_secs())
        .unwrap_or(1);
    let pid = std::process::id() as u64;
    let mixed = nanos
        .wrapping_mul(6364136223846793005)
        .wrapping_add(pid ^ 1442695040888963407);
    (mixed as usize) % len
}

fn pick_random_image(paths: &WallpaperPaths) -> Result<PathBuf, String> {
    let imgs = list_slideshow_images(paths);
    if imgs.is_empty() {
        return Err(format!(
            "No slideshow images found in {}",
            paths
                .slideshow_dirs
                .iter()
                .map(|p| p.display().to_string())
                .collect::<Vec<_>>()
                .join(" or ")
        ));
    }
    Ok(imgs[random_index(imgs.len())].clone())
}

fn pick_base_image(paths: &WallpaperPaths, keep_bg: bool) -> Result<PathBuf, String> {
    if keep_bg {
        if let Ok(saved) = fs::read_to_string(&paths.current_bg_file) {
            let trimmed = saved.trim();
            if !trimmed.is_empty() {
                let candidate = PathBuf::from(trimmed);
                if candidate.is_file() {
                    return Ok(candidate);
                }
            }
        }
    }
    let chosen = pick_random_image(paths)?;
    let _ = fs::create_dir_all(&paths.target_dir);
    let _ = atomic_write_bytes(
        &paths.current_bg_file,
        format!("{}\n", chosen.display()).as_bytes(),
    );
    Ok(chosen)
}

fn atomic_write_bytes(dest: &Path, bytes: &[u8]) -> Result<(), String> {
    let parent = dest
        .parent()
        .ok_or_else(|| format!("Invalid destination path: {}", dest.display()))?;
    fs::create_dir_all(parent).map_err(|e| format!("mkdir {}: {e}", parent.display()))?;
    let name = dest
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("file");
    let tmp = parent.join(format!(".{name}.{}.tmp", std::process::id()));
    fs::write(&tmp, bytes).map_err(|e| format!("write {}: {e}", tmp.display()))?;
    fs::rename(&tmp, dest).map_err(|e| {
        let _ = fs::remove_file(&tmp);
        format!("rename {} -> {}: {e}", tmp.display(), dest.display())
    })
}

fn parse_rotation_frequency(raw: &str) -> Option<u64> {
    for line in raw.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("rotation_frequency:") {
            let num = rest.trim().trim_end_matches(',').trim();
            if let Ok(v) = num.parse::<u64>() {
                return Some(v);
            }
        }
    }
    None
}

fn build_cosmic_config(sticky_png: &Path, rotation_frequency: u64) -> String {
    format!(
        "(\n    output: \"all\",\n    source: Path(\"{}\"),\n    filter_by_theme: true,\n    rotation_frequency: {rotation_frequency},\n    filter_method: Lanczos,\n    scaling_mode: Zoom,\n    sampling_method: Alphanumeric,\n)",
        sticky_png.display()
    )
}

fn apply_cosmic_config(paths: &WallpaperPaths) -> Result<(), String> {
    let active_conf = paths.active_cosmic_conf();
    let cur = fs::read_to_string(&active_conf)
        .ok()
        .and_then(|s| parse_rotation_frequency(&s))
        .unwrap_or(300);
    let next_freq = cur.max(300) + 1;
    let body = build_cosmic_config(&paths.sticky_png, next_freq);

    for dir in [
        &paths.cosmic_base_dir,
        &paths.cosmic_dark_dir,
        &paths.cosmic_light_dir,
    ] {
        let conf = dir.join("all");
        atomic_write_bytes(&conf, body.as_bytes())?;
    }
    Ok(())
}

fn swap_clean_image_into_target(paths: &WallpaperPaths, src: &Path) -> Result<(), String> {
    fs::create_dir_all(&paths.target_dir)
        .map_err(|e| format!("mkdir {}: {e}", paths.target_dir.display()))?;
    let tmp = paths
        .target_dir
        .join(format!(".swap-wallpaper.{}.png", std::process::id()));
    fs::copy(src, &tmp).map_err(|e| format!("copy {} -> {}: {e}", src.display(), tmp.display()))?;
    fs::rename(&tmp, &paths.sticky_png).map_err(|e| {
        let _ = fs::remove_file(&tmp);
        format!("rename {}: {e}", e)
    })
}

pub fn apply_clean_wallpaper(data_dir: &Path) -> Result<(), String> {
    let paths = WallpaperPaths::discover(data_dir);
    let img = pick_random_image(&paths)?;
    swap_clean_image_into_target(&paths, &img)?;
    apply_cosmic_config(&paths)
}

pub fn render_and_apply_state(
    data_dir: &Path,
    state: &HotState,
    keep_bg: bool,
    output_override: Option<&Path>,
) -> Result<bool, String> {
    let paths = WallpaperPaths::discover(data_dir);
    let has_tasks = state.buckets.iter().any(|b| !b.tasks.is_empty());
    if !has_tasks && output_override.is_none() {
        apply_clean_wallpaper(data_dir)?;
        return Ok(false);
    }

    let base_img = pick_base_image(&paths, keep_bg)?;
    let out_path = output_override.unwrap_or(&paths.sticky_png);
    render_wallpaper_png(&base_img, state, out_path, now_ms())?;

    if output_override.is_none() {
        apply_cosmic_config(&paths)?;
    }
    Ok(true)
}

// ---------------------------------------------------------------------------
// In-process Rust + Cairo/Pango wallpaper renderer
// ---------------------------------------------------------------------------

fn load_image_as_argb32(path: &Path) -> Result<cairo::ImageSurface, String> {
    let pixbuf = gdk_pixbuf::Pixbuf::from_file(path)
        .map_err(|e| format!("Failed to decode {}: {e}", path.display()))?;
    let width = pixbuf.width();
    let height = pixbuf.height();
    let n_channels = pixbuf.n_channels() as usize;
    let has_alpha = pixbuf.has_alpha();
    let src_stride = pixbuf.rowstride() as usize;
    let pixel_bytes = pixbuf.read_pixel_bytes();
    let src = pixel_bytes.as_ref();

    let mut surface = cairo::ImageSurface::create(cairo::Format::ARgb32, width, height)
        .map_err(|e| format!("Cairo surface create failed: {e}"))?;
    let dst_stride = surface.stride() as usize;

    {
        let mut dst = surface
            .data()
            .map_err(|e| format!("Cairo surface lock failed: {e}"))?;
        for y in 0..(height as usize) {
            let src_row = &src[y * src_stride..];
            let dst_row = &mut dst[y * dst_stride..y * dst_stride + (width as usize) * 4];
            for x in 0..(width as usize) {
                let si = x * n_channels;
                let r = src_row[si] as u32;
                let g = src_row[si + 1] as u32;
                let b = src_row[si + 2] as u32;
                let a = if has_alpha && n_channels >= 4 {
                    src_row[si + 3] as u32
                } else {
                    255
                };
                // Cairo ARGB32 uses native-endian premultiplied 0xAARRGGBB.
                let (pr, pg, pb) = if a == 255 {
                    (r, g, b)
                } else if a == 0 {
                    (0, 0, 0)
                } else {
                    ((r * a + 127) / 255, (g * a + 127) / 255, (b * a + 127) / 255)
                };
                let word = (a << 24) | (pr << 16) | (pg << 8) | pb;
                let di = x * 4;
                dst_row[di..di + 4].copy_from_slice(&word.to_ne_bytes());
            }
        }
    }
    surface.mark_dirty();
    Ok(surface)
}

/// Fast 3-pass separable box blur approximating a Gaussian blur on ARgb32 surfaces.
fn blur_surface_in_place(surface: &mut cairo::ImageSurface, radius: usize, passes: usize) {
    if radius == 0 || passes == 0 {
        return;
    }
    let w = surface.width() as usize;
    let h = surface.height() as usize;
    let stride = surface.stride() as usize;
    if w == 0 || h == 0 {
        return;
    }

    let Ok(mut data) = surface.data() else {
        return;
    };
    let mut buf = vec![0u32; w * h];
    for y in 0..h {
        let row = &data[y * stride..y * stride + w * 4];
        for x in 0..w {
            let i = x * 4;
            buf[y * w + x] = u32::from_ne_bytes([row[i], row[i + 1], row[i + 2], row[i + 3]]);
        }
    }

    let mut tmp = vec![0u32; w * h];
    let window = (radius * 2 + 1) as u32;

    for _ in 0..passes {
        // Horizontal pass
        for y in 0..h {
            let row_off = y * w;
            let (mut sa, mut sr, mut sg, mut sb) = (0u32, 0u32, 0u32, 0u32);
            for dx in -(radius as isize)..=(radius as isize) {
                let sx = dx.clamp(0, (w - 1) as isize) as usize;
                let p = buf[row_off + sx];
                sa += (p >> 24) & 0xff;
                sr += (p >> 16) & 0xff;
                sg += (p >> 8) & 0xff;
                sb += p & 0xff;
            }
            for x in 0..w {
                tmp[row_off + x] =
                    ((sa / window) << 24) | ((sr / window) << 16) | ((sg / window) << 8) | (sb / window);
                let out_x = (x as isize - radius as isize).clamp(0, (w - 1) as isize) as usize;
                let in_x = (x as isize + radius as isize + 1).clamp(0, (w - 1) as isize) as usize;
                let p_out = buf[row_off + out_x];
                let p_in = buf[row_off + in_x];
                sa = sa + ((p_in >> 24) & 0xff) - ((p_out >> 24) & 0xff);
                sr = sr + ((p_in >> 16) & 0xff) - ((p_out >> 16) & 0xff);
                sg = sg + ((p_in >> 8) & 0xff) - ((p_out >> 8) & 0xff);
                sb = sb + (p_in & 0xff) - (p_out & 0xff);
            }
        }

        // Vertical pass
        for x in 0..w {
            let (mut sa, mut sr, mut sg, mut sb) = (0u32, 0u32, 0u32, 0u32);
            for dy in -(radius as isize)..=(radius as isize) {
                let sy = dy.clamp(0, (h - 1) as isize) as usize;
                let p = tmp[sy * w + x];
                sa += (p >> 24) & 0xff;
                sr += (p >> 16) & 0xff;
                sg += (p >> 8) & 0xff;
                sb += p & 0xff;
            }
            for y in 0..h {
                buf[y * w + x] =
                    ((sa / window) << 24) | ((sr / window) << 16) | ((sg / window) << 8) | (sb / window);
                let out_y = (y as isize - radius as isize).clamp(0, (h - 1) as isize) as usize;
                let in_y = (y as isize + radius as isize + 1).clamp(0, (h - 1) as isize) as usize;
                let p_out = tmp[out_y * w + x];
                let p_in = tmp[in_y * w + x];
                sa = sa + ((p_in >> 24) & 0xff) - ((p_out >> 24) & 0xff);
                sr = sr + ((p_in >> 16) & 0xff) - ((p_out >> 16) & 0xff);
                sg = sg + ((p_in >> 8) & 0xff) - ((p_out >> 8) & 0xff);
                sb = sb + (p_in & 0xff) - (p_out & 0xff);
            }
        }
    }

    for y in 0..h {
        let row = &mut data[y * stride..y * stride + w * 4];
        for x in 0..w {
            let i = x * 4;
            row[i..i + 4].copy_from_slice(&buf[y * w + x].to_ne_bytes());
        }
    }
    drop(data);
    surface.mark_dirty();
}

fn rounded_rect_path(cr: &cairo::Context, x: f64, y: f64, w: f64, h: f64, r: f64) {
    let r = r.min(w * 0.5).min(h * 0.5);
    cr.new_sub_path();
    cr.arc(x + w - r, y + r, r, -FRAC_PI_2, 0.0);
    cr.arc(x + w - r, y + h - r, r, 0.0, FRAC_PI_2);
    cr.arc(x + r, y + h - r, r, FRAC_PI_2, std::f64::consts::PI);
    cr.arc(x + r, y + r, r, std::f64::consts::PI, 3.0 * FRAC_PI_2);
    cr.close_path();
}

#[derive(Clone, Copy)]
struct RenderMetrics {
    margin_x: i32,
    margin_y: i32,
    gap_x: i32,
    gap_y: i32,
    card_w: i32,
    max_col_h: i32,
    radius: f64,
    shadow_pad: i32,
    card_pad: i32,
    head_pad_y: i32,
    row_pad_x: i32,
    row_pad_y: i32,
    row_gap: i32,
    head_px: i32,
    title_px: i32,
    meta_px: i32,
    sub_px: i32,
}

impl RenderMetrics {
    fn for_size(img_w: i32, img_h: i32) -> Self {
        let scale = (img_w as f64 / 1920.0).clamp(0.75, 2.2);
        let margin_x = (img_w * 3 / 100).max(24);
        let margin_y = (img_h * 4 / 100).max(24);
        let gap_x = (img_w * 2 / 100).max(16);
        let gap_y = (img_h * 2 / 100).max(14);
        let card_w = (img_w * 23 / 100).clamp(280, 920);
        let max_col_h = (img_h - margin_y * 2).max(160);
        Self {
            margin_x,
            margin_y,
            gap_x,
            gap_y,
            card_w,
            max_col_h,
            radius: 12.0 * scale,
            shadow_pad: (14.0 * scale).round() as i32,
            card_pad: (13.0 * scale).round() as i32,
            head_pad_y: (9.0 * scale).round() as i32,
            row_pad_x: (10.0 * scale).round() as i32,
            row_pad_y: (8.0 * scale).round() as i32,
            row_gap: (7.0 * scale).round() as i32,
            head_px: (17.0 * scale).round().clamp(14.0, 36.0) as i32,
            title_px: (15.5 * scale).round().clamp(13.0, 33.0) as i32,
            meta_px: (12.0 * scale).round().clamp(11.0, 26.0) as i32,
            sub_px: (12.5 * scale).round().clamp(11.0, 27.0) as i32,
        }
    }
}

struct MeasuredTaskRow {
    task: TaskNote,
    urgency_level: u8,
    is_overdue: bool,
    take_time_label: String,
    deadline_label: String,
    sub_summary: Option<String>,
    visible_subtasks: Vec<SubTask>,
    title_h: i32,
    meta_h: i32,
    desc_h: i32,
    subtasks_h: Vec<i32>,
    total_h: i32,
}

struct CardChunk {
    heading: String,
    rows: Vec<MeasuredTaskRow>,
    card_h: i32,
    divider_y: i32,
    head_h: i32,
}

fn make_font_desc(px: i32, bold: bool, italic: bool) -> pango::FontDescription {
    let mut fd = pango::FontDescription::new();
    fd.set_family("Sans");
    fd.set_weight(if bold {
        pango::Weight::Bold
    } else {
        pango::Weight::Normal
    });
    fd.set_style(if italic {
        pango::Style::Italic
    } else {
        pango::Style::Normal
    });
    fd.set_absolute_size((px as f64) * (pango::SCALE as f64));
    fd
}

fn measure_text(
    cr: &cairo::Context,
    text: &str,
    width_px: i32,
    px: i32,
    bold: bool,
    italic: bool,
) -> (i32, i32) {
    let layout = create_pango_layout(cr);
    layout.set_font_description(Some(&make_font_desc(px, bold, italic)));
    layout.set_width(width_px * pango::SCALE);
    layout.set_wrap(pango::WrapMode::WordChar);
    layout.set_text(text);
    layout.pixel_size()
}

fn draw_text(
    cr: &cairo::Context,
    text: &str,
    x: f64,
    y: f64,
    width_px: i32,
    px: i32,
    bold: bool,
    italic: bool,
    rgba: (f64, f64, f64, f64),
    strikethrough: bool,
) {
    let layout = create_pango_layout(cr);
    layout.set_font_description(Some(&make_font_desc(px, bold, italic)));
    layout.set_width(width_px * pango::SCALE);
    layout.set_wrap(pango::WrapMode::WordChar);
    if strikethrough {
        let attrs = pango::AttrList::new();
        attrs.insert(pango::AttrInt::new_strikethrough(true));
        layout.set_attributes(Some(&attrs));
    }
    layout.set_text(text);

    // Subtle 1px drop shadow for crisp readability over glass
    let _ = cr.save();
    cr.move_to(x + 1.0, y + 1.0);
    cr.set_source_rgba(0.0, 0.0, 0.0, 0.55);
    show_pango_layout(cr, &layout);
    cr.move_to(x, y);
    cr.set_source_rgba(rgba.0, rgba.1, rgba.2, rgba.3);
    show_pango_layout(cr, &layout);
    let _ = cr.restore();
}

fn measure_task_row(
    cr: &cairo::Context,
    task: &TaskNote,
    m: &RenderMetrics,
    now_ms_val: i64,
) -> MeasuredTaskRow {
    let inner_w = m.card_w - m.card_pad * 2 - m.row_pad_x * 2 - 6;
    let (_, title_h) = measure_text(cr, &task.title, inner_w, m.title_px, true, false);
    let take_time_label = task.formatted_take_time();
    let deadline_label = task.formatted_deadline(now_ms_val);
    let urgency_level = task.deadline_color_level(now_ms_val);
    let is_overdue = task.deadline_at_ms <= now_ms_val;

    let sub_summary = if !task.is_sub_notes_visible && task.has_sub_notes() {
        if !task.subtasks.is_empty() {
            let done = task.subtasks.iter().filter(|s| s.done).count();
            Some(format!("{done}/{} sub", task.subtasks.len()))
        } else {
            Some("notes".to_string())
        }
    } else {
        None
    };

    let mut meta_parts: Vec<&str> = Vec::new();
    if !take_time_label.is_empty() {
        meta_parts.push(&take_time_label);
    }
    if !deadline_label.is_empty() {
        meta_parts.push(&deadline_label);
    }
    if let Some(s) = &sub_summary {
        meta_parts.push(s.as_str());
    }
    let meta_sample = meta_parts.join(" · ");
    let meta_h = if meta_sample.is_empty() {
        0
    } else {
        measure_text(cr, &meta_sample, inner_w, m.meta_px, false, false).1
    };

    let mut total_h = m.row_pad_y + title_h + if meta_h > 0 { 3 + meta_h } else { 0 } + m.row_pad_y;

    let mut desc_h = 0;
    let mut visible_subtasks = Vec::new();
    let mut subtasks_h = Vec::new();

    if task.is_sub_notes_visible {
        if !task.description.trim().is_empty() {
            let (_, dh) = measure_text(
                cr,
                task.description.trim(),
                inner_w,
                m.sub_px,
                false,
                true,
            );
            desc_h = dh;
            total_h += 5 + desc_h;
        }
        visible_subtasks = task.ordered_subtasks();
        for sub in &visible_subtasks {
            let box_char = if sub.done { "☑" } else { "☐" };
            let line = if sub.has_take_time() {
                format!("{box_char} {} ({})", sub.title, sub.formatted_take_time())
            } else {
                format!("{box_char} {}", sub.title)
            };
            let (_, sh) = measure_text(cr, &line, inner_w, m.sub_px, false, false);
            subtasks_h.push(sh);
            total_h += 4 + sh;
        }
        if desc_h > 0 || !visible_subtasks.is_empty() {
            total_h += 4;
        }
    }

    MeasuredTaskRow {
        task: task.clone(),
        urgency_level,
        is_overdue,
        take_time_label,
        deadline_label,
        sub_summary,
        visible_subtasks,
        title_h,
        meta_h,
        desc_h,
        subtasks_h,
        total_h,
    }
}

fn split_bucket_into_cards(
    cr: &cairo::Context,
    bucket: &TaskBucket,
    m: &RenderMetrics,
    now_ms_val: i64,
) -> Vec<CardChunk> {
    let tasks = bucket.active_tasks(now_ms_val);
    if tasks.is_empty() {
        return Vec::new();
    }

    let raw_title = bucket.name.trim();
    let base_heading = if raw_title.is_empty() {
        "TASK BUCKET".to_string()
    } else {
        raw_title.to_uppercase()
    };

    let head_max_w = m.card_w - m.card_pad * 2;
    let (_, head_h) = measure_text(cr, &base_heading, head_max_w, m.head_px, true, false);
    let divider_y = m.head_pad_y + head_h + m.head_pad_y;
    let chrome_h = divider_y + 1 + m.card_pad * 2;

    let measured: Vec<MeasuredTaskRow> = tasks
        .iter()
        .map(|t| measure_task_row(cr, t, m, now_ms_val))
        .collect();

    let mut groups: Vec<Vec<MeasuredTaskRow>> = Vec::new();
    let mut current: Vec<MeasuredTaskRow> = Vec::new();
    let mut acc_h = chrome_h;

    for row in measured {
        let extra = if current.is_empty() {
            row.total_h
        } else {
            m.row_gap + row.total_h
        };
        if !current.is_empty() && acc_h + extra > m.max_col_h {
            groups.push(current);
            current = Vec::new();
            acc_h = chrome_h + row.total_h;
            current.push(row);
        } else {
            acc_h += extra;
            current.push(row);
        }
    }
    if !current.is_empty() {
        groups.push(current);
    }

    let total_parts = groups.len();
    groups
        .into_iter()
        .enumerate()
        .map(|(idx, rows)| {
            let heading = if total_parts == 1 {
                base_heading.clone()
            } else {
                format!("{base_heading} ({}/{total_parts})", idx + 1)
            };
            let (_, hh) = measure_text(cr, &heading, head_max_w, m.head_px, true, false);
            let div_y = m.head_pad_y + hh + m.head_pad_y;
            let body_h: i32 = rows.iter().map(|r| r.total_h).sum::<i32>()
                + m.row_gap * (rows.len().saturating_sub(1) as i32);
            let card_h = (div_y + 1 + m.card_pad + body_h + m.card_pad).max(70);
            CardChunk {
                heading,
                rows,
                card_h,
                divider_y: div_y,
                head_h: hh,
            }
        })
        .collect()
}

fn draw_card(
    target_surface: &mut cairo::ImageSurface,
    cr: &cairo::Context,
    card: &CardChunk,
    nx: i32,
    ny: i32,
    m: &RenderMetrics,
) -> Result<(), String> {
    let w = m.card_w;
    let h = card.card_h;

    // 1. Soft dark drop shadow
    let sh_w = w + m.shadow_pad * 2;
    let sh_h = h + m.shadow_pad * 2;
    let mut shadow = cairo::ImageSurface::create(cairo::Format::ARgb32, sh_w, sh_h)
        .map_err(|e| format!("Shadow surface failed: {e}"))?;
    {
        let scr = cairo::Context::new(&shadow).map_err(|e| e.to_string())?;
        rounded_rect_path(
            &scr,
            m.shadow_pad as f64,
            m.shadow_pad as f64,
            w as f64,
            h as f64,
            m.radius,
        );
        scr.set_source_rgba(0.0, 0.0, 0.0, 0.45);
        let _ = scr.fill();
    }
    blur_surface_in_place(&mut shadow, 8, 2);

    // 2. Crop background under card and apply frosted-glass blur + dark tint
    let mut glass = cairo::ImageSurface::create(cairo::Format::ARgb32, w, h)
        .map_err(|e| format!("Glass surface failed: {e}"))?;
    {
        let gcr = cairo::Context::new(&glass).map_err(|e| e.to_string())?;
        let _ = gcr.set_source_surface(target_surface, -(nx as f64), -(ny as f64));
        let _ = gcr.paint();
    }
    blur_surface_in_place(&mut glass, 6, 3);

    {
        let gcr = cairo::Context::new(&glass).map_err(|e| e.to_string())?;
        gcr.set_source_rgba(16.0 / 255.0, 20.0 / 255.0, 26.0 / 255.0, 0.78);
        let _ = gcr.paint();
    }

    // 3. Composite drop shadow onto main canvas
    let _ = cr.set_source_surface(
        &shadow,
        (nx - m.shadow_pad) as f64,
        (ny - m.shadow_pad + 5) as f64,
    );
    let _ = cr.paint();

    // 4. Composite rounded frosted glass card onto main canvas
    let _ = cr.save();
    rounded_rect_path(cr, nx as f64, ny as f64, w as f64, h as f64, m.radius);
    cr.clip();
    let _ = cr.set_source_surface(&glass, nx as f64, ny as f64);
    let _ = cr.paint();
    let _ = cr.restore();

    // 5. Outer 1px subtle border + header divider
    rounded_rect_path(
        cr,
        nx as f64 + 0.5,
        ny as f64 + 0.5,
        w as f64 - 1.0,
        h as f64 - 1.0,
        m.radius,
    );
    cr.set_source_rgba(1.0, 1.0, 1.0, 0.14);
    cr.set_line_width(1.0);
    let _ = cr.stroke();

    let div_y = ny as f64 + card.divider_y as f64 + 0.5;
    cr.move_to(nx as f64 + 1.0, div_y);
    cr.line_to((nx + w) as f64 - 1.0, div_y);
    cr.set_source_rgba(1.0, 1.0, 1.0, 0.16);
    let _ = cr.stroke();

    // 6. Card header (soft lavender bold, matching sticky)
    let text_x = (nx + m.card_pad) as f64;
    let head_max_w = w - m.card_pad * 2;
    draw_text(
        cr,
        &card.heading,
        text_x,
        (ny + m.head_pad_y) as f64,
        head_max_w,
        m.head_px,
        true,
        false,
        (0.769, 0.655, 0.906, 1.0), // #c4a7e7
        false,
    );

    // 7. Task rows (modeled on mobile widget: urgency tint + title + duration + deadline + subtasks)
    let mut ry = ny + card.divider_y + 1 + m.card_pad;
    let row_w = w - m.card_pad * 2;
    let inner_w = row_w - m.row_pad_x * 2 - 6;

    for row in &card.rows {
        let urgency = (row.urgency_level as f64) / 10.0;
        let row_bg_alpha = urgency;
        let uses_dark_text = row.urgency_level >= 5;

        let _ = cr.save();
        rounded_rect_path(
            cr,
            text_x,
            ry as f64,
            row_w as f64,
            row.total_h as f64,
            (m.radius * 0.65).max(6.0),
        );
        cr.set_source_rgba(1.0, 1.0, 1.0, row_bg_alpha);
        let _ = cr.fill_preserve();
        cr.set_source_rgba(1.0, 1.0, 1.0, 0.14 + urgency * 0.86);
        cr.set_line_width(1.0);
        let _ = cr.stroke();
        let _ = cr.restore();

        // Left urgency indicator bar
        let bar_color = if row.is_overdue {
            if uses_dark_text {
                (0.863, 0.149, 0.149, 0.95) // #DC2626
            } else {
                (1.0, 0.482, 0.447, 0.95) // #ff7b72 overdue coral
            }
        } else if row.urgency_level >= 6 {
            if uses_dark_text {
                (0.145, 0.388, 0.922, 0.95) // #2563EB
            } else {
                (0.376, 0.647, 0.980, 0.95) // #60a5fa
            }
        } else if row.urgency_level >= 3 {
            (0.478, 0.635, 0.780, 0.80)
        } else {
            (0.580, 0.639, 0.722, 0.45)
        };
        let _ = cr.save();
        rounded_rect_path(
            cr,
            text_x + 3.0,
            ry as f64 + 5.0,
            3.5,
            (row.total_h - 10).max(8) as f64,
            1.75,
        );
        cr.set_source_rgba(bar_color.0, bar_color.1, bar_color.2, bar_color.3);
        let _ = cr.fill();
        let _ = cr.restore();

        let content_x = text_x + (m.row_pad_x as f64) + 5.0;
        let mut cy = ry + m.row_pad_y;

        let title_color = if row.task.is_important {
            if uses_dark_text {
                (0.725, 0.110, 0.110, 0.98) // #B91C1C
            } else {
                (0.988, 0.647, 0.647, 0.98) // #FCA5A5
            }
        } else if uses_dark_text {
            (0.059, 0.090, 0.165, 0.98) // #0F172A
        } else {
            (0.925, 0.945, 0.969, 0.96)
        };
        draw_text(
            cr,
            &row.task.title,
            content_x,
            cy as f64,
            inner_w,
            m.title_px,
            true,
            false,
            title_color,
            false,
        );
        cy += row.title_h;

        if row.meta_h > 0 {
            cy += 3;
            // Take-time + deadline (+ optional collapsed sub summary)
            let meta_color = if row.is_overdue {
                if uses_dark_text {
                    (0.761, 0.255, 0.047, 0.95) // #C2410C
                } else {
                    (1.0, 0.54, 0.50, 0.95)
                }
            } else if uses_dark_text {
                (0.278, 0.333, 0.412, 0.92) // #475569
            } else {
                (0.718, 0.765, 0.812, 0.88)
            };
            let mut rest_parts: Vec<&str> = Vec::new();
            if !row.deadline_label.is_empty() {
                rest_parts.push(&row.deadline_label);
            }
            if let Some(s) = &row.sub_summary {
                rest_parts.push(s.as_str());
            }
            let rest_joined = rest_parts.join(" · ");

            if !row.take_time_label.is_empty() {
                let (time_w, _) = measure_text(
                    cr,
                    &row.take_time_label,
                    inner_w,
                    m.meta_px,
                    true,
                    false,
                );
                let time_color = if uses_dark_text {
                    (0.114, 0.306, 0.847, 0.98) // #1D4ED8
                } else {
                    (0.561, 0.816, 1.0, 0.98) // #8fd0ff
                };
                draw_text(
                    cr,
                    &row.take_time_label,
                    content_x,
                    cy as f64,
                    inner_w,
                    m.meta_px,
                    true,
                    false,
                    time_color,
                    false,
                );
                if !rest_joined.is_empty() {
                    let rest_meta = format!(" · {rest_joined}");
                    draw_text(
                        cr,
                        &rest_meta,
                        content_x + time_w as f64,
                        cy as f64,
                        (inner_w - time_w).max(40),
                        m.meta_px,
                        false,
                        false,
                        meta_color,
                        false,
                    );
                }
            } else if !rest_joined.is_empty() {
                draw_text(
                    cr,
                    &rest_joined,
                    content_x,
                    cy as f64,
                    inner_w,
                    m.meta_px,
                    false,
                    false,
                    meta_color,
                    false,
                );
            }
            cy += row.meta_h;
        }

        if row.task.is_sub_notes_visible {
            if row.desc_h > 0 {
                cy += 5;
                let desc_color = if uses_dark_text {
                    (0.278, 0.333, 0.412, 0.92)
                } else {
                    (0.74, 0.79, 0.84, 0.86)
                };
                draw_text(
                    cr,
                    row.task.description.trim(),
                    content_x,
                    cy as f64,
                    inner_w,
                    m.sub_px,
                    false,
                    true,
                    desc_color,
                    false,
                );
                cy += row.desc_h;
            }
            for (sub, sh) in row.visible_subtasks.iter().zip(row.subtasks_h.iter()) {
                cy += 4;
                let box_char = if sub.done { "☑" } else { "☐" };
                let line = if sub.has_take_time() {
                    format!("{box_char} {} ({})", sub.title, sub.formatted_take_time())
                } else {
                    format!("{box_char} {}", sub.title)
                };
                let sub_rgba = if uses_dark_text {
                    if sub.done {
                        (0.392, 0.455, 0.545, 0.78)
                    } else {
                        (0.118, 0.161, 0.231, 0.94)
                    }
                } else if sub.done {
                    (0.72, 0.77, 0.84, 0.78)
                } else {
                    (0.86, 0.90, 0.94, 0.92)
                };
                draw_text(
                    cr,
                    &line,
                    content_x,
                    cy as f64,
                    inner_w,
                    m.sub_px,
                    false,
                    false,
                    sub_rgba,
                    sub.done,
                );
                cy += *sh;
            }
        }

        ry += row.total_h + m.row_gap;
    }

    let _ = card.head_h;
    Ok(())
}

pub fn render_wallpaper_png(
    base_img: &Path,
    state: &HotState,
    output_png: &Path,
    now_ms_val: i64,
) -> Result<(), String> {
    let surface = load_image_as_argb32(base_img)?;
    let img_w = surface.width();
    let img_h = surface.height();
    let m = RenderMetrics::for_size(img_w, img_h);

    let cr = cairo::Context::new(&surface).map_err(|e| format!("Cairo context failed: {e}"))?;

    let mut cards = Vec::new();
    for bucket in &state.buckets {
        cards.extend(split_bucket_into_cards(&cr, bucket, &m, now_ms_val));
    }

    if !cards.is_empty() {
        let mut col_right_x = img_w - m.margin_x;
        let mut current_y = m.margin_y;

        // Snapshot clean background before compositing cards so frosted glass
        // crops only blur the underlying wallpaper, never prior card shadows.
        let mut clean_bg = cairo::ImageSurface::create(cairo::Format::ARgb32, img_w, img_h)
            .map_err(|e| format!("Clean bg copy failed: {e}"))?;
        {
            let bg_cr = cairo::Context::new(&clean_bg).map_err(|e| e.to_string())?;
            let _ = bg_cr.set_source_surface(&surface, 0.0, 0.0);
            let _ = bg_cr.paint();
        }

        for card in &cards {
            if current_y > m.margin_y && current_y + card.card_h > img_h - m.margin_y {
                col_right_x -= m.card_w + m.gap_x;
                current_y = m.margin_y;
            }
            let nx = (col_right_x - m.card_w).max(m.margin_x).max(0);
            let ny = current_y.max(0);
            draw_card(&mut clean_bg, &cr, card, nx, ny, &m)?;
            current_y += card.card_h + m.gap_y;
        }
    }

    drop(cr);

    let out_parent = output_png
        .parent()
        .ok_or_else(|| format!("Invalid output path: {}", output_png.display()))?;
    fs::create_dir_all(out_parent).map_err(|e| format!("mkdir {}: {e}", out_parent.display()))?;
    let name = output_png
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("Sticky.png");
    let tmp = out_parent.join(format!(".{name}.{}.tmp", std::process::id()));
    write_surface_to_png(&surface, &tmp)?;
    fs::rename(&tmp, output_png).map_err(|e| {
        let _ = fs::remove_file(&tmp);
        format!("rename {} -> {}: {e}", tmp.display(), output_png.display())
    })
}

// ---------------------------------------------------------------------------
// In-process D-Bus session / lock / sleep / shutdown / signal controller
// ---------------------------------------------------------------------------

fn current_uid() -> Option<u32> {
    use std::os::unix::fs::MetadataExt;
    fs::metadata("/proc/self").ok().map(|m| m.uid())
}

/// Checks via in-process D-Bus `org.freedesktop.login1` whether a real user
/// graphical/user session is currently active (prevents rendering on greeter).
/// Fails open if login1 is unreachable so manual/headless runs still work.
pub fn real_session_active() -> bool {
    let Ok(conn) = gio::bus_get_sync(gio::BusType::System, gio::Cancellable::NONE) else {
        return true;
    };
    let Ok(res) = conn.call_sync(
        Some("org.freedesktop.login1"),
        "/org/freedesktop/login1",
        "org.freedesktop.login1.Manager",
        "ListSessions",
        None,
        Some(glib::VariantTy::new("(a(susso))").expect("valid variant type")),
        gio::DBusCallFlags::NONE,
        2000,
        gio::Cancellable::NONE,
    ) else {
        return true;
    };

    let my_uid = current_uid();
    let list = res.child_value(0);
    let mut seen_any = false;
    for idx in 0..list.n_children() {
        let entry = list.child_value(idx);
        let uid = entry.child_value(1).get::<u32>().unwrap_or(u32::MAX);
        if let Some(mine) = my_uid {
            if uid != mine {
                continue;
            }
        }
        seen_any = true;
        let obj_val = entry.child_value(4);
        let Some(path_str) = obj_val.str() else {
            continue;
        };
        let Ok(props_var) = conn.call_sync(
            Some("org.freedesktop.login1"),
            path_str,
            "org.freedesktop.DBus.Properties",
            "GetAll",
            Some(&("org.freedesktop.login1.Session",).into()),
            Some(glib::VariantTy::new("(a{sv})").expect("valid variant type")),
            gio::DBusCallFlags::NONE,
            1500,
            gio::Cancellable::NONE,
        ) else {
            continue;
        };
        let Some(dict) = props_var
            .child_value(0)
            .get::<std::collections::HashMap<String, glib::Variant>>()
        else {
            continue;
        };
        let state = dict.get("State").and_then(|v| v.str()).unwrap_or("");
        let class = dict.get("Class").and_then(|v| v.str()).unwrap_or("");
        let locked_hint = dict
            .get("LockedHint")
            .and_then(|v| v.get::<bool>())
            .unwrap_or(false);
        if state == "active" && class == "user" && !locked_hint {
            return true;
        }
    }

    !seen_any
}

#[derive(Clone)]
pub struct WallpaperController {
    data_dir: PathBuf,
    generation: Arc<AtomicU64>,
    locked: Arc<AtomicBool>,
    tx: mpsc::Sender<RenderCommand>,
    apply_lock: Arc<Mutex<()>>,
}

#[derive(Clone, Copy)]
enum RenderCommand {
    Refresh { keep_bg: bool },
}

impl WallpaperController {
    pub fn start(data_dir: PathBuf) -> Self {
        let (tx, rx) = mpsc::channel::<RenderCommand>();
        let generation = Arc::new(AtomicU64::new(0));
        let locked = Arc::new(AtomicBool::new(false));
        let apply_lock = Arc::new(Mutex::new(()));

        let ctrl = Self {
            data_dir: data_dir.clone(),
            generation: generation.clone(),
            locked: locked.clone(),
            tx: tx.clone(),
            apply_lock: apply_lock.clone(),
        };

        // Latest-wins debounced render worker
        {
            let dir = data_dir.clone();
            let gen = generation.clone();
            let lock_flag = locked.clone();
            let guard = apply_lock.clone();
            std::thread::spawn(move || {
                while let Ok(mut cmd) = rx.recv() {
                    // Coalesce bursts of rapid DB/sync events into one final render
                    std::thread::sleep(Duration::from_millis(90));
                    while let Ok(next) = rx.try_recv() {
                        cmd = next;
                    }
                    let my_gen = gen.load(Ordering::SeqCst);
                    let _g = guard.lock().ok();
                    if gen.load(Ordering::SeqCst) != my_gen {
                        continue;
                    }
                    let RenderCommand::Refresh { keep_bg } = cmd;
                    if lock_flag.load(Ordering::SeqCst)
                        || !is_wallpaper_enabled(&dir)
                        || !real_session_active()
                    {
                        continue;
                    }
                    let state = load_state(&dir);
                    if let Err(e) = render_and_apply_state(&dir, &state, keep_bg, None) {
                        eprintln!("ram-notes daemon: wallpaper render failed: {e}");
                    }
                }
            });
        }

        // In-process D-Bus login1 + SIGTERM/SIGINT watcher
        {
            let ctrl_dbus = ctrl.clone();
            std::thread::spawn(move || {
                run_session_and_signal_loop(ctrl_dbus);
            });
        }

        // Periodic 60s refresh so urgency levels and Overdue labels stay accurate
        {
            let ctrl_tick = ctrl.clone();
            std::thread::spawn(move || loop {
                std::thread::sleep(Duration::from_secs(60));
                ctrl_tick.request_refresh(true);
            });
        }

        ctrl.request_refresh(true);
        ctrl
    }

    pub fn request_refresh(&self, keep_bg: bool) {
        self.generation.fetch_add(1, Ordering::SeqCst);
        let _ = self.tx.send(RenderCommand::Refresh { keep_bg });
    }

    pub fn switch_off_now(&self) {
        self.generation.fetch_add(1, Ordering::SeqCst);
        let _g = self.apply_lock.lock().ok();
        if let Err(e) = apply_clean_wallpaper(&self.data_dir) {
            eprintln!("ram-notes daemon: switch_off_now failed: {e}");
        }
    }
}

fn run_session_and_signal_loop(ctrl: WallpaperController) {
    let main_loop = glib::MainLoop::new(None, false);
    let mut _sys_subs = Vec::new();
    let mut _sess_subs = Vec::new();

    // Keep D-Bus connections alive for the entire lifetime of main_loop.run();
    // dropping the last ref to gio::bus_get_sync closes the connection and drops subscriptions.
    let _sys_conn = gio::bus_get_sync(gio::BusType::System, gio::Cancellable::NONE).ok();
    if let Some(ref conn) = _sys_conn {
        let c_lock = ctrl.clone();
        _sys_subs.push(conn.signal_subscribe(
            None,
            Some("org.freedesktop.login1.Session"),
            Some("Lock"),
            None,
            None,
            gio::DBusSignalFlags::NONE,
            move |_, _, path, _, _, _| {
                eprintln!("ram-notes daemon: Lock signal on {path} -> wallpaper off");
                c_lock.locked.store(true, Ordering::SeqCst);
                c_lock.switch_off_now();
            },
        ));

        let c_unlock = ctrl.clone();
        _sys_subs.push(conn.signal_subscribe(
            None,
            Some("org.freedesktop.login1.Session"),
            Some("Unlock"),
            None,
            None,
            gio::DBusSignalFlags::NONE,
            move |_, _, path, _, _, _| {
                eprintln!("ram-notes daemon: Unlock signal on {path} -> refresh wallpaper");
                c_unlock.locked.store(false, Ordering::SeqCst);
                c_unlock.request_refresh(true);
                crate::sync::notify_daemon_unlock();
            },
        ));

        let c_props = ctrl.clone();
        _sys_subs.push(conn.signal_subscribe(
            None,
            Some("org.freedesktop.DBus.Properties"),
            Some("PropertiesChanged"),
            None,
            Some("org.freedesktop.login1.Session"),
            gio::DBusSignalFlags::NONE,
            move |_, _, path, _, _, params| {
                let Some(changed) = params
                    .child_value(1)
                    .get::<std::collections::HashMap<String, glib::Variant>>()
                else {
                    return;
                };
                if let Some(val) = changed.get("LockedHint").and_then(|v| v.get::<bool>()) {
                    eprintln!("ram-notes daemon: LockedHint={val} on {path}");
                    c_props.locked.store(val, Ordering::SeqCst);
                    if val {
                        c_props.switch_off_now();
                    } else {
                        c_props.request_refresh(true);
                        crate::sync::notify_daemon_unlock();
                    }
                }
            },
        ));

        let c_sleep = ctrl.clone();
        _sys_subs.push(conn.signal_subscribe(
            None,
            Some("org.freedesktop.login1.Manager"),
            Some("PrepareForSleep"),
            Some("/org/freedesktop/login1"),
            None,
            gio::DBusSignalFlags::NONE,
            move |_, _, _, _, _, params| {
                let starting = params.child_value(0).get::<bool>().unwrap_or(false);
                eprintln!("ram-notes daemon: PrepareForSleep={starting}");
                if starting {
                    c_sleep.locked.store(true, Ordering::SeqCst);
                    c_sleep.switch_off_now();
                } else {
                    c_sleep.locked.store(false, Ordering::SeqCst);
                    c_sleep.request_refresh(true);
                    crate::sync::notify_daemon_unlock();
                }
            },
        ));

        _sys_subs.push(conn.signal_subscribe(
            None,
            Some("org.freedesktop.NetworkManager"),
            Some("StateChanged"),
            Some("/org/freedesktop/NetworkManager"),
            None,
            gio::DBusSignalFlags::NONE,
            move |_, _, _, _, _, _| {
                crate::sync::notify_daemon_network_changed();
            },
        ));

        _sys_subs.push(conn.signal_subscribe(
            None,
            Some("org.freedesktop.DBus.Properties"),
            Some("PropertiesChanged"),
            Some("/org/freedesktop/NetworkManager"),
            Some("org.freedesktop.NetworkManager"),
            gio::DBusSignalFlags::NONE,
            move |_, _, _, _, _, _| {
                crate::sync::notify_daemon_network_changed();
            },
        ));

        let c_shutdown = ctrl.clone();
        _sys_subs.push(conn.signal_subscribe(
            None,
            Some("org.freedesktop.login1.Manager"),
            Some("PrepareForShutdown"),
            Some("/org/freedesktop/login1"),
            None,
            gio::DBusSignalFlags::NONE,
            move |_, _, _, _, _, params| {
                let starting = params.child_value(0).get::<bool>().unwrap_or(false);
                eprintln!("ram-notes daemon: PrepareForShutdown={starting}");
                if starting {
                    c_shutdown.locked.store(true, Ordering::SeqCst);
                    c_shutdown.switch_off_now();
                }
            },
        ));
    }

    let _sess_conn = gio::bus_get_sync(gio::BusType::Session, gio::Cancellable::NONE).ok();
    if let Some(ref sess_conn) = _sess_conn {
        let c_ss = ctrl.clone();
        _sess_subs.push(sess_conn.signal_subscribe(
            None,
            Some("org.freedesktop.ScreenSaver"),
            Some("ActiveChanged"),
            None,
            None,
            gio::DBusSignalFlags::NONE,
            move |_, _, _, _, _, params| {
                let active = params.child_value(0).get::<bool>().unwrap_or(false);
                eprintln!("ram-notes daemon: ScreenSaver ActiveChanged={active}");
                c_ss.locked.store(active, Ordering::SeqCst);
                if active {
                    c_ss.switch_off_now();
                } else {
                    c_ss.request_refresh(true);
                    crate::sync::notify_daemon_unlock();
                }
            },
        ));
    }

    eprintln!(
        "ram-notes daemon: lock/session watcher active (sys_subs={}, sess_subs={})",
        _sys_subs.len(),
        _sess_subs.len()
    );

    // Logout / service stop: clean wallpaper immediately before exiting
    for sig in [15_i32, 2_i32] {
        let c_sig = ctrl.clone();
        let ml = main_loop.clone();
        glib::unix_signal_add(sig, move || {
            eprintln!("ram-notes daemon: received signal {sig} -> wallpaper off");
            c_sig.locked.store(true, Ordering::SeqCst);
            c_sig.switch_off_now();
            ml.quit();
            std::process::exit(0);
        });
    }

    main_loop.run();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_and_increments_cosmic_rotation_frequency() {
        let sample = "(\n    output: \"all\",\n    rotation_frequency: 368,\n)";
        assert_eq!(parse_rotation_frequency(sample), Some(368));
        let built = build_cosmic_config(Path::new("/tmp/Sticky.png"), 369);
        assert!(built.contains("Path(\"/tmp/Sticky.png\")"));
        assert_eq!(parse_rotation_frequency(&built), Some(369));
    }

    #[test]
    fn renders_wallpaper_png_from_hot_state() {
        let tmp = std::env::temp_dir().join(format!("ram_notes_wp_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();

        let base = tmp.join("base.png");
        let surf = cairo::ImageSurface::create(cairo::Format::ARgb32, 1280, 720).unwrap();
        {
            let cr = cairo::Context::new(&surf).unwrap();
            cr.set_source_rgb(0.1, 0.16, 0.24);
            let _ = cr.paint();
        }
        write_surface_to_png(&surf, &base).unwrap();

        let mut state = HotState::default();
        let now = now_ms();
        state.buckets[0].name = "Focus Now".to_string();
        state.buckets[0].tasks.push(TaskNote {
            id: "t1".into(),
            title: "Ship native Rust wallpaper generator".into(),
            description: "Includes frosted glass & subtasks".into(),
            take_time_minutes: 25,
            manual_take_time: false,
            deadline_at_ms: now + 3600_000,
            created_at_ms: now,
            updated_at_ms: now,
            is_sub_notes_visible: true,
            subtasks: vec![SubTask {
                id: "s1".into(),
                title: "Verify Pango layout".into(),
                take_time_minutes: 10,
                done: true,
                created_at_ms: now,
                ..Default::default()
            }],
            ..Default::default()
        });

        let out = tmp.join("out.png");
        render_wallpaper_png(&base, &state, &out, now).unwrap();
        assert!(out.is_file());
        assert!(fs::metadata(&out).unwrap().len() > 1000);
        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn real_session_active_runs_without_panic() {
        let _ = real_session_active();
    }
}

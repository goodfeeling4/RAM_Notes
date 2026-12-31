use crate::icons::{fixed_icon_button, update_icon_only_button};
use crate::models::ThemePreference;
use crate::storage::{
    default_md_filename, get_external_md_link, md_doc_disk_path, sanitize_md_filename,
    set_external_md_link,
};
use gtk4::gdk;
use gtk4::gio;
use gtk4::glib;
use gtk4::pango;
use gtk4::prelude::*;
use gtk4::{
    Align, Box as GtkBox, Button, CheckButton, Entry, Expander, FileDialog, FileFilter, Grid,
    Label, Orientation, Paned, Picture, PolicyType, ScrolledWindow, Separator, TextBuffer,
    TextTag, TextView, Window, WrapMode,
};
use pulldown_cmark::{
    Alignment, CodeBlockKind, Event, HeadingLevel, Options, Parser, Tag, TagEnd,
};
use std::cell::RefCell;
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::rc::Rc;

#[derive(Clone, Copy, PartialEq, Eq)]
enum ViewMode {
    Edit,
    Split,
    Preview,
}

#[derive(Clone, Debug)]
pub struct MarkdownTarget {
    pub owner_id: String,
    pub owner_title: String,
    pub is_subtask: bool,
    pub parent_task_title: Option<String>,
    pub file_name: String,
    pub content: String,
}

#[derive(Clone, Debug)]
pub struct HeadingEntry {
    pub level: u8,
    pub text: String,
    pub slug: String,
    pub line: usize,
}

pub fn markdown_options() -> Options {
    Options::ENABLE_TABLES
        | Options::ENABLE_FOOTNOTES
        | Options::ENABLE_STRIKETHROUGH
        | Options::ENABLE_TASKLISTS
        | Options::ENABLE_SMART_PUNCTUATION
        | Options::ENABLE_HEADING_ATTRIBUTES
        | Options::ENABLE_YAML_STYLE_METADATA_BLOCKS
        | Options::ENABLE_PLUSES_DELIMITED_METADATA_BLOCKS
        | Options::ENABLE_MATH
        | Options::ENABLE_GFM
        | Options::ENABLE_SUPERSCRIPT
        | Options::ENABLE_SUBSCRIPT
        | Options::ENABLE_DEFINITION_LIST
}

pub fn slugify_heading(text: &str) -> String {
    let mut out = String::new();
    let mut last_dash = false;
    for ch in text.trim().to_lowercase().chars() {
        if ch.is_ascii_alphanumeric() {
            out.push(ch);
            last_dash = false;
        } else if (ch.is_whitespace() || ch == '-' || ch == '_') && !last_dash && !out.is_empty() {
            out.push('-');
            last_dash = true;
        }
    }
    out.trim_matches('-').to_string()
}

pub fn extract_headings(markdown: &str) -> Vec<HeadingEntry> {
    let mut headings = Vec::new();
    let mut in_heading = false;
    let mut level = 1u8;
    let mut current_text = String::new();
    let mut current_offset = 0usize;
    let mut seen_slugs: HashMap<String, usize> = HashMap::new();

    for (ev, range) in Parser::new_ext(markdown, markdown_options()).into_offset_iter() {
        match ev {
            Event::Start(Tag::Heading { level: lvl, .. }) => {
                in_heading = true;
                level = heading_level_num(lvl);
                current_text.clear();
                current_offset = range.start;
            }
            Event::End(TagEnd::Heading(_)) => {
                if in_heading {
                    let clean = current_text.trim().to_string();
                    if !clean.is_empty() {
                        let base_slug = slugify_heading(&clean);
                        let count = seen_slugs.entry(base_slug.clone()).or_insert(0);
                        let slug = if *count == 0 {
                            base_slug
                        } else {
                            format!("{base_slug}-{}", *count)
                        };
                        *count += 1;
                        let line = markdown[..current_offset.min(markdown.len())]
                            .bytes()
                            .filter(|&b| b == b'\n')
                            .count();
                        headings.push(HeadingEntry {
                            level,
                            text: clean,
                            slug,
                            line,
                        });
                    }
                    in_heading = false;
                }
            }
            Event::Text(t) | Event::Code(t) | Event::InlineMath(t) if in_heading => {
                current_text.push_str(&t);
            }
            Event::SoftBreak | Event::HardBreak if in_heading => {
                current_text.push(' ');
            }
            _ => {}
        }
    }
    headings
}

fn heading_level_num(lvl: HeadingLevel) -> u8 {
    match lvl {
        HeadingLevel::H1 => 1,
        HeadingLevel::H2 => 2,
        HeadingLevel::H3 => 3,
        HeadingLevel::H4 => 4,
        HeadingLevel::H5 => 5,
        HeadingLevel::H6 => 6,
    }
}

/// Converts common LaTeX math symbols to readable Unicode for native GTK preview.
pub fn format_math_unicode(raw: &str) -> String {
    let mut s = raw.trim().to_string();
    let replacements = [
        ("\\alpha", "α"),
        ("\\beta", "β"),
        ("\\gamma", "γ"),
        ("\\delta", "δ"),
        ("\\epsilon", "ε"),
        ("\\theta", "θ"),
        ("\\lambda", "λ"),
        ("\\mu", "μ"),
        ("\\pi", "π"),
        ("\\sigma", "σ"),
        ("\\phi", "φ"),
        ("\\omega", "ω"),
        ("\\Delta", "Δ"),
        ("\\Sigma", "Σ"),
        ("\\Omega", "Ω"),
        ("\\infty", "∞"),
        ("\\sum", "∑"),
        ("\\prod", "∏"),
        ("\\int", "∫"),
        ("\\sqrt", "√"),
        ("\\partial", "∂"),
        ("\\nabla", "∇"),
        ("\\times", "×"),
        ("\\cdot", "·"),
        ("\\div", "÷"),
        ("\\pm", "±"),
        ("\\leq", "≤"),
        ("\\geq", "≥"),
        ("\\neq", "≠"),
        ("\\approx", "≈"),
        ("\\equiv", "≡"),
        ("\\in", "∈"),
        ("\\notin", "∉"),
        ("\\subset", "⊂"),
        ("\\subseteq", "⊆"),
        ("\\cup", "∪"),
        ("\\cap", "∩"),
        ("\\forall", "∀"),
        ("\\exists", "∃"),
        ("\\rightarrow", "→"),
        ("\\leftarrow", "←"),
        ("\\Rightarrow", "⇒"),
        ("\\Leftrightarrow", "⇔"),
        ("\\to", "→"),
        ("\\land", "∧"),
        ("\\lor", "∨"),
        ("\\neg", "¬"),
        ("\\ldots", "…"),
        ("\\cdots", "⋯"),
    ];
    for (pat, rep) in replacements {
        s = s.replace(pat, rep);
    }
    s
}

pub fn toggle_task_checkbox_in_markdown(markdown: &str, byte_offset: usize, checked: bool) -> String {
    let bytes = markdown.as_bytes();
    let search_start = byte_offset.min(bytes.len());
    // Search within the current line starting around byte_offset
    let line_start = markdown[..search_start]
        .rfind('\n')
        .map(|i| i + 1)
        .unwrap_or(0);
    let line_end = markdown[search_start..]
        .find('\n')
        .map(|i| search_start + i)
        .unwrap_or(markdown.len());
    let line = &markdown[line_start..line_end];

    let target = if checked { "[ ]" } else { "[x]" };
    let target_upper = if checked { "[ ]" } else { "[X]" };
    let replacement = if checked { "[x]" } else { "[ ]" };

    if let Some(rel) = line.find(target).or_else(|| line.find(target_upper)) {
        let abs = line_start + rel;
        let mut out = String::with_capacity(markdown.len());
        out.push_str(&markdown[..abs]);
        out.push_str(replacement);
        out.push_str(&markdown[abs + 3..]);
        out
    } else {
        markdown.to_string()
    }
}

pub fn open_markdown_editor(
    parent: &Window,
    data_dir: PathBuf,
    theme: ThemePreference,
    target: MarkdownTarget,
    on_save: Rc<dyn Fn(String, String)>,
) {
    let resolved_name = if target.file_name.trim().is_empty() {
        default_md_filename(&target.owner_title)
    } else {
        sanitize_md_filename(&target.file_name, &target.owner_title)
    };

    let initial_disk_link = get_external_md_link(&data_dir, &target.owner_id);
    let initial_content = if let Some(ref ext_path) = initial_disk_link {
        std::fs::read_to_string(ext_path).unwrap_or_else(|_| target.content.clone())
    } else {
        target.content.clone()
    };

    let current_file_name = Rc::new(RefCell::new(resolved_name.clone()));
    let external_link_path = Rc::new(RefCell::new(initial_disk_link.clone()));
    let view_mode = Rc::new(RefCell::new(ViewMode::Split));
    let show_outline = Rc::new(RefCell::new(false));
    let is_dirty = Rc::new(RefCell::new(false));
    let suppress_change = Rc::new(RefCell::new(false));

    let context_label = if target.is_subtask {
        match &target.parent_task_title {
            Some(p) => format!("Subtask of \"{p}\" · {}", target.owner_title),
            None => format!("Subtask · {}", target.owner_title),
        }
    } else {
        format!("Task · {}", target.owner_title)
    };

    let win = Window::builder()
        .transient_for(parent)
        .modal(false)
        .title(&format!("{resolved_name} — Markdown Editor"))
        .default_width(1140)
        .default_height(740)
        .build();

    let root = GtkBox::new(Orientation::Vertical, 0);
    root.add_css_class("app-root");

    // 1. Top Header Bar: context badge, editable .md filename, mode toggle, file actions, Save
    let top_bar = GtkBox::new(Orientation::Horizontal, 8);
    top_bar.add_css_class("header-bar");

    let title_col = GtkBox::new(Orientation::Vertical, 2);
    let ctx_lbl = Label::new(Some(&context_label));
    ctx_lbl.add_css_class("muted-label");
    ctx_lbl.set_halign(Align::Start);
    ctx_lbl.set_ellipsize(pango::EllipsizeMode::End);

    let file_row = GtkBox::new(Orientation::Horizontal, 6);
    file_row.set_valign(Align::Center);
    let md_pill = Label::new(Some(".MD"));
    md_pill.add_css_class("md-file-pill");
    md_pill.set_valign(Align::Center);
    let filename_entry = Entry::new();
    filename_entry.set_text(&resolved_name);
    filename_entry.set_width_chars(22);
    filename_entry.set_valign(Align::Center);
    filename_entry.add_css_class("md-filename-entry");
    let ext_badge = Label::new(None);
    ext_badge.add_css_class("muted-label");
    ext_badge.set_valign(Align::Center);
    ext_badge.set_ellipsize(pango::EllipsizeMode::Start);
    ext_badge.set_max_width_chars(28);

    file_row.append(&md_pill);
    file_row.append(&filename_entry);
    file_row.append(&ext_badge);

    title_col.append(&ctx_lbl);
    title_col.append(&file_row);
    title_col.set_hexpand(true);
    title_col.set_valign(Align::Center);
    top_bar.append(&title_col);

    // View mode segmented control: Edit | Split | Preview
    let mode_box = GtkBox::new(Orientation::Horizontal, 2);
    mode_box.add_css_class("md-segmented");
    mode_box.set_valign(Align::Center);
    let btn_edit_mode = fixed_icon_button("ram-mode-edit-symbolic", 17, 32, "Edit mode");
    let btn_split_mode = fixed_icon_button("ram-mode-split-symbolic", 17, 32, "Split mode");
    let btn_preview_mode = fixed_icon_button("ram-mode-preview-symbolic", 17, 32, "Preview mode");
    mode_box.append(&btn_edit_mode);
    mode_box.append(&btn_split_mode);
    mode_box.append(&btn_preview_mode);
    top_bar.append(&mode_box);

    let btn_outline = fixed_icon_button("ram-outline-symbolic", 18, 34, "Toggle Table of Contents");
    btn_outline.add_css_class("md-top-btn");

    // File actions: Import, Export, Find, Unlink, Save
    let btn_open_file = fixed_icon_button("ram-import-symbolic", 18, 34, "Import a .md file from disk");
    btn_open_file.add_css_class("md-top-btn");

    let btn_save_as = fixed_icon_button("ram-export-symbolic", 18, 34, "Export as a .md file");
    btn_save_as.add_css_class("md-top-btn");

    let btn_find = fixed_icon_button("ram-find-symbolic", 18, 34, "Find & Replace (Ctrl+F)");
    btn_find.add_css_class("md-top-btn");

    let btn_unlink = fixed_icon_button(
        "ram-unlink-symbolic",
        18,
        34,
        "Remove .md attachment from this item",
    );
    btn_unlink.add_css_class("md-danger-btn");

    let btn_save = fixed_icon_button("ram-save-symbolic", 18, 34, "Save & sync (Ctrl+S)");
    btn_save.add_css_class("md-save-btn");

    top_bar.append(&btn_outline);
    top_bar.append(&btn_open_file);
    top_bar.append(&btn_save_as);
    top_bar.append(&btn_find);
    top_bar.append(&btn_unlink);
    top_bar.append(&btn_save);
    root.append(&top_bar);

    // 2. Formatting Toolbar
    let fmt_scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Automatic)
        .vscrollbar_policy(PolicyType::Never)
        .build();
    let fmt_bar = GtkBox::new(Orientation::Horizontal, 4);
    fmt_bar.add_css_class("md-toolbar");

    // 3. Find & Replace bar (hidden by default)
    let find_bar = GtkBox::new(Orientation::Horizontal, 6);
    find_bar.add_css_class("md-find-bar");
    find_bar.set_visible(false);
    let find_entry = Entry::new();
    find_entry.set_placeholder_text(Some("Find in Markdown..."));
    find_entry.set_width_chars(22);
    let replace_entry = Entry::new();
    replace_entry.set_placeholder_text(Some("Replace with..."));
    replace_entry.set_width_chars(20);
    let btn_find_prev = fixed_icon_button("ram-up-symbolic", 16, 30, "Previous match");
    btn_find_prev.add_css_class("icon-btn");
    let btn_find_next = fixed_icon_button("ram-down-symbolic", 16, 30, "Next match");
    btn_find_next.add_css_class("icon-btn");
    let btn_replace_one = fixed_icon_button("ram-replace-symbolic", 16, 30, "Replace next match");
    btn_replace_one.add_css_class("icon-btn");
    let btn_replace_all =
        fixed_icon_button("ram-replace-all-symbolic", 16, 30, "Replace all matches");
    btn_replace_all.add_css_class("icon-btn");
    let find_count_lbl = Label::new(Some(""));
    find_count_lbl.add_css_class("muted-label");
    let btn_find_close = fixed_icon_button("ram-close-symbolic", 16, 30, "Close find bar");
    btn_find_close.add_css_class("icon-btn");

    find_bar.append(&find_entry);
    find_bar.append(&btn_find_prev);
    find_bar.append(&btn_find_next);
    find_bar.append(&replace_entry);
    find_bar.append(&btn_replace_one);
    find_bar.append(&btn_replace_all);
    find_bar.append(&find_count_lbl);
    let find_spacer = GtkBox::new(Orientation::Horizontal, 0);
    find_spacer.set_hexpand(true);
    find_bar.append(&find_spacer);
    find_bar.append(&btn_find_close);

    // 4. Main workspace: Optional Outline sidebar + Paned (Editor | Preview)
    let workspace = GtkBox::new(Orientation::Horizontal, 0);
    workspace.set_vexpand(true);
    workspace.set_hexpand(true);

    let outline_scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Never)
        .vscrollbar_policy(PolicyType::Automatic)
        .min_content_width(210)
        .build();
    outline_scroll.add_css_class("md-outline-pane");
    outline_scroll.set_visible(false);
    let outline_box = GtkBox::new(Orientation::Vertical, 4);
    outline_box.set_margin_top(10);
    outline_box.set_margin_bottom(10);
    outline_box.set_margin_start(10);
    outline_box.set_margin_end(10);
    outline_scroll.set_child(Some(&outline_box));

    let paned = Paned::new(Orientation::Horizontal);
    paned.set_hexpand(true);
    paned.set_vexpand(true);
    paned.set_wide_handle(true);

    // Left: Editor TextView
    let editor_view = TextView::new();
    editor_view.add_css_class("md-editor-view");
    editor_view.set_wrap_mode(WrapMode::WordChar);
    editor_view.set_monospace(true);
    editor_view.set_left_margin(16);
    editor_view.set_right_margin(16);
    editor_view.set_top_margin(14);
    editor_view.set_bottom_margin(14);
    let editor_buffer = editor_view.buffer();
    editor_buffer.set_enable_undo(true);
    setup_editor_syntax_tags(&editor_buffer, theme);

    let editor_scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Automatic)
        .vscrollbar_policy(PolicyType::Automatic)
        .hexpand(true)
        .vexpand(true)
        .child(&editor_view)
        .build();

    // Right: Rich Preview Box
    let preview_box = GtkBox::new(Orientation::Vertical, 8);
    preview_box.add_css_class("md-preview-canvas");
    preview_box.set_margin_top(16);
    preview_box.set_margin_bottom(24);
    preview_box.set_margin_start(22);
    preview_box.set_margin_end(22);
    preview_box.set_hexpand(true);

    let preview_scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Never)
        .vscrollbar_policy(PolicyType::Automatic)
        .hexpand(true)
        .vexpand(true)
        .child(&preview_box)
        .build();

    paned.set_start_child(Some(&editor_scroll));
    paned.set_end_child(Some(&preview_scroll));
    paned.set_position(540);

    workspace.append(&outline_scroll);
    workspace.append(&paned);

    // 5. Status bar
    let status_bar = GtkBox::new(Orientation::Horizontal, 12);
    status_bar.add_css_class("md-status-bar");
    let stats_lbl = Label::new(Some("0 lines · 0 words · 0 chars"));
    stats_lbl.add_css_class("muted-label");
    stats_lbl.set_hexpand(true);
    stats_lbl.set_halign(Align::Start);

    let disk_path_lbl = Label::new(None);
    disk_path_lbl.add_css_class("muted-label");
    disk_path_lbl.set_ellipsize(pango::EllipsizeMode::Middle);

    let btn_open_folder =
        fixed_icon_button("ram-folder-symbolic", 16, 30, "Reveal local .md file folder");
    btn_open_folder.add_css_class("icon-btn");

    status_bar.append(&stats_lbl);
    status_bar.append(&disk_path_lbl);
    status_bar.append(&btn_open_folder);

    fmt_scroll.set_child(Some(&fmt_bar));
    root.append(&fmt_scroll);
    root.append(&find_bar);
    root.append(&workspace);
    root.append(&status_bar);

    win.set_child(Some(&root));

    // Anchor registry for clickable #heading and footnote jumps inside Preview
    let anchor_widgets: Rc<RefCell<HashMap<String, gtk4::Widget>>> =
        Rc::new(RefCell::new(HashMap::new()));

    let update_ext_badge = {
        let external_link_path = external_link_path.clone();
        let ext_badge = ext_badge.clone();
        let disk_path_lbl = disk_path_lbl.clone();
        let data_dir = data_dir.clone();
        let owner_id = target.owner_id.clone();
        let owner_title = target.owner_title.clone();
        let current_file_name = current_file_name.clone();
        Rc::new(move || {
            if let Some(ref p) = *external_link_path.borrow() {
                ext_badge.set_text(&format!("Linked: {}", p.display()));
                disk_path_lbl.set_text(&format!("Disk: {}", p.display()));
            } else {
                ext_badge.set_text("");
                let local_p = md_doc_disk_path(
                    &data_dir,
                    &owner_id,
                    &current_file_name.borrow(),
                    &owner_title,
                );
                disk_path_lbl.set_text(&format!("Local: {}", local_p.display()));
            }
        })
    };

    let update_window_title = {
        let win = win.clone();
        let current_file_name = current_file_name.clone();
        let is_dirty = is_dirty.clone();
        Rc::new(move || {
            let dirty_mark = if *is_dirty.borrow() { " *" } else { "" };
            win.set_title(Some(&format!(
                "{}{} — Markdown Editor",
                current_file_name.borrow(),
                dirty_mark
            )));
        })
    };

    let apply_view_mode = {
        let view_mode = view_mode.clone();
        let btn_edit_mode = btn_edit_mode.clone();
        let btn_split_mode = btn_split_mode.clone();
        let btn_preview_mode = btn_preview_mode.clone();
        let editor_scroll = editor_scroll.clone();
        let preview_scroll = preview_scroll.clone();
        let fmt_scroll = fmt_scroll.clone();
        let paned = paned.clone();
        Rc::new(move |mode: ViewMode| {
            *view_mode.borrow_mut() = mode;
            for (b, active) in [
                (&btn_edit_mode, mode == ViewMode::Edit),
                (&btn_split_mode, mode == ViewMode::Split),
                (&btn_preview_mode, mode == ViewMode::Preview),
            ] {
                b.remove_css_class("md-seg-btn");
                b.remove_css_class("md-seg-btn-active");
                b.add_css_class(if active {
                    "md-seg-btn-active"
                } else {
                    "md-seg-btn"
                });
            }
            match mode {
                ViewMode::Edit => {
                    editor_scroll.set_visible(true);
                    preview_scroll.set_visible(false);
                    fmt_scroll.set_visible(true);
                }
                ViewMode::Split => {
                    editor_scroll.set_visible(true);
                    preview_scroll.set_visible(true);
                    fmt_scroll.set_visible(true);
                    if paned.width() > 200 {
                        paned.set_position(paned.width() / 2);
                    }
                }
                ViewMode::Preview => {
                    editor_scroll.set_visible(false);
                    preview_scroll.set_visible(true);
                    fmt_scroll.set_visible(false);
                }
            }
        })
    };

    let refresh_slot: Rc<RefCell<Option<Rc<dyn Fn()>>>> = Rc::new(RefCell::new(None));

    let save_doc = {
        let editor_buffer = editor_buffer.clone();
        let filename_entry = filename_entry.clone();
        let current_file_name = current_file_name.clone();
        let external_link_path = external_link_path.clone();
        let is_dirty = is_dirty.clone();
        let owner_title = target.owner_title.clone();
        let on_save = on_save.clone();
        let update_ext_badge = update_ext_badge.clone();
        let update_window_title = update_window_title.clone();
        Rc::new(move || {
            let clean_name = sanitize_md_filename(&filename_entry.text(), &owner_title);
            *current_file_name.borrow_mut() = clean_name.clone();
            if filename_entry.text().as_str() != clean_name {
                filename_entry.set_text(&clean_name);
            }
            let text = buffer_text(&editor_buffer);
            if let Some(ref ext_path) = *external_link_path.borrow() {
                let _ = std::fs::write(ext_path, text.as_bytes());
            }
            on_save(clean_name, text);
            *is_dirty.borrow_mut() = false;
            update_ext_badge();
            update_window_title();
        })
    };

    let cached_doc_stats = Rc::new(RefCell::new((1usize, 0usize, 0usize)));

    {
        let editor_buffer = editor_buffer.clone();
        let preview_box = preview_box.clone();
        let preview_scroll = preview_scroll.clone();
        let outline_box = outline_box.clone();
        let stats_lbl = stats_lbl.clone();
        let cached_doc_stats_c = cached_doc_stats.clone();
        let editor_view = editor_view.clone();
        let anchor_widgets = anchor_widgets.clone();
        let external_link_path = external_link_path.clone();
        let suppress_change = suppress_change.clone();
        let is_dirty = is_dirty.clone();
        let save_doc_for_cb = save_doc.clone();
        let refresh_slot_c = refresh_slot.clone();

        let scroll_to_anchor: Rc<dyn Fn(&str)> = {
            let anchor_widgets = anchor_widgets.clone();
            let preview_scroll = preview_scroll.clone();
            let preview_box = preview_box.clone();
            Rc::new(move |slug: &str| {
                if let Some(widget) = anchor_widgets.borrow().get(slug).cloned() {
                    if let Some(bounds) = widget.compute_bounds(&preview_box) {
                        let vadj = preview_scroll.vadjustment();
                        vadj.set_value((bounds.y() as f64 - 12.0).max(0.0));
                    }
                }
            })
        };

        let render_fn: Rc<dyn Fn()> = Rc::new(move || {
            let text = buffer_text(&editor_buffer);
            apply_editor_syntax_highlighting(&editor_buffer, &text);
            let lines = text.lines().count().max(1);
            let words = text.split_whitespace().count();
            let chars = text.chars().count();
            *cached_doc_stats_c.borrow_mut() = (lines, words, chars);
            update_stats_cursor_only(&stats_lbl, &editor_buffer, (lines, words, chars));

            // Rebuild outline
            while let Some(ch) = outline_box.first_child() {
                outline_box.remove(&ch);
            }
            let outline_hdr = Label::new(Some("Table of Contents"));
            outline_hdr.add_css_class("task-title");
            outline_hdr.set_halign(Align::Start);
            outline_hdr.set_margin_bottom(6);
            outline_box.append(&outline_hdr);

            let headings = extract_headings(&text);
            if headings.is_empty() {
                let empty = Label::new(Some("No headings (#) yet"));
                empty.add_css_class("muted-label");
                empty.set_halign(Align::Start);
                outline_box.append(&empty);
            } else {
                for h in headings {
                    let indent = "  ".repeat((h.level.saturating_sub(1)) as usize);
                    let btn = Button::with_label(&format!("{indent}{}", h.text));
                    btn.add_css_class("md-outline-item");
                    btn.set_halign(Align::Fill);
                    if let Some(child) = btn.child().and_then(|c| c.downcast::<Label>().ok()) {
                        child.set_halign(Align::Start);
                        child.set_xalign(0.0);
                        child.set_ellipsize(pango::EllipsizeMode::End);
                    }
                    let ed_buf = editor_buffer.clone();
                    let ed_view = editor_view.clone();
                    let scroll_fn = scroll_to_anchor.clone();
                    let slug = h.slug.clone();
                    let line = h.line;
                    btn.connect_clicked(move |_| {
                        if let Some(mut it) = ed_buf.iter_at_line(line as i32) {
                            ed_buf.place_cursor(&it);
                            ed_view.scroll_to_iter(&mut it, 0.1, false, 0.0, 0.0);
                        }
                        scroll_fn(&slug);
                    });
                    outline_box.append(&btn);
                }
            }

            // Rebuild preview
            let base_dir = external_link_path
                .borrow()
                .as_ref()
                .and_then(|p| p.parent().map(Path::to_path_buf));

            let on_toggle_task: Rc<dyn Fn(usize, bool)> = {
                let ed_buf = editor_buffer.clone();
                let suppress = suppress_change.clone();
                let is_dirty = is_dirty.clone();
                let save_cb = save_doc_for_cb.clone();
                let refresh_slot_inner = refresh_slot_c.clone();
                Rc::new(move |offset, checked| {
                    let cur = buffer_text(&ed_buf);
                    let updated = toggle_task_checkbox_in_markdown(&cur, offset, checked);
                    if updated != cur {
                        *suppress.borrow_mut() = true;
                        ed_buf.set_text(&updated);
                        *suppress.borrow_mut() = false;
                        *is_dirty.borrow_mut() = true;
                        save_cb();
                        if let Some(cb) = refresh_slot_inner.borrow().as_ref() {
                            cb();
                        }
                    }
                })
            };

            render_markdown_preview(
                &preview_box,
                &text,
                theme,
                base_dir.as_deref(),
                &anchor_widgets,
                &scroll_to_anchor,
                on_toggle_task,
            );
        });

        *refresh_slot.borrow_mut() = Some(render_fn);
    }

    // Populate initial content
    *suppress_change.borrow_mut() = true;
    editor_buffer.set_text(&initial_content);
    *suppress_change.borrow_mut() = false;

    // Toolbar buttons wiring
    build_formatting_toolbar(&fmt_bar, &editor_buffer, &editor_view);

    // Mode switching
    {
        let apply = apply_view_mode.clone();
        btn_edit_mode.connect_clicked(move |_| apply(ViewMode::Edit));
    }
    {
        let apply = apply_view_mode.clone();
        btn_split_mode.connect_clicked(move |_| apply(ViewMode::Split));
    }
    {
        let apply = apply_view_mode.clone();
        btn_preview_mode.connect_clicked(move |_| apply(ViewMode::Preview));
    }
    {
        let show_outline = show_outline.clone();
        let outline_scroll = outline_scroll.clone();
        let btn_outline_c = btn_outline.clone();
        btn_outline.connect_clicked(move |_| {
            let next = !*show_outline.borrow();
            *show_outline.borrow_mut() = next;
            outline_scroll.set_visible(next);
            btn_outline_c.remove_css_class("md-top-btn");
            btn_outline_c.remove_css_class("md-top-btn-active");
            btn_outline_c.add_css_class(if next {
                "md-top-btn-active"
            } else {
                "md-top-btn"
            });
        });
    }

    // Debounced live preview & syntax highlighting on buffer changes
    let pending_refresh: Rc<RefCell<Option<glib::SourceId>>> = Rc::new(RefCell::new(None));
    {
        let suppress_change = suppress_change.clone();
        let is_dirty = is_dirty.clone();
        let update_window_title = update_window_title.clone();
        let pending_refresh = pending_refresh.clone();
        let refresh_slot = refresh_slot.clone();
        editor_buffer.connect_changed(move |_| {
            if *suppress_change.borrow() {
                return;
            }
            *is_dirty.borrow_mut() = true;
            update_window_title();
            if let Some(id) = pending_refresh.borrow_mut().take() {
                id.remove();
            }
            let slot_c = refresh_slot.clone();
            let pending_c = pending_refresh.clone();
            let id = glib::timeout_add_local_once(std::time::Duration::from_millis(90), move || {
                *pending_c.borrow_mut() = None;
                if let Some(cb) = slot_c.borrow().as_ref() {
                    cb();
                }
            });
            *pending_refresh.borrow_mut() = Some(id);
        });
    }
    {
        let stats_lbl = stats_lbl.clone();
        let cached_doc_stats = cached_doc_stats.clone();
        editor_buffer.connect_cursor_position_notify(move |buf| {
            update_stats_cursor_only(&stats_lbl, buf, *cached_doc_stats.borrow());
        });
    }

    // Smart Enter + Tab indentation + Keyboard Shortcuts (Ctrl+B/I/K/S/F)
    {
        let key_ctrl = gtk4::EventControllerKey::new();
        let ed_buf = editor_buffer.clone();
        let ed_view = editor_view.clone();
        let save_c = save_doc.clone();
        let find_bar_c = find_bar.clone();
        let find_entry_c = find_entry.clone();
        key_ctrl.connect_key_pressed(move |_, key, _, mods| {
            let ctrl = mods.contains(gdk::ModifierType::CONTROL_MASK);
            let shift = mods.contains(gdk::ModifierType::SHIFT_MASK);

            if ctrl {
                match key {
                    gdk::Key::s | gdk::Key::S => {
                        save_c();
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::b | gdk::Key::B => {
                        wrap_selection(&ed_buf, "**", "**", "bold text");
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::i | gdk::Key::I => {
                        wrap_selection(&ed_buf, "*", "*", "italic text");
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::k | gdk::Key::K => {
                        wrap_selection(&ed_buf, "[", "](https://)", "link text");
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::f | gdk::Key::F => {
                        find_bar_c.set_visible(true);
                        find_entry_c.grab_focus();
                        return glib::Propagation::Stop;
                    }
                    _ => {}
                }
            }

            if key == gdk::Key::Tab || key == gdk::Key::ISO_Left_Tab {
                if shift || key == gdk::Key::ISO_Left_Tab {
                    unindent_current_line(&ed_buf);
                } else {
                    ed_buf.insert_at_cursor("  ");
                }
                return glib::Propagation::Stop;
            }

            if (key == gdk::Key::Return || key == gdk::Key::KP_Enter) && !shift && !ctrl {
                if handle_smart_markdown_enter(&ed_buf, &ed_view) {
                    return glib::Propagation::Stop;
                }
            }
            glib::Propagation::Proceed
        });
        editor_view.add_controller(key_ctrl);
    }

    // Find & Replace wiring
    wire_find_replace(
        &find_bar,
        &find_entry,
        &replace_entry,
        &btn_find,
        &btn_find_prev,
        &btn_find_next,
        &btn_replace_one,
        &btn_replace_all,
        &find_count_lbl,
        &btn_find_close,
        &editor_buffer,
        &editor_view,
    );

    // Save button & filename enter
    {
        let save_c = save_doc.clone();
        btn_save.connect_clicked(move |_| save_c());
    }
    {
        let save_c = save_doc.clone();
        filename_entry.connect_activate(move |_| save_c());
    }

    // Import .md file from disk
    {
        let win_c = win.clone();
        let editor_buffer = editor_buffer.clone();
        let filename_entry = filename_entry.clone();
        let external_link_path = external_link_path.clone();
        let data_dir = data_dir.clone();
        let owner_id = target.owner_id.clone();
        let save_c = save_doc.clone();
        let refresh_slot = refresh_slot.clone();
        btn_open_file.connect_clicked(move |_| {
            let filter = FileFilter::new();
            filter.set_name(Some("Markdown files (*.md, *.markdown)"));
            filter.add_pattern("*.md");
            filter.add_pattern("*.markdown");
            filter.add_pattern("*.txt");
            let filters = gio::ListStore::new::<FileFilter>();
            filters.append(&filter);

            let dialog = FileDialog::builder()
                .title("Import Markdown (.md) File")
                .filters(&filters)
                .build();

            let ed_buf = editor_buffer.clone();
            let fn_entry = filename_entry.clone();
            let ext_link = external_link_path.clone();
            let d_dir = data_dir.clone();
            let o_id = owner_id.clone();
            let save_inner = save_c.clone();
            let refresh_inner = refresh_slot.clone();

            dialog.open(Some(&win_c), gio::Cancellable::NONE, move |res| {
                const MAX_IMPORT_BYTES: u64 = 4 * 1024 * 1024;
                if let Ok(file) = res {
                    if let Some(path) = file.path() {
                        let too_large = std::fs::metadata(&path)
                            .map(|m| m.len() > MAX_IMPORT_BYTES)
                            .unwrap_or(false);
                        if too_large {
                            fn_entry.set_text("file-too-large-gt-4mb.md");
                            return;
                        }
                        if let Ok(text) = std::fs::read_to_string(&path) {
                            let name = path
                                .file_name()
                                .map(|n| n.to_string_lossy().to_string())
                                .unwrap_or_else(|| "note.md".to_string());
                            set_external_md_link(&d_dir, &o_id, None);
                            *ext_link.borrow_mut() = None;
                            fn_entry.set_text(&name);
                            ed_buf.set_text(&text);
                            save_inner();
                            if let Some(cb) = refresh_inner.borrow().as_ref() {
                                cb();
                            }
                        }
                    }
                }
            });
        });
    }

    // Export .md file to disk
    {
        let win_c = win.clone();
        let editor_buffer = editor_buffer.clone();
        let current_file_name = current_file_name.clone();
        btn_save_as.connect_clicked(move |_| {
            let dialog = FileDialog::builder()
                .title("Export Markdown (.md) File")
                .initial_name(&*current_file_name.borrow())
                .build();

            let ed_buf = editor_buffer.clone();

            dialog.save(Some(&win_c), gio::Cancellable::NONE, move |res| {
                if let Ok(file) = res {
                    if let Some(mut path) = file.path() {
                        if path.extension().is_none() {
                            path.set_extension("md");
                        }
                        let text = buffer_text(&ed_buf);
                        let _ = std::fs::write(&path, text.as_bytes());
                    }
                }
            });
        });
    }

    // Open Folder containing .md file
    {
        let external_link_path = external_link_path.clone();
        let data_dir = data_dir.clone();
        let owner_id = target.owner_id.clone();
        let current_file_name = current_file_name.clone();
        let owner_title = target.owner_title.clone();
        btn_open_folder.connect_clicked(move |_| {
            let folder = external_link_path
                .borrow()
                .as_ref()
                .and_then(|p| p.parent().map(Path::to_path_buf))
                .unwrap_or_else(|| {
                    md_doc_disk_path(
                        &data_dir,
                        &owner_id,
                        &current_file_name.borrow(),
                        &owner_title,
                    )
                    .parent()
                    .map(Path::to_path_buf)
                    .unwrap_or_else(|| data_dir.clone())
                });
            let _ = std::fs::create_dir_all(&folder);
            let uri = format!("file://{}", folder.display());
            let _ = gio::AppInfo::launch_default_for_uri(&uri, None::<&gio::AppLaunchContext>);
        });
    }

    // Unlink .md attachment
    {
        let win_c = win.clone();
        let data_dir = data_dir.clone();
        let owner_id = target.owner_id.clone();
        let on_save = on_save.clone();
        let is_dirty = is_dirty.clone();
        btn_unlink.connect_clicked(move |_| {
            set_external_md_link(&data_dir, &owner_id, None);
            *is_dirty.borrow_mut() = false;
            on_save(String::new(), String::new());
            win_c.close();
        });
    }

    // Save automatically on window close if dirty
    {
        let is_dirty = is_dirty.clone();
        let save_c = save_doc.clone();
        let pending_refresh = pending_refresh.clone();
        win.connect_close_request(move |_| {
            if let Some(id) = pending_refresh.borrow_mut().take() {
                id.remove();
            }
            if *is_dirty.borrow() {
                save_c();
            }
            glib::Propagation::Proceed
        });
    }

    apply_view_mode(ViewMode::Split);
    update_ext_badge();
    update_window_title();
    if let Some(cb) = refresh_slot.borrow().as_ref() {
        cb();
    }

    {
        let win_c = win.clone();
        let find_bar_c = find_bar.clone();
        let find_entry_c = find_entry.clone();
        let ed_view_c = editor_view.clone();
        let save_c = save_doc.clone();
        let key_ctrl = gtk4::EventControllerKey::new();
        key_ctrl.connect_key_pressed(move |_, key, _, mods| {
            let ctrl = mods.contains(gdk::ModifierType::CONTROL_MASK);
            if key == gdk::Key::Escape {
                if find_bar_c.is_visible() {
                    find_bar_c.set_visible(false);
                    ed_view_c.grab_focus();
                } else {
                    win_c.close();
                }
                return glib::Propagation::Stop;
            }
            if ctrl {
                match key {
                    gdk::Key::s | gdk::Key::S => {
                        save_c();
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::f | gdk::Key::F => {
                        find_bar_c.set_visible(true);
                        find_entry_c.grab_focus();
                        return glib::Propagation::Stop;
                    }
                    _ => {}
                }
            }
            glib::Propagation::Proceed
        });
        win.add_controller(key_ctrl);
    }

    win.present();
}

fn buffer_text(buf: &TextBuffer) -> String {
    buf.text(&buf.start_iter(), &buf.end_iter(), false).to_string()
}

fn update_stats_cursor_only(lbl: &Label, buf: &TextBuffer, (lines, words, chars): (usize, usize, usize)) {
    let mark = buf.get_insert();
    let iter = buf.iter_at_mark(&mark);
    let ln = iter.line() + 1;
    let col = iter.line_offset() + 1;
    lbl.set_text(&format!(
        "Ln {ln}, Col {col}  ·  {lines} lines  ·  {words} words  ·  {chars} chars"
    ));
}

fn wrap_selection(buf: &TextBuffer, prefix: &str, suffix: &str, placeholder: &str) {
    buf.begin_user_action();
    if let Some((mut start, mut end)) = buf.selection_bounds() {
        let selected = buf.text(&start, &end, false).to_string();
        buf.delete(&mut start, &mut end);
        buf.insert(&mut start, &format!("{prefix}{selected}{suffix}"));
    } else {
        let mut cur = buf.iter_at_mark(&buf.get_insert());
        let offset_before = cur.offset();
        buf.insert(&mut cur, &format!("{prefix}{placeholder}{suffix}"));
        let s = buf.iter_at_offset(offset_before + prefix.chars().count() as i32);
        let e = buf.iter_at_offset(
            offset_before + (prefix.chars().count() + placeholder.chars().count()) as i32,
        );
        buf.select_range(&s, &e);
    }
    buf.end_user_action();
}

fn prefix_current_line(buf: &TextBuffer, prefix: &str) {
    buf.begin_user_action();
    let cur = buf.iter_at_mark(&buf.get_insert());
    let mut line_start = buf.iter_at_line(cur.line()).unwrap_or(cur);
    buf.insert(&mut line_start, prefix);
    buf.end_user_action();
}

fn unindent_current_line(buf: &TextBuffer) {
    let cur = buf.iter_at_mark(&buf.get_insert());
    let Some(mut start) = buf.iter_at_line(cur.line()) else {
        return;
    };
    let mut end = start;
    end.forward_chars(2);
    let head = buf.text(&start, &end, false).to_string();
    if head == "  " {
        buf.begin_user_action();
        buf.delete(&mut start, &mut end);
        buf.end_user_action();
    } else if head.starts_with('\t') || head.starts_with(' ') {
        let mut one = start;
        one.forward_char();
        buf.begin_user_action();
        buf.delete(&mut start, &mut one);
        buf.end_user_action();
    }
}

fn handle_smart_markdown_enter(buf: &TextBuffer, view: &TextView) -> bool {
    if buf.has_selection() {
        return false;
    }
    let cur = buf.iter_at_mark(&buf.get_insert());
    let line_idx = cur.line();
    let Some(mut line_start) = buf.iter_at_line(line_idx) else {
        return false;
    };
    let before_cursor = buf.text(&line_start, &cur, false).to_string();
    let indent: String = before_cursor.chars().take_while(|c| *c == ' ' || *c == '\t').collect();
    let trimmed = &before_cursor[indent.len()..];

    let next_prefix: Option<String> = if let Some(rest) = trimmed
        .strip_prefix("- [ ] ")
        .or_else(|| trimmed.strip_prefix("- [x] "))
        .or_else(|| trimmed.strip_prefix("- [X] "))
    {
        if rest.trim().is_empty() {
            Some(String::new())
        } else {
            Some(format!("{indent}- [ ] "))
        }
    } else if let Some(rest) = trimmed
        .strip_prefix("- ")
        .or_else(|| trimmed.strip_prefix("* "))
        .or_else(|| trimmed.strip_prefix("+ "))
    {
        let marker = &trimmed[..2];
        if rest.trim().is_empty() {
            Some(String::new())
        } else {
            Some(format!("{indent}{marker}"))
        }
    } else if let Some(rest) = trimmed.strip_prefix("> ") {
        if rest.trim().is_empty() {
            Some(String::new())
        } else {
            Some(format!("{indent}> "))
        }
    } else if let Some(dot_pos) = trimmed.find(". ") {
        let num_part = &trimmed[..dot_pos];
        if !num_part.is_empty() && num_part.chars().all(|c| c.is_ascii_digit()) {
            let rest = &trimmed[dot_pos + 2..];
            if rest.trim().is_empty() {
                Some(String::new())
            } else if let Ok(n) = num_part.parse::<u32>() {
                Some(format!("{indent}{}. ", n + 1))
            } else {
                None
            }
        } else {
            None
        }
    } else {
        None
    };

    let Some(prefix) = next_prefix else {
        return false;
    };

    buf.begin_user_action();
    if prefix.is_empty() {
        // Clear empty list/quote prefix
        let mut end = cur;
        buf.delete(&mut line_start, &mut end);
    } else {
        let mut cur_mut = cur;
        buf.insert(&mut cur_mut, &format!("\n{prefix}"));
    }
    buf.end_user_action();
    let mut after = buf.iter_at_mark(&buf.get_insert());
    view.scroll_to_iter(&mut after, 0.05, false, 0.0, 0.0);
    true
}

fn build_formatting_toolbar(bar: &GtkBox, buf: &TextBuffer, view: &TextView) {
    let add_btn = |icon_name: &str, tip: &str, cb: Rc<dyn Fn()>| {
        let b = fixed_icon_button(icon_name, 16, 30, tip);
        b.add_css_class("md-tool-btn");
        b.connect_clicked(move |_| cb());
        bar.append(&b);
    };

    for (icon, prefix, tip) in [
        ("ram-h1-symbolic", "# ", "Heading 1"),
        ("ram-h2-symbolic", "## ", "Heading 2"),
        ("ram-h3-symbolic", "### ", "Heading 3"),
    ] {
        let b = buf.clone();
        let v = view.clone();
        add_btn(
            icon,
            tip,
            Rc::new(move || {
                prefix_current_line(&b, prefix);
                v.grab_focus();
            }),
        );
    }

    for (icon, pre, suf, ph, tip) in [
        ("ram-bold-symbolic", "**", "**", "bold", "Bold (Ctrl+B)"),
        ("ram-italic-symbolic", "*", "*", "italic", "Italic (Ctrl+I)"),
        ("ram-strike-symbolic", "~~", "~~", "strikethrough", "Strikethrough"),
        ("ram-code-symbolic", "`", "`", "code", "Inline code"),
        ("ram-link-symbolic", "[", "](https://)", "title", "Insert link (Ctrl+K)"),
        ("ram-image-symbolic", "![", "](path/to/image.png)", "alt", "Insert image"),
        ("ram-math-symbolic", "$$", "$$", "E = mc^2", "Display math block"),
    ] {
        let b = buf.clone();
        let v = view.clone();
        add_btn(
            icon,
            tip,
            Rc::new(move || {
                wrap_selection(&b, pre, suf, ph);
                v.grab_focus();
            }),
        );
    }

    {
        let b = buf.clone();
        let v = view.clone();
        add_btn(
            "ram-code-block-symbolic",
            "Fenced code block",
            Rc::new(move || {
                wrap_selection(&b, "```\n", "\n```", "// code");
                v.grab_focus();
            }),
        );
    }

    for (icon, snippet, tip) in [
        ("ram-list-bullet-symbolic", "- ", "Bullet list"),
        ("ram-list-num-symbolic", "1. ", "Numbered list"),
        ("ram-checklist-symbolic", "- [ ] ", "Task checkbox"),
        ("ram-quote-symbolic", "> ", "Blockquote"),
        ("ram-note-symbolic", "> [!NOTE]\n> ", "GitHub callout note"),
        ("ram-hr-symbolic", "\n---\n", "Horizontal rule"),
        (
            "ram-table-symbolic",
            "\n| Column 1 | Column 2 | Column 3 |\n| :--- | :---: | ---: |\n| Cell 1 | Cell 2 | Cell 3 |\n",
            "Insert GFM table",
        ),
    ] {
        let b = buf.clone();
        let v = view.clone();
        add_btn(
            icon,
            tip,
            Rc::new(move || {
                if snippet.contains('\n') {
                    b.begin_user_action();
                    b.insert_at_cursor(snippet);
                    b.end_user_action();
                } else {
                    prefix_current_line(&b, snippet);
                }
                v.grab_focus();
            }),
        );
    }

    {
        let b = buf.clone();
        let v = view.clone();
        add_btn(
            "ram-undo-symbolic",
            "Undo",
            Rc::new(move || {
                if b.can_undo() {
                    b.undo();
                }
                v.grab_focus();
            }),
        );
    }
    {
        let b = buf.clone();
        let v = view.clone();
        add_btn(
            "ram-redo-symbolic",
            "Redo",
            Rc::new(move || {
                if b.can_redo() {
                    b.redo();
                }
                v.grab_focus();
            }),
        );
    }
}

fn wire_find_replace(
    find_bar: &GtkBox,
    find_entry: &Entry,
    replace_entry: &Entry,
    btn_find: &Button,
    btn_prev: &Button,
    btn_next: &Button,
    btn_replace_one: &Button,
    btn_replace_all: &Button,
    count_lbl: &Label,
    btn_close: &Button,
    buf: &TextBuffer,
    view: &TextView,
) {
    {
        let find_bar = find_bar.clone();
        let find_entry = find_entry.clone();
        btn_find.connect_clicked(move |_| {
            let next = !find_bar.is_visible();
            find_bar.set_visible(next);
            if next {
                find_entry.grab_focus();
            }
        });
    }
    {
        let find_bar = find_bar.clone();
        btn_close.connect_clicked(move |_| find_bar.set_visible(false));
    }

    let update_count = {
        let find_entry = find_entry.clone();
        let buf = buf.clone();
        let count_lbl = count_lbl.clone();
        Rc::new(move || {
            let needle = find_entry.text().to_string();
            if needle.is_empty() {
                count_lbl.set_text("");
                return;
            }
            let text = buffer_text(&buf);
            let n_low = needle.to_lowercase();
            let count = text.to_lowercase().matches(&n_low).count();
            count_lbl.set_text(&format!("{count} matches"));
        })
    };

    {
        let update = update_count.clone();
        find_entry.connect_changed(move |_| update());
    }

    let jump_match = |forward: bool| {
        let find_entry = find_entry.clone();
        let buf = buf.clone();
        let view = view.clone();
        let update = update_count.clone();
        move |_: &Button| {
            update();
            let needle = find_entry.text().to_string();
            if needle.is_empty() {
                return;
            }
            let cur = buf.iter_at_mark(&buf.get_insert());
            if forward {
                let mut start = cur;
                if let Some((b, e)) = buf.selection_bounds() {
                    if buf.text(&b, &e, false).eq_ignore_ascii_case(&needle) {
                        start = e;
                    }
                }
                let found = start
                    .forward_search(&needle, gtk4::TextSearchFlags::CASE_INSENSITIVE, None)
                    .or_else(|| {
                        buf.start_iter().forward_search(
                            &needle,
                            gtk4::TextSearchFlags::CASE_INSENSITIVE,
                            None,
                        )
                    });
                if let Some((mut m_start, m_end)) = found {
                    buf.select_range(&m_start, &m_end);
                    view.scroll_to_iter(&mut m_start, 0.15, false, 0.0, 0.0);
                }
            } else {
                let found = cur
                    .backward_search(&needle, gtk4::TextSearchFlags::CASE_INSENSITIVE, None)
                    .or_else(|| {
                        buf.end_iter().backward_search(
                            &needle,
                            gtk4::TextSearchFlags::CASE_INSENSITIVE,
                            None,
                        )
                    });
                if let Some((mut m_start, m_end)) = found {
                    buf.select_range(&m_start, &m_end);
                    view.scroll_to_iter(&mut m_start, 0.15, false, 0.0, 0.0);
                }
            }
        }
    };

    btn_next.connect_clicked(jump_match(true));
    btn_prev.connect_clicked(jump_match(false));
    {
        let btn_next = btn_next.clone();
        find_entry.connect_activate(move |_| btn_next.emit_clicked());
    }
    {
        let btn_prev = btn_prev.clone();
        let key_ctrl = gtk4::EventControllerKey::new();
        key_ctrl.connect_key_pressed(move |_, key, _, mods| {
            if (key == gdk::Key::Return || key == gdk::Key::KP_Enter)
                && mods.contains(gdk::ModifierType::SHIFT_MASK)
            {
                btn_prev.emit_clicked();
                return glib::Propagation::Stop;
            }
            glib::Propagation::Proceed
        });
        find_entry.add_controller(key_ctrl);
    }
    {
        let btn_replace_one = btn_replace_one.clone();
        replace_entry.connect_activate(move |_| btn_replace_one.emit_clicked());
    }

    {
        let find_entry = find_entry.clone();
        let replace_entry = replace_entry.clone();
        let buf = buf.clone();
        let update = update_count.clone();
        btn_replace_one.connect_clicked(move |_| {
            let needle = find_entry.text().to_string();
            if needle.is_empty() {
                return;
            }
            let rep = replace_entry.text().to_string();
            if let Some((mut s, mut e)) = buf.selection_bounds() {
                if buf.text(&s, &e, false).eq_ignore_ascii_case(&needle) {
                    buf.begin_user_action();
                    buf.delete(&mut s, &mut e);
                    buf.insert(&mut s, &rep);
                    buf.end_user_action();
                    update();
                }
            }
        });
    }

    {
        let find_entry = find_entry.clone();
        let replace_entry = replace_entry.clone();
        let buf = buf.clone();
        let update = update_count.clone();
        btn_replace_all.connect_clicked(move |_| {
            let needle = find_entry.text().to_string();
            if needle.is_empty() {
                return;
            }
            let rep = replace_entry.text().to_string();
            let cur = buffer_text(&buf);
            let next = cur.replace(&needle, &rep);
            if next != cur {
                buf.begin_user_action();
                buf.set_text(&next);
                buf.end_user_action();
                update();
            }
        });
    }
}

// =============================================================================
// Editor Live Syntax Highlighting
// =============================================================================

fn setup_editor_syntax_tags(buf: &TextBuffer, theme: ThemePreference) {
    let (heading_col, code_bg, link_col, quote_col, marker_col) = match theme {
        ThemePreference::Paper => ("#C2410C", "#ECE7DC", "#2563EB", "#646860", "#2E7D6B"),
        ThemePreference::Ink => ("#FB923C", "#2B302B", "#60A5FA", "#9BA098", "#58B09C"),
    };

    let t_heading = TextTag::builder()
        .name("md-heading")
        .weight(700)
        .foreground(heading_col)
        .build();
    let t_bold = TextTag::builder().name("md-bold").weight(700).build();
    let t_italic = TextTag::builder()
        .name("md-italic")
        .style(pango::Style::Italic)
        .build();
    let t_strike = TextTag::builder()
        .name("md-strike")
        .strikethrough(true)
        .build();
    let t_code = TextTag::builder()
        .name("md-code")
        .background(code_bg)
        .build();
    let t_link = TextTag::builder()
        .name("md-link")
        .foreground(link_col)
        .underline(pango::Underline::Single)
        .build();
    let t_quote = TextTag::builder()
        .name("md-quote")
        .foreground(quote_col)
        .style(pango::Style::Italic)
        .build();
    let t_marker = TextTag::builder()
        .name("md-marker")
        .foreground(marker_col)
        .weight(700)
        .build();

    let table = buf.tag_table();
    for t in [
        t_heading, t_bold, t_italic, t_strike, t_code, t_link, t_quote, t_marker,
    ] {
        table.add(&t);
    }
}

fn apply_tag_bytes(buf: &TextBuffer, text: &str, name: &str, b_start: usize, b_end: usize) {
    if b_start >= b_end || b_end > text.len() {
        return;
    }
    let c_start = text[..b_start].chars().count() as i32;
    let c_end = text[..b_end].chars().count() as i32;
    let s = buf.iter_at_offset(c_start);
    let e = buf.iter_at_offset(c_end);
    buf.apply_tag_by_name(name, &s, &e);
}

fn apply_editor_syntax_highlighting(buf: &TextBuffer, text: &str) {
    let start = buf.start_iter();
    let end = buf.end_iter();
    for tag in [
        "md-heading",
        "md-bold",
        "md-italic",
        "md-strike",
        "md-code",
        "md-link",
        "md-quote",
        "md-marker",
    ] {
        buf.remove_tag_by_name(tag, &start, &end);
    }

    let mut offset = 0usize;
    let mut in_fence = false;
    let mut fence_start = 0usize;

    for raw_line in text.split_inclusive('\n') {
        let line = raw_line.trim_end_matches(&['\n', '\r'][..]);
        let line_end = offset + line.len();
        let trimmed = line.trim_start();

        if trimmed.starts_with("```") || trimmed.starts_with("~~~") {
            if !in_fence {
                in_fence = true;
                fence_start = offset;
            } else {
                apply_tag_bytes(buf, text, "md-code", fence_start, line_end);
                in_fence = false;
            }
            offset += raw_line.len();
            continue;
        }

        if in_fence {
            offset += raw_line.len();
            continue;
        }

        if trimmed.starts_with('#') {
            apply_tag_bytes(buf, text, "md-heading", offset, line_end);
        } else if trimmed.starts_with('>') {
            apply_tag_bytes(buf, text, "md-quote", offset, line_end);
        } else if trimmed.starts_with("- [ ] ")
            || trimmed.starts_with("- [x] ")
            || trimmed.starts_with("- [X] ")
        {
            let lead = line.len() - trimmed.len();
            apply_tag_bytes(buf, text, "md-marker", offset + lead, offset + lead + 6);
        } else if trimmed.starts_with("- ") || trimmed.starts_with("* ") || trimmed.starts_with("+ ") {
            let lead = line.len() - trimmed.len();
            apply_tag_bytes(buf, text, "md-marker", offset + lead, offset + lead + 2);
        } else if let Some(dot) = trimmed.find(". ") {
            if !trimmed[..dot].is_empty() && trimmed[..dot].chars().all(|c| c.is_ascii_digit()) {
                let lead = line.len() - trimmed.len();
                apply_tag_bytes(buf, text, "md-marker", offset + lead, offset + lead + dot + 2);
            }
        }

        // Inline spans on non-fenced lines
        highlight_delimited(buf, text, offset, line, "`", "md-code");
        highlight_delimited(buf, text, offset, line, "**", "md-bold");
        highlight_delimited(buf, text, offset, line, "~~", "md-strike");

        // Links [label](url)
        let mut scan = 0usize;
        while let Some(rel_open) = line[scan..].find('[') {
            let open = scan + rel_open;
            if let Some(rel_mid) = line[open..].find("](") {
                let mid = open + rel_mid;
                if let Some(rel_close) = line[mid + 2..].find(')') {
                    let close = mid + 2 + rel_close + 1;
                    apply_tag_bytes(buf, text, "md-link", offset + open, offset + close);
                    scan = close;
                    continue;
                }
            }
            scan = open + 1;
        }

        offset += raw_line.len();
    }

    if in_fence {
        apply_tag_bytes(buf, text, "md-code", fence_start, text.len());
    }
}

fn highlight_delimited(
    buf: &TextBuffer,
    full_text: &str,
    line_offset: usize,
    line: &str,
    delim: &str,
    tag: &str,
) {
    let mut pos = 0usize;
    while let Some(rel_s) = line[pos..].find(delim) {
        let s = pos + rel_s;
        let after_s = s + delim.len();
        if let Some(rel_e) = line[after_s..].find(delim) {
            let e = after_s + rel_e + delim.len();
            apply_tag_bytes(buf, full_text, tag, line_offset + s, line_offset + e);
            pos = e;
        } else {
            break;
        }
    }
}

// =============================================================================
// Full CommonMark + GFM + Math + Footnotes + Callouts Native GTK4 Renderer
// =============================================================================

#[derive(Clone, Copy, PartialEq, Eq)]
enum ListKind {
    Unordered,
    Ordered(u64),
}

#[derive(Clone, Debug)]
struct InlineRun {
    text: String,
    bold: bool,
    italic: bool,
    strike: bool,
    code: bool,
    superscript: bool,
    subscript: bool,
    underline: bool,
    highlight: bool,
    link_url: Option<String>,
}

struct InlineState {
    bold: bool,
    italic: bool,
    strike: bool,
    superscript: bool,
    subscript: bool,
    underline: bool,
    highlight: bool,
    link_stack: Vec<String>,
}

impl Default for InlineState {
    fn default() -> Self {
        Self {
            bold: false,
            italic: false,
            strike: false,
            superscript: false,
            subscript: false,
            underline: false,
            highlight: false,
            link_stack: Vec::new(),
        }
    }
}

impl InlineState {
    fn push_text(&self, runs: &mut Vec<InlineRun>, text: &str, code: bool) {
        if text.is_empty() {
            return;
        }
        runs.push(InlineRun {
            text: text.to_string(),
            bold: self.bold,
            italic: self.italic,
            strike: self.strike,
            code,
            superscript: self.superscript,
            subscript: self.subscript,
            underline: self.underline,
            highlight: self.highlight,
            link_url: self.link_stack.last().cloned(),
        });
    }
}

struct TableModel {
    alignments: Vec<Alignment>,
    header: Vec<Vec<InlineRun>>,
    rows: Vec<Vec<Vec<InlineRun>>>,
    in_head: bool,
    current_row: Vec<Vec<InlineRun>>,
    current_cell: Vec<InlineRun>,
}

struct FootnoteModel {
    label: String,
    runs: Vec<InlineRun>,
}

struct PreviewFrame {
    container: GtkBox,
    list_stack: Vec<(ListKind, u64)>,
}

pub fn render_markdown_preview(
    root_box: &GtkBox,
    markdown: &str,
    theme: ThemePreference,
    base_dir: Option<&Path>,
    anchor_widgets: &Rc<RefCell<HashMap<String, gtk4::Widget>>>,
    on_anchor_jump: &Rc<dyn Fn(&str)>,
    on_toggle_task: Rc<dyn Fn(usize, bool)>,
) {
    while let Some(ch) = root_box.first_child() {
        root_box.remove(&ch);
    }
    anchor_widgets.borrow_mut().clear();

    if markdown.trim().is_empty() {
        let empty = Label::new(Some(
            "Empty Markdown document.\nStart writing in the editor or click \"Import\" to load a .md file.",
        ));
        empty.add_css_class("muted-label");
        empty.set_halign(Align::Start);
        empty.set_margin_top(12);
        root_box.append(&empty);
        return;
    }

    let mut stack: Vec<PreviewFrame> = vec![PreviewFrame {
        container: root_box.clone(),
        list_stack: Vec::new(),
    }];

    let mut inline = InlineState::default();
    let mut para_runs: Vec<InlineRun> = Vec::new();
    let mut in_paragraph = false;
    let mut pending_task_list: Option<(usize, bool)> = None;
    let mut in_item = false;
    let mut item_has_block = false;
    let mut item_indent_depth = 0usize;

    let mut in_heading = false;
    let mut heading_level = HeadingLevel::H1;
    let mut heading_runs: Vec<InlineRun> = Vec::new();
    let mut heading_text_plain = String::new();
    let mut seen_slugs: HashMap<String, usize> = HashMap::new();

    let mut in_code_block = false;
    let mut code_lang = String::new();
    let mut code_text = String::new();

    let mut in_metadata = false;
    let mut metadata_text = String::new();

    let mut table_opt: Option<TableModel> = None;

    let mut in_footnote_def = false;
    let mut footnote_label = String::new();
    let mut footnote_runs: Vec<InlineRun> = Vec::new();
    let mut footnotes: Vec<FootnoteModel> = Vec::new();

    let mut callout_tag_pending = false;
    let mut blockquote_callout_kinds: Vec<Option<String>> = Vec::new();

    let mut in_image = false;
    let mut image_url = String::new();
    let mut image_alt = String::new();

    let mut details_depth: usize = 0;

    let events: Vec<(Event, std::ops::Range<usize>)> =
        Parser::new_ext(markdown, markdown_options())
            .into_offset_iter()
            .collect();

    for (idx, (ev, range)) in events.iter().enumerate() {
        match ev {
            Event::Start(Tag::MetadataBlock(_kind)) => {
                in_metadata = true;
                metadata_text.clear();
            }
            Event::End(TagEnd::MetadataBlock(_)) => {
                if in_metadata {
                    in_metadata = false;
                    let card = GtkBox::new(Orientation::Vertical, 4);
                    card.add_css_class("md-frontmatter-card");
                    let hdr = Label::new(Some("Frontmatter"));
                    hdr.add_css_class("md-badge-label");
                    hdr.set_halign(Align::Start);
                    let body = Label::new(Some(metadata_text.trim()));
                    body.add_css_class("muted-label");
                    body.set_halign(Align::Start);
                    body.set_xalign(0.0);
                    body.set_wrap(true);
                    body.set_selectable(true);
                    card.append(&hdr);
                    card.append(&body);
                    stack.last().unwrap().container.append(&card);
                }
            }
            Event::Start(Tag::Heading { level, id, .. }) => {
                in_heading = true;
                heading_level = *level;
                heading_runs.clear();
                heading_text_plain = id.as_ref().map(|s| s.to_string()).unwrap_or_default();
            }
            Event::End(TagEnd::Heading(_)) => {
                if in_heading {
                    in_heading = false;
                    let plain: String = heading_runs.iter().map(|r| r.text.as_str()).collect();
                    let raw_slug = if heading_text_plain.is_empty() {
                        slugify_heading(&plain)
                    } else {
                        heading_text_plain.clone()
                    };
                    let cnt = seen_slugs.entry(raw_slug.clone()).or_insert(0);
                    let slug = if *cnt == 0 {
                        raw_slug
                    } else {
                        format!("{raw_slug}-{}", *cnt)
                    };
                    *cnt += 1;

                    let lvl_num = heading_level_num(heading_level);
                    let h_box = GtkBox::new(Orientation::Vertical, 4);
                    let scale = match lvl_num {
                        1 => 1.55,
                        2 => 1.32,
                        3 => 1.15,
                        4 => 1.04,
                        5 => 0.96,
                        _ => 0.90,
                    };
                    let mut bold_runs = heading_runs.clone();
                    for r in &mut bold_runs {
                        r.bold = true;
                    }
                    let tv = build_rich_text_view(
                        &bold_runs,
                        theme,
                        scale,
                        on_anchor_jump,
                    );
                    h_box.append(&tv);
                    if lvl_num <= 2 {
                        let sep = Separator::new(Orientation::Horizontal);
                        sep.set_margin_bottom(4);
                        h_box.append(&sep);
                    }
                    h_box.set_margin_top(if lvl_num == 1 { 10 } else { 6 });
                    anchor_widgets
                        .borrow_mut()
                        .insert(slug, h_box.clone().upcast());
                    stack.last().unwrap().container.append(&h_box);
                }
            }
            Event::Start(Tag::Paragraph) => {
                if in_footnote_def {
                    continue;
                }
                in_paragraph = true;
                para_runs.clear();
            }
            Event::End(TagEnd::Paragraph) => {
                if in_footnote_def {
                    inline.push_text(&mut footnote_runs, "\n", false);
                    continue;
                }
                if in_paragraph {
                    in_paragraph = false;
                    if let Some((offset, checked)) = pending_task_list.take() {
                        let c = stack.last().unwrap().container.clone();
                        append_task_item_row(
                            &c,
                            &para_runs,
                            checked,
                            offset,
                            item_indent_depth,
                            theme,
                            on_anchor_jump,
                            &on_toggle_task,
                        );
                        item_has_block = true;
                    } else if !para_runs.is_empty() {
                        let tv = build_rich_text_view(&para_runs, theme, 1.0, on_anchor_jump);
                        if in_item && !item_has_block {
                            // Handled inside list row
                            let row = build_list_bullet_row(
                                stack.last_mut().unwrap(),
                                item_indent_depth,
                                tv.upcast(),
                            );
                            stack.last().unwrap().container.append(&row);
                            item_has_block = true;
                        } else {
                            if in_item {
                                tv.set_margin_start((item_indent_depth * 18) as i32);
                            }
                            stack.last().unwrap().container.append(&tv);
                        }
                    }
                    para_runs.clear();
                }
            }
            Event::Start(Tag::BlockQuote(kind)) => {
                let detected_kind = kind.map(|k| format!("{k:?}").to_uppercase());
                let box_wrap = GtkBox::new(Orientation::Vertical, 4);
                box_wrap.add_css_class("md-blockquote");
                if let Some(ref k) = detected_kind {
                    add_callout_header(&box_wrap, k);
                } else {
                    callout_tag_pending = true;
                }
                blockquote_callout_kinds.push(detected_kind);
                stack.last().unwrap().container.append(&box_wrap);
                stack.push(PreviewFrame {
                    container: box_wrap,
                    list_stack: Vec::new(),
                });
            }
            Event::End(TagEnd::BlockQuote(_)) => {
                callout_tag_pending = false;
                blockquote_callout_kinds.pop();
                if stack.len() > 1 {
                    stack.pop();
                }
            }
            Event::Start(Tag::CodeBlock(kind)) => {
                in_code_block = true;
                code_text.clear();
                code_lang = match kind {
                    CodeBlockKind::Fenced(lang) => lang.split_whitespace().next().unwrap_or("").to_string(),
                    CodeBlockKind::Indented => String::new(),
                };
            }
            Event::End(TagEnd::CodeBlock) => {
                if in_code_block {
                    in_code_block = false;
                    let widget = build_code_block_widget(&code_lang, &code_text, theme);
                    if in_item {
                        widget.set_margin_start((item_indent_depth * 18) as i32);
                    }
                    stack.last().unwrap().container.append(&widget);
                }
            }
            Event::Start(Tag::List(start_num)) => {
                // Flush any pending tight list item text before starting a nested sub-list
                if in_item && (!para_runs.is_empty() || pending_task_list.is_some()) {
                    if let Some((offset, checked)) = pending_task_list.take() {
                        let c = stack.last().unwrap().container.clone();
                        append_task_item_row(
                            &c,
                            &para_runs,
                            checked,
                            offset,
                            item_indent_depth,
                            theme,
                            on_anchor_jump,
                            &on_toggle_task,
                        );
                        item_has_block = true;
                    } else if !para_runs.is_empty() {
                        let tv = build_rich_text_view(&para_runs, theme, 1.0, on_anchor_jump);
                        if !item_has_block {
                            let row = build_list_bullet_row(
                                stack.last_mut().unwrap(),
                                item_indent_depth,
                                tv.upcast(),
                            );
                            stack.last().unwrap().container.append(&row);
                            item_has_block = true;
                        } else {
                            tv.set_margin_start((item_indent_depth * 18) as i32);
                            stack.last().unwrap().container.append(&tv);
                        }
                    }
                    para_runs.clear();
                }
                let kind = match start_num {
                    Some(n) => ListKind::Ordered(*n),
                    None => ListKind::Unordered,
                };
                if let Some(frame) = stack.last_mut() {
                    frame.list_stack.push((kind, start_num.unwrap_or(1)));
                }
                item_indent_depth = stack.last().map(|f| f.list_stack.len()).unwrap_or(0);
            }
            Event::End(TagEnd::List(_)) => {
                if let Some(frame) = stack.last_mut() {
                    frame.list_stack.pop();
                    item_indent_depth = frame.list_stack.len();
                }
                in_item = item_indent_depth > 0;
            }
            Event::Start(Tag::Item) => {
                in_item = true;
                item_has_block = false;
                pending_task_list = None;
                para_runs.clear();
            }
            Event::End(TagEnd::Item) => {
                if let Some((offset, checked)) = pending_task_list.take() {
                    let c = stack.last().unwrap().container.clone();
                    append_task_item_row(
                        &c,
                        &para_runs,
                        checked,
                        offset,
                        item_indent_depth,
                        theme,
                        on_anchor_jump,
                        &on_toggle_task,
                    );
                } else if !para_runs.is_empty() {
                    let tv = build_rich_text_view(&para_runs, theme, 1.0, on_anchor_jump);
                    if !item_has_block {
                        let row = build_list_bullet_row(
                            stack.last_mut().unwrap(),
                            item_indent_depth,
                            tv.upcast(),
                        );
                        stack.last().unwrap().container.append(&row);
                    } else {
                        tv.set_margin_start((item_indent_depth * 18) as i32);
                        stack.last().unwrap().container.append(&tv);
                    }
                }
                para_runs.clear();
                in_item = false;
                item_has_block = false;
            }
            Event::TaskListMarker(checked) => {
                // Capture byte offset for interactive toggling
                pending_task_list = Some((range.start, *checked));
            }
            Event::Start(Tag::Table(aligns)) => {
                table_opt = Some(TableModel {
                    alignments: aligns.clone(),
                    header: Vec::new(),
                    rows: Vec::new(),
                    in_head: false,
                    current_row: Vec::new(),
                    current_cell: Vec::new(),
                });
            }
            Event::End(TagEnd::Table) => {
                if let Some(tbl) = table_opt.take() {
                    let widget = build_table_widget(&tbl, theme, on_anchor_jump);
                    stack.last().unwrap().container.append(&widget);
                }
            }
            Event::Start(Tag::TableHead) => {
                if let Some(tbl) = table_opt.as_mut() {
                    tbl.in_head = true;
                    tbl.current_row.clear();
                }
            }
            Event::End(TagEnd::TableHead) => {
                if let Some(tbl) = table_opt.as_mut() {
                    tbl.header = std::mem::take(&mut tbl.current_row);
                    tbl.in_head = false;
                }
            }
            Event::Start(Tag::TableRow) => {
                if let Some(tbl) = table_opt.as_mut() {
                    tbl.current_row.clear();
                }
            }
            Event::End(TagEnd::TableRow) => {
                if let Some(tbl) = table_opt.as_mut() {
                    let row = std::mem::take(&mut tbl.current_row);
                    if tbl.in_head {
                        tbl.header = row;
                    } else {
                        tbl.rows.push(row);
                    }
                }
            }
            Event::Start(Tag::TableCell) => {
                if let Some(tbl) = table_opt.as_mut() {
                    tbl.current_cell.clear();
                }
            }
            Event::End(TagEnd::TableCell) => {
                if let Some(tbl) = table_opt.as_mut() {
                    let cell = std::mem::take(&mut tbl.current_cell);
                    tbl.current_row.push(cell);
                }
            }
            Event::Start(Tag::FootnoteDefinition(label)) => {
                in_footnote_def = true;
                footnote_label = label.to_string();
                footnote_runs.clear();
            }
            Event::End(TagEnd::FootnoteDefinition) => {
                if in_footnote_def {
                    in_footnote_def = false;
                    footnotes.push(FootnoteModel {
                        label: std::mem::take(&mut footnote_label),
                        runs: std::mem::take(&mut footnote_runs),
                    });
                }
            }
            Event::FootnoteReference(label) => {
                let target_runs = if in_heading {
                    &mut heading_runs
                } else if let Some(tbl) = table_opt.as_mut() {
                    &mut tbl.current_cell
                } else if in_footnote_def {
                    &mut footnote_runs
                } else {
                    &mut para_runs
                };
                target_runs.push(InlineRun {
                    text: format!("[{label}]"),
                    bold: false,
                    italic: false,
                    strike: false,
                    code: false,
                    superscript: true,
                    subscript: false,
                    underline: false,
                    highlight: false,
                    link_url: Some(format!("#fn-{label}")),
                });
            }
            Event::Start(Tag::Strong) => inline.bold = true,
            Event::End(TagEnd::Strong) => inline.bold = false,
            Event::Start(Tag::Emphasis) => inline.italic = true,
            Event::End(TagEnd::Emphasis) => inline.italic = false,
            Event::Start(Tag::Strikethrough) => inline.strike = true,
            Event::End(TagEnd::Strikethrough) => inline.strike = false,
            Event::Start(Tag::Superscript) => inline.superscript = true,
            Event::End(TagEnd::Superscript) => inline.superscript = false,
            Event::Start(Tag::Subscript) => inline.subscript = true,
            Event::End(TagEnd::Subscript) => inline.subscript = false,
            Event::Start(Tag::Link { dest_url, .. }) => {
                inline.link_stack.push(dest_url.to_string());
            }
            Event::End(TagEnd::Link) => {
                inline.link_stack.pop();
            }
            Event::Start(Tag::Image { dest_url, .. }) => {
                in_image = true;
                image_url = dest_url.to_string();
                image_alt.clear();
            }
            Event::End(TagEnd::Image) => {
                if in_image {
                    in_image = false;
                    let widget = build_image_widget(&image_alt, &image_url, base_dir);
                    stack.last().unwrap().container.append(&widget);
                }
            }
            Event::Start(Tag::DefinitionListTitle) => {
                in_paragraph = true;
                para_runs.clear();
                inline.bold = true;
            }
            Event::End(TagEnd::DefinitionListTitle) => {
                inline.bold = false;
                if !para_runs.is_empty() {
                    let tv = build_rich_text_view(&para_runs, theme, 1.0, on_anchor_jump);
                    stack.last().unwrap().container.append(&tv);
                    para_runs.clear();
                }
                in_paragraph = false;
            }
            Event::Start(Tag::DefinitionListDefinition) => {
                in_paragraph = true;
                para_runs.clear();
            }
            Event::End(TagEnd::DefinitionListDefinition) => {
                if !para_runs.is_empty() {
                    let tv = build_rich_text_view(&para_runs, theme, 1.0, on_anchor_jump);
                    tv.set_margin_start(20);
                    stack.last().unwrap().container.append(&tv);
                    para_runs.clear();
                }
                in_paragraph = false;
            }
            Event::Rule => {
                let sep = Separator::new(Orientation::Horizontal);
                sep.set_margin_top(6);
                sep.set_margin_bottom(6);
                stack.last().unwrap().container.append(&sep);
            }
            Event::Html(html) | Event::InlineHtml(html) => {
                let raw = html.trim();
                let lower = raw.to_ascii_lowercase();
                if lower.starts_with("<details") {
                    let summary = extract_tag_inner(raw, "summary")
                        .unwrap_or_else(|| "Details".to_string());
                    let exp = Expander::new(Some(&summary));
                    let inner_box = GtkBox::new(Orientation::Vertical, 4);
                    inner_box.set_margin_start(12);
                    inner_box.set_margin_top(4);
                    exp.set_child(Some(&inner_box));
                    stack.last().unwrap().container.append(&exp);
                    details_depth += 1;
                    stack.push(PreviewFrame {
                        container: inner_box,
                        list_stack: Vec::new(),
                    });
                } else if lower.starts_with("</details>") {
                    if details_depth > 0 && stack.len() > 1 {
                        details_depth -= 1;
                        stack.pop();
                    }
                } else if lower == "<br>" || lower == "<br/>" || lower == "<br />" {
                    let target_runs = current_runs_mut(
                        in_heading,
                        &mut heading_runs,
                        &mut table_opt,
                        in_footnote_def,
                        &mut footnote_runs,
                        &mut para_runs,
                    );
                    inline.push_text(target_runs, "\n", false);
                } else if lower == "<hr>" || lower == "<hr/>" || lower == "<hr />" {
                    stack
                        .last()
                        .unwrap()
                        .container
                        .append(&Separator::new(Orientation::Horizontal));
                } else if lower == "<u>" || lower == "<ins>" {
                    inline.underline = true;
                } else if lower == "</u>" || lower == "</ins>" {
                    inline.underline = false;
                } else if lower == "<mark>" {
                    inline.highlight = true;
                } else if lower == "</mark>" {
                    inline.highlight = false;
                } else if lower == "<sup>" {
                    inline.superscript = true;
                } else if lower == "</sup>" {
                    inline.superscript = false;
                } else if lower == "<sub>" {
                    inline.subscript = true;
                } else if lower == "</sub>" {
                    inline.subscript = false;
                } else if lower == "<b>" || lower == "<strong>" {
                    inline.bold = true;
                } else if lower == "</b>" || lower == "</strong>" {
                    inline.bold = false;
                } else if lower == "<i>" || lower == "<em>" {
                    inline.italic = true;
                } else if lower == "</i>" || lower == "</em>" {
                    inline.italic = false;
                } else if lower == "<kbd>" || lower == "<code>" {
                    // Treated as inline code until closing tag
                } else if lower.starts_with("<a ") {
                    if let Some(href) = extract_href_attr(raw) {
                        inline.link_stack.push(href);
                    }
                } else if lower == "</a>" {
                    inline.link_stack.pop();
                } else if !raw.starts_with("<!--") && !raw.starts_with("</") && !raw.starts_with('<') {
                    let target_runs = current_runs_mut(
                        in_heading,
                        &mut heading_runs,
                        &mut table_opt,
                        in_footnote_def,
                        &mut footnote_runs,
                        &mut para_runs,
                    );
                    inline.push_text(target_runs, raw, false);
                }
            }
            Event::Text(t) => {
                if in_metadata {
                    metadata_text.push_str(t);
                    continue;
                }
                if in_code_block {
                    code_text.push_str(t);
                    continue;
                }
                if in_image {
                    image_alt.push_str(t);
                    continue;
                }
                if callout_tag_pending {
                    callout_tag_pending = false;
                    let trimmed = t.trim();
                    if let Some(kind) = parse_callout_marker(trimmed) {
                        if let Some(frame) = stack.last() {
                            frame.container.add_css_class(&format!("md-callout-{}", kind.to_lowercase()));
                            add_callout_header(&frame.container, &kind);
                        }
                        let remainder = trimmed
                            .strip_prefix(&format!("[!{kind}]"))
                            .unwrap_or("")
                            .trim_start();
                        if !remainder.is_empty() {
                            let target_runs = current_runs_mut(
                                in_heading,
                                &mut heading_runs,
                                &mut table_opt,
                                in_footnote_def,
                                &mut footnote_runs,
                                &mut para_runs,
                            );
                            push_text_with_highlights(&inline, target_runs, remainder);
                        }
                        continue;
                    }
                }

                let target_runs = current_runs_mut(
                    in_heading,
                    &mut heading_runs,
                    &mut table_opt,
                    in_footnote_def,
                    &mut footnote_runs,
                    &mut para_runs,
                );
                // Support ==highlight== syntax inside text
                push_text_with_highlights(&inline, target_runs, t);
            }
            Event::Code(c) => {
                if in_image {
                    image_alt.push_str(c);
                    continue;
                }
                let target_runs = current_runs_mut(
                    in_heading,
                    &mut heading_runs,
                    &mut table_opt,
                    in_footnote_def,
                    &mut footnote_runs,
                    &mut para_runs,
                );
                inline.push_text(target_runs, c, true);
            }
            Event::InlineMath(m) => {
                let target_runs = current_runs_mut(
                    in_heading,
                    &mut heading_runs,
                    &mut table_opt,
                    in_footnote_def,
                    &mut footnote_runs,
                    &mut para_runs,
                );
                let formatted = format_math_unicode(m);
                inline.push_text(target_runs, &formatted, true);
            }
            Event::DisplayMath(m) => {
                let math_card = GtkBox::new(Orientation::Vertical, 2);
                math_card.add_css_class("md-math-block");
                let lbl = Label::new(Some(&format_math_unicode(m)));
                lbl.add_css_class("md-math-text");
                lbl.set_halign(Align::Center);
                lbl.set_wrap(true);
                lbl.set_selectable(true);
                math_card.append(&lbl);
                stack.last().unwrap().container.append(&math_card);
            }
            Event::SoftBreak => {
                let _ = idx;
                if in_code_block {
                    code_text.push('\n');
                } else {
                    let target_runs = current_runs_mut(
                        in_heading,
                        &mut heading_runs,
                        &mut table_opt,
                        in_footnote_def,
                        &mut footnote_runs,
                        &mut para_runs,
                    );
                    inline.push_text(target_runs, " ", false);
                }
            }
            Event::HardBreak => {
                let target_runs = current_runs_mut(
                    in_heading,
                    &mut heading_runs,
                    &mut table_opt,
                    in_footnote_def,
                    &mut footnote_runs,
                    &mut para_runs,
                );
                inline.push_text(target_runs, "\n", false);
            }
            _ => {}
        }
    }

    if !footnotes.is_empty() {
        let sep = Separator::new(Orientation::Horizontal);
        sep.set_margin_top(12);
        sep.set_margin_bottom(6);
        root_box.append(&sep);
        let fn_hdr = Label::new(Some("Footnotes"));
        fn_hdr.add_css_class("muted-label");
        fn_hdr.set_halign(Align::Start);
        root_box.append(&fn_hdr);
        for f in footnotes {
            let row = GtkBox::new(Orientation::Horizontal, 6);
            let badge = Label::new(Some(&format!("[{}]", f.label)));
            badge.add_css_class("md-badge-label");
            badge.set_valign(Align::Start);
            let tv = build_rich_text_view(&f.runs, theme, 0.92, on_anchor_jump);
            tv.set_hexpand(true);
            row.append(&badge);
            row.append(&tv);
            anchor_widgets
                .borrow_mut()
                .insert(format!("fn-{}", f.label), row.clone().upcast());
            root_box.append(&row);
        }
    }
}

fn current_runs_mut<'a>(
    in_heading: bool,
    heading_runs: &'a mut Vec<InlineRun>,
    table_opt: &'a mut Option<TableModel>,
    in_footnote_def: bool,
    footnote_runs: &'a mut Vec<InlineRun>,
    para_runs: &'a mut Vec<InlineRun>,
) -> &'a mut Vec<InlineRun> {
    if in_heading {
        heading_runs
    } else if let Some(tbl) = table_opt.as_mut() {
        &mut tbl.current_cell
    } else if in_footnote_def {
        footnote_runs
    } else {
        para_runs
    }
}

fn push_text_with_highlights(inline: &InlineState, runs: &mut Vec<InlineRun>, text: &str) {
    let mut rest = text;
    while let Some(start) = rest.find("==") {
        let before = &rest[..start];
        if !before.is_empty() {
            inline.push_text(runs, before, false);
        }
        let after = &rest[start + 2..];
        if let Some(end) = after.find("==") {
            let inner = &after[..end];
            runs.push(InlineRun {
                text: inner.to_string(),
                bold: inline.bold,
                italic: inline.italic,
                strike: inline.strike,
                code: false,
                superscript: inline.superscript,
                subscript: inline.subscript,
                underline: inline.underline,
                highlight: true,
                link_url: inline.link_stack.last().cloned(),
            });
            rest = &after[end + 2..];
        } else {
            inline.push_text(runs, &rest[start..], false);
            return;
        }
    }
    if !rest.is_empty() {
        inline.push_text(runs, rest, false);
    }
}

fn parse_callout_marker(text: &str) -> Option<String> {
    for kind in ["NOTE", "TIP", "IMPORTANT", "WARNING", "CAUTION"] {
        if text.starts_with(&format!("[!{kind}]")) {
            return Some(kind.to_string());
        }
    }
    None
}

fn add_callout_header(box_wrap: &GtkBox, kind: &str) {
    box_wrap.add_css_class(&format!("md-callout-{}", kind.to_lowercase()));
    let lbl = Label::new(Some(kind));
    lbl.add_css_class("md-callout-title");
    lbl.set_halign(Align::Start);
    box_wrap.append(&lbl);
}

fn extract_tag_inner(raw: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let s = raw.find(&open)? + open.len();
    let e = raw[s..].find(&close)? + s;
    Some(raw[s..e].trim().to_string())
}

fn extract_href_attr(raw: &str) -> Option<String> {
    let pos = raw.find("href=")?;
    let rest = &raw[pos + 5..];
    let quote = rest.chars().next()?;
    if quote == '"' || quote == '\'' {
        let inner = &rest[1..];
        let end = inner.find(quote)?;
        Some(inner[..end].to_string())
    } else {
        None
    }
}

fn build_list_bullet_row(
    frame: &mut PreviewFrame,
    depth: usize,
    content_widget: gtk4::Widget,
) -> GtkBox {
    let row = GtkBox::new(Orientation::Horizontal, 8);
    row.set_margin_start((depth.saturating_sub(1) * 18) as i32);

    let bullet_str = match frame.list_stack.last_mut() {
        Some((ListKind::Ordered(_), counter)) => {
            let s = format!("{counter}.");
            *counter += 1;
            s
        }
        _ => match depth % 3 {
            1 => "•".to_string(),
            2 => "◦".to_string(),
            _ => "▪".to_string(),
        },
    };

    let marker = Label::new(Some(&bullet_str));
    marker.add_css_class("md-list-marker");
    marker.set_valign(Align::Start);
    marker.set_margin_top(2);

    content_widget.set_hexpand(true);
    row.append(&marker);
    row.append(&content_widget);
    row
}

fn append_task_item_row(
    container: &GtkBox,
    runs: &[InlineRun],
    checked: bool,
    byte_offset: usize,
    depth: usize,
    theme: ThemePreference,
    on_anchor_jump: &Rc<dyn Fn(&str)>,
    on_toggle_task: &Rc<dyn Fn(usize, bool)>,
) {
    let row = GtkBox::new(Orientation::Horizontal, 6);
    row.set_margin_start((depth.saturating_sub(1) * 18) as i32);
    let chk = CheckButton::new();
    chk.set_active(checked);
    chk.set_valign(Align::Start);

    let mut styled_runs = runs.to_vec();
    if checked {
        for r in &mut styled_runs {
            r.strike = true;
        }
    }
    let tv = build_rich_text_view(&styled_runs, theme, 1.0, on_anchor_jump);
    tv.set_hexpand(true);
    if checked {
        tv.add_css_class("subtask-done");
    }

    let toggle_cb = on_toggle_task.clone();
    chk.connect_toggled(move |btn| {
        toggle_cb(byte_offset, btn.is_active());
    });

    row.append(&chk);
    row.append(&tv);
    container.append(&row);
}

fn build_rich_text_view(
    runs: &[InlineRun],
    theme: ThemePreference,
    scale: f64,
    on_anchor_jump: &Rc<dyn Fn(&str)>,
) -> TextView {
    let tv = TextView::new();
    tv.add_css_class("md-preview-text");
    tv.set_editable(false);
    tv.set_cursor_visible(false);
    tv.set_wrap_mode(WrapMode::WordChar);
    tv.set_hexpand(true);

    let buf = tv.buffer();
    let table = buf.tag_table();
    let (code_bg, code_fg, link_fg, mark_bg) = match theme {
        ThemePreference::Paper => ("#EAE5DA", "#B45309", "#2563EB", "#FEF08A"),
        ThemePreference::Ink => ("#2B302B", "#FDBA74", "#60A5FA", "#713F12"),
    };

    let mut link_ranges: Vec<(i32, i32, String)> = Vec::new();
    let mut cursor_offset = 0i32;

    for (i, run) in runs.iter().enumerate() {
        let mut iter = buf.end_iter();
        let start_off = iter.offset();
        buf.insert(&mut iter, &run.text);
        let end_off = buf.end_iter().offset();

        let tag_name = format!("r_{i}");
        let mut b = TextTag::builder().name(&tag_name);
        if (scale - 1.0).abs() > 0.01 {
            b = b.scale(scale);
        }
        if run.bold {
            b = b.weight(700);
        }
        if run.italic {
            b = b.style(pango::Style::Italic);
        }
        if run.strike {
            b = b.strikethrough(true);
        }
        if run.underline || run.link_url.is_some() {
            b = b.underline(pango::Underline::Single);
        }
        if run.code {
            b = b.family("monospace").background(code_bg).foreground(code_fg);
        }
        if run.highlight {
            b = b.background(mark_bg);
        }
        if run.superscript {
            b = b.rise(4000).scale(0.8);
        } else if run.subscript {
            b = b.rise(-3000).scale(0.8);
        }
        if let Some(ref url) = run.link_url {
            b = b.foreground(link_fg);
            link_ranges.push((start_off, end_off, url.clone()));
        }

        let tag = b.build();
        table.add(&tag);
        let s_it = buf.iter_at_offset(start_off);
        let e_it = buf.iter_at_offset(end_off);
        buf.apply_tag(&tag, &s_it, &e_it);
        cursor_offset = end_off;
    }
    let _ = cursor_offset;

    if !link_ranges.is_empty() {
        let click = gtk4::GestureClick::new();
        let tv_c = tv.clone();
        let jump = on_anchor_jump.clone();
        click.connect_released(move |_, _, x, y| {
            let (bx, by) = tv_c.window_to_buffer_coords(gtk4::TextWindowType::Widget, x as i32, y as i32);
            if let Some(iter) = tv_c.iter_at_location(bx, by) {
                let off = iter.offset();
                for (s, e, url) in &link_ranges {
                    if off >= *s && off < *e {
                        if let Some(slug) = url.strip_prefix('#') {
                            jump(slug);
                        } else if is_safe_external_uri(url) {
                            let _ = gio::AppInfo::launch_default_for_uri(
                                url,
                                None::<&gio::AppLaunchContext>,
                            );
                        }
                        break;
                    }
                }
            }
        });
        tv.add_controller(click);
    }

    tv
}

fn build_code_block_widget(lang: &str, code: &str, theme: ThemePreference) -> GtkBox {
    let card = GtkBox::new(Orientation::Vertical, 0);
    card.add_css_class("md-code-block");

    let hdr = GtkBox::new(Orientation::Horizontal, 6);
    hdr.add_css_class("md-code-header");
    let lang_lbl = Label::new(Some(if lang.is_empty() { "code" } else { lang }));
    lang_lbl.add_css_class("md-badge-label");
    lang_lbl.set_hexpand(true);
    lang_lbl.set_halign(Align::Start);

    let copy_btn = fixed_icon_button("ram-copy-symbolic", 16, 28, "Copy code");
    copy_btn.add_css_class("icon-btn");
    let code_owned = code.trim_end_matches('\n').to_string();
    {
        let c_txt = code_owned.clone();
        let btn_c = copy_btn.clone();
        copy_btn.connect_clicked(move |_| {
            if let Some(display) = gdk::Display::default() {
                display.clipboard().set_text(&c_txt);
                update_icon_only_button(&btn_c, "ram-done-symbolic", "Copied!");
            }
        });
    }
    hdr.append(&lang_lbl);
    hdr.append(&copy_btn);
    card.append(&hdr);

    let tv = TextView::new();
    tv.add_css_class("md-code-body");
    tv.set_editable(false);
    tv.set_cursor_visible(false);
    tv.set_monospace(true);
    tv.set_wrap_mode(WrapMode::None);
    tv.set_left_margin(12);
    tv.set_right_margin(12);
    tv.set_top_margin(8);
    tv.set_bottom_margin(10);

    let buf = tv.buffer();
    buf.set_text(&code_owned);
    apply_code_syntax_highlighting(&buf, &code_owned, lang, theme);

    let scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Automatic)
        .vscrollbar_policy(PolicyType::Never)
        .child(&tv)
        .build();
    card.append(&scroll);
    card
}

fn apply_code_syntax_highlighting(
    buf: &TextBuffer,
    code: &str,
    lang: &str,
    theme: ThemePreference,
) {
    let (kw_col, str_col, com_col, num_col, typ_col) = match theme {
        ThemePreference::Paper => ("#9333EA", "#15803D", "#64748B", "#C2410C", "#0369A1"),
        ThemePreference::Ink => ("#C084FC", "#4ADE80", "#94A3B8", "#FB923C", "#38BDF8"),
    };

    let t_kw = TextTag::builder().name("syn_kw").foreground(kw_col).weight(700).build();
    let t_str = TextTag::builder().name("syn_str").foreground(str_col).build();
    let t_com = TextTag::builder()
        .name("syn_com")
        .foreground(com_col)
        .style(pango::Style::Italic)
        .build();
    let t_num = TextTag::builder().name("syn_num").foreground(num_col).build();
    let t_typ = TextTag::builder().name("syn_typ").foreground(typ_col).build();

    let table = buf.tag_table();
    for t in [t_kw, t_str, t_com, t_num, t_typ] {
        table.add(&t);
    }

    let keywords: &[&str] = &[
        "fn", "let", "mut", "pub", "struct", "enum", "impl", "trait", "for", "while", "loop",
        "if", "else", "match", "return", "use", "mod", "crate", "where", "async", "await",
        "fun", "val", "var", "class", "object", "interface", "data", "sealed", "override",
        "def", "import", "from", "as", "with", "try", "except", "finally", "lambda", "yield",
        "function", "const", "export", "default", "switch", "case", "break", "continue", "new",
        "SELECT", "FROM", "WHERE", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE",
        "CREATE", "TABLE", "ALTER", "JOIN", "ON", "ORDER", "BY", "GROUP", "true", "false",
        "null", "None", "Some", "Ok", "Err", "self", "Self", "this", "super",
    ];
    let _ = lang;

    let bytes = code.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        // Line comment // or # or --
        if (i + 1 < bytes.len() && (&bytes[i..i + 2] == b"//" || &bytes[i..i + 2] == b"--"))
            || bytes[i] == b'#'
        {
            let start = i;
            while i < bytes.len() && bytes[i] != b'\n' {
                i += 1;
            }
            apply_tag_bytes(buf, code, "syn_com", start, i);
            continue;
        }
        // Block comment /* ... */
        if i + 1 < bytes.len() && &bytes[i..i + 2] == b"/*" {
            let start = i;
            i += 2;
            while i + 1 < bytes.len() && &bytes[i..i + 2] != b"*/" {
                i += 1;
            }
            i = (i + 2).min(bytes.len());
            apply_tag_bytes(buf, code, "syn_com", start, i);
            continue;
        }
        // Strings "..." or '...'
        if bytes[i] == b'"' || bytes[i] == b'\'' {
            let q = bytes[i];
            let start = i;
            i += 1;
            while i < bytes.len() {
                if bytes[i] == b'\\' && i + 1 < bytes.len() {
                    i += 2;
                    continue;
                }
                if bytes[i] == q {
                    i += 1;
                    break;
                }
                i += 1;
            }
            apply_tag_bytes(buf, code, "syn_str", start, i);
            continue;
        }
        // Numbers
        if bytes[i].is_ascii_digit()
            && (i == 0 || !(bytes[i - 1].is_ascii_alphanumeric() || bytes[i - 1] == b'_'))
        {
            let start = i;
            while i < bytes.len()
                && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'.' || bytes[i] == b'_')
            {
                i += 1;
            }
            apply_tag_bytes(buf, code, "syn_num", start, i);
            continue;
        }
        // Identifiers / keywords / PascalCase types
        if bytes[i].is_ascii_alphabetic() || bytes[i] == b'_' {
            let start = i;
            while i < bytes.len() && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_') {
                i += 1;
            }
            let word = &code[start..i];
            if keywords.contains(&word) {
                apply_tag_bytes(buf, code, "syn_kw", start, i);
            } else if word.chars().next().is_some_and(|c| c.is_ascii_uppercase()) {
                apply_tag_bytes(buf, code, "syn_typ", start, i);
            }
            continue;
        }
        i += 1;
    }
}

fn build_table_widget(
    tbl: &TableModel,
    theme: ThemePreference,
    on_anchor_jump: &Rc<dyn Fn(&str)>,
) -> ScrolledWindow {
    let grid = Grid::new();
    grid.add_css_class("md-table");
    grid.set_column_spacing(0);
    grid.set_row_spacing(0);

    let add_cell = |col: usize, row: usize, runs: &[InlineRun], is_head: bool| {
        let cell = GtkBox::new(Orientation::Horizontal, 4);
        cell.add_css_class(if is_head {
            "md-table-head-cell"
        } else if row % 2 == 1 {
            "md-table-cell-alt"
        } else {
            "md-table-cell"
        });
        let mut cell_runs = runs.to_vec();
        if is_head {
            for r in &mut cell_runs {
                r.bold = true;
            }
        }
        let tv = build_rich_text_view(&cell_runs, theme, 0.95, on_anchor_jump);
        match tbl.alignments.get(col).copied().unwrap_or(Alignment::None) {
            Alignment::Center => tv.set_justification(gtk4::Justification::Center),
            Alignment::Right => tv.set_justification(gtk4::Justification::Right),
            _ => tv.set_justification(gtk4::Justification::Left),
        }
        tv.set_hexpand(true);
        cell.append(&tv);
        grid.attach(&cell, col as i32, row as i32, 1, 1);
    };

    for (c, cell_runs) in tbl.header.iter().enumerate() {
        add_cell(c, 0, cell_runs, true);
    }
    for (r_idx, row_cells) in tbl.rows.iter().enumerate() {
        for (c, cell_runs) in row_cells.iter().enumerate() {
            add_cell(c, r_idx + 1, cell_runs, false);
        }
    }

    ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Automatic)
        .vscrollbar_policy(PolicyType::Never)
        .child(&grid)
        .build()
}

fn build_image_widget(alt: &str, url: &str, base_dir: Option<&Path>) -> GtkBox {
    let box_wrap = GtkBox::new(Orientation::Vertical, 4);
    box_wrap.add_css_class("md-image-box");

    let resolved_path: Option<PathBuf> = if let Some(stripped) = url.strip_prefix("file://") {
        Some(PathBuf::from(stripped))
    } else if !url.contains("://") {
        let candidate = PathBuf::from(url);
        if candidate.is_absolute() {
            Some(candidate)
        } else {
            base_dir.map(|d| d.join(candidate))
        }
    } else {
        None
    };

    if let Some(p) = resolved_path.filter(|p| p.exists()) {
        let pic = Picture::for_file(&gio::File::for_path(&p));
        pic.set_can_shrink(true);
        pic.set_content_fit(gtk4::ContentFit::ScaleDown);
        pic.set_size_request(-1, 240);
        box_wrap.append(&pic);
        if !alt.trim().is_empty() {
            let cap = Label::new(Some(alt.trim()));
            cap.add_css_class("muted-label");
            box_wrap.append(&cap);
        }
    } else {
        let link = Button::with_label(&format!(
            "🖼 {} ({})",
            if alt.trim().is_empty() { "Image" } else { alt.trim() },
            url
        ));
        link.add_css_class("pill-btn");
        link.set_halign(Align::Start);
        let u = url.to_string();
        link.connect_clicked(move |_| {
            if is_safe_external_uri(&u) {
                let _ = gio::AppInfo::launch_default_for_uri(&u, None::<&gio::AppLaunchContext>);
            }
        });
        box_wrap.append(&link);
    }

    box_wrap
}

fn is_safe_external_uri(url: &str) -> bool {
    let lower = url.trim().to_ascii_lowercase();
    lower.starts_with("http://") || lower.starts_with("https://") || lower.starts_with("mailto:")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extract_headings_tracks_levels_deduped_slugs_and_lines() {
        let md = "# Title\n\nIntro\n\n## Section\n\n### Section\n\n```rust\n# not a heading\n```";
        let headings = extract_headings(md);
        assert_eq!(headings.len(), 3);
        assert_eq!((headings[0].level, headings[0].text.as_str(), headings[0].slug.as_str(), headings[0].line), (1, "Title", "title", 0));
        assert_eq!((headings[1].level, headings[1].text.as_str(), headings[1].slug.as_str(), headings[1].line), (2, "Section", "section", 4));
        assert_eq!((headings[2].level, headings[2].text.as_str(), headings[2].slug.as_str(), headings[2].line), (3, "Section", "section-1", 6));
    }

    #[test]
    fn toggle_task_checkbox_updates_target_line_cleanly() {
        let md = "- [ ] First\n- [x] Second\n- [ ] Third";
        let second_offset = md.find("[x]").unwrap();
        let toggled_off = toggle_task_checkbox_in_markdown(md, second_offset, false);
        assert_eq!(toggled_off, "- [ ] First\n- [ ] Second\n- [ ] Third");

        let third_offset = toggled_off.rfind("[ ]").unwrap();
        let toggled_on = toggle_task_checkbox_in_markdown(&toggled_off, third_offset, true);
        assert_eq!(toggled_on, "- [ ] First\n- [ ] Second\n- [x] Third");
    }

    #[test]
    fn format_math_unicode_converts_latex_symbols() {
        assert_eq!(format_math_unicode(r"\sum \alpha \leq \infty"), "∑ α ≤ ∞");
    }
}

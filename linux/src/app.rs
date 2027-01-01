use crate::editor::open_task_editor;
use crate::icons::{
    fixed_icon_button, icon_text_button, register_icons, update_icon_only_button,
    update_icon_text_button,
};
use crate::markdown_editor::{open_markdown_editor, MarkdownTarget};
use crate::models::{new_id, now_ms, sort_subtasks_in_place, HotState, TaskBucket, ThemePreference};
use crate::popup::{PopupHandle, PopupHost};
use crate::storage::{
    clear_trusted_peers, default_data_dir, disk_md_fingerprint, disk_md_fingerprint_conn,
    get_meta, list_trusted_peers, load_state, open_db, query_data_version, revoke_trusted_peer,
    save_state, set_meta,
};
use crate::style::build_css;
use crate::timer_window::{create_timer_window, open_timer_popup};
use gtk4::prelude::*;
use gtk4::{
    gdk, glib, Align, Application, ApplicationWindow, Box as GtkBox, Button, CenterBox,
    CheckButton, CssProvider, Entry, EventControllerKey, Label, Orientation, PolicyType,
    ScrolledWindow, Stack, StackTransitionType, Window,
};
use std::cell::{Cell, RefCell};
use std::path::PathBuf;
use std::rc::Rc;

struct ActiveBucketDrag {
    bucket_id: String,
}

struct OverduePopupState {
    bucket_id: String,
    handle: PopupHandle,
    title_lbl: Label,
    badge_lbl: Label,
    list_box: GtkBox,
}

struct RenderedBucketUi {
    bucket_id: String,
    card: GtkBox,
    name_entry: Entry,
    add_task_btn: Button,
    overdue_btn: Button,
    task_cards: Vec<(String, gtk4::Widget)>,
}

struct AppCtx {
    state: Rc<RefCell<HotState>>,
    data_dir: PathBuf,
    show_history: Rc<RefCell<bool>>,
    content_stack: Stack,
    buckets_scroll: ScrolledWindow,
    buckets_row: GtkBox,
    rendered_bucket_cards: Rc<RefCell<Vec<(String, GtkBox)>>>,
    rendered_buckets: Rc<RefCell<Vec<RenderedBucketUi>>>,
    active_drag_bucket: Rc<RefCell<Option<ActiveBucketDrag>>>,
    last_rendered_bucket_count: Rc<Cell<usize>>,
    pending_scroll_bucket_idx: Rc<Cell<Option<usize>>>,
    selected_bucket_id: Rc<RefCell<Option<String>>>,
    pending_focus_task: Rc<RefCell<Option<(String, String)>>>,
    pending_rename_bucket: Rc<RefCell<Option<String>>>,
    history_scroll: ScrolledWindow,
    history_row: GtkBox,
    css_provider: CssProvider,
    main_window: ApplicationWindow,
    popup_host: PopupHost,
    sync_btn: Button,
    timer_btn: Button,
    history_btn: Button,
    theme_btn: Button,
    timer_popup_refresh: Rc<RefCell<Option<Rc<dyn Fn()>>>>,
    timer_popup_handle: Rc<RefCell<Option<PopupHandle>>>,
    overdue_popup: Rc<RefCell<Option<OverduePopupState>>>,
}

pub fn run(start_timer_only: bool) {
    let app = Application::builder()
        .application_id(crate::install::APP_ID)
        .build();

    app.connect_activate(move |app| {
        let data_dir = default_data_dir();
        register_icons(&data_dir);
        let initial_state = load_state(&data_dir);
        crate::tbar::sync_tbar_process(&data_dir, &initial_state.timer);
        let state = Rc::new(RefCell::new(initial_state));

        let css_provider = CssProvider::new();
        css_provider.load_from_string(&build_css(state.borrow().theme));
        if let Some(display) = gtk4::gdk::Display::default() {
            gtk4::style_context_add_provider_for_display(
                &display,
                &css_provider,
                gtk4::STYLE_PROVIDER_PRIORITY_APPLICATION,
            );
        }

        if start_timer_only {
            let timer_handle = create_timer_window(app, state.clone(), data_dir.clone());
            timer_handle.present();
            return;
        }

        let main_window = ApplicationWindow::builder()
            .application(app)
            .title("RAM-Notes")
            .icon_name(crate::install::APP_ID)
            .default_width(1140)
            .default_height(840)
            .build();

        let root = GtkBox::new(Orientation::Vertical, 0);
        root.add_css_class("app-root");

        // Header bar
        let header = GtkBox::new(Orientation::Horizontal, 8);
        header.add_css_class("header-bar");

        let title = Label::new(Some("RAM-Notes"));
        title.add_css_class("app-title");

        let spacer = GtkBox::new(Orientation::Horizontal, 0);
        spacer.set_hexpand(true);

        let add_bucket_btn = fixed_icon_button(
            "ram-bucket-add-symbolic",
            19,
            36,
            "Create a new bucket (B / Ctrl+Shift+N)",
        );
        add_bucket_btn.add_css_class("header-icon-btn-active");

        let sync_btn = fixed_icon_button(
            "ram-sync-symbolic",
            19,
            36,
            "Direct Hotspot / LAN Sync (S / Ctrl+L)",
        );
        sync_btn.add_css_class("header-icon-btn");

        let timer_btn =
            fixed_icon_button("ram-timer-symbolic", 19, 36, "Open focus timer (T / Ctrl+T)");
        timer_btn.add_css_class("header-icon-btn");

        let history_btn = fixed_icon_button(
            "ram-history-symbolic",
            19,
            36,
            "View 30-day deleted task history (H / Ctrl+H)",
        );
        history_btn.add_css_class("header-icon-btn");

        let (theme_icon, theme_tip) = match state.borrow().theme {
            ThemePreference::Paper => (
                "ram-theme-dark-symbolic",
                "Switch to Ink theme (Ctrl+Shift+T)",
            ),
            ThemePreference::Ink => (
                "ram-theme-light-symbolic",
                "Switch to Paper theme (Ctrl+Shift+T)",
            ),
        };
        let theme_btn = fixed_icon_button(theme_icon, 19, 36, theme_tip);
        theme_btn.add_css_class("header-icon-btn");

        header.append(&title);
        header.append(&spacer);
        header.append(&add_bucket_btn);
        header.append(&sync_btn);
        header.append(&timer_btn);
        header.append(&history_btn);
        header.append(&theme_btn);

        let content_stack = Stack::new();
        content_stack.set_transition_type(StackTransitionType::None);
        content_stack.set_vexpand(true);
        content_stack.set_hexpand(true);
        content_stack.set_margin_top(12);
        content_stack.set_margin_bottom(12);
        content_stack.set_margin_start(12);
        content_stack.set_margin_end(12);

        // Persistent buckets page (keeping ScrolledWindow alive avoids 1-frame scroll-to-0 glitches)
        let buckets_scroll = ScrolledWindow::builder()
            .hscrollbar_policy(PolicyType::Automatic)
            .vscrollbar_policy(PolicyType::Never)
            .vexpand(true)
            .hexpand(true)
            .build();
        let buckets_row = GtkBox::new(Orientation::Horizontal, 12);
        buckets_row.set_vexpand(true);
        buckets_row.set_halign(Align::Center);
        buckets_scroll.set_child(Some(&buckets_row));

        let rendered_bucket_cards: Rc<RefCell<Vec<(String, GtkBox)>>> =
            Rc::new(RefCell::new(Vec::new()));
        let active_drag_bucket: Rc<RefCell<Option<ActiveBucketDrag>>> =
            Rc::new(RefCell::new(None));

        // Edge auto-scroll during bucket drag-and-drop
        {
            let drop_motion = gtk4::DropControllerMotion::new();
            let h_scroll_c = buckets_scroll.clone();
            drop_motion.connect_motion(move |_, x, _| {
                let w = h_scroll_c.width() as f64;
                if w <= 0.0 {
                    return;
                }
                let hadj = h_scroll_c.hadjustment();
                let max_x = (hadj.upper() - hadj.page_size()).max(0.0);
                if max_x <= 0.0 {
                    return;
                }
                if x < 56.0 {
                    hadj.set_value((hadj.value() - 20.0).max(0.0));
                } else if x > w - 56.0 {
                    hadj.set_value((hadj.value() + 20.0).min(max_x));
                }
            });
            buckets_scroll.add_controller(drop_motion);
        }

        // Persistent history page
        let history_page = GtkBox::new(Orientation::Vertical, 10);
        history_page.set_vexpand(true);
        history_page.set_hexpand(true);

        let banner = GtkBox::new(Orientation::Horizontal, 8);
        banner.add_css_class("history-banner");
        let banner_lbl = Label::new(Some(
            "30-Day Deleted History · Unlinked .md files on the left, deleted task buckets beside it. Auto-purged after 30 days.",
        ));
        banner_lbl.add_css_class("muted-label");
        banner_lbl.set_hexpand(true);
        banner_lbl.set_halign(Align::Start);
        banner.append(&banner_lbl);
        history_page.append(&banner);

        let history_scroll = ScrolledWindow::builder()
            .hscrollbar_policy(PolicyType::Automatic)
            .vscrollbar_policy(PolicyType::Never)
            .vexpand(true)
            .hexpand(true)
            .build();
        let history_row = GtkBox::new(Orientation::Horizontal, 12);
        history_row.set_vexpand(true);
        history_row.set_halign(Align::Center);
        history_scroll.set_child(Some(&history_row));
        history_page.append(&history_scroll);

        content_stack.add_named(&buckets_scroll, Some("buckets"));
        content_stack.add_named(&history_page, Some("history"));

        root.append(&header);
        root.append(&content_stack);
        let popup_host = PopupHost::new(&root, &main_window);
        main_window.set_child(Some(popup_host.widget()));

        let pending_scroll_bucket_idx = Rc::new(Cell::new(None::<usize>));
        {
            let pending_idx = pending_scroll_bucket_idx.clone();
            buckets_scroll.hadjustment().connect_changed(move |adj| {
                if let Some(idx) = pending_idx.get() {
                    let upper = adj.upper();
                    let page = adj.page_size();
                    if upper > 0.0 && page > 0.0 {
                        let max_x = (upper - page).max(0.0);
                        let step = 370.0 + 12.0;
                        let center = (idx as f64) * step + 185.0;
                        let target_x = (center - page * 0.5).clamp(0.0, max_x);
                        adj.set_value(target_x);
                        pending_idx.set(None);
                    }
                }
            });
        }

        let ctx = Rc::new(AppCtx {
            state,
            data_dir,
            show_history: Rc::new(RefCell::new(false)),
            content_stack,
            buckets_scroll,
            buckets_row,
            rendered_bucket_cards,
            rendered_buckets: Rc::new(RefCell::new(Vec::new())),
            active_drag_bucket,
            last_rendered_bucket_count: Rc::new(Cell::new(0)),
            pending_scroll_bucket_idx,
            selected_bucket_id: Rc::new(RefCell::new(None)),
            pending_focus_task: Rc::new(RefCell::new(None)),
            pending_rename_bucket: Rc::new(RefCell::new(None)),
            history_scroll,
            history_row,
            css_provider,
            main_window: main_window.clone(),
            popup_host,
            sync_btn: sync_btn.clone(),
            timer_btn: timer_btn.clone(),
            history_btn: history_btn.clone(),
            theme_btn: theme_btn.clone(),
            timer_popup_refresh: Rc::new(RefCell::new(None)),
            timer_popup_handle: Rc::new(RefCell::new(None)),
            overdue_popup: Rc::new(RefCell::new(None)),
        });

        // Gap-free live bucket drag-and-drop reordering across the entire buckets viewport.
        // Uses glib::Bytes + Capture phase so child Entry/Button/ScrolledWindow widgets never steal drops.
        {
            let move_dragged_bucket_to_x = |ctx_ref: &Rc<AppCtx>, src_b_id: &str, x: f64| {
                let mut cards = ctx_ref.rendered_bucket_cards.borrow_mut();
                let Some(from_idx) = cards.iter().position(|(id, _)| id == src_b_id) else {
                    return;
                };
                let mut bounds_list = Vec::with_capacity(cards.len());
                for (_, card) in cards.iter() {
                    let Some(b) = card.compute_bounds(&ctx_ref.buckets_scroll) else {
                        return;
                    };
                    bounds_list.push((b.x() as f64, b.width() as f64));
                }
                // Wait one frame if GTK4 hasn't laid out the previous live swap yet.
                if !bounds_list
                    .windows(2)
                    .all(|p| p[0].0 + p[0].1 * 0.5 <= p[1].0 + p[1].1 * 0.5)
                {
                    return;
                }
                let target_idx = compute_bucket_drag_target_index(&bounds_list, from_idx, x);
                if target_idx != from_idx {
                    let moved = cards.remove(from_idx);
                    let moved_card = moved.1.clone();
                    cards.insert(target_idx, moved);
                    let anchor = if target_idx > 0 {
                        Some(cards[target_idx - 1].1.clone())
                    } else {
                        None
                    };
                    ctx_ref
                        .buckets_row
                        .reorder_child_after(&moved_card, anchor.as_ref());
                }
            };

            let drop_target = gtk4::DropTarget::new(
                gtk4::glib::Bytes::static_type(),
                gtk4::gdk::DragAction::MOVE,
            );
            drop_target.set_propagation_phase(gtk4::PropagationPhase::Capture);
            {
                let ctx_m = ctx.clone();
                drop_target.connect_motion(move |_, x, _| {
                    let src_id = {
                        let drag_guard = ctx_m.active_drag_bucket.borrow();
                        let Some(ref active) = *drag_guard else {
                            return gtk4::gdk::DragAction::MOVE;
                        };
                        active.bucket_id.clone()
                    };
                    move_dragged_bucket_to_x(&ctx_m, &src_id, x);
                    gtk4::gdk::DragAction::MOVE
                });
            }
            {
                let ctx_d = ctx.clone();
                drop_target.connect_drop(move |_, value, x, _| {
                    let Ok(bytes) = value.get::<gtk4::glib::Bytes>() else {
                        return false;
                    };
                    let Ok(src_id) = std::str::from_utf8(bytes.as_ref()) else {
                        return false;
                    };
                    if !src_id.starts_with("bucket:") {
                        return false;
                    }
                    let src_b_id = &src_id["bucket:".len()..];

                    move_dragged_bucket_to_x(&ctx_d, src_b_id, x);
                    let final_ids: Vec<String> = {
                        let cards = ctx_d.rendered_bucket_cards.borrow();
                        for (id, card) in cards.iter() {
                            if id == src_b_id {
                                card.remove_css_class("bucket-card-dragging");
                            }
                        }
                        cards.iter().map(|(id, _)| id.clone()).collect()
                    };
                    *ctx_d.active_drag_bucket.borrow_mut() = None;

                    let changed = {
                        let mut st = ctx_d.state.borrow_mut();
                        let current_ids: Vec<String> =
                            st.buckets.iter().map(|b| b.id.clone()).collect();
                        if final_ids.len() == current_ids.len() && final_ids != current_ids {
                            if st.reorder_buckets(&final_ids, now_ms()) {
                                let _ = save_state(&ctx_d.data_dir, &st);
                                true
                            } else {
                                false
                            }
                        } else {
                            false
                        }
                    };

                    if changed {
                        let ctx_idle = ctx_d.clone();
                        gtk4::glib::idle_add_local_once(move || {
                            render(&ctx_idle);
                        });
                    }
                    true
                });
            }
            ctx.buckets_scroll.add_controller(drop_target);
        }

        render(&ctx);

        {
            let ctx = ctx.clone();
            add_bucket_btn.connect_clicked(move |_| {
                create_bucket_and_focus(&ctx, false);
            });
        }

        {
            let ctx = ctx.clone();
            sync_btn.connect_clicked(move |_| {
                open_sync_dialog(&ctx);
            });
        }

        {
            let ctx = ctx.clone();
            timer_btn.connect_clicked(move |_| {
                if let Some(existing) = ctx.timer_popup_handle.borrow().as_ref() {
                    if existing.is_open() {
                        return;
                    }
                }
                let handle = open_timer_popup(
                    &ctx.popup_host,
                    ctx.state.clone(),
                    ctx.data_dir.clone(),
                    ctx.timer_popup_refresh.clone(),
                );
                *ctx.timer_popup_handle.borrow_mut() = Some(handle);
            });
        }

        {
            let ctx = ctx.clone();
            history_btn.connect_clicked(move |_| {
                let mut flag = ctx.show_history.borrow_mut();
                *flag = !*flag;
                let opening = *flag;
                drop(flag);
                if opening {
                    let purged = ctx.state.borrow_mut().purge_expired_history(now_ms());
                    if purged {
                        let _ = save_state(&ctx.data_dir, &ctx.state.borrow());
                    }
                }
                render(&ctx);
            });
        }

        {
            let ctx = ctx.clone();
            theme_btn.connect_clicked(move |_| {
                let new_theme = {
                    let mut st = ctx.state.borrow_mut();
                    st.theme = match st.theme {
                        ThemePreference::Paper => ThemePreference::Ink,
                        ThemePreference::Ink => ThemePreference::Paper,
                    };
                    let _ = save_state(&ctx.data_dir, &st);
                    st.theme
                };
                ctx.css_provider.load_from_string(&build_css(new_theme));
                let (icon_name, theme_tip) = match new_theme {
                    ThemePreference::Paper => (
                        "ram-theme-dark-symbolic",
                        "Switch to Ink theme (Ctrl+Shift+T)",
                    ),
                    ThemePreference::Ink => (
                        "ram-theme-light-symbolic",
                        "Switch to Paper theme (Ctrl+Shift+T)",
                    ),
                };
                update_icon_only_button(&ctx.theme_btn, icon_name, theme_tip);
                if let Some(refresh) = ctx.timer_popup_refresh.borrow().as_ref() {
                    refresh();
                }
            });
        }

        // Watch ram_notes.db via PRAGMA data_version and local md_notes files for external edits/syncs
        {
            let ctx = ctx.clone();
            let win_weak = main_window.downgrade();
            let watch_conn = open_db(&ctx.data_dir).ok();
            let last_ver = Rc::new(RefCell::new(
                watch_conn.as_ref().map(query_data_version).unwrap_or(0),
            ));
            let last_disk_fp = Rc::new(RefCell::new(match &watch_conn {
                Some(c) => disk_md_fingerprint_conn(c, &ctx.data_dir),
                None => disk_md_fingerprint(&ctx.data_dir),
            }));
            gtk4::glib::timeout_add_local(std::time::Duration::from_millis(400), move || {
                if win_weak.upgrade().is_none() {
                    return gtk4::glib::ControlFlow::Break;
                }
                let cur_disk_fp = match &watch_conn {
                    Some(c) => disk_md_fingerprint_conn(c, &ctx.data_dir),
                    None => disk_md_fingerprint(&ctx.data_dir),
                };
                let disk_changed = cur_disk_fp != *last_disk_fp.borrow();
                if let Some(conn) = &watch_conn {
                    let ver = query_data_version(conn);
                    let mut prev = last_ver.borrow_mut();
                    if ver != *prev || disk_changed {
                        let reloaded = load_state(&ctx.data_dir);
                        *prev = query_data_version(conn);
                        *last_disk_fp.borrow_mut() = disk_md_fingerprint_conn(conn, &ctx.data_dir);
                        crate::tbar::sync_tbar_process(&ctx.data_dir, &reloaded.timer);
                        let (theme_changed, ui_changed) = {
                            let cur = ctx.state.borrow();
                            (
                                cur.theme != reloaded.theme,
                                cur.theme != reloaded.theme
                                    || cur.buckets != reloaded.buckets
                                    || cur.deleted_history != reloaded.deleted_history
                                    || cur.unlinked_md_history != reloaded.unlinked_md_history,
                            )
                        };
                        let new_theme = reloaded.theme;
                        *ctx.state.borrow_mut() = reloaded;
                        if let Some(refresh) = ctx.timer_popup_refresh.borrow().as_ref() {
                            refresh();
                        }
                        if theme_changed {
                            ctx.css_provider.load_from_string(&build_css(new_theme));
                            let (icon_name, theme_tip) = match new_theme {
                                ThemePreference::Paper => {
                                    ("ram-theme-dark-symbolic", "Switch to Ink theme")
                                }
                                ThemePreference::Ink => {
                                    ("ram-theme-light-symbolic", "Switch to Paper theme")
                                }
                            };
                            update_icon_only_button(&ctx.theme_btn, icon_name, theme_tip);
                        }
                        if ui_changed && ctx.active_drag_bucket.borrow().is_none() {
                            render(&ctx);
                        }
                    }
                } else if disk_changed {
                    let reloaded = load_state(&ctx.data_dir);
                    *last_disk_fp.borrow_mut() = disk_md_fingerprint(&ctx.data_dir);
                    let ui_changed = {
                        let cur = ctx.state.borrow();
                        cur.theme != reloaded.theme
                            || cur.buckets != reloaded.buckets
                            || cur.deleted_history != reloaded.deleted_history
                            || cur.unlinked_md_history != reloaded.unlinked_md_history
                    };
                    *ctx.state.borrow_mut() = reloaded;
                    if ui_changed && ctx.active_drag_bucket.borrow().is_none() {
                        render(&ctx);
                    }
                }
                gtk4::glib::ControlFlow::Continue
            });
        }

        // Refresh deadline urgency colors every 60 seconds only if history purged or urgency levels shifted
        {
            let ctx = ctx.clone();
            let win_weak = main_window.downgrade();
            let snapshot_levels = |st: &HotState, ts: i64| -> Vec<(String, u8, bool)> {
                st.buckets
                    .iter()
                    .flat_map(|b| b.tasks.iter())
                    .map(|t| (t.id.clone(), t.deadline_color_level(ts), t.is_overdue(ts)))
                    .collect()
            };
            let last_levels = Rc::new(RefCell::new(snapshot_levels(&ctx.state.borrow(), now_ms())));
            gtk4::glib::timeout_add_local(std::time::Duration::from_secs(60), move || {
                if win_weak.upgrade().is_none() {
                    return gtk4::glib::ControlFlow::Break;
                }
                let current_ts = now_ms();
                let purged = ctx.state.borrow_mut().purge_expired_history(current_ts);
                if purged {
                    let _ = save_state(&ctx.data_dir, &ctx.state.borrow());
                }
                let cur_levels = snapshot_levels(&ctx.state.borrow(), current_ts);
                let mut prev = last_levels.borrow_mut();
                if purged || *prev != cur_levels {
                    *prev = cur_levels;
                    drop(prev);
                    render(&ctx);
                }
                gtk4::glib::ControlFlow::Continue
            });
        }

        // Keyboard-driven main window navigation and shortcuts
        {
            let ctx_k = ctx.clone();
            let key_ctrl = EventControllerKey::new();
            key_ctrl.set_propagation_phase(gtk4::PropagationPhase::Capture);
            key_ctrl.connect_key_pressed(move |_, key, _, mods| {
                if ctx_k.popup_host.has_open_popup() {
                    return glib::Propagation::Proceed;
                }
                let ctrl = mods.contains(gdk::ModifierType::CONTROL_MASK);
                let shift = mods.contains(gdk::ModifierType::SHIFT_MASK);
                let alt = mods.contains(gdk::ModifierType::ALT_MASK);
                if alt {
                    return glib::Propagation::Proceed;
                }
                let in_history = *ctx_k.show_history.borrow();

                if ctrl {
                    if shift {
                        match key {
                            gdk::Key::n | gdk::Key::N => {
                                create_bucket_and_focus(&ctx_k, true);
                                return glib::Propagation::Stop;
                            }
                            gdk::Key::t | gdk::Key::T => {
                                ctx_k.theme_btn.emit_clicked();
                                return glib::Propagation::Stop;
                            }
                            _ => {}
                        }
                    } else {
                        match key {
                            gdk::Key::n | gdk::Key::N if !in_history => {
                                if let Some(idx) = target_bucket_index(&ctx_k) {
                                    if let Some(rb) = ctx_k.rendered_buckets.borrow().get(idx) {
                                        rb.add_task_btn.emit_clicked();
                                        return glib::Propagation::Stop;
                                    }
                                }
                            }
                            gdk::Key::t | gdk::Key::T => {
                                ctx_k.timer_btn.emit_clicked();
                                return glib::Propagation::Stop;
                            }
                            gdk::Key::h | gdk::Key::H => {
                                ctx_k.history_btn.emit_clicked();
                                return glib::Propagation::Stop;
                            }
                            gdk::Key::l | gdk::Key::L => {
                                ctx_k.sync_btn.emit_clicked();
                                return glib::Propagation::Stop;
                            }
                            gdk::Key::o | gdk::Key::O if !in_history => {
                                if let Some(idx) = target_bucket_index(&ctx_k) {
                                    if let Some(rb) = ctx_k.rendered_buckets.borrow().get(idx) {
                                        rb.overdue_btn.emit_clicked();
                                        return glib::Propagation::Stop;
                                    }
                                }
                            }
                            _ => {}
                        }
                    }
                    return glib::Propagation::Proceed;
                }

                if is_text_input_focused(&ctx_k.main_window) {
                    return glib::Propagation::Proceed;
                }

                if key == gdk::Key::Escape && in_history {
                    ctx_k.history_btn.emit_clicked();
                    return glib::Propagation::Stop;
                }

                match key {
                    gdk::Key::n | gdk::Key::N if !in_history => {
                        if let Some(idx) = target_bucket_index(&ctx_k) {
                            if let Some(rb) = ctx_k.rendered_buckets.borrow().get(idx) {
                                rb.add_task_btn.emit_clicked();
                                return glib::Propagation::Stop;
                            }
                        }
                    }
                    gdk::Key::b | gdk::Key::B => {
                        create_bucket_and_focus(&ctx_k, true);
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::t | gdk::Key::T => {
                        ctx_k.timer_btn.emit_clicked();
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::h | gdk::Key::H => {
                        ctx_k.history_btn.emit_clicked();
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::s | gdk::Key::S => {
                        ctx_k.sync_btn.emit_clicked();
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::o | gdk::Key::O if !in_history => {
                        if let Some(idx) = target_bucket_index(&ctx_k) {
                            if let Some(rb) = ctx_k.rendered_buckets.borrow().get(idx) {
                                rb.overdue_btn.emit_clicked();
                                return glib::Propagation::Stop;
                            }
                        }
                    }
                    gdk::Key::F2 if !in_history => {
                        if let Some(idx) = target_bucket_index(&ctx_k) {
                            let entry_opt = ctx_k
                                .rendered_buckets
                                .borrow()
                                .get(idx)
                                .map(|rb| rb.name_entry.clone());
                            if let Some(entry) = entry_opt {
                                entry.set_can_focus(true);
                                entry.grab_focus();
                                entry.select_region(0, -1);
                                return glib::Propagation::Stop;
                            }
                        }
                    }
                    gdk::Key::Up | gdk::Key::k | gdk::Key::K if !in_history => {
                        if move_task_focus_vertical(&ctx_k, -1) {
                            return glib::Propagation::Stop;
                        }
                    }
                    gdk::Key::Down | gdk::Key::j | gdk::Key::J if !in_history => {
                        if move_task_focus_vertical(&ctx_k, 1) {
                            return glib::Propagation::Stop;
                        }
                    }
                    gdk::Key::Left if !in_history => {
                        if move_bucket_focus_horizontal(&ctx_k, -1) {
                            return glib::Propagation::Stop;
                        }
                    }
                    gdk::Key::Right if !in_history => {
                        if move_bucket_focus_horizontal(&ctx_k, 1) {
                            return glib::Propagation::Stop;
                        }
                    }
                    _ => {
                        if !in_history {
                            let digit_idx = match key {
                                gdk::Key::_1 | gdk::Key::KP_1 => Some(0),
                                gdk::Key::_2 | gdk::Key::KP_2 => Some(1),
                                gdk::Key::_3 | gdk::Key::KP_3 => Some(2),
                                gdk::Key::_4 | gdk::Key::KP_4 => Some(3),
                                gdk::Key::_5 | gdk::Key::KP_5 => Some(4),
                                gdk::Key::_6 | gdk::Key::KP_6 => Some(5),
                                gdk::Key::_7 | gdk::Key::KP_7 => Some(6),
                                gdk::Key::_8 | gdk::Key::KP_8 => Some(7),
                                gdk::Key::_9 | gdk::Key::KP_9 => Some(8),
                                _ => None,
                            };
                            if let Some(idx) = digit_idx {
                                if focus_bucket_by_index(&ctx_k, idx) {
                                    return glib::Propagation::Stop;
                                }
                            }
                        }
                    }
                }
                glib::Propagation::Proceed
            });
            main_window.add_controller(key_ctrl);
        }

        main_window.present();
    });

    app.run_with_args(&Vec::<String>::new());
}

fn render(ctx: &Rc<AppCtx>) {
    // Clear focus if it was inside the content stack so rebuilding cards never triggers
    // GTK4 fallback focus onto the first bucket's title Entry.
    if let Some(focused) = gtk4::prelude::GtkWindowExt::focus(&ctx.main_window) {
        if focused.is_ancestor(&ctx.content_stack) {
            gtk4::prelude::GtkWindowExt::set_focus(&ctx.main_window, None::<&gtk4::Widget>);
        }
    }

    let show_history = *ctx.show_history.borrow();
    let history_count = {
        let st = ctx.state.borrow();
        st.deleted_history.len() + st.unlinked_md_history.len()
    };

    ctx.history_btn.remove_css_class("header-icon-btn");
    ctx.history_btn.remove_css_class("header-icon-btn-active");
    if show_history {
        ctx.history_btn.add_css_class("header-icon-btn-active");
        ctx.history_btn.set_tooltip_text(Some("Close History"));
    } else {
        ctx.history_btn.add_css_class("header-icon-btn");
        if history_count > 0 {
            ctx.history_btn.set_tooltip_text(Some(&format!(
                "View 30-day deleted task history ({history_count})"
            )));
        } else {
            ctx.history_btn
                .set_tooltip_text(Some("View 30-day deleted task history"));
        }
    }

    if show_history {
        ctx.content_stack.set_visible_child_name("history");
        render_history_view(ctx);
    } else {
        ctx.content_stack.set_visible_child_name("buckets");
        render_buckets_view(ctx);
    }
    refresh_overdue_popup(ctx);
}

fn create_bucket_and_focus(ctx: &Rc<AppCtx>, focus_rename: bool) {
    let (new_idx, new_id_str) = {
        let mut st = ctx.state.borrow_mut();
        let count = st.buckets.len() + 1;
        let ts = now_ms();
        let has_explicit_order = st.buckets.iter().any(|b| b.order_updated_at_ms > 0);
        let next_sort_order = if has_explicit_order {
            st.buckets.iter().map(|b| b.sort_order).max().unwrap_or(-1) + 1
        } else {
            0
        };
        let b_id = new_id("bucket");
        st.buckets.push(TaskBucket {
            id: b_id.clone(),
            name: format!("Bucket {count}"),
            tasks: Vec::new(),
            created_at_ms: ts,
            updated_at_ms: ts,
            name_updated_at_ms: ts,
            sort_order: next_sort_order,
            order_updated_at_ms: if has_explicit_order { ts } else { 0 },
        });
        let _ = save_state(&ctx.data_dir, &st);
        (st.buckets.len().saturating_sub(1), b_id)
    };
    *ctx.show_history.borrow_mut() = false;
    *ctx.selected_bucket_id.borrow_mut() = Some(new_id_str.clone());
    ctx.pending_scroll_bucket_idx.set(Some(new_idx));
    if focus_rename {
        *ctx.pending_rename_bucket.borrow_mut() = Some(new_id_str);
    }
    render(ctx);
}

fn set_selected_bucket(ctx: &Rc<AppCtx>, bucket_id: &str) {
    *ctx.selected_bucket_id.borrow_mut() = Some(bucket_id.to_string());
    let buckets = ctx.rendered_buckets.borrow();
    for rb in buckets.iter() {
        if rb.bucket_id == bucket_id {
            rb.card.add_css_class("bucket-card-focused");
        } else {
            rb.card.remove_css_class("bucket-card-focused");
        }
    }
}

fn is_text_input_focused(window: &ApplicationWindow) -> bool {
    let Some(focused) = gtk4::prelude::GtkWindowExt::focus(window) else {
        return false;
    };
    focused.is::<gtk4::Text>()
        || focused.is::<gtk4::TextView>()
        || focused.is::<Entry>()
        || focused.ancestor(Entry::static_type()).is_some()
        || focused.ancestor(gtk4::TextView::static_type()).is_some()
}

fn target_bucket_index(ctx: &Rc<AppCtx>) -> Option<usize> {
    let focused_b_id = {
        let buckets = ctx.rendered_buckets.borrow();
        if buckets.is_empty() {
            return None;
        }
        if let Some(focused) = gtk4::prelude::GtkWindowExt::focus(&ctx.main_window) {
            if let Some(idx) = buckets
                .iter()
                .position(|rb| focused == rb.card || focused.is_ancestor(&rb.card))
            {
                let b_id = buckets[idx].bucket_id.clone();
                drop(buckets);
                set_selected_bucket(ctx, &b_id);
                return Some(idx);
            }
        }
        ctx.selected_bucket_id.borrow().clone()
    };

    let buckets = ctx.rendered_buckets.borrow();
    if let Some(b_id) = focused_b_id {
        if let Some(idx) = buckets.iter().position(|rb| rb.bucket_id == b_id) {
            return Some(idx);
        }
    }
    Some(0)
}

fn scroll_bucket_into_view(ctx: &Rc<AppCtx>, idx: usize) {
    let hadj = ctx.buckets_scroll.hadjustment();
    let upper = hadj.upper();
    let page = hadj.page_size();
    if upper > page && page > 0.0 {
        let max_x = (upper - page).max(0.0);
        let step = 370.0 + 12.0;
        let center = (idx as f64) * step + 185.0;
        let target_x = (center - page * 0.5).clamp(0.0, max_x);
        hadj.set_value(target_x);
    }
}

fn focus_bucket_by_index(ctx: &Rc<AppCtx>, idx: usize) -> bool {
    let (b_id, target_widget) = {
        let buckets = ctx.rendered_buckets.borrow();
        let Some(rb) = buckets.get(idx) else {
            return false;
        };
        let w = rb
            .task_cards
            .first()
            .map(|(_, w)| w.clone())
            .unwrap_or_else(|| rb.add_task_btn.clone().upcast());
        (rb.bucket_id.clone(), w)
    };
    set_selected_bucket(ctx, &b_id);
    scroll_bucket_into_view(ctx, idx);
    target_widget.grab_focus();
    true
}

fn move_bucket_focus_horizontal(ctx: &Rc<AppCtx>, delta: isize) -> bool {
    let count = ctx.rendered_buckets.borrow().len();
    if count == 0 {
        return false;
    }
    let cur = target_bucket_index(ctx).unwrap_or(0) as isize;
    let next = (cur + delta).clamp(0, (count - 1) as isize) as usize;
    focus_bucket_by_index(ctx, next)
}

fn move_task_focus_vertical(ctx: &Rc<AppCtx>, delta: isize) -> bool {
    let Some(b_idx) = target_bucket_index(ctx) else {
        return false;
    };
    let focused = gtk4::prelude::GtkWindowExt::focus(&ctx.main_window);
    let (b_id, target_widget) = {
        let buckets = ctx.rendered_buckets.borrow();
        let Some(rb) = buckets.get(b_idx) else {
            return false;
        };
        let w = if rb.task_cards.is_empty() {
            rb.add_task_btn.clone().upcast()
        } else {
            let cur_pos = focused.as_ref().and_then(|f| {
                rb.task_cards
                    .iter()
                    .position(|(_, w)| f == w || f.is_ancestor(w))
            });
            let next_pos = match cur_pos {
                Some(pos) => ((pos as isize) + delta).clamp(0, (rb.task_cards.len() - 1) as isize)
                    as usize,
                None => {
                    if delta >= 0 {
                        0
                    } else {
                        rb.task_cards.len() - 1
                    }
                }
            };
            rb.task_cards[next_pos].1.clone()
        };
        (rb.bucket_id.clone(), w)
    };
    set_selected_bucket(ctx, &b_id);
    scroll_bucket_into_view(ctx, b_idx);
    target_widget.grab_focus();
    true
}

fn render_buckets_view(ctx: &Rc<AppCtx>) {
    let current_ms = now_ms();
    let st = ctx.state.borrow();
    let bucket_count = st.buckets.len();
    let prev_bucket_count = ctx.last_rendered_bucket_count.get();
    ctx.last_rendered_bucket_count.set(bucket_count);

    let active_bucket_id = {
        let mut sel = ctx.selected_bucket_id.borrow_mut();
        let valid = sel
            .as_ref()
            .is_some_and(|id| st.buckets.iter().any(|b| &b.id == id));
        if !valid {
            *sel = st.buckets.first().map(|b| b.id.clone());
        }
        sel.clone()
    };

    ctx.rendered_bucket_cards.borrow_mut().clear();
    ctx.rendered_buckets.borrow_mut().clear();
    while let Some(child) = ctx.buckets_row.first_child() {
        ctx.buckets_row.remove(&child);
    }

    for bucket in &st.buckets {
        let card = GtkBox::new(Orientation::Vertical, 10);
        card.add_css_class("bucket-card");
        if active_bucket_id.as_deref() == Some(bucket.id.as_str()) {
            card.add_css_class("bucket-card-focused");
        }
        card.set_size_request(370, -1);
        card.set_vexpand(true);
        {
            let ctx_c = ctx.clone();
            let b_id = bucket.id.clone();
            let click_ctrl = gtk4::GestureClick::new();
            click_ctrl.set_propagation_phase(gtk4::PropagationPhase::Capture);
            click_ctrl.set_button(0);
            click_ctrl.connect_pressed(move |_, _, _, _| {
                set_selected_bucket(&ctx_c, &b_id);
            });
            card.add_controller(click_ctrl);
        }
        ctx.rendered_bucket_cards
            .borrow_mut()
            .push((bucket.id.clone(), card.clone()));

        // Top row: drag handle + optional delete on left, centered click-to-rename title, + Add task on right
        let top_row = CenterBox::new();
        let left_box = GtkBox::new(Orientation::Horizontal, 4);
        left_box.set_valign(Align::Center);

        if bucket_count > 1 {
            let drag_handle = GtkBox::new(Orientation::Horizontal, 0);
            drag_handle.set_size_request(32, 32);
            drag_handle.set_halign(Align::Center);
            drag_handle.set_valign(Align::Center);
            drag_handle.add_css_class("bucket-drag-handle");
            drag_handle.set_cursor_from_name(Some("grab"));
            drag_handle.set_tooltip_text(Some("Drag to reorder bucket"));
            let drag_icon = crate::icons::make_icon("ram-drag-handle-symbolic", 17);
            drag_icon.set_halign(Align::Center);
            drag_icon.set_valign(Align::Center);
            drag_icon.set_hexpand(true);
            drag_handle.append(&drag_icon);

            let drag_src = gtk4::DragSource::new();
            drag_src.set_actions(gtk4::gdk::DragAction::MOVE);
            {
                let b_id = bucket.id.clone();
                drag_src.connect_prepare(move |_, _, _| {
                    let payload = format!("bucket:{b_id}");
                    let bytes = gtk4::glib::Bytes::from_owned(payload.into_bytes());
                    Some(gtk4::gdk::ContentProvider::for_value(&bytes.to_value()))
                });
            }
            {
                let b_id = bucket.id.clone();
                let card_c = card.clone();
                let top_row_c = top_row.clone();
                let ctx_c = ctx.clone();
                drag_src.connect_drag_begin(move |src, _| {
                    *ctx_c.active_drag_bucket.borrow_mut() = Some(ActiveBucketDrag {
                        bucket_id: b_id.clone(),
                    });
                    card_c.add_css_class("bucket-card-dragging");
                    let paintable = gtk4::WidgetPaintable::new(Some(&top_row_c));
                    src.set_icon(Some(&paintable), 24, 16);
                });
            }
            {
                let card_c = card.clone();
                let ctx_c = ctx.clone();
                drag_src.connect_drag_end(move |_, _, delete_data| {
                    card_c.remove_css_class("bucket-card-dragging");
                    let was_active = ctx_c.active_drag_bucket.borrow_mut().take().is_some();
                    if was_active && !delete_data {
                        let ctx_idle = ctx_c.clone();
                        gtk4::glib::idle_add_local_once(move || {
                            render(&ctx_idle);
                        });
                    }
                });
            }
            drag_handle.add_controller(drag_src);
            left_box.append(&drag_handle);
        }

        if bucket_count > 1 && !bucket.tasks.iter().any(|t| t.is_pinned) {
            let del_bucket_btn = fixed_icon_button("ram-delete-symbolic", 17, 32, "Delete bucket");
            del_bucket_btn.add_css_class("bucket-danger-btn");
            let b_id = bucket.id.clone();
            let ctx_c = ctx.clone();
            del_bucket_btn.connect_clicked(move |_| {
                {
                    let mut st = ctx_c.state.borrow_mut();
                    st.delete_bucket(&b_id, now_ms());
                    let _ = save_state(&ctx_c.data_dir, &st);
                }
                render(&ctx_c);
            });
            left_box.append(&del_bucket_btn);
        }

        let name_entry = Entry::new();
        name_entry.set_text(&bucket.name);
        gtk4::prelude::EditableExt::set_alignment(&name_entry, 0.5);
        name_entry.set_has_frame(false);
        name_entry.set_width_chars(16);
        name_entry.set_can_focus(false);
        name_entry.add_css_class("bucket-title-entry");
        name_entry.set_tooltip_text(Some("Click or press F2 to rename bucket"));

        {
            let entry_c = name_entry.clone();
            let click_ctrl = gtk4::GestureClick::new();
            click_ctrl.set_propagation_phase(gtk4::PropagationPhase::Capture);
            click_ctrl.connect_pressed(move |_, _, _, _| {
                if !entry_c.is_focus() {
                    entry_c.set_can_focus(true);
                    entry_c.grab_focus();
                }
            });
            name_entry.add_controller(click_ctrl);
        }
        {
            let b_id = bucket.id.clone();
            let ctx_c = ctx.clone();
            name_entry.connect_activate(move |entry| {
                if let Some(name) = save_bucket_name(&ctx_c, &b_id, &entry.text()) {
                    if entry.text().as_str() != name {
                        entry.set_text(&name);
                    }
                }
                entry.select_region(0, 0);
                entry.set_can_focus(false);
                gtk4::prelude::GtkWindowExt::set_focus(&ctx_c.main_window, None::<&gtk4::Widget>);
            });
        }
        {
            let b_id = bucket.id.clone();
            let ctx_c = ctx.clone();
            let entry_c = name_entry.clone();
            let key_ctrl = gtk4::EventControllerKey::new();
            key_ctrl.connect_key_pressed(move |_, key, _, _| {
                if key == gtk4::gdk::Key::Escape {
                    if let Some(name) = ctx_c
                        .state
                        .borrow()
                        .buckets
                        .iter()
                        .find(|b| b.id == b_id)
                        .map(|b| b.name.clone())
                    {
                        entry_c.set_text(&name);
                    }
                    entry_c.select_region(0, 0);
                    entry_c.set_can_focus(false);
                    gtk4::prelude::GtkWindowExt::set_focus(
                        &ctx_c.main_window,
                        None::<&gtk4::Widget>,
                    );
                    return gtk4::glib::Propagation::Stop;
                }
                gtk4::glib::Propagation::Proceed
            });
            name_entry.add_controller(key_ctrl);
        }
        {
            let b_id = bucket.id.clone();
            let ctx_c = ctx.clone();
            let entry_c = name_entry.clone();
            let focus_ctrl = gtk4::EventControllerFocus::new();
            focus_ctrl.connect_leave(move |_| {
                if let Some(name) = save_bucket_name(&ctx_c, &b_id, &entry_c.text()) {
                    if entry_c.text().as_str() != name {
                        entry_c.set_text(&name);
                    }
                }
                entry_c.select_region(0, 0);
                entry_c.set_can_focus(false);
            });
            name_entry.add_controller(focus_ctrl);
        }

        let add_task_btn =
            fixed_icon_button("ram-add-symbolic", 17, 32, "Add task to this bucket (N / Ctrl+N)");
        add_task_btn.add_css_class("bucket-icon-btn");
        {
            let b_id = bucket.id.clone();
            let ctx_c = ctx.clone();
            add_task_btn.connect_clicked(move |_| {
                let buckets_snap = ctx_c.state.borrow().buckets.clone();
                let ctx_save = ctx_c.clone();
                open_task_editor(
                    &ctx_c.popup_host,
                    &buckets_snap,
                    &b_id,
                    None,
                    None,
                    Rc::new(move |target_bucket_id, note| {
                        let saved_id = note.id.clone();
                        {
                            let mut st = ctx_save.state.borrow_mut();
                            let ts = now_ms().max(note.updated_at_ms);
                            st.deleted_buckets.retain(|db| db.id != target_bucket_id);
                            if let Some(b) = st.buckets.iter_mut().find(|b| b.id == target_bucket_id) {
                                b.updated_at_ms = b.updated_at_ms.max(ts);
                                b.tasks.push(note);
                            }
                            let _ = save_state(&ctx_save.data_dir, &st);
                        }
                        *ctx_save.pending_focus_task.borrow_mut() =
                            Some((target_bucket_id, saved_id));
                        render(&ctx_save);
                    }),
                );
            });
        }

        top_row.set_start_widget(Some(&left_box));
        top_row.set_center_widget(Some(&name_entry));
        top_row.set_end_widget(Some(&add_task_btn));
        card.append(&top_row);

        // Tasks list
        let list_scroll = ScrolledWindow::builder()
            .hscrollbar_policy(PolicyType::Never)
            .vscrollbar_policy(PolicyType::Automatic)
            .vexpand(true)
            .build();
        let list_box = GtkBox::new(Orientation::Vertical, 8);

        let active_tasks = bucket.active_tasks(current_ms);
        let overdue_count = bucket.overdue_tasks(current_ms).len();
        let mut rendered_task_cards: Vec<(String, gtk4::Widget)> = Vec::new();
        if active_tasks.is_empty() {
            let empty_msg = if overdue_count > 0 {
                format!("No upcoming tasks · {overdue_count} overdue")
            } else {
                "No tasks yet · Click + or press N to add".to_string()
            };
            let empty = Label::new(Some(&empty_msg));
            empty.add_css_class("muted-label");
            empty.set_margin_top(24);
            list_box.append(&empty);
        } else {
            for task in active_tasks {
                let task_id = task.id.clone();
                let task_card = build_task_card(
                    ctx,
                    &task,
                    TaskCardMode::Active {
                        bucket_id: bucket.id.clone(),
                    },
                    current_ms,
                );
                rendered_task_cards.push((task_id, task_card.clone()));
                list_box.append(&task_card);
            }
        }

        list_scroll.set_child(Some(&list_box));
        card.append(&list_scroll);

        let bottom_row = GtkBox::new(Orientation::Horizontal, 6);
        bottom_row.set_halign(Align::Start);
        let overdue_btn = if overdue_count > 0 {
            let btn = icon_text_button("ram-clock-symbolic", &overdue_count.to_string(), 14);
            btn.add_css_class("overdue-pill-btn");
            btn.set_tooltip_text(Some(&format!(
                "Show {overdue_count} overdue tasks in {} (O)",
                bucket.name
            )));
            btn
        } else {
            let btn = fixed_icon_button(
                "ram-clock-symbolic",
                15,
                30,
                &format!("No overdue tasks in {} (O)", bucket.name),
            );
            btn.add_css_class("overdue-pill-btn-muted");
            btn
        };
        {
            let ctx_c = ctx.clone();
            let b_id = bucket.id.clone();
            overdue_btn.connect_clicked(move |_| {
                open_overdue_popup(&ctx_c, &b_id);
            });
        }
        bottom_row.append(&overdue_btn);
        card.append(&bottom_row);

        ctx.rendered_buckets.borrow_mut().push(RenderedBucketUi {
            bucket_id: bucket.id.clone(),
            card: card.clone(),
            name_entry,
            add_task_btn,
            overdue_btn,
            task_cards: rendered_task_cards,
        });
        ctx.buckets_row.append(&card);
    }

    // If bucket count didn't change (e.g. drag-and-drop reorder) or all buckets fit inside
    // the viewport, apply/clear pending scroll synchronously because upper() won't emit `changed`.
    if let Some(idx) = ctx.pending_scroll_bucket_idx.get() {
        let hadj = ctx.buckets_scroll.hadjustment();
        let upper = hadj.upper();
        let page = hadj.page_size();
        let content_w = if bucket_count > 0 {
            (bucket_count as f64) * 382.0 - 12.0
        } else {
            0.0
        };
        if upper > 0.0 && page > 0.0 && (bucket_count == prev_bucket_count || content_w <= page) {
            let max_x = (upper - page).max(0.0);
            let step = 370.0 + 12.0;
            let center = (idx as f64) * step + 185.0;
            let target_x = (center - page * 0.5).clamp(0.0, max_x);
            hadj.set_value(target_x);
            ctx.pending_scroll_bucket_idx.set(None);
        }
    }

    if let Some(rename_b_id) = ctx.pending_rename_bucket.borrow_mut().take() {
        let entry_opt = ctx
            .rendered_buckets
            .borrow()
            .iter()
            .find(|rb| rb.bucket_id == rename_b_id)
            .map(|rb| rb.name_entry.clone());
        if let Some(entry) = entry_opt {
            entry.set_can_focus(true);
            entry.grab_focus();
            entry.select_region(0, -1);
        }
    } else if let Some((target_b_id, target_t_id)) = ctx.pending_focus_task.borrow_mut().take() {
        let widget_opt = {
            let buckets = ctx.rendered_buckets.borrow();
            buckets
                .iter()
                .find(|rb| rb.bucket_id == target_b_id)
                .and_then(|rb| {
                    rb.task_cards
                        .iter()
                        .find(|(tid, _)| tid == &target_t_id)
                        .or_else(|| rb.task_cards.first())
                        .map(|(_, w)| w.clone())
                        .or_else(|| Some(rb.add_task_btn.clone().upcast()))
                })
        };
        if let Some(w) = widget_opt {
            w.grab_focus();
        }
    }
}

fn active_parent_window(ctx: &Rc<AppCtx>) -> Window {
    ctx.main_window.clone().upcast()
}

fn refresh_overdue_popup(ctx: &Rc<AppCtx>) {
    let popup_snap = ctx.overdue_popup.borrow().as_ref().map(|p| {
        (
            p.bucket_id.clone(),
            p.title_lbl.clone(),
            p.badge_lbl.clone(),
            p.list_box.clone(),
        )
    });
    let Some((bucket_id, title_lbl, badge_lbl, list_box)) = popup_snap else {
        return;
    };

    let current_ms = now_ms();
    let bucket_opt = {
        let st = ctx.state.borrow();
        st.buckets.iter().find(|b| b.id == bucket_id).cloned()
    };

    while let Some(child) = list_box.first_child() {
        list_box.remove(&child);
    }

    let Some(bucket) = bucket_opt else {
        badge_lbl.set_text("Overdue");
        let empty = Label::new(Some("Bucket no longer exists."));
        empty.add_css_class("muted-label");
        empty.set_margin_top(24);
        list_box.append(&empty);
        return;
    };

    let overdue = bucket.overdue_tasks(current_ms);
    title_lbl.set_text(&bucket.name);
    if overdue.is_empty() {
        badge_lbl.set_text("Overdue");
        let empty = Label::new(Some(&format!("No overdue tasks in \"{}\".", bucket.name)));
        empty.add_css_class("muted-label");
        empty.set_margin_top(24);
        list_box.append(&empty);
    } else {
        badge_lbl.set_text(&format!("Overdue ({})", overdue.len()));
        for task in overdue {
            let task_card = build_task_card(
                ctx,
                &task,
                TaskCardMode::Active {
                    bucket_id: bucket.id.clone(),
                },
                current_ms,
            );
            list_box.append(&task_card);
        }
    }
}

fn open_overdue_popup(ctx: &Rc<AppCtx>, bucket_id: &str) {
    if let Some(prev) = ctx.overdue_popup.borrow_mut().take() {
        prev.handle.close();
    }

    let bucket_name = ctx
        .state
        .borrow()
        .buckets
        .iter()
        .find(|b| b.id == bucket_id)
        .map(|b| b.name.clone())
        .unwrap_or_else(|| TaskBucket::DEFAULT_NAME.to_string());

    let root = GtkBox::new(Orientation::Vertical, 10);
    root.add_css_class("app-root");
    root.set_margin_top(14);
    root.set_margin_bottom(14);
    root.set_margin_start(14);
    root.set_margin_end(14);

    let header = GtkBox::new(Orientation::Horizontal, 8);
    let badge_lbl = Label::new(Some("Overdue"));
    badge_lbl.add_css_class("overdue-badge-pill");

    let title_lbl = Label::new(Some(&bucket_name));
    title_lbl.add_css_class("app-title");
    title_lbl.set_hexpand(true);
    title_lbl.set_halign(Align::Start);
    title_lbl.set_ellipsize(gtk4::pango::EllipsizeMode::End);

    let close_btn = fixed_icon_button("ram-close-symbolic", 16, 30, "Close");
    close_btn.add_css_class("bucket-icon-btn");

    header.append(&badge_lbl);
    header.append(&title_lbl);
    header.append(&close_btn);
    root.append(&header);

    let scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Never)
        .vscrollbar_policy(PolicyType::Automatic)
        .propagate_natural_height(true)
        .max_content_height(ctx.popup_host.max_popup_content_height(84))
        .vexpand(true)
        .build();
    let list_box = GtkBox::new(Orientation::Vertical, 8);
    {
        let lb_c = list_box.clone();
        let key_ctrl = EventControllerKey::new();
        key_ctrl.connect_key_pressed(move |_, key, _, mods| {
            if mods.contains(gdk::ModifierType::CONTROL_MASK)
                || mods.contains(gdk::ModifierType::ALT_MASK)
            {
                return glib::Propagation::Proceed;
            }
            let delta = match key {
                gdk::Key::Down | gdk::Key::j | gdk::Key::J => 1isize,
                gdk::Key::Up | gdk::Key::k | gdk::Key::K => -1isize,
                _ => return glib::Propagation::Proceed,
            };
            let mut cards = Vec::new();
            let mut child = lb_c.first_child();
            while let Some(w) = child {
                let next = w.next_sibling();
                if w.is_focusable() {
                    cards.push(w);
                }
                child = next;
            }
            if cards.is_empty() {
                return glib::Propagation::Proceed;
            }
            let cur_pos = cards.iter().position(|w| w.has_focus() || w.is_focus());
            let next_pos = match cur_pos {
                Some(p) => ((p as isize) + delta).clamp(0, (cards.len() - 1) as isize) as usize,
                None if delta >= 0 => 0,
                None => cards.len() - 1,
            };
            cards[next_pos].grab_focus();
            glib::Propagation::Stop
        });
        list_box.add_controller(key_ctrl);
    }
    scroll.set_child(Some(&list_box));
    root.append(&scroll);

    let on_close = {
        let popup_slot = ctx.overdue_popup.clone();
        let target_b_id = bucket_id.to_string();
        Rc::new(move || {
            let mut guard = popup_slot.borrow_mut();
            if guard.as_ref().map(|p| p.bucket_id.as_str()) == Some(target_b_id.as_str()) {
                *guard = None;
            }
        })
    };

    let handle = ctx.popup_host.open_popup(
        &root,
        480,
        Rc::new(|| false),
        "",
        Some(on_close),
    );

    {
        let handle_c = handle.clone();
        close_btn.connect_clicked(move |_| {
            handle_c.close();
        });
    }

    *ctx.overdue_popup.borrow_mut() = Some(OverduePopupState {
        bucket_id: bucket_id.to_string(),
        handle,
        title_lbl,
        badge_lbl,
        list_box: list_box.clone(),
    });

    refresh_overdue_popup(ctx);
    let lb_c = list_box;
    glib::idle_add_local_once(move || {
        if let Some(first_card) = lb_c.first_child() {
            if first_card.is_focusable() {
                first_card.grab_focus();
            }
        }
    });
}

enum TaskCardMode {
    Active {
        bucket_id: String,
    },
    History {
        deleted_at_ms: i64,
        deleted_meta: String,
    },
}

fn build_task_card(
    ctx: &Rc<AppCtx>,
    task: &crate::models::TaskNote,
    mode: TaskCardMode,
    current_ms: i64,
) -> gtk4::Widget {
    let level = task.deadline_color_level(current_ms);
    let card = GtkBox::new(Orientation::Vertical, 6);
    card.set_focusable(true);
    card.add_css_class("task-card");
    card.add_css_class(&format!("deadline-level-{level}"));
    if task.uses_dark_text(current_ms) {
        card.add_css_class("deadline-dark-text");
    }

    // Full-width title row so long notes use the entire card width cleanly
    let title_lbl = Label::new(Some(&task.title));
    title_lbl.add_css_class("task-title");
    if task.is_important {
        title_lbl.add_css_class("important-text");
    }
    title_lbl.set_hexpand(true);
    title_lbl.set_halign(Align::Fill);
    title_lbl.set_xalign(0.0);
    title_lbl.set_wrap(true);
    title_lbl.set_wrap_mode(gtk4::pango::WrapMode::WordChar);
    card.append(&title_lbl);

    // Compact footer row: deadline/deleted meta on left, duration pill + action icons on right
    let footer_row = GtkBox::new(Orientation::Horizontal, 6);
    let meta_text = match &mode {
        TaskCardMode::Active { .. } => task.formatted_deadline(current_ms),
        TaskCardMode::History { deleted_meta, .. } => {
            if task.has_deadline() {
                format!("{} · {deleted_meta}", task.formatted_deadline(current_ms))
            } else {
                deleted_meta.clone()
            }
        }
    };

    let actions_box = GtkBox::new(Orientation::Horizontal, 4);
    actions_box.set_valign(Align::Center);

    if task.has_take_time() {
        let time_badge = Label::new(Some(&task.formatted_take_time()));
        time_badge.add_css_class("time-badge");
        time_badge.set_valign(Align::Center);
        actions_box.append(&time_badge);
    }

    let mut toggle_btn_opt: Option<Button> = None;
    if task.has_sub_notes() {
        let toggle_icon = if task.is_sub_notes_visible {
            "ram-chevron-down-symbolic"
        } else {
            "ram-chevron-right-symbolic"
        };
        let toggle_btn = fixed_icon_button(toggle_icon, 16, 28, "Show/hide sub-notes (Space / V)");
        toggle_btn.add_css_class("icon-btn");
        let t_id = task.id.clone();
        let ctx_c = ctx.clone();
        match &mode {
            TaskCardMode::Active { bucket_id } => {
                let b_id = bucket_id.clone();
                toggle_btn.connect_clicked(move |_| {
                    {
                        let mut st = ctx_c.state.borrow_mut();
                        let ts = now_ms();
                        let mut changed = false;
                        if let Some(b) = st.buckets.iter_mut().find(|b| b.id == b_id) {
                            if let Some(t) = b.tasks.iter_mut().find(|t| t.id == t_id) {
                                t.is_sub_notes_visible = !t.is_sub_notes_visible;
                                t.sub_notes_visible_updated_at_ms = ts;
                                t.updated_at_ms = t.updated_at_ms.max(ts);
                                b.updated_at_ms = b.updated_at_ms.max(ts);
                                changed = true;
                            }
                        }
                        if changed {
                            st.deleted_buckets.retain(|db| db.id != b_id);
                            let _ = save_state(&ctx_c.data_dir, &st);
                        }
                    }
                    render(&ctx_c);
                });
            }
            TaskCardMode::History { deleted_at_ms, .. } => {
                let del_at = *deleted_at_ms;
                toggle_btn.connect_clicked(move |_| {
                    {
                        let mut st = ctx_c.state.borrow_mut();
                        if st.toggle_deleted_task_sub_notes(&t_id, del_at, now_ms()) {
                            let _ = save_state(&ctx_c.data_dir, &st);
                        }
                    }
                    render(&ctx_c);
                });
            }
        }
        actions_box.append(&toggle_btn);
        toggle_btn_opt = Some(toggle_btn);
    }

    let md_btn = fixed_icon_button(
        if task.has_markdown() {
            "ram-md-linked-symbolic"
        } else {
            "ram-md-symbolic"
        },
        17,
        28,
        if task.has_markdown() {
            "Open linked .md editor & preview"
        } else {
            "Create or link .md file"
        },
    );
    md_btn.add_css_class(if task.has_markdown() {
        "md-btn-linked"
    } else {
        "md-btn"
    });
    {
        let t_clone = task.clone();
        let ctx_c = ctx.clone();
        match &mode {
            TaskCardMode::Active { bucket_id } => {
                let b_id = bucket_id.clone();
                md_btn.connect_clicked(move |_| {
                    let parent_win = active_parent_window(&ctx_c);
                    let data_dir = ctx_c.data_dir.clone();
                    let fresh_state = load_state(&data_dir);
                    let theme = fresh_state.theme;
                    let fresh_task = fresh_state
                        .buckets
                        .iter()
                        .flat_map(|b| b.tasks.iter())
                        .find(|t| t.id == t_clone.id)
                        .cloned()
                        .unwrap_or_else(|| t_clone.clone());
                    *ctx_c.state.borrow_mut() = fresh_state;
                    let ctx_save = ctx_c.clone();
                    let b_id_save = b_id.clone();
                    let t_id_save = fresh_task.id.clone();
                    let target = MarkdownTarget {
                        owner_id: fresh_task.id.clone(),
                        owner_title: fresh_task.title.clone(),
                        is_subtask: false,
                        parent_task_title: None,
                        file_name: fresh_task.md_file_name.clone(),
                        content: fresh_task.md_content.clone(),
                    };
                    open_markdown_editor(
                        &parent_win,
                        data_dir,
                        theme,
                        target,
                        Rc::new(move |file_name, content| {
                            {
                                let mut st = ctx_save.state.borrow_mut();
                                st.update_task_markdown(
                                    &b_id_save,
                                    &t_id_save,
                                    file_name,
                                    content,
                                    now_ms(),
                                );
                                let _ = save_state(&ctx_save.data_dir, &st);
                            }
                            render(&ctx_save);
                        }),
                    );
                });
            }
            TaskCardMode::History { deleted_at_ms, .. } => {
                let del_at = *deleted_at_ms;
                md_btn.connect_clicked(move |_| {
                    let parent_win = active_parent_window(&ctx_c);
                    let data_dir = ctx_c.data_dir.clone();
                    let fresh_state = load_state(&data_dir);
                    let theme = fresh_state.theme;
                    let fresh_task = fresh_state
                        .deleted_history
                        .iter()
                        .find(|d| d.task.id == t_clone.id && d.deleted_at_ms == del_at)
                        .map(|d| d.task.clone())
                        .unwrap_or_else(|| t_clone.clone());
                    *ctx_c.state.borrow_mut() = fresh_state;
                    let ctx_save = ctx_c.clone();
                    let t_id_save = fresh_task.id.clone();
                    let target = MarkdownTarget {
                        owner_id: fresh_task.id.clone(),
                        owner_title: fresh_task.title.clone(),
                        is_subtask: false,
                        parent_task_title: None,
                        file_name: fresh_task.md_file_name.clone(),
                        content: fresh_task.md_content.clone(),
                    };
                    open_markdown_editor(
                        &parent_win,
                        data_dir,
                        theme,
                        target,
                        Rc::new(move |file_name, content| {
                            {
                                let mut st = ctx_save.state.borrow_mut();
                                st.update_deleted_task_markdown(
                                    &t_id_save,
                                    del_at,
                                    file_name,
                                    content,
                                    now_ms(),
                                );
                                let _ = save_state(&ctx_save.data_dir, &st);
                            }
                            render(&ctx_save);
                        }),
                    );
                });
            }
        }
    }

    let pin_tooltip = match &mode {
        TaskCardMode::Active { .. } => {
            if task.is_pinned {
                "Unpin task"
            } else {
                "Pin task (never deletable)"
            }
        }
        TaskCardMode::History { .. } => {
            if task.is_pinned {
                "Unpin task"
            } else {
                "Pin task (no auto-delete)"
            }
        }
    };
    let pin_btn = fixed_icon_button(
        if task.is_pinned {
            "ram-pin-on-symbolic"
        } else {
            "ram-pin-off-symbolic"
        },
        16,
        28,
        pin_tooltip,
    );
    pin_btn.add_css_class(if task.is_pinned {
        "pin-btn-active"
    } else {
        "icon-btn"
    });
    {
        let t_id = task.id.clone();
        let ctx_c = ctx.clone();
        match &mode {
            TaskCardMode::Active { bucket_id } => {
                let b_id = bucket_id.clone();
                pin_btn.connect_clicked(move |_| {
                    {
                        let mut st = ctx_c.state.borrow_mut();
                        st.toggle_task_pinned(&b_id, &t_id, now_ms());
                        let _ = save_state(&ctx_c.data_dir, &st);
                    }
                    render(&ctx_c);
                });
            }
            TaskCardMode::History { deleted_at_ms, .. } => {
                let del_at = *deleted_at_ms;
                pin_btn.connect_clicked(move |_| {
                    {
                        let mut st = ctx_c.state.borrow_mut();
                        st.toggle_deleted_task_pinned(&t_id, del_at, now_ms());
                        let _ = save_state(&ctx_c.data_dir, &st);
                    }
                    render(&ctx_c);
                });
            }
        }
    }

    actions_box.append(&md_btn);
    actions_box.append(&pin_btn);

    let mut del_btn_opt: Option<Button> = None;
    let primary_btn = match &mode {
        TaskCardMode::Active { bucket_id } => {
            let edit_btn = fixed_icon_button("ram-edit-symbolic", 16, 28, "Edit task (Enter / E)");
            edit_btn.add_css_class("icon-btn");
            {
                let b_id = bucket_id.clone();
                let task_clone = task.clone();
                let ctx_c = ctx.clone();
                edit_btn.connect_clicked(move |_| {
                    let buckets_snap = ctx_c.state.borrow().buckets.clone();
                    let ctx_save = ctx_c.clone();
                    let b_id_save = b_id.clone();
                    let t_id_save = task_clone.id.clone();
                    open_task_editor(
                        &ctx_c.popup_host,
                        &buckets_snap,
                        &b_id,
                        Some(task_clone.clone()),
                        None,
                        Rc::new(move |target_bucket_id, updated| {
                            {
                                let mut st = ctx_save.state.borrow_mut();
                                let ts = now_ms().max(updated.updated_at_ms);
                                st.deleted_buckets.retain(|db| db.id != target_bucket_id);
                                if target_bucket_id == b_id_save {
                                    if let Some(b) =
                                        st.buckets.iter_mut().find(|b| b.id == b_id_save)
                                    {
                                        b.updated_at_ms = b.updated_at_ms.max(ts);
                                        if let Some(t) =
                                            b.tasks.iter_mut().find(|t| t.id == t_id_save)
                                        {
                                            *t = updated;
                                        }
                                    }
                                } else {
                                    if let Some(old_b) =
                                        st.buckets.iter_mut().find(|b| b.id == b_id_save)
                                    {
                                        old_b.tasks.retain(|t| t.id != t_id_save);
                                    }
                                    if let Some(new_b) =
                                        st.buckets.iter_mut().find(|b| b.id == target_bucket_id)
                                    {
                                        new_b.updated_at_ms = new_b.updated_at_ms.max(ts);
                                        new_b.tasks.push(updated);
                                    }
                                }
                                let _ = save_state(&ctx_save.data_dir, &st);
                            }
                            *ctx_save.pending_focus_task.borrow_mut() =
                                Some((target_bucket_id, t_id_save.clone()));
                            render(&ctx_save);
                        }),
                    );
                });
            }
            actions_box.append(&edit_btn);

            if !task.is_pinned {
                let del_btn = fixed_icon_button(
                    "ram-delete-symbolic",
                    16,
                    28,
                    "Delete (moves to 30-day history · Del)",
                );
                del_btn.add_css_class("icon-btn");
                {
                    let b_id = bucket_id.clone();
                    let t_id = task.id.clone();
                    let ctx_c = ctx.clone();
                    del_btn.connect_clicked(move |_| {
                        {
                            let mut st = ctx_c.state.borrow_mut();
                            st.delete_task(&b_id, &t_id, now_ms());
                            let _ = save_state(&ctx_c.data_dir, &st);
                        }
                        render(&ctx_c);
                    });
                }
                actions_box.append(&del_btn);
                del_btn_opt = Some(del_btn);
            }
            edit_btn
        }
        TaskCardMode::History { deleted_at_ms, .. } => {
            let del_at = *deleted_at_ms;
            let restore_btn = fixed_icon_button(
                "ram-restore-symbolic",
                16,
                28,
                "Restore task back to bucket (Enter / R)",
            );
            restore_btn.add_css_class("restore-icon-btn");
            {
                let t_id = task.id.clone();
                let ctx_c = ctx.clone();
                restore_btn.connect_clicked(move |_| {
                    {
                        let mut st = ctx_c.state.borrow_mut();
                        st.restore_deleted_task(&t_id, del_at, now_ms());
                        let _ = save_state(&ctx_c.data_dir, &st);
                    }
                    render(&ctx_c);
                });
            }
            actions_box.append(&restore_btn);

            if !task.is_pinned {
                let purge_btn =
                    fixed_icon_button("ram-delete-symbolic", 16, 28, "Delete permanently (Del)");
                purge_btn.add_css_class("danger-icon-btn");
                {
                    let t_id = task.id.clone();
                    let ctx_c = ctx.clone();
                    purge_btn.connect_clicked(move |_| {
                        {
                            let mut st = ctx_c.state.borrow_mut();
                            st.permanently_delete_history(&t_id, del_at, now_ms());
                            let _ = save_state(&ctx_c.data_dir, &st);
                        }
                        render(&ctx_c);
                    });
                }
                actions_box.append(&purge_btn);
                del_btn_opt = Some(purge_btn);
            }
            restore_btn
        }
    };

    {
        let active_bucket_id = match &mode {
            TaskCardMode::Active { bucket_id } => Some(bucket_id.clone()),
            TaskCardMode::History { .. } => None,
        };
        let t_id = task.id.clone();
        let ctx_k = ctx.clone();
        let md_c = md_btn.clone();
        let pin_c = pin_btn.clone();
        let toggle_c = toggle_btn_opt.clone();
        let primary_c = primary_btn;
        let del_c = del_btn_opt;
        let key_ctrl = EventControllerKey::new();
        key_ctrl.connect_key_pressed(move |_, key, _, mods| {
            if mods.contains(gdk::ModifierType::CONTROL_MASK)
                || mods.contains(gdk::ModifierType::ALT_MASK)
            {
                return glib::Propagation::Proceed;
            }
            match key {
                gdk::Key::Return | gdk::Key::KP_Enter => {
                    primary_c.emit_clicked();
                    return glib::Propagation::Stop;
                }
                gdk::Key::e | gdk::Key::E if active_bucket_id.is_some() => {
                    primary_c.emit_clicked();
                    return glib::Propagation::Stop;
                }
                gdk::Key::r | gdk::Key::R if active_bucket_id.is_none() => {
                    primary_c.emit_clicked();
                    return glib::Propagation::Stop;
                }
                gdk::Key::p | gdk::Key::P => {
                    if let Some(b_id) = &active_bucket_id {
                        *ctx_k.pending_focus_task.borrow_mut() = Some((b_id.clone(), t_id.clone()));
                    }
                    pin_c.emit_clicked();
                    return glib::Propagation::Stop;
                }
                gdk::Key::m | gdk::Key::M => {
                    md_c.emit_clicked();
                    return glib::Propagation::Stop;
                }
                gdk::Key::space | gdk::Key::v | gdk::Key::V => {
                    if let Some(btn) = &toggle_c {
                        if let Some(b_id) = &active_bucket_id {
                            *ctx_k.pending_focus_task.borrow_mut() =
                                Some((b_id.clone(), t_id.clone()));
                        }
                        btn.emit_clicked();
                        return glib::Propagation::Stop;
                    }
                }
                gdk::Key::Delete | gdk::Key::BackSpace => {
                    if let Some(btn) = &del_c {
                        if let Some(b_id) = &active_bucket_id {
                            let next_focus = {
                                let buckets = ctx_k.rendered_buckets.borrow();
                                buckets.iter().find(|rb| &rb.bucket_id == b_id).and_then(|rb| {
                                    let pos =
                                        rb.task_cards.iter().position(|(id, _)| id == &t_id)?;
                                    rb.task_cards
                                        .get(pos + 1)
                                        .or_else(|| {
                                            pos.checked_sub(1).and_then(|i| rb.task_cards.get(i))
                                        })
                                        .map(|(id, _)| (b_id.clone(), id.clone()))
                                })
                            };
                            *ctx_k.pending_focus_task.borrow_mut() =
                                next_focus.or_else(|| Some((b_id.clone(), String::new())));
                        }
                        btn.emit_clicked();
                        return glib::Propagation::Stop;
                    }
                }
                _ => {}
            }
            glib::Propagation::Proceed
        });
        card.add_controller(key_ctrl);
    }

    if meta_text.is_empty() {
        let spacer = GtkBox::new(Orientation::Horizontal, 0);
        spacer.set_hexpand(true);
        footer_row.append(&spacer);
    } else {
        let deadline_lbl = Label::new(Some(&meta_text));
        deadline_lbl.add_css_class("task-meta");
        deadline_lbl.set_hexpand(true);
        deadline_lbl.set_halign(Align::Start);
        deadline_lbl.set_xalign(0.0);
        deadline_lbl.set_valign(Align::Center);
        deadline_lbl.set_wrap(true);
        deadline_lbl.set_wrap_mode(gtk4::pango::WrapMode::WordChar);
        footer_row.append(&deadline_lbl);
    }
    footer_row.append(&actions_box);
    card.append(&footer_row);

    // Collapsible sub-notes & subtasks
    if task.has_sub_notes() && task.is_sub_notes_visible {
        let sub_box = GtkBox::new(Orientation::Vertical, 4);
        sub_box.set_margin_top(4);

        if !task.description.trim().is_empty() {
            let desc_lbl = Label::new(Some(&task.description));
            desc_lbl.add_css_class("task-desc");
            desc_lbl.set_halign(Align::Start);
            desc_lbl.set_xalign(0.0);
            desc_lbl.set_wrap(true);
            desc_lbl.set_wrap_mode(gtk4::pango::WrapMode::WordChar);
            sub_box.append(&desc_lbl);
        }

        for sub in task.ordered_subtasks() {
            let row = GtkBox::new(Orientation::Horizontal, 6);
            row.add_css_class("subtask-row");
            if sub.done {
                row.add_css_class("subtask-done");
            }

            let chk_lbl = Label::new(Some(&sub.title));
            chk_lbl.set_wrap(true);
            chk_lbl.set_wrap_mode(gtk4::pango::WrapMode::WordChar);
            chk_lbl.set_xalign(0.0);
            chk_lbl.set_halign(Align::Start);
            let chk = CheckButton::new();
            chk.set_child(Some(&chk_lbl));
            chk.set_active(sub.done);
            chk.set_hexpand(true);

            let sub_time_badge = Label::new(Some(&sub.formatted_take_time()));
            sub_time_badge.add_css_class("time-badge");
            sub_time_badge.set_valign(Align::Center);

            {
                let t_id = task.id.clone();
                let s_id = sub.id.clone();
                let ctx_c = ctx.clone();
                match &mode {
                    TaskCardMode::Active { bucket_id } => {
                        let b_id = bucket_id.clone();
                        chk.connect_toggled(move |c| {
                            let checked = c.is_active();
                            {
                                let mut st = ctx_c.state.borrow_mut();
                                let ts = now_ms();
                                st.deleted_buckets.retain(|db| db.id != b_id);
                                if let Some(b) = st.buckets.iter_mut().find(|b| b.id == b_id) {
                                    b.updated_at_ms = b.updated_at_ms.max(ts);
                                    if let Some(t) = b.tasks.iter_mut().find(|t| t.id == t_id) {
                                        t.updated_at_ms = t.updated_at_ms.max(ts);
                                        if let Some(s) = t.subtasks.iter_mut().find(|s| s.id == s_id) {
                                            s.done = checked;
                                            s.done_updated_at_ms = ts;
                                            s.updated_at_ms = s.updated_at_ms.max(ts);
                                        }
                                        sort_subtasks_in_place(&mut t.subtasks);
                                    }
                                }
                                let _ = save_state(&ctx_c.data_dir, &st);
                            }
                            render(&ctx_c);
                        });
                    }
                    TaskCardMode::History { deleted_at_ms, .. } => {
                        let del_at = *deleted_at_ms;
                        chk.connect_toggled(move |c| {
                            let checked = c.is_active();
                            {
                                let mut st = ctx_c.state.borrow_mut();
                                if st.toggle_deleted_subtask_done(
                                    &t_id,
                                    del_at,
                                    &s_id,
                                    checked,
                                    now_ms(),
                                ) {
                                    let _ = save_state(&ctx_c.data_dir, &st);
                                }
                            }
                            render(&ctx_c);
                        });
                    }
                }
            }

            let md_sub_btn = fixed_icon_button(
                if sub.has_markdown() {
                    "ram-md-linked-symbolic"
                } else {
                    "ram-md-symbolic"
                },
                16,
                26,
                if sub.has_markdown() {
                    "Open linked .md editor & preview"
                } else {
                    "Create or link .md file to subtask"
                },
            );
            md_sub_btn.add_css_class(if sub.has_markdown() {
                "md-btn-linked"
            } else {
                "md-btn"
            });
            {
                let t_id = task.id.clone();
                let t_title = task.title.clone();
                let sub_clone = sub.clone();
                let ctx_c = ctx.clone();
                match &mode {
                    TaskCardMode::Active { bucket_id } => {
                        let b_id = bucket_id.clone();
                        md_sub_btn.connect_clicked(move |_| {
                            let parent_win = active_parent_window(&ctx_c);
                            let data_dir = ctx_c.data_dir.clone();
                            let fresh_state = load_state(&data_dir);
                            let theme = fresh_state.theme;
                            let fresh_sub = fresh_state
                                .buckets
                                .iter()
                                .flat_map(|b| b.tasks.iter())
                                .find(|t| t.id == t_id)
                                .and_then(|t| t.subtasks.iter().find(|s| s.id == sub_clone.id))
                                .cloned()
                                .unwrap_or_else(|| sub_clone.clone());
                            *ctx_c.state.borrow_mut() = fresh_state;
                            let ctx_save = ctx_c.clone();
                            let b_id_save = b_id.clone();
                            let t_id_save = t_id.clone();
                            let s_id_save = fresh_sub.id.clone();
                            let target = MarkdownTarget {
                                owner_id: fresh_sub.id.clone(),
                                owner_title: fresh_sub.title.clone(),
                                is_subtask: true,
                                parent_task_title: Some(t_title.clone()),
                                file_name: fresh_sub.md_file_name.clone(),
                                content: fresh_sub.md_content.clone(),
                            };
                            open_markdown_editor(
                                &parent_win,
                                data_dir,
                                theme,
                                target,
                                Rc::new(move |file_name, content| {
                                    {
                                        let mut st = ctx_save.state.borrow_mut();
                                        st.update_subtask_markdown(
                                            &b_id_save,
                                            &t_id_save,
                                            &s_id_save,
                                            file_name,
                                            content,
                                            now_ms(),
                                        );
                                        let _ = save_state(&ctx_save.data_dir, &st);
                                    }
                                    render(&ctx_save);
                                }),
                            );
                        });
                    }
                    TaskCardMode::History { deleted_at_ms, .. } => {
                        let del_at = *deleted_at_ms;
                        md_sub_btn.connect_clicked(move |_| {
                            let parent_win = active_parent_window(&ctx_c);
                            let data_dir = ctx_c.data_dir.clone();
                            let fresh_state = load_state(&data_dir);
                            let theme = fresh_state.theme;
                            let fresh_sub = fresh_state
                                .deleted_history
                                .iter()
                                .find(|d| d.task.id == t_id && d.deleted_at_ms == del_at)
                                .and_then(|d| {
                                    d.task.subtasks.iter().find(|s| s.id == sub_clone.id)
                                })
                                .cloned()
                                .unwrap_or_else(|| sub_clone.clone());
                            *ctx_c.state.borrow_mut() = fresh_state;
                            let ctx_save = ctx_c.clone();
                            let t_id_save = t_id.clone();
                            let s_id_save = fresh_sub.id.clone();
                            let target = MarkdownTarget {
                                owner_id: fresh_sub.id.clone(),
                                owner_title: fresh_sub.title.clone(),
                                is_subtask: true,
                                parent_task_title: Some(t_title.clone()),
                                file_name: fresh_sub.md_file_name.clone(),
                                content: fresh_sub.md_content.clone(),
                            };
                            open_markdown_editor(
                                &parent_win,
                                data_dir,
                                theme,
                                target,
                                Rc::new(move |file_name, content| {
                                    {
                                        let mut st = ctx_save.state.borrow_mut();
                                        st.update_deleted_subtask_markdown(
                                            &t_id_save,
                                            del_at,
                                            &s_id_save,
                                            file_name,
                                            content,
                                            now_ms(),
                                        );
                                        let _ = save_state(&ctx_save.data_dir, &st);
                                    }
                                    render(&ctx_save);
                                }),
                            );
                        });
                    }
                }
            }

            row.append(&chk);
            if sub.has_take_time() {
                row.append(&sub_time_badge);
            }
            row.append(&md_sub_btn);

            if let TaskCardMode::Active { bucket_id } = &mode {
                let edit_sub_btn =
                    fixed_icon_button("ram-edit-symbolic", 15, 26, "Edit subtask");
                edit_sub_btn.add_css_class("icon-btn");
                let b_id = bucket_id.clone();
                let task_clone = task.clone();
                let sub_id = sub.id.clone();
                let ctx_c = ctx.clone();
                edit_sub_btn.connect_clicked(move |_| {
                    let buckets_snap = ctx_c.state.borrow().buckets.clone();
                    let ctx_save = ctx_c.clone();
                    let b_id_save = b_id.clone();
                    let t_id_save = task_clone.id.clone();
                    open_task_editor(
                        &ctx_c.popup_host,
                        &buckets_snap,
                        &b_id,
                        Some(task_clone.clone()),
                        Some(sub_id.clone()),
                        Rc::new(move |target_bucket_id, updated| {
                            {
                                let mut st = ctx_save.state.borrow_mut();
                                let ts = now_ms().max(updated.updated_at_ms);
                                st.deleted_buckets.retain(|db| db.id != target_bucket_id);
                                if target_bucket_id == b_id_save {
                                    if let Some(b) =
                                        st.buckets.iter_mut().find(|b| b.id == b_id_save)
                                    {
                                        b.updated_at_ms = b.updated_at_ms.max(ts);
                                        if let Some(t) =
                                            b.tasks.iter_mut().find(|t| t.id == t_id_save)
                                        {
                                            *t = updated;
                                        }
                                    }
                                } else {
                                    if let Some(old_b) =
                                        st.buckets.iter_mut().find(|b| b.id == b_id_save)
                                    {
                                        old_b.tasks.retain(|t| t.id != t_id_save);
                                    }
                                    if let Some(new_b) =
                                        st.buckets.iter_mut().find(|b| b.id == target_bucket_id)
                                    {
                                        new_b.updated_at_ms = new_b.updated_at_ms.max(ts);
                                        new_b.tasks.push(updated);
                                    }
                                }
                                let _ = save_state(&ctx_save.data_dir, &st);
                            }
                            render(&ctx_save);
                        }),
                    );
                });
                row.append(&edit_sub_btn);
            }

            sub_box.append(&row);
        }

        card.append(&sub_box);
    }

    card.upcast()
}

fn build_unlinked_md_bucket(ctx: &Rc<AppCtx>, current_ms: i64) -> GtkBox {
    let entries: Vec<crate::models::UnlinkedMdEntry> = {
        let st = ctx.state.borrow();
        st.active_unlinked_md_history(current_ms)
            .into_iter()
            .cloned()
            .collect()
    };

    let card = GtkBox::new(Orientation::Vertical, 10);
    card.add_css_class("unlinked-md-bucket-card");
    card.set_size_request(370, -1);
    card.set_vexpand(true);

    let header = GtkBox::new(Orientation::Horizontal, 8);
    header.set_halign(Align::Center);
    header.set_valign(Align::Center);
    let title = Label::new(Some("Unlinked .md Files"));
    title.add_css_class("unlinked-md-bucket-title");
    let count_lbl = Label::new(Some(&entries.len().to_string()));
    count_lbl.add_css_class("unlinked-md-badge");
    header.append(&title);
    header.append(&count_lbl);
    card.append(&header);

    let list_scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Never)
        .vscrollbar_policy(PolicyType::Automatic)
        .vexpand(true)
        .build();
    let list_box = GtkBox::new(Orientation::Vertical, 8);

    if entries.is_empty() {
        let empty = Label::new(Some("No unlinked .md files."));
        empty.add_css_class("muted-label");
        empty.set_halign(Align::Center);
        empty.set_margin_top(24);
        list_box.append(&empty);
    } else {
        for entry in entries {
            let item = GtkBox::new(Orientation::Vertical, 6);
            item.add_css_class("unlinked-md-item-card");

            let name_lbl = Label::new(Some(&entry.file_name));
            name_lbl.add_css_class("task-title");
            name_lbl.set_hexpand(true);
            name_lbl.set_halign(Align::Fill);
            name_lbl.set_xalign(0.0);
            name_lbl.set_wrap(true);
            name_lbl.set_wrap_mode(gtk4::pango::WrapMode::WordChar);
            item.append(&name_lbl);

            let footer = GtkBox::new(Orientation::Horizontal, 6);
            let meta_text = format!(
                "{} · {}",
                entry.formatted_unlinked_meta(current_ms),
                entry.source_label()
            );
            let meta_lbl = Label::new(Some(&meta_text));
            meta_lbl.add_css_class("task-meta");
            meta_lbl.add_css_class("muted-label");
            meta_lbl.set_hexpand(true);
            meta_lbl.set_halign(Align::Start);
            meta_lbl.set_xalign(0.0);
            meta_lbl.set_valign(Align::Center);
            meta_lbl.set_wrap(true);
            meta_lbl.set_wrap_mode(gtk4::pango::WrapMode::WordChar);

            let actions_box = GtkBox::new(Orientation::Horizontal, 4);
            actions_box.set_valign(Align::Center);

            let pin_btn = fixed_icon_button(
                if entry.is_pinned {
                    "ram-pin-on-symbolic"
                } else {
                    "ram-pin-off-symbolic"
                },
                16,
                28,
                if entry.is_pinned {
                    "Unpin .md file"
                } else {
                    "Pin .md file (no auto-delete)"
                },
            );
            pin_btn.add_css_class(if entry.is_pinned {
                "pin-btn-active"
            } else {
                "icon-btn"
            });
            {
                let id = entry.id.clone();
                let ctx_c = ctx.clone();
                pin_btn.connect_clicked(move |_| {
                    {
                        let mut st = ctx_c.state.borrow_mut();
                        st.toggle_unlinked_md_pinned(&id, now_ms());
                        let _ = save_state(&ctx_c.data_dir, &st);
                    }
                    render(&ctx_c);
                });
            }

            let restore_btn = fixed_icon_button(
                "ram-restore-symbolic",
                16,
                28,
                "Restore .md file back to task",
            );
            restore_btn.add_css_class("restore-icon-btn");
            {
                let id = entry.id.clone();
                let ctx_c = ctx.clone();
                restore_btn.connect_clicked(move |_| {
                    {
                        let mut st = ctx_c.state.borrow_mut();
                        st.restore_unlinked_md(&id, now_ms());
                        let _ = save_state(&ctx_c.data_dir, &st);
                    }
                    render(&ctx_c);
                });
            }

            actions_box.append(&pin_btn);
            actions_box.append(&restore_btn);

            if !entry.is_pinned {
                let purge_btn =
                    fixed_icon_button("ram-delete-symbolic", 16, 28, "Delete permanently");
                purge_btn.add_css_class("danger-icon-btn");
                {
                    let id = entry.id.clone();
                    let ctx_c = ctx.clone();
                    purge_btn.connect_clicked(move |_| {
                        {
                            let mut st = ctx_c.state.borrow_mut();
                            st.permanently_delete_unlinked_md(&id, now_ms());
                            let _ = save_state(&ctx_c.data_dir, &st);
                        }
                        render(&ctx_c);
                    });
                }
                actions_box.append(&purge_btn);
            }

            footer.append(&meta_lbl);
            footer.append(&actions_box);
            item.append(&footer);
            list_box.append(&item);
        }
    }

    list_scroll.set_child(Some(&list_box));
    card.append(&list_scroll);
    card
}

fn render_history_view(ctx: &Rc<AppCtx>) {
    let current_ms = now_ms();
    let groups: Vec<(String, String, Vec<crate::models::DeletedTaskEntry>)> = {
        let st = ctx.state.borrow();
        st.deleted_grouped_by_bucket()
            .into_iter()
            .map(|(id, name, entries)| {
                (id, name, entries.into_iter().cloned().collect())
            })
            .collect()
    };

    while let Some(child) = ctx.history_row.first_child() {
        ctx.history_row.remove(&child);
    }
    ctx.history_scroll.set_visible(true);

    // Leftmost vertical bucket: persistent Unlinked .md Files history
    let unlinked_card = build_unlinked_md_bucket(ctx, current_ms);
    ctx.history_row.append(&unlinked_card);

    if groups.is_empty() {
        let empty = Label::new(Some("No deleted tasks in the last 30 days."));
        empty.add_css_class("muted-label");
        empty.set_valign(Align::Center);
        empty.set_margin_start(16);
        empty.set_margin_end(16);
        ctx.history_row.append(&empty);
        return;
    }

    for (_b_id, b_name, entries) in groups {
        let card = GtkBox::new(Orientation::Vertical, 10);
        card.add_css_class("bucket-card");
        card.set_size_request(370, -1);
        card.set_vexpand(true);

        let header = Label::new(Some(&b_name));
        header.add_css_class("bucket-title-entry");
        header.set_halign(Align::Center);
        header.set_wrap(true);
        header.set_wrap_mode(gtk4::pango::WrapMode::WordChar);
        card.append(&header);

        let list_scroll = ScrolledWindow::builder()
            .hscrollbar_policy(PolicyType::Never)
            .vscrollbar_policy(PolicyType::Automatic)
            .vexpand(true)
            .build();
        let list_box = GtkBox::new(Orientation::Vertical, 8);

        for entry in entries {
            let deleted_meta = entry.formatted_deleted_meta(current_ms);
            let task_card = build_task_card(
                ctx,
                &entry.task,
                TaskCardMode::History {
                    deleted_at_ms: entry.deleted_at_ms,
                    deleted_meta,
                },
                current_ms,
            );
            list_box.append(&task_card);
        }

        list_scroll.set_child(Some(&list_box));
        card.append(&list_scroll);
        ctx.history_row.append(&card);
    }
}

fn save_bucket_name(ctx: &Rc<AppCtx>, bucket_id: &str, raw_name: &str) -> Option<String> {
    let trimmed = raw_name.trim();
    let mut st = ctx.state.borrow_mut();
    let b = st.buckets.iter_mut().find(|b| b.id == bucket_id)?;
    if trimmed.is_empty() {
        return Some(b.name.clone());
    }
    if b.name != trimmed {
        let ts = now_ms();
        b.name = trimmed.to_string();
        b.name_updated_at_ms = ts;
        b.updated_at_ms = b.updated_at_ms.max(ts);
        let saved = b.name.clone();
        let _ = save_state(&ctx.data_dir, &st);
        Some(saved)
    } else {
        Some(b.name.clone())
    }
}

fn open_sync_dialog(ctx: &Rc<AppCtx>) {
    let outer = GtkBox::new(Orientation::Vertical, 0);
    outer.add_css_class("app-root");

    let header = GtkBox::new(Orientation::Horizontal, 8);
    header.set_margin_top(14);
    header.set_margin_start(16);
    header.set_margin_end(16);
    let title_lbl = Label::new(Some("Direct Hotspot / LAN Sync"));
    title_lbl.add_css_class("app-title");
    title_lbl.set_hexpand(true);
    title_lbl.set_halign(Align::Start);
    let close_btn = fixed_icon_button("ram-close-symbolic", 16, 30, "Close");
    close_btn.add_css_class("bucket-icon-btn");
    header.append(&title_lbl);
    header.append(&close_btn);
    outer.append(&header);

    let scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Never)
        .vscrollbar_policy(PolicyType::Automatic)
        .propagate_natural_height(true)
        .max_content_height(ctx.popup_host.max_popup_content_height(84))
        .vexpand(true)
        .build();

    let root = GtkBox::new(Orientation::Vertical, 10);
    root.set_margin_top(10);
    root.set_margin_bottom(14);
    root.set_margin_start(16);
    root.set_margin_end(16);

    let local_ip = crate::sync::detect_local_ip();
    let port = crate::sync::DEFAULT_SYNC_PORT;

    let info_lbl = Label::new(Some(&format!(
        "Direct Wi-Fi / Hotspot Sync (No router or internet needed)\nThis laptop: {local_ip}:{port}"
    )));
    info_lbl.set_halign(Align::Start);
    info_lbl.set_wrap(true);
    info_lbl.add_css_class("muted-label");

    let qr_payload = crate::sync::create_pairing_uri(&ctx.data_dir, &local_ip, port)
        .unwrap_or_else(|_| format!("{local_ip}:{port}"));
    let qr_box = build_qr_widget(&qr_payload, &format!("{local_ip}:{port} (2m one-time pair QR)"));

    let use_systemd = crate::sync::systemd_daemon_unit_exists();
    let daemon_active = if use_systemd {
        crate::sync::is_systemd_daemon_active()
    } else {
        crate::sync::is_local_daemon_running(port)
    };
    let server_handle: Rc<RefCell<Option<crate::sync::SyncServerHandle>>> =
        Rc::new(RefCell::new(None));
    let server_btn = icon_text_button(
        if daemon_active {
            "ram-stop-symbolic"
        } else {
            "ram-play-symbolic"
        },
        if daemon_active {
            "Stop Background Daemon (47474)"
        } else if use_systemd {
            "Start Background Daemon (47474)"
        } else {
            "Start Laptop Sync Server"
        },
        14,
    );
    if daemon_active {
        server_btn.add_css_class("danger-btn");
    } else {
        server_btn.add_css_class("pill-btn-active");
    }

    let status_lbl = Label::new(Some(if daemon_active {
        "ram-notes --daemon is listening on port 47474"
    } else {
        "Background daemon stopped"
    }));
    status_lbl.set_halign(Align::Start);
    status_lbl.set_wrap(true);
    status_lbl.add_css_class("muted-label");

    let peer_lbl = Label::new(Some("Or push & merge with phone (IP:port):"));
    peer_lbl.set_halign(Align::Start);
    peer_lbl.add_css_class("muted-label");

    let peer_row = GtkBox::new(Orientation::Horizontal, 8);
    let peer_entry = Entry::new();
    peer_entry.set_placeholder_text(Some(&format!("e.g. 192.168.43.1:{port}")));
    let saved_peer = get_meta(&ctx.data_dir, "last_sync_peer")
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_default();
    let baseline_peer = Rc::new(RefCell::new(saved_peer.clone()));
    peer_entry.set_text(&saved_peer);
    peer_entry.set_hexpand(true);

    let sync_now_btn = fixed_icon_button("ram-sync-symbolic", 18, 34, "Sync Now (Enter)");
    sync_now_btn.add_css_class("header-icon-btn-active");
    {
        let sync_btn_c = sync_now_btn.clone();
        peer_entry.connect_activate(move |_| sync_btn_c.emit_clicked());
    }
    peer_row.append(&peer_entry);
    peer_row.append(&sync_now_btn);

    let peers_lbl = Label::new(Some("Trusted Paired Devices:"));
    peers_lbl.set_halign(Align::Start);
    peers_lbl.add_css_class("muted-label");

    let peers_box = GtkBox::new(Orientation::Vertical, 4);
    let peers = list_trusted_peers(&ctx.data_dir);
    if peers.is_empty() {
        let none_lbl = Label::new(Some("No paired devices yet · Scan QR on phone"));
        none_lbl.set_halign(Align::Start);
        none_lbl.add_css_class("muted-label");
        peers_box.append(&none_lbl);
    } else {
        for peer in peers {
            let p_row = GtkBox::new(Orientation::Horizontal, 6);
            let p_lbl = Label::new(Some(&format!("{} ({})", peer.label, peer.device_id)));
            p_lbl.set_hexpand(true);
            p_lbl.set_halign(Align::Start);
            p_lbl.add_css_class("muted-label");

            let revoke_btn =
                fixed_icon_button("ram-unlink-symbolic", 16, 28, "Revoke paired device");
            revoke_btn.add_css_class("danger-icon-btn");
            let d_id = peer.device_id.clone();
            let dir_r = ctx.data_dir.clone();
            let row_ref = p_row.clone();
            let peer_entry_r = peer_entry.clone();
            let baseline_peer_r = baseline_peer.clone();
            revoke_btn.connect_clicked(move |_| {
                if revoke_trusted_peer(&dir_r, &d_id) {
                    *baseline_peer_r.borrow_mut() = String::new();
                    peer_entry_r.set_text("");
                }
                crate::sync::notify_daemon_peer_revoked();
                row_ref.set_visible(false);
            });
            p_row.append(&p_lbl);
            p_row.append(&revoke_btn);
            peers_box.append(&p_row);
        }
    }

    let regen_btn = icon_text_button("ram-delete-symbolic", "Regenerate Keys (Unpair All)", 13);
    regen_btn.add_css_class("danger-btn");

    root.append(&info_lbl);
    root.append(&qr_box);
    root.append(&server_btn);
    root.append(&peer_lbl);
    root.append(&peer_row);
    root.append(&peers_lbl);
    root.append(&peers_box);
    root.append(&regen_btn);
    root.append(&status_lbl);

    scroll.set_child(Some(&root));
    outer.append(&scroll);

    let is_dirty: Rc<dyn Fn() -> bool> = {
        let peer_entry = peer_entry.clone();
        let baseline_peer = baseline_peer.clone();
        Rc::new(move || peer_entry.text().trim() != baseline_peer.borrow().as_str())
    };
    let on_close = {
        let server_handle = server_handle.clone();
        let data_dir_c = ctx.data_dir.clone();
        Rc::new(move || {
            crate::sync::clear_pairing_session(&data_dir_c);
            if let Some(h) = server_handle.borrow_mut().take() {
                h.stop();
            }
        })
    };

    let handle = ctx.popup_host.open_popup(
        &outer,
        480,
        is_dirty,
        "Unsaved peer address — click Sync or Close",
        Some(on_close),
    );

    {
        let handle_c = handle.clone();
        close_btn.connect_clicked(move |_| handle_c.close());
    }

    {
        let server_handle = server_handle.clone();
        let data_dir = ctx.data_dir.clone();
        let status_lbl = status_lbl.clone();
        let ctx_c = ctx.clone();
        let (tx, rx) = std::sync::mpsc::channel::<()>();

        let ctx_poll = ctx_c.clone();
        let handle_poll = handle.clone();
        gtk4::glib::timeout_add_local(std::time::Duration::from_millis(250), move || {
            if !handle_poll.is_open() {
                return gtk4::glib::ControlFlow::Break;
            }
            if rx.try_recv().is_ok() {
                let reloaded = load_state(&ctx_poll.data_dir);
                *ctx_poll.state.borrow_mut() = reloaded;
                render(&ctx_poll);
            }
            gtk4::glib::ControlFlow::Continue
        });

        let tx_arc = std::sync::Arc::new(tx);
        let local_ip_c = local_ip.clone();
        server_btn.connect_clicked(move |btn| {
            if use_systemd {
                if crate::sync::is_systemd_daemon_active() {
                    match crate::sync::stop_systemd_daemon() {
                        Ok(()) => {
                            update_icon_text_button(
                                btn,
                                "ram-play-symbolic",
                                "Start Background Daemon (47474)",
                            );
                            btn.remove_css_class("danger-btn");
                            btn.add_css_class("pill-btn-active");
                            status_lbl.set_text("Background daemon stopped.");
                        }
                        Err(e) => status_lbl.set_text(&e),
                    }
                } else {
                    match crate::sync::start_systemd_daemon() {
                        Ok(()) => {
                            update_icon_text_button(
                                btn,
                                "ram-stop-symbolic",
                                "Stop Background Daemon (47474)",
                            );
                            btn.remove_css_class("pill-btn-active");
                            btn.add_css_class("danger-btn");
                            status_lbl.set_text(&format!(
                                "ram-notes --daemon listening on {local_ip_c}:{port}"
                            ));
                        }
                        Err(e) => status_lbl.set_text(&e),
                    }
                }
                return;
            }

            let mut guard = server_handle.borrow_mut();
            if let Some(handle) = guard.take() {
                handle.stop();
                update_icon_text_button(btn, "ram-play-symbolic", "Start Laptop Sync Server");
                btn.remove_css_class("danger-btn");
                btn.add_css_class("pill-btn-active");
                status_lbl.set_text("Server stopped.");
            } else {
                let tx_cb = tx_arc.clone();
                match crate::sync::start_sync_server(
                    port,
                    data_dir.clone(),
                    std::sync::Arc::new(move || {
                        let _ = tx_cb.send(());
                    }),
                ) {
                    Ok(h) => {
                        *guard = Some(h);
                        update_icon_text_button(
                            btn,
                            "ram-stop-symbolic",
                            "Stop Laptop Sync Server",
                        );
                        btn.remove_css_class("pill-btn-active");
                        btn.add_css_class("danger-btn");
                        status_lbl.set_text(&format!(
                            "Listening on {local_ip_c}:{port} (POST /pair or POST /sync)"
                        ));
                    }
                    Err(e) => {
                        status_lbl.set_text(&e);
                    }
                }
            }
        });
    }

    {
        let ctx_c = ctx.clone();
        let peer_entry = peer_entry.clone();
        let baseline_peer = baseline_peer.clone();
        let status_lbl = status_lbl.clone();
        let handle_sync = handle.clone();
        sync_now_btn.connect_clicked(move |btn| {
            let addr = peer_entry.text().trim().to_string();
            if addr.is_empty() {
                status_lbl.set_text("Enter phone IP:port first.");
                return;
            }
            btn.set_sensitive(false);
            status_lbl.set_text(&format!("Syncing with {addr}..."));

            let addr_c = addr.clone();
            let dir_sync = ctx_c.data_dir.clone();
            let (tx, rx) = std::sync::mpsc::channel::<Result<HotState, String>>();
            std::thread::spawn(move || {
                let local_snapshot = load_state(&dir_sync);
                let res = crate::sync::sync_with_peer(&dir_sync, &addr, &local_snapshot);
                let _ = tx.send(res);
            });

            let btn_c = btn.clone();
            let status_c = status_lbl.clone();
            let ctx_done = ctx_c.clone();
            let handle_poll = handle_sync.clone();
            let baseline_done = baseline_peer.clone();
            gtk4::glib::timeout_add_local(std::time::Duration::from_millis(80), move || {
                if !handle_poll.is_open() {
                    return gtk4::glib::ControlFlow::Break;
                }
                match rx.try_recv() {
                    Ok(Ok(merged)) => {
                        set_meta(&ctx_done.data_dir, "last_sync_peer", &addr_c);
                        *baseline_done.borrow_mut() = addr_c.clone();
                        let local_cur = ctx_done.state.borrow().clone();
                        if !merged.same_sync_content(&local_cur) {
                            let _ = save_state(&ctx_done.data_dir, &merged);
                            *ctx_done.state.borrow_mut() = merged;
                            render(&ctx_done);
                        }
                        status_c.set_text("Synced and merged successfully!");
                        btn_c.set_sensitive(true);
                        gtk4::glib::ControlFlow::Break
                    }
                    Ok(Err(e)) => {
                        status_c.set_text(&e);
                        btn_c.set_sensitive(true);
                        gtk4::glib::ControlFlow::Break
                    }
                    Err(std::sync::mpsc::TryRecvError::Empty) => {
                        gtk4::glib::ControlFlow::Continue
                    }
                    Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                        status_c.set_text("Sync thread ended unexpectedly.");
                        btn_c.set_sensitive(true);
                        gtk4::glib::ControlFlow::Break
                    }
                }
            });
        });
    }

    {
        let ctx_r = ctx.clone();
        let handle_r = handle;
        let status_r = status_lbl.clone();
        let peer_entry_r = peer_entry.clone();
        let baseline_r = baseline_peer;
        regen_btn.connect_clicked(move |_| {
            if let Err(e) = crate::crypto::DeviceIdentity::regenerate(&ctx_r.data_dir) {
                status_r.set_text(&e);
                return;
            }
            clear_trusted_peers(&ctx_r.data_dir);
            *baseline_r.borrow_mut() = String::new();
            peer_entry_r.set_text("");
            crate::sync::notify_daemon_peer_revoked();
            if crate::sync::is_systemd_daemon_active() {
                let _ = crate::sync::restart_systemd_daemon();
            }
            handle_r.close();
            open_sync_dialog(&ctx_r);
        });
    }
}

fn build_qr_widget(payload: &str, caption: &str) -> GtkBox {
    let container = GtkBox::new(Orientation::Vertical, 4);
    container.set_halign(Align::Center);

    if let Ok(code) = qrcode::QrCode::new(payload.as_bytes()) {
        let width = code.width();
        let colors = code.to_colors();
        let area = gtk4::DrawingArea::new();
        area.set_content_width(216);
        area.set_content_height(216);
        area.set_halign(Align::Center);
        area.set_draw_func(move |_, cr, w, h| {
            cr.set_source_rgb(1.0, 1.0, 1.0);
            let _ = cr.paint();

            let quiet = 3.0;
            let total_modules = (width as f64) + quiet * 2.0;
            let size = (w.min(h) as f64).max(1.0);
            let cell = size / total_modules;
            let offset_x = (w as f64 - size) / 2.0 + quiet * cell;
            let offset_y = (h as f64 - size) / 2.0 + quiet * cell;

            cr.set_source_rgb(0.0, 0.0, 0.0);
            for y in 0..width {
                for x in 0..width {
                    if colors[y * width + x] == qrcode::Color::Dark {
                        cr.rectangle(
                            offset_x + (x as f64) * cell,
                            offset_y + (y as f64) * cell,
                            cell + 0.35,
                            cell + 0.35,
                        );
                    }
                }
            }
            let _ = cr.fill();
        });
        container.append(&area);
    }

    let hint = Label::new(Some(caption));
    hint.add_css_class("muted-label");
    hint.set_halign(Align::Center);
    container.append(&hint);

    container
}

/// Computes the target bucket index during horizontal drag using `(x, width)` card bounds
/// with directional hysteresis (`30%` entry moving right, `70%` entry moving left).
fn compute_bucket_drag_target_index(
    bounds_list: &[(f64, f64)],
    from_idx: usize,
    pointer_x: f64,
) -> usize {
    if from_idx >= bounds_list.len() {
        return from_idx;
    }
    let mut target_idx = from_idx;
    for (i, &(bx, bw)) in bounds_list.iter().enumerate().skip(from_idx + 1) {
        if pointer_x > bx + bw * 0.30 {
            target_idx = i;
        } else {
            break;
        }
    }
    if target_idx == from_idx {
        for (i, &(bx, bw)) in bounds_list[..from_idx].iter().enumerate().rev() {
            if pointer_x < bx + bw * 0.70 {
                target_idx = i;
            } else {
                break;
            }
        }
    }
    target_idx
}

#[cfg(test)]
mod tests {
    use super::compute_bucket_drag_target_index;

    #[test]
    fn bucket_drag_target_moves_across_multiple_cards_both_directions() {
        // 4 buckets of width 370 with 12px spacing
        let bounds = vec![
            (0.0, 370.0),
            (382.0, 370.0),
            (764.0, 370.0),
            (1146.0, 370.0),
        ];

        // Dragging bucket 0 left-to-right can cross 1, 2, or all 3 buckets
        assert_eq!(compute_bucket_drag_target_index(&bounds, 0, 200.0), 0);
        assert_eq!(compute_bucket_drag_target_index(&bounds, 0, 520.0), 1);
        assert_eq!(compute_bucket_drag_target_index(&bounds, 0, 900.0), 2);
        assert_eq!(compute_bucket_drag_target_index(&bounds, 0, 1300.0), 3);

        // Dragging bucket 3 right-to-left can cross 1, 2, or all 3 buckets
        assert_eq!(compute_bucket_drag_target_index(&bounds, 3, 1300.0), 3);
        assert_eq!(compute_bucket_drag_target_index(&bounds, 3, 900.0), 2);
        assert_eq!(compute_bucket_drag_target_index(&bounds, 3, 500.0), 1);
        assert_eq!(compute_bucket_drag_target_index(&bounds, 3, 120.0), 0);
    }
}

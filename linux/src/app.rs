use crate::editor::open_task_editor;
use crate::icons::{icon_only_button, icon_text_button, register_icons, update_icon_text_button};
use crate::markdown_editor::{open_markdown_editor, MarkdownTarget};
use crate::models::{new_id, now_ms, sort_subtasks_in_place, HotState, TaskBucket, ThemePreference};
use crate::storage::{
    clear_trusted_peers, default_data_dir, disk_md_fingerprint, get_meta, list_trusted_peers,
    load_state, open_db, query_data_version, revoke_trusted_peer, save_state, set_meta,
};
use crate::style::build_css;
use crate::timer_window::{create_timer_window, TimerWindowHandle};
use gtk4::prelude::*;
use gtk4::{
    Align, Application, ApplicationWindow, Box as GtkBox, Button, CheckButton, CssProvider, Entry,
    Label, Orientation, PolicyType, ScrolledWindow, Window,
};
use std::cell::RefCell;
use std::path::PathBuf;
use std::rc::Rc;

struct AppCtx {
    state: Rc<RefCell<HotState>>,
    data_dir: PathBuf,
    show_history: Rc<RefCell<bool>>,
    css_provider: CssProvider,
    main_window: ApplicationWindow,
    content_box: GtkBox,
    history_btn: Button,
    theme_btn: Button,
    timer_handle: TimerWindowHandle,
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

        let timer_handle = create_timer_window(app, state.clone(), data_dir.clone());
        if start_timer_only {
            timer_handle.present();
            return;
        }

        let main_window = ApplicationWindow::builder()
            .application(app)
            .title("RAM-Notes")
            .icon_name(crate::install::APP_ID)
            .default_width(1080)
            .default_height(660)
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

        let add_bucket_btn = icon_text_button("ram-add-symbolic", "Bucket", 14);
        add_bucket_btn.add_css_class("pill-btn-active");
        add_bucket_btn.set_tooltip_text(Some("Create a new bucket"));

        let sync_btn = icon_text_button("ram-sync-symbolic", "Sync", 14);
        sync_btn.add_css_class("pill-btn");
        sync_btn.set_tooltip_text(Some("Direct Hotspot / LAN Sync"));

        let timer_btn = icon_text_button("ram-timer-symbolic", "Timer", 14);
        timer_btn.add_css_class("pill-btn");
        timer_btn.set_tooltip_text(Some("Open focus timer"));

        let history_btn = icon_text_button("ram-history-symbolic", "History", 14);
        history_btn.add_css_class("pill-btn");
        history_btn.set_tooltip_text(Some("View 30-day deleted task history"));

        let (theme_icon, theme_label) = match state.borrow().theme {
            ThemePreference::Paper => ("ram-theme-dark-symbolic", "Ink"),
            ThemePreference::Ink => ("ram-theme-light-symbolic", "Paper"),
        };
        let theme_btn = icon_text_button(theme_icon, theme_label, 14);
        theme_btn.add_css_class("pill-btn");
        theme_btn.set_tooltip_text(Some("Switch theme (Paper / Ink)"));

        header.append(&title);
        header.append(&spacer);
        header.append(&add_bucket_btn);
        header.append(&sync_btn);
        header.append(&timer_btn);
        header.append(&history_btn);
        header.append(&theme_btn);

        let content_box = GtkBox::new(Orientation::Vertical, 10);
        content_box.set_vexpand(true);
        content_box.set_margin_top(12);
        content_box.set_margin_bottom(12);
        content_box.set_margin_start(12);
        content_box.set_margin_end(12);

        root.append(&header);
        root.append(&content_box);
        main_window.set_child(Some(&root));

        let ctx = Rc::new(AppCtx {
            state,
            data_dir,
            show_history: Rc::new(RefCell::new(false)),
            css_provider,
            main_window: main_window.clone(),
            content_box,
            history_btn: history_btn.clone(),
            theme_btn: theme_btn.clone(),
            timer_handle,
        });

        render(&ctx);

        {
            let ctx = ctx.clone();
            add_bucket_btn.connect_clicked(move |_| {
                {
                    let mut st = ctx.state.borrow_mut();
                    let count = st.buckets.len() + 1;
                    let ts = now_ms();
                    st.buckets.push(TaskBucket {
                        id: new_id("bucket"),
                        name: format!("Bucket {count}"),
                        tasks: Vec::new(),
                        created_at_ms: ts,
                        updated_at_ms: ts,
                        name_updated_at_ms: ts,
                    });
                    let _ = save_state(&ctx.data_dir, &st);
                }
                *ctx.show_history.borrow_mut() = false;
                render(&ctx);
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
                ctx.timer_handle.present();
            });
        }

        {
            let ctx = ctx.clone();
            history_btn.connect_clicked(move |_| {
                let mut flag = ctx.show_history.borrow_mut();
                *flag = !*flag;
                drop(flag);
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
                let (icon_name, label_text) = match new_theme {
                    ThemePreference::Paper => ("ram-theme-dark-symbolic", "Ink"),
                    ThemePreference::Ink => ("ram-theme-light-symbolic", "Paper"),
                };
                update_icon_text_button(&ctx.theme_btn, icon_name, label_text);
                ctx.timer_handle.refresh();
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
            let last_disk_fp = Rc::new(RefCell::new(disk_md_fingerprint(&ctx.data_dir)));
            gtk4::glib::timeout_add_local(std::time::Duration::from_millis(400), move || {
                if win_weak.upgrade().is_none() {
                    return gtk4::glib::ControlFlow::Break;
                }
                let cur_disk_fp = disk_md_fingerprint(&ctx.data_dir);
                let disk_changed = cur_disk_fp != *last_disk_fp.borrow();
                if let Some(conn) = &watch_conn {
                    let ver = query_data_version(conn);
                    let mut prev = last_ver.borrow_mut();
                    if ver != *prev || disk_changed {
                        let reloaded = load_state(&ctx.data_dir);
                        *prev = query_data_version(conn);
                        *last_disk_fp.borrow_mut() = disk_md_fingerprint(&ctx.data_dir);
                        crate::tbar::sync_tbar_process(&ctx.data_dir, &reloaded.timer);
                        *ctx.state.borrow_mut() = reloaded;
                        ctx.timer_handle.refresh();
                        render(&ctx);
                    }
                } else if disk_changed {
                    let reloaded = load_state(&ctx.data_dir);
                    *last_disk_fp.borrow_mut() = disk_md_fingerprint(&ctx.data_dir);
                    *ctx.state.borrow_mut() = reloaded;
                    render(&ctx);
                }
                gtk4::glib::ControlFlow::Continue
            });
        }

        // Refresh deadline urgency colors every 60 seconds only if history purged or urgency levels shifted
        {
            let ctx = ctx.clone();
            let win_weak = main_window.downgrade();
            let snapshot_levels = |st: &HotState, ts: i64| -> Vec<(String, u8)> {
                st.buckets
                    .iter()
                    .flat_map(|b| b.tasks.iter())
                    .map(|t| (t.id.clone(), t.deadline_color_level(ts)))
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

        main_window.present();
    });

    app.run_with_args(&Vec::<String>::new());
}

fn render(ctx: &Rc<AppCtx>) {
    while let Some(child) = ctx.content_box.first_child() {
        ctx.content_box.remove(&child);
    }

    let show_history = *ctx.show_history.borrow();
    let history_count = ctx.state.borrow().deleted_history.len();

    ctx.history_btn.remove_css_class("pill-btn");
    ctx.history_btn.remove_css_class("pill-btn-active");
    if show_history {
        ctx.history_btn.add_css_class("pill-btn-active");
        update_icon_text_button(&ctx.history_btn, "ram-close-symbolic", "Close History");
    } else {
        ctx.history_btn.add_css_class("pill-btn");
        if history_count > 0 {
            update_icon_text_button(
                &ctx.history_btn,
                "ram-history-symbolic",
                &format!("History ({history_count})"),
            );
        } else {
            update_icon_text_button(&ctx.history_btn, "ram-history-symbolic", "History");
        }
    }

    if show_history {
        render_history_view(ctx);
    } else {
        render_buckets_view(ctx);
    }
}

fn render_buckets_view(ctx: &Rc<AppCtx>) {
    let current_ms = now_ms();
    let st = ctx.state.borrow();
    let bucket_count = st.buckets.len();

    let h_scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Automatic)
        .vscrollbar_policy(PolicyType::Never)
        .vexpand(true)
        .hexpand(true)
        .build();

    let buckets_row = GtkBox::new(Orientation::Horizontal, 12);
    buckets_row.set_vexpand(true);

    for bucket in &st.buckets {
        let card = GtkBox::new(Orientation::Vertical, 10);
        card.add_css_class("bucket-card");
        card.set_size_request(340, -1);
        card.set_vexpand(true);

        // Top row: optional delete bucket, centered editable name, + Add task
        let top_row = GtkBox::new(Orientation::Horizontal, 6);

        if bucket_count > 1 && !bucket.tasks.iter().any(|t| t.is_pinned) {
            let del_bucket_btn = icon_only_button("ram-delete-symbolic", 14, "Delete bucket");
            del_bucket_btn.add_css_class("icon-btn");
            del_bucket_btn.set_valign(Align::Center);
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
            top_row.append(&del_bucket_btn);
        }

        let name_entry = Entry::new();
        name_entry.set_text(&bucket.name);
        gtk4::prelude::EditableExt::set_alignment(&name_entry, 0.5);
        name_entry.set_has_frame(false);
        name_entry.set_hexpand(true);
        name_entry.add_css_class("bucket-title-entry");

        {
            let b_id = bucket.id.clone();
            let ctx_c = ctx.clone();
            name_entry.connect_activate(move |entry| {
                save_bucket_name(&ctx_c, &b_id, &entry.text());
            });
        }
        {
            let b_id = bucket.id.clone();
            let ctx_c = ctx.clone();
            let entry_c = name_entry.clone();
            let focus_ctrl = gtk4::EventControllerFocus::new();
            focus_ctrl.connect_leave(move |_| {
                save_bucket_name(&ctx_c, &b_id, &entry_c.text());
            });
            name_entry.add_controller(focus_ctrl);
        }

        let add_task_btn = icon_only_button("ram-add-symbolic", 14, "Add task to this bucket");
        add_task_btn.add_css_class("pill-btn");
        add_task_btn.set_valign(Align::Center);
        {
            let b_id = bucket.id.clone();
            let ctx_c = ctx.clone();
            add_task_btn.connect_clicked(move |_| {
                let parent_win: Window = ctx_c.main_window.clone().upcast();
                let buckets_snap = ctx_c.state.borrow().buckets.clone();
                let ctx_save = ctx_c.clone();
                open_task_editor(
                    &parent_win,
                    &buckets_snap,
                    &b_id,
                    None,
                    None,
                    Rc::new(move |target_bucket_id, note| {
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
                        render(&ctx_save);
                    }),
                );
            });
        }

        top_row.append(&name_entry);
        top_row.append(&add_task_btn);
        card.append(&top_row);

        // Tasks list
        let list_scroll = ScrolledWindow::builder()
            .hscrollbar_policy(PolicyType::Never)
            .vscrollbar_policy(PolicyType::Automatic)
            .vexpand(true)
            .build();
        let list_box = GtkBox::new(Orientation::Vertical, 8);

        let ordered = bucket.ordered_tasks();
        if ordered.is_empty() {
            let empty = Label::new(Some("No tasks yet · Click + to add"));
            empty.add_css_class("muted-label");
            empty.set_margin_top(24);
            list_box.append(&empty);
        } else {
            for task in ordered {
                let task_card = build_task_card(ctx, &bucket.id, &task, current_ms);
                list_box.append(&task_card);
            }
        }

        list_scroll.set_child(Some(&list_box));
        card.append(&list_scroll);
        buckets_row.append(&card);
    }

    h_scroll.set_child(Some(&buckets_row));
    ctx.content_box.append(&h_scroll);
}

fn build_task_card(
    ctx: &Rc<AppCtx>,
    bucket_id: &str,
    task: &crate::models::TaskNote,
    current_ms: i64,
) -> gtk4::Widget {
    let level = task.deadline_color_level(current_ms);
    let card = GtkBox::new(Orientation::Vertical, 4);
    card.add_css_class("task-card");
    card.add_css_class(&format!("deadline-level-{level}"));
    if task.uses_light_text(current_ms) {
        card.add_css_class("deadline-light-text");
    }

    // Header row
    let header_row = GtkBox::new(Orientation::Horizontal, 6);

    let title_lbl = Label::new(Some(&task.title));
    title_lbl.add_css_class("task-title");
    title_lbl.set_hexpand(true);
    title_lbl.set_halign(Align::Start);
    title_lbl.set_xalign(0.0);
    title_lbl.set_wrap(true);

    let time_badge = Label::new(Some(&task.formatted_take_time()));
    time_badge.add_css_class("time-badge");

    header_row.append(&title_lbl);
    header_row.append(&time_badge);

    if task.has_sub_notes() {
        let toggle_icon = if task.is_sub_notes_visible {
            "ram-chevron-down-symbolic"
        } else {
            "ram-chevron-right-symbolic"
        };
        let toggle_btn = icon_only_button(toggle_icon, 14, "Show/hide sub-notes");
        toggle_btn.set_valign(Align::Center);
        toggle_btn.add_css_class("icon-btn");
        let b_id = bucket_id.to_string();
        let t_id = task.id.clone();
        let ctx_c = ctx.clone();
        toggle_btn.connect_clicked(move |_| {
            {
                let mut st = ctx_c.state.borrow_mut();
                if let Some(b) = st.buckets.iter_mut().find(|b| b.id == b_id) {
                    if let Some(t) = b.tasks.iter_mut().find(|t| t.id == t_id) {
                        t.is_sub_notes_visible = !t.is_sub_notes_visible;
                    }
                }
                let _ = save_state(&ctx_c.data_dir, &st);
            }
            render(&ctx_c);
        });
        header_row.append(&toggle_btn);
    }

    let edit_btn = icon_only_button("ram-edit-symbolic", 14, "Edit task");
    edit_btn.set_valign(Align::Center);
    edit_btn.add_css_class("icon-btn");
    {
        let b_id = bucket_id.to_string();
        let task_clone = task.clone();
        let ctx_c = ctx.clone();
        edit_btn.connect_clicked(move |_| {
            let parent_win: Window = ctx_c.main_window.clone().upcast();
            let buckets_snap = ctx_c.state.borrow().buckets.clone();
            let ctx_save = ctx_c.clone();
            let b_id_save = b_id.clone();
            let t_id_save = task_clone.id.clone();
            open_task_editor(
                &parent_win,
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
                            if let Some(b) = st.buckets.iter_mut().find(|b| b.id == b_id_save) {
                                b.updated_at_ms = b.updated_at_ms.max(ts);
                                if let Some(t) = b.tasks.iter_mut().find(|t| t.id == t_id_save) {
                                    *t = updated;
                                }
                            }
                        } else {
                            if let Some(old_b) = st.buckets.iter_mut().find(|b| b.id == b_id_save) {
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
    }

    let pin_btn = icon_only_button(
        if task.is_pinned {
            "ram-pin-on-symbolic"
        } else {
            "ram-pin-off-symbolic"
        },
        14,
        if task.is_pinned {
            "Unpin task"
        } else {
            "Pin task (never deletable)"
        },
    );
    pin_btn.set_valign(Align::Center);
    pin_btn.add_css_class(if task.is_pinned {
        "pin-btn-active"
    } else {
        "icon-btn"
    });
    {
        let b_id = bucket_id.to_string();
        let t_id = task.id.clone();
        let ctx_c = ctx.clone();
        pin_btn.connect_clicked(move |_| {
            {
                let mut st = ctx_c.state.borrow_mut();
                st.toggle_task_pinned(&b_id, &t_id, now_ms());
                let _ = save_state(&ctx_c.data_dir, &st);
            }
            render(&ctx_c);
        });
    }

    let md_btn = icon_text_button(
        if task.has_markdown() {
            "ram-md-linked-symbolic"
        } else {
            "ram-md-symbolic"
        },
        "MD",
        12,
    );
    md_btn.set_valign(Align::Center);
    md_btn.add_css_class(if task.has_markdown() {
        "md-btn-linked"
    } else {
        "md-btn"
    });
    md_btn.set_tooltip_text(Some(if task.has_markdown() {
        "Open linked .md editor & preview"
    } else {
        "Create or link .md file"
    }));
    {
        let b_id = bucket_id.to_string();
        let t_clone = task.clone();
        let ctx_c = ctx.clone();
        md_btn.connect_clicked(move |_| {
            let parent_win: Window = ctx_c.main_window.clone().upcast();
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

    header_row.append(&md_btn);
    header_row.append(&pin_btn);
    header_row.append(&edit_btn);
    if !task.is_pinned {
        let del_btn = icon_only_button(
            "ram-delete-symbolic",
            14,
            "Delete (moves to 30-day history)",
        );
        del_btn.set_valign(Align::Center);
        del_btn.add_css_class("icon-btn");
        {
            let b_id = bucket_id.to_string();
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
        header_row.append(&del_btn);
    }
    card.append(&header_row);

    // Deadline line
    let deadline_lbl = Label::new(Some(&task.formatted_deadline(current_ms)));
    deadline_lbl.add_css_class("task-meta");
    deadline_lbl.set_halign(Align::Start);
    card.append(&deadline_lbl);

    // Collapsible sub-notes & subtasks
    if task.has_sub_notes() && task.is_sub_notes_visible {
        let sub_box = GtkBox::new(Orientation::Vertical, 4);
        sub_box.set_margin_top(6);

        if !task.description.trim().is_empty() {
            let desc_lbl = Label::new(Some(&task.description));
            desc_lbl.add_css_class("task-desc");
            desc_lbl.set_halign(Align::Start);
            desc_lbl.set_xalign(0.0);
            desc_lbl.set_wrap(true);
            sub_box.append(&desc_lbl);
        }

        for sub in task.ordered_subtasks() {
            let row = GtkBox::new(Orientation::Horizontal, 6);
            row.add_css_class("subtask-row");
            if sub.done {
                row.add_css_class("subtask-done");
            }

            let chk = CheckButton::with_label(&format!(
                "{} ({})",
                sub.title,
                sub.formatted_take_time()
            ));
            chk.set_active(sub.done);
            chk.set_hexpand(true);

            let b_id = bucket_id.to_string();
            let t_id = task.id.clone();
            let s_id = sub.id.clone();
            let ctx_c = ctx.clone();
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

            let edit_sub_btn = icon_only_button("ram-edit-symbolic", 13, "Edit subtask");
            edit_sub_btn.set_valign(Align::Center);
            edit_sub_btn.add_css_class("icon-btn");
            {
                let b_id = bucket_id.to_string();
                let task_clone = task.clone();
                let sub_id = sub.id.clone();
                let ctx_c = ctx.clone();
                edit_sub_btn.connect_clicked(move |_| {
                    let parent_win: Window = ctx_c.main_window.clone().upcast();
                    let buckets_snap = ctx_c.state.borrow().buckets.clone();
                    let ctx_save = ctx_c.clone();
                    let b_id_save = b_id.clone();
                    let t_id_save = task_clone.id.clone();
                    open_task_editor(
                        &parent_win,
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
                                    if let Some(b) = st.buckets.iter_mut().find(|b| b.id == b_id_save) {
                                        b.updated_at_ms = b.updated_at_ms.max(ts);
                                        if let Some(t) = b.tasks.iter_mut().find(|t| t.id == t_id_save) {
                                            *t = updated;
                                        }
                                    }
                                } else {
                                    if let Some(old_b) = st.buckets.iter_mut().find(|b| b.id == b_id_save) {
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
            }

            let md_sub_btn = icon_text_button(
                if sub.has_markdown() {
                    "ram-md-linked-symbolic"
                } else {
                    "ram-md-symbolic"
                },
                "MD",
                11,
            );
            md_sub_btn.set_valign(Align::Center);
            md_sub_btn.add_css_class(if sub.has_markdown() {
                "md-btn-linked"
            } else {
                "md-btn"
            });
            md_sub_btn.set_tooltip_text(Some(if sub.has_markdown() {
                "Open linked .md editor & preview"
            } else {
                "Create or link .md file to subtask"
            }));
            {
                let b_id = bucket_id.to_string();
                let t_id = task.id.clone();
                let t_title = task.title.clone();
                let sub_clone = sub.clone();
                let ctx_c = ctx.clone();
                md_sub_btn.connect_clicked(move |_| {
                    let parent_win: Window = ctx_c.main_window.clone().upcast();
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

            row.append(&chk);
            row.append(&md_sub_btn);
            row.append(&edit_sub_btn);
            sub_box.append(&row);
        }

        card.append(&sub_box);
    }

    if task.is_important {
        let overlay = gtk4::Overlay::new();
        overlay.set_child(Some(&card));
        let dot = GtkBox::new(Orientation::Horizontal, 0);
        dot.add_css_class("important-dot");
        dot.set_size_request(8, 8);
        dot.set_halign(Align::End);
        dot.set_valign(Align::Start);
        dot.set_margin_top(6);
        dot.set_margin_end(6);
        dot.set_can_target(false);
        overlay.add_overlay(&dot);
        overlay.upcast()
    } else {
        card.upcast()
    }
}

fn render_history_view(ctx: &Rc<AppCtx>) {
    let current_ms = now_ms();
    let banner = GtkBox::new(Orientation::Horizontal, 8);
    banner.add_css_class("history-banner");
    let banner_lbl = Label::new(Some(
        "30-Day Deleted History · Separated by bucket, ordered by deleted date. Auto-purged after 30 days.",
    ));
    banner_lbl.add_css_class("muted-label");
    banner_lbl.set_hexpand(true);
    banner_lbl.set_halign(Align::Start);
    banner.append(&banner_lbl);
    ctx.content_box.append(&banner);

    let st = ctx.state.borrow();
    let groups = st.deleted_grouped_by_bucket();

    if groups.is_empty() {
        let empty = Label::new(Some("No deleted tasks in the last 30 days."));
        empty.add_css_class("muted-label");
        empty.set_vexpand(true);
        ctx.content_box.append(&empty);
        return;
    }

    let h_scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Automatic)
        .vscrollbar_policy(PolicyType::Never)
        .vexpand(true)
        .hexpand(true)
        .build();
    let row = GtkBox::new(Orientation::Horizontal, 12);
    row.set_vexpand(true);

    for (_b_id, b_name, entries) in groups {
        let card = GtkBox::new(Orientation::Vertical, 10);
        card.add_css_class("bucket-card");
        card.set_size_request(340, -1);
        card.set_vexpand(true);

        let header = Label::new(Some(&b_name));
        header.add_css_class("bucket-title-entry");
        header.set_halign(Align::Center);
        card.append(&header);

        let list_scroll = ScrolledWindow::builder()
            .hscrollbar_policy(PolicyType::Never)
            .vscrollbar_policy(PolicyType::Automatic)
            .vexpand(true)
            .build();
        let list_box = GtkBox::new(Orientation::Vertical, 8);

        for entry in entries {
            let item = GtkBox::new(Orientation::Vertical, 4);
            item.add_css_class("task-card");
            item.add_css_class("deadline-level-0");

            let top = GtkBox::new(Orientation::Horizontal, 6);
            let title_lbl = Label::new(Some(&entry.task.title));
            title_lbl.add_css_class("task-title");
            title_lbl.set_hexpand(true);
            title_lbl.set_halign(Align::Start);
            title_lbl.set_wrap(true);

            let badge = Label::new(Some(&entry.task.formatted_take_time()));
            badge.add_css_class("time-badge");

            let pin_btn = icon_only_button(
                if entry.task.is_pinned {
                    "ram-pin-on-symbolic"
                } else {
                    "ram-pin-off-symbolic"
                },
                14,
                if entry.task.is_pinned {
                    "Unpin task"
                } else {
                    "Pin task (no auto-delete)"
                },
            );
            pin_btn.set_valign(Align::Center);
            pin_btn.add_css_class(if entry.task.is_pinned {
                "pin-btn-active"
            } else {
                "icon-btn"
            });
            {
                let t_id = entry.task.id.clone();
                let del_at = entry.deleted_at_ms;
                let ctx_c = ctx.clone();
                pin_btn.connect_clicked(move |_| {
                    {
                        let mut st = ctx_c.state.borrow_mut();
                        st.toggle_deleted_task_pinned(&t_id, del_at, now_ms());
                        let _ = save_state(&ctx_c.data_dir, &st);
                    }
                    render(&ctx_c);
                });
            }

            let restore_btn = icon_text_button("ram-restore-symbolic", "Restore", 13);
            restore_btn.set_valign(Align::Center);
            restore_btn.add_css_class("pill-btn");
            restore_btn.set_tooltip_text(Some("Restore task back to bucket"));
            {
                let t_id = entry.task.id.clone();
                let del_at = entry.deleted_at_ms;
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

            top.append(&title_lbl);
            top.append(&badge);
            top.append(&pin_btn);
            top.append(&restore_btn);
            if !entry.task.is_pinned {
                let purge_btn = icon_only_button("ram-delete-symbolic", 14, "Delete permanently");
                purge_btn.set_valign(Align::Center);
                purge_btn.add_css_class("danger-btn");
                {
                    let t_id = entry.task.id.clone();
                    let del_at = entry.deleted_at_ms;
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
                top.append(&purge_btn);
            }

            let meta = Label::new(Some(&entry.formatted_deleted_meta(current_ms)));
            meta.add_css_class("task-meta");
            meta.add_css_class("muted-label");
            meta.set_halign(Align::Start);

            item.append(&top);
            item.append(&meta);
            list_box.append(&item);
        }

        list_scroll.set_child(Some(&list_box));
        card.append(&list_scroll);
        row.append(&card);
    }

    h_scroll.set_child(Some(&row));
    ctx.content_box.append(&h_scroll);
}

fn save_bucket_name(ctx: &Rc<AppCtx>, bucket_id: &str, raw_name: &str) {
    let trimmed = raw_name.trim();
    if trimmed.is_empty() {
        return;
    }
    let mut st = ctx.state.borrow_mut();
    if let Some(b) = st.buckets.iter_mut().find(|b| b.id == bucket_id) {
        if b.name != trimmed {
            let ts = now_ms();
            b.name = trimmed.to_string();
            b.name_updated_at_ms = ts;
            b.updated_at_ms = b.updated_at_ms.max(ts);
            let _ = save_state(&ctx.data_dir, &st);
        }
    }
}

fn open_sync_dialog(ctx: &Rc<AppCtx>) {
    let win = Window::builder()
        .transient_for(&ctx.main_window)
        .modal(true)
        .title("Direct Hotspot / LAN Sync")
        .default_width(420)
        .default_height(460)
        .build();

    let root = GtkBox::new(Orientation::Vertical, 10);
    root.add_css_class("app-root");
    root.set_margin_top(14);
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

    {
        let server_handle = server_handle.clone();
        let data_dir = ctx.data_dir.clone();
        let status_lbl = status_lbl.clone();
        let ctx_c = ctx.clone();
        let (tx, rx) = std::sync::mpsc::channel::<()>();

        let ctx_poll = ctx_c.clone();
        let win_weak = win.downgrade();
        gtk4::glib::timeout_add_local(std::time::Duration::from_millis(250), move || {
            if win_weak.upgrade().is_none() {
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

    let peer_lbl = Label::new(Some("Or push & merge with phone (IP:port):"));
    peer_lbl.set_halign(Align::Start);
    peer_lbl.add_css_class("muted-label");

    let peer_row = GtkBox::new(Orientation::Horizontal, 8);
    let peer_entry = Entry::new();
    let saved_peer = get_meta(&ctx.data_dir, "last_sync_peer")
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| format!("192.168.43.1:{port}"));
    peer_entry.set_text(&saved_peer);
    peer_entry.set_hexpand(true);

    let sync_now_btn = icon_text_button("ram-sync-symbolic", "Sync Now", 14);
    sync_now_btn.add_css_class("pill-btn-active");
    peer_row.append(&peer_entry);
    peer_row.append(&sync_now_btn);

    {
        let ctx_c = ctx.clone();
        let peer_entry = peer_entry.clone();
        let status_lbl = status_lbl.clone();
        let win_weak = win.downgrade();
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
            let win_w = win_weak.clone();
            gtk4::glib::timeout_add_local(std::time::Duration::from_millis(80), move || {
                if win_w.upgrade().is_none() {
                    return gtk4::glib::ControlFlow::Break;
                }
                match rx.try_recv() {
                    Ok(Ok(merged)) => {
                        set_meta(&ctx_done.data_dir, "last_sync_peer", &addr_c);
                        let _ = save_state(&ctx_done.data_dir, &merged);
                        *ctx_done.state.borrow_mut() = merged;
                        render(&ctx_done);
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
        let server_handle = server_handle.clone();
        win.connect_close_request(move |_| {
            if let Some(h) = server_handle.borrow_mut().take() {
                h.stop();
            }
            gtk4::glib::Propagation::Proceed
        });
    }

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

            let revoke_btn = icon_text_button("ram-unlink-symbolic", "Revoke", 12);
            revoke_btn.add_css_class("danger-btn");
            let d_id = peer.device_id.clone();
            let dir_r = ctx.data_dir.clone();
            let row_ref = p_row.clone();
            revoke_btn.connect_clicked(move |_| {
                revoke_trusted_peer(&dir_r, &d_id);
                row_ref.set_visible(false);
            });
            p_row.append(&p_lbl);
            p_row.append(&revoke_btn);
            peers_box.append(&p_row);
        }
    }

    let regen_btn = icon_text_button("ram-delete-symbolic", "Regenerate Keys (Unpair All)", 13);
    regen_btn.add_css_class("danger-btn");
    {
        let ctx_r = ctx.clone();
        let win_r = win.clone();
        let status_r = status_lbl.clone();
        regen_btn.connect_clicked(move |_| {
            if let Err(e) = crate::crypto::DeviceIdentity::regenerate(&ctx_r.data_dir) {
                status_r.set_text(&e);
                return;
            }
            clear_trusted_peers(&ctx_r.data_dir);
            if crate::sync::is_systemd_daemon_active() {
                let _ = crate::sync::restart_systemd_daemon();
            }
            win_r.close();
            open_sync_dialog(&ctx_r);
        });
    }

    root.append(&info_lbl);
    root.append(&qr_box);
    root.append(&server_btn);
    root.append(&peer_lbl);
    root.append(&peer_row);
    root.append(&peers_lbl);
    root.append(&peers_box);
    root.append(&regen_btn);
    root.append(&status_lbl);

    win.set_child(Some(&root));
    win.present();
}

fn build_qr_widget(payload: &str, caption: &str) -> GtkBox {
    let container = GtkBox::new(Orientation::Vertical, 4);
    container.set_halign(Align::Center);

    if let Ok(code) = qrcode::QrCode::new(payload.as_bytes()) {
        let width = code.width();
        let colors = code.to_colors();
        let area = gtk4::DrawingArea::new();
        area.set_content_width(176);
        area.set_content_height(176);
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

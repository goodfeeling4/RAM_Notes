use crate::icons::{
    fixed_icon_button, icon_text_button, update_icon_only_button, update_icon_text_button,
};
use crate::models::{
    format_minutes_label, new_id, now_ms, sort_subtasks_in_place, SubTask, TaskBucket, TaskNote,
    TAKE_TIME_PRESETS,
};
use crate::popup::PopupHost;
use chrono::{Datelike, Local, NaiveDate, TimeZone, Timelike};
use gtk4::prelude::*;
use gtk4::{
    gdk, glib, Align, Box as GtkBox, Button, Calendar, CheckButton, DropDown, Entry,
    EventControllerKey, Label, Orientation, PolicyType, PropagationPhase, ScrolledWindow,
    SpinButton, StringList, TextView,
};
use std::cell::RefCell;
use std::rc::Rc;

#[derive(Clone, PartialEq)]
struct EditorSnapshot {
    bucket_idx: u32,
    title: String,
    main_mins: u32,
    is_manual: bool,
    desc: String,
    is_important: bool,
    is_pinned: bool,
    subtasks: Vec<SubTask>,
    editing_sub_id: Option<String>,
    sub_title: String,
    sub_mins: u32,
    deadline_ms: i64,
}

fn format_duration_option(minutes: u32) -> String {
    if minutes == 0 {
        "None".to_string()
    } else {
        format_minutes_label(minutes)
    }
}

fn default_deadline_seed_ms() -> i64 {
    let now = Local::now();
    let candidate = now
        .date_naive()
        .and_hms_opt(18, 0, 0)
        .and_then(|ndt| Local.from_local_datetime(&ndt).single());
    let target = match candidate {
        Some(today_6pm) if today_6pm > now => today_6pm,
        _ => (now + chrono::Duration::days(1))
            .date_naive()
            .and_hms_opt(18, 0, 0)
            .and_then(|ndt| Local.from_local_datetime(&ndt).single())
            .unwrap_or(now),
    };
    target.timestamp_millis()
}

pub fn open_task_editor(
    popup_host: &PopupHost,
    buckets: &[TaskBucket],
    initial_bucket_id: &str,
    existing: Option<TaskNote>,
    initial_edit_subtask_id: Option<String>,
    on_save: Rc<dyn Fn(String, TaskNote)>,
) {
    let is_edit = existing.is_some();

    let initial_deadline_ms = existing
        .as_ref()
        .filter(|t| t.deadline_at_ms > 0)
        .map(|t| t.deadline_at_ms)
        .unwrap_or(0);

    let deadline_ms = Rc::new(RefCell::new(initial_deadline_ms));
    let suppress_deadline_signal = Rc::new(RefCell::new(false));
    let draft_subtasks: Rc<RefCell<Vec<SubTask>>> = Rc::new(RefCell::new(
        existing
            .as_ref()
            .map(|t| t.ordered_subtasks())
            .unwrap_or_default(),
    ));

    let initial_minutes = existing
        .as_ref()
        .map(|t| t.take_time_minutes)
        .unwrap_or(0);
    let initial_manual = initial_minutes > 0;

    let main_time_options: Rc<RefCell<Vec<u32>>> = Rc::new(RefCell::new({
        let mut opts = vec![0];
        opts.extend_from_slice(TAKE_TIME_PRESETS);
        if initial_minutes > 0 && !opts.contains(&initial_minutes) {
            opts.push(initial_minutes);
            opts.sort_unstable();
        }
        opts
    }));
    let is_main_manual = Rc::new(RefCell::new(initial_manual));
    let last_valid_main = Rc::new(RefCell::new(initial_minutes));
    let suppress_main_signal = Rc::new(RefCell::new(false));

    let outer = GtkBox::new(Orientation::Vertical, 0);
    outer.add_css_class("app-root");

    let scroll = ScrolledWindow::builder()
        .hscrollbar_policy(PolicyType::Never)
        .vscrollbar_policy(PolicyType::Automatic)
        .propagate_natural_height(true)
        .max_content_height(popup_host.max_popup_content_height(96))
        .vexpand(true)
        .build();

    let root = GtkBox::new(Orientation::Vertical, 10);
    root.set_margin_top(16);
    root.set_margin_bottom(16);
    root.set_margin_start(18);
    root.set_margin_end(18);

    // 1. Heading + explicit close button
    let initial_bucket = buckets
        .iter()
        .find(|b| b.id == initial_bucket_id)
        .or_else(|| buckets.first());
    let heading_text = if is_edit {
        "Edit Task".to_string()
    } else if buckets.len() <= 1 {
        initial_bucket
            .map(|b| format!("Add to {}", b.name))
            .unwrap_or_else(|| "Add Task".to_string())
    } else {
        "Add Task".to_string()
    };
    let heading_row = GtkBox::new(Orientation::Horizontal, 8);
    let heading_lbl = Label::new(Some(&heading_text));
    heading_lbl.add_css_class("app-title");
    heading_lbl.set_hexpand(true);
    heading_lbl.set_halign(Align::Start);
    let top_close_btn = fixed_icon_button("ram-close-symbolic", 16, 30, "Close (Esc)");
    top_close_btn.add_css_class("bucket-icon-btn");
    heading_row.append(&heading_lbl);
    heading_row.append(&top_close_btn);
    root.append(&heading_row);

    // 2. Bucket selector (visible when multiple buckets exist)
    let bucket_names: Vec<String> = buckets.iter().map(|b| b.name.clone()).collect();
    let bucket_refs: Vec<&str> = bucket_names.iter().map(|s| s.as_str()).collect();
    let bucket_dropdown =
        DropDown::new(Some(StringList::new(&bucket_refs)), None::<gtk4::Expression>);
    let init_bucket_idx = buckets
        .iter()
        .position(|b| b.id == initial_bucket_id)
        .unwrap_or(0) as u32;
    bucket_dropdown.set_selected(init_bucket_idx);
    bucket_dropdown.set_hexpand(true);

    if buckets.len() > 1 {
        let bucket_row = GtkBox::new(Orientation::Horizontal, 10);
        let b_lbl = Label::new(Some("Bucket"));
        b_lbl.add_css_class("muted-label");
        bucket_row.append(&b_lbl);
        bucket_row.append(&bucket_dropdown);
        root.append(&bucket_row);
    }

    // 3. Main task title box + required time dropdown beside it
    let title_row = GtkBox::new(Orientation::Horizontal, 8);
    let title_entry = Entry::new();
    title_entry.add_css_class("main-task-input");
    title_entry.set_placeholder_text(Some("Main task title"));
    title_entry.set_hexpand(true);
    if let Some(t) = &existing {
        title_entry.set_text(&t.title);
    }

    let make_time_list = |opts: &[u32]| -> StringList {
        let labels: Vec<String> = opts.iter().map(|&m| format_duration_option(m)).collect();
        let refs: Vec<&str> = labels.iter().map(|s| s.as_str()).collect();
        StringList::new(&refs)
    };

    let take_time_dropdown = DropDown::new(
        Some(make_time_list(&main_time_options.borrow())),
        None::<gtk4::Expression>,
    );
    let init_main_idx = main_time_options
        .borrow()
        .iter()
        .position(|&m| m == initial_minutes)
        .unwrap_or(0) as u32;
    take_time_dropdown.set_selected(init_main_idx);

    title_row.append(&title_entry);
    title_row.append(&take_time_dropdown);
    root.append(&title_row);

    // 4. Description (optional, hidden until show clicked)
    let desc_view = TextView::new();
    desc_view.set_wrap_mode(gtk4::WrapMode::WordChar);
    desc_view.set_accepts_tab(false);
    if let Some(t) = &existing {
        desc_view.buffer().set_text(&t.description);
    }
    let desc_scroll = ScrolledWindow::builder()
        .min_content_height(64)
        .max_content_height(96)
        .child(&desc_view)
        .build();
    root.append(&desc_scroll);

    // 4b. Important & Pin checkboxes
    let flags_row = GtkBox::new(Orientation::Horizontal, 16);
    flags_row.set_halign(Align::Start);
    let important_check = CheckButton::with_label("Important");
    important_check.set_tooltip_text(Some("Toggle important (Alt+I)"));
    let pinned_check = CheckButton::with_label("Pin task");
    pinned_check.set_tooltip_text(Some("Toggle pin (Alt+P)"));
    if let Some(t) = &existing {
        important_check.set_active(t.is_important);
        pinned_check.set_active(t.is_pinned);
    }
    flags_row.append(&important_check);
    flags_row.append(&pinned_check);
    root.append(&flags_row);

    // 5. Subtasks section
    let sub_hdr = Label::new(Some("Subtasks (sorted by time · deadline follows main task)"));
    sub_hdr.add_css_class("muted-label");
    sub_hdr.set_halign(Align::Start);
    root.append(&sub_hdr);

    let subtasks_list = GtkBox::new(Orientation::Vertical, 4);
    root.append(&subtasks_list);

    let add_sub_row = GtkBox::new(Orientation::Horizontal, 6);
    let sub_title_entry = Entry::new();
    sub_title_entry.add_css_class("subtask-input");
    sub_title_entry.set_placeholder_text(Some("Add subtask..."));
    sub_title_entry.set_tooltip_text(Some("Focus subtask input (Alt+S) · Enter to add"));
    sub_title_entry.set_hexpand(true);

    let sub_time_options = Rc::new(RefCell::new({
        let mut opts = vec![0];
        opts.extend_from_slice(TAKE_TIME_PRESETS);
        opts
    }));
    let sub_time_dropdown = DropDown::new(
        Some(make_time_list(&sub_time_options.borrow())),
        None::<gtk4::Expression>,
    );
    sub_time_dropdown.set_selected(0);

    let add_sub_btn = fixed_icon_button("ram-add-symbolic", 17, 32, "Add subtask");
    add_sub_btn.add_css_class("bucket-icon-btn");
    let cancel_edit_sub_btn =
        fixed_icon_button("ram-close-symbolic", 17, 32, "Cancel editing subtask");
    cancel_edit_sub_btn.add_css_class("bucket-danger-btn");
    cancel_edit_sub_btn.set_visible(false);
    add_sub_row.append(&sub_title_entry);
    add_sub_row.append(&sub_time_dropdown);
    add_sub_row.append(&add_sub_btn);
    add_sub_row.append(&cancel_edit_sub_btn);
    root.append(&add_sub_row);

    // 6. Deadline section
    let deadline_hdr = Label::new(Some("Deadline (optional)"));
    deadline_hdr.add_css_class("muted-label");
    deadline_hdr.set_halign(Align::Start);
    root.append(&deadline_hdr);

    let deadline_btn_row = GtkBox::new(Orientation::Horizontal, 8);
    let date_btn = icon_text_button("ram-calendar-symbolic", "Set date", 14);
    date_btn.add_css_class("pill-btn");
    date_btn.set_tooltip_text(Some("Pick deadline date (Alt+D)"));
    date_btn.set_hexpand(true);
    let time_btn = icon_text_button("ram-clock-symbolic", "Set time", 14);
    time_btn.add_css_class("pill-btn");
    time_btn.set_tooltip_text(Some("Pick deadline time (Alt+T)"));
    time_btn.set_hexpand(true);
    let clear_deadline_btn = fixed_icon_button("ram-close-symbolic", 16, 36, "Clear deadline (Alt+X)");
    clear_deadline_btn.add_css_class("bucket-danger-btn");
    clear_deadline_btn.set_visible(initial_deadline_ms > 0);
    deadline_btn_row.append(&date_btn);
    deadline_btn_row.append(&time_btn);
    deadline_btn_row.append(&clear_deadline_btn);
    root.append(&deadline_btn_row);

    // Quick deadline preset chips (+1h, +3h, +1d, +3d, +7d)
    let quick_row = GtkBox::new(Orientation::Horizontal, 6);
    quick_row.set_homogeneous(true);
    let mut quick_chips: Vec<Button> = Vec::new();
    for (idx, (label, hours)) in [("+1h", 1i64), ("+3h", 3), ("+1d", 24), ("+3d", 72), ("+7d", 168)]
        .into_iter()
        .enumerate()
    {
        let chip = Button::with_label(label);
        chip.add_css_class("pill-btn");
        chip.set_tooltip_text(Some(&format!("Set deadline {label} from now (Alt+{})", idx + 1)));
        chip.set_hexpand(true);
        quick_row.append(&chip);
        // Wired after inline pickers are created
        chip.set_widget_name(&hours.to_string());
        quick_chips.push(chip);
    }
    root.append(&quick_row);

    // Inline Calendar & Time picker container (hidden by default, matches Android)
    let picker_container = GtkBox::new(Orientation::Vertical, 8);
    picker_container.set_visible(false);

    let calendar = Calendar::new();
    calendar.set_visible(false);

    let time_picker_box = GtkBox::new(Orientation::Horizontal, 8);
    time_picker_box.set_halign(Align::Center);
    time_picker_box.set_visible(false);
    let hour_spin = SpinButton::with_range(0.0, 23.0, 1.0);
    let colon_lbl = Label::new(Some(":"));
    let min_spin = SpinButton::with_range(0.0, 59.0, 1.0);
    time_picker_box.append(&Label::new(Some("Time (24h):")));
    time_picker_box.append(&hour_spin);
    time_picker_box.append(&colon_lbl);
    time_picker_box.append(&min_spin);

    picker_container.append(&calendar);
    picker_container.append(&time_picker_box);
    root.append(&picker_container);

    let error_lbl = Label::new(None);
    error_lbl.add_css_class("danger-btn");
    error_lbl.set_halign(Align::Start);
    error_lbl.set_visible(false);
    root.append(&error_lbl);

    // Sync deadline button labels & inline pickers
    let update_deadline_ui: Rc<dyn Fn(bool)> = {
        let deadline_ms = deadline_ms.clone();
        let suppress_deadline_signal = suppress_deadline_signal.clone();
        let date_btn = date_btn.clone();
        let time_btn = time_btn.clone();
        let clear_deadline_btn = clear_deadline_btn.clone();
        let calendar = calendar.clone();
        let hour_spin = hour_spin.clone();
        let min_spin = min_spin.clone();

        Rc::new(move |sync_widgets: bool| {
            let ms = *deadline_ms.borrow();
            if ms <= 0 {
                update_icon_text_button(&date_btn, "ram-calendar-symbolic", "Set date");
                update_icon_text_button(&time_btn, "ram-clock-symbolic", "Set time");
                clear_deadline_btn.set_visible(false);
                if sync_widgets {
                    let seed = default_deadline_seed_ms();
                    let dt = Local
                        .timestamp_millis_opt(seed)
                        .single()
                        .unwrap_or_else(Local::now);
                    *suppress_deadline_signal.borrow_mut() = true;
                    calendar.set_year(dt.year());
                    calendar.set_month(dt.month0() as i32);
                    calendar.set_day(dt.day() as i32);
                    hour_spin.set_value(dt.hour() as f64);
                    min_spin.set_value(dt.minute() as f64);
                    *suppress_deadline_signal.borrow_mut() = false;
                }
                return;
            }
            let dt = Local
                .timestamp_millis_opt(ms)
                .single()
                .unwrap_or_else(Local::now);
            update_icon_text_button(
                &date_btn,
                "ram-calendar-symbolic",
                &dt.format("%a, %b %-d, %Y").to_string(),
            );
            update_icon_text_button(
                &time_btn,
                "ram-clock-symbolic",
                &dt.format("%-I:%M %p").to_string(),
            );
            clear_deadline_btn.set_visible(true);
            if sync_widgets {
                *suppress_deadline_signal.borrow_mut() = true;
                calendar.set_year(dt.year());
                calendar.set_month(dt.month0() as i32);
                calendar.set_day(dt.day() as i32);
                hour_spin.set_value(dt.hour() as f64);
                min_spin.set_value(dt.minute() as f64);
                *suppress_deadline_signal.borrow_mut() = false;
            }
        })
    };
    update_deadline_ui(true);

    {
        let deadline_ms = deadline_ms.clone();
        let picker_container = picker_container.clone();
        let calendar = calendar.clone();
        let time_picker_box = time_picker_box.clone();
        let update_deadline_ui = update_deadline_ui.clone();
        clear_deadline_btn.connect_clicked(move |_| {
            *deadline_ms.borrow_mut() = 0;
            picker_container.set_visible(false);
            calendar.set_visible(false);
            time_picker_box.set_visible(false);
            update_deadline_ui(true);
        });
    }

    // Wire quick deadline chips
    let mut chip_child = quick_row.first_child();
    while let Some(w) = chip_child {
        let next = w.next_sibling();
        if let Ok(btn) = w.downcast::<Button>() {
            if let Ok(hours) = btn.widget_name().parse::<i64>() {
                let deadline_ms = deadline_ms.clone();
                let update_deadline_ui = update_deadline_ui.clone();
                btn.connect_clicked(move |_| {
                    *deadline_ms.borrow_mut() = now_ms() + hours * 3_600_000;
                    update_deadline_ui(true);
                });
            }
        }
        chip_child = next;
    }

    // Wire inline calendar / time toggles
    {
        let deadline_ms = deadline_ms.clone();
        let picker_container = picker_container.clone();
        let calendar = calendar.clone();
        let time_picker_box = time_picker_box.clone();
        let update_deadline_ui = update_deadline_ui.clone();
        date_btn.connect_clicked(move |_| {
            let show = !calendar.is_visible();
            if show && *deadline_ms.borrow() <= 0 {
                *deadline_ms.borrow_mut() = default_deadline_seed_ms();
                update_deadline_ui(true);
            }
            picker_container.set_visible(show);
            calendar.set_visible(show);
            time_picker_box.set_visible(false);
            if show {
                calendar.grab_focus();
            }
        });
    }
    {
        let deadline_ms = deadline_ms.clone();
        let picker_container = picker_container.clone();
        let calendar = calendar.clone();
        let time_picker_box = time_picker_box.clone();
        let hour_spin = hour_spin.clone();
        let update_deadline_ui = update_deadline_ui.clone();
        time_btn.connect_clicked(move |_| {
            let show = !time_picker_box.is_visible();
            if show && *deadline_ms.borrow() <= 0 {
                *deadline_ms.borrow_mut() = default_deadline_seed_ms();
                update_deadline_ui(true);
            }
            picker_container.set_visible(show);
            time_picker_box.set_visible(show);
            calendar.set_visible(false);
            if show {
                hour_spin.grab_focus();
            }
        });
    }
    {
        let deadline_ms = deadline_ms.clone();
        let suppress_deadline_signal = suppress_deadline_signal.clone();
        let update_deadline_ui = update_deadline_ui.clone();
        calendar.connect_day_selected(move |cal| {
            if *suppress_deadline_signal.borrow() {
                return;
            }
            let base_ms = *deadline_ms.borrow();
            let cur_ms = if base_ms > 0 {
                base_ms
            } else {
                default_deadline_seed_ms()
            };
            let cur = Local
                .timestamp_millis_opt(cur_ms)
                .single()
                .unwrap_or_else(Local::now);
            if let Some(nd) = NaiveDate::from_ymd_opt(
                cal.year(),
                (cal.month() + 1).max(1) as u32,
                cal.day().max(1) as u32,
            ) {
                if let Some(dt) = nd
                    .and_hms_opt(cur.hour(), cur.minute(), 0)
                    .and_then(|ndt| Local.from_local_datetime(&ndt).single())
                {
                    *deadline_ms.borrow_mut() = dt.timestamp_millis();
                    update_deadline_ui(false);
                }
            }
        });
    }
    for spin in [&hour_spin, &min_spin] {
        let deadline_ms = deadline_ms.clone();
        let suppress_deadline_signal = suppress_deadline_signal.clone();
        let hour_spin = hour_spin.clone();
        let min_spin = min_spin.clone();
        let update_deadline_ui = update_deadline_ui.clone();
        spin.connect_value_changed(move |_| {
            if *suppress_deadline_signal.borrow() {
                return;
            }
            let base_ms = *deadline_ms.borrow();
            let cur_ms = if base_ms > 0 {
                base_ms
            } else {
                default_deadline_seed_ms()
            };
            let cur = Local
                .timestamp_millis_opt(cur_ms)
                .single()
                .unwrap_or_else(Local::now);
            if let Some(dt) = cur
                .date_naive()
                .and_hms_opt(hour_spin.value() as u32, min_spin.value() as u32, 0)
                .and_then(|ndt| Local.from_local_datetime(&ndt).single())
            {
                *deadline_ms.borrow_mut() = dt.timestamp_millis();
                update_deadline_ui(false);
            }
        });
    }

    // Subtasks & time constraints helpers
    let selected_main_minutes = {
        let take_time_dropdown = take_time_dropdown.clone();
        let main_time_options = main_time_options.clone();
        move || -> u32 {
            let idx = take_time_dropdown.selected() as usize;
            *main_time_options.borrow().get(idx).unwrap_or(&0)
        }
    };

    let editing_subtask_id: Rc<RefCell<Option<String>>> = Rc::new(RefCell::new(None));
    let preferred_sub_minutes: Rc<RefCell<Option<u32>>> = Rc::new(RefCell::new(None));

    let sync_constraints: Rc<dyn Fn()> = {
        let is_main_manual = is_main_manual.clone();
        let draft_subtasks = draft_subtasks.clone();
        let editing_subtask_id = editing_subtask_id.clone();
        let preferred_sub_minutes = preferred_sub_minutes.clone();
        let last_valid_main = last_valid_main.clone();
        let sub_time_options = sub_time_options.clone();
        let sub_time_dropdown = sub_time_dropdown.clone();
        let sub_title_entry = sub_title_entry.clone();

        Rc::new(move || {
            let active_edit_id = editing_subtask_id.borrow().clone();
            let other_subs_sum: u32 = draft_subtasks
                .borrow()
                .iter()
                .filter(|s| active_edit_id.as_deref() != Some(s.id.as_str()))
                .map(|s| s.take_time_minutes)
                .sum();

            let main_mins = *last_valid_main.borrow();
            let has_main_limit = *is_main_manual.borrow() && main_mins > 0;
            let remaining = main_mins.saturating_sub(other_subs_sum);
            let preferred = preferred_sub_minutes.borrow_mut().take();
            let base_opts = {
                let mut opts = vec![0];
                opts.extend_from_slice(TAKE_TIME_PRESETS);
                if let Some(pref) = preferred {
                    if pref > 0 && !opts.contains(&pref) {
                        opts.push(pref);
                        opts.sort_unstable();
                    }
                }
                opts
            };
            let allowed: Vec<u32> = if has_main_limit {
                base_opts
                    .into_iter()
                    .filter(|&m| m == 0 || m <= remaining)
                    .collect()
            } else {
                base_opts
            };

            sub_time_dropdown.set_sensitive(true);
            if active_edit_id.is_some() {
                if has_main_limit {
                    sub_title_entry.set_placeholder_text(Some(&format!(
                        "Edit subtask ({} max)...",
                        format_duration_option(remaining)
                    )));
                } else {
                    sub_title_entry.set_placeholder_text(Some("Edit subtask..."));
                }
            } else if has_main_limit && remaining == 0 {
                sub_title_entry.set_placeholder_text(Some("Add subtask (0m left · None only)..."));
            } else if has_main_limit {
                sub_title_entry.set_placeholder_text(Some(&format!(
                    "Add subtask ({} left)...",
                    format_minutes_label(remaining)
                )));
            } else {
                sub_title_entry.set_placeholder_text(Some("Add subtask..."));
            }

            *sub_time_options.borrow_mut() = allowed.clone();
            let labels: Vec<String> = allowed
                .iter()
                .map(|&m| format_duration_option(m))
                .collect();
            let refs: Vec<&str> = labels.iter().map(|s| s.as_str()).collect();
            sub_time_dropdown.set_model(Some(&StringList::new(&refs)));
            let target_mins = preferred.unwrap_or(0);
            let idx = allowed
                .iter()
                .position(|&m| m == target_mins)
                .unwrap_or(0) as u32;
            sub_time_dropdown.set_selected(idx);
        })
    };

    let render_subtasks: Rc<dyn Fn()> = Rc::new(|| {});
    let _ = render_subtasks;
    // Use Rc<RefCell<Option<Rc<dyn Fn()>>>> for self-referential edit/delete button callbacks
    let render_slot: Rc<RefCell<Option<Rc<dyn Fn()>>>> = Rc::new(RefCell::new(None));

    let begin_edit_subtask: Rc<dyn Fn(SubTask)> = {
        let editing_subtask_id = editing_subtask_id.clone();
        let preferred_sub_minutes = preferred_sub_minutes.clone();
        let sub_title_entry = sub_title_entry.clone();
        let add_sub_btn = add_sub_btn.clone();
        let cancel_edit_sub_btn = cancel_edit_sub_btn.clone();
        let error_lbl = error_lbl.clone();
        let sync_constraints = sync_constraints.clone();
        let render_slot = render_slot.clone();

        Rc::new(move |sub: SubTask| {
            *editing_subtask_id.borrow_mut() = Some(sub.id.clone());
            *preferred_sub_minutes.borrow_mut() = Some(sub.take_time_minutes);
            sub_title_entry.set_text(&sub.title);
            sub_title_entry.set_position(-1);
            update_icon_only_button(&add_sub_btn, "ram-save-symbolic", "Save subtask");
            cancel_edit_sub_btn.set_visible(true);
            error_lbl.set_visible(false);
            sync_constraints();
            if let Some(cb) = render_slot.borrow().as_ref() {
                cb();
            }
            sub_title_entry.grab_focus();
        })
    };

    let cancel_edit_subtask: Rc<dyn Fn()> = {
        let editing_subtask_id = editing_subtask_id.clone();
        let preferred_sub_minutes = preferred_sub_minutes.clone();
        let sub_title_entry = sub_title_entry.clone();
        let add_sub_btn = add_sub_btn.clone();
        let cancel_edit_sub_btn = cancel_edit_sub_btn.clone();
        let error_lbl = error_lbl.clone();
        let sync_constraints = sync_constraints.clone();
        let render_slot = render_slot.clone();

        Rc::new(move || {
            *editing_subtask_id.borrow_mut() = None;
            *preferred_sub_minutes.borrow_mut() = None;
            sub_title_entry.set_text("");
            update_icon_only_button(&add_sub_btn, "ram-add-symbolic", "Add subtask");
            cancel_edit_sub_btn.set_visible(false);
            error_lbl.set_visible(false);
            sync_constraints();
            if let Some(cb) = render_slot.borrow().as_ref() {
                cb();
            }
        })
    };

    {
        let draft_subtasks = draft_subtasks.clone();
        let subtasks_list = subtasks_list.clone();
        let editing_subtask_id = editing_subtask_id.clone();
        let begin_edit_subtask = begin_edit_subtask.clone();
        let sub_title_entry = sub_title_entry.clone();
        let add_sub_btn = add_sub_btn.clone();
        let cancel_edit_sub_btn = cancel_edit_sub_btn.clone();
        let sync_constraints = sync_constraints.clone();
        let render_slot_c = render_slot.clone();

        *render_slot.borrow_mut() = Some(Rc::new(move || {
            while let Some(child) = subtasks_list.first_child() {
                subtasks_list.remove(&child);
            }
            let active_id = editing_subtask_id.borrow().clone();
            let subs = draft_subtasks.borrow().clone();
            for sub in subs {
                let row = GtkBox::new(Orientation::Horizontal, 6);
                row.add_css_class("subtask-row");
                if sub.done {
                    row.add_css_class("subtask-done");
                }
                if active_id.as_deref() == Some(sub.id.as_str()) {
                    row.add_css_class("subtask-input");
                }
                let lbl = Label::new(Some(&sub.title));
                lbl.set_hexpand(true);
                lbl.set_halign(Align::Start);
                lbl.set_xalign(0.0);

                let edit_btn = fixed_icon_button("ram-edit-symbolic", 16, 28, "Edit subtask");
                edit_btn.add_css_class("icon-btn");
                {
                    let sub_c = sub.clone();
                    let begin_c = begin_edit_subtask.clone();
                    edit_btn.connect_clicked(move |_| {
                        begin_c(sub_c.clone());
                    });
                }

                let del_btn = fixed_icon_button("ram-delete-symbolic", 16, 28, "Remove subtask");
                del_btn.add_css_class("icon-btn");
                let sub_id = sub.id.clone();
                let draft_c = draft_subtasks.clone();
                let edit_id_c = editing_subtask_id.clone();
                let entry_c = sub_title_entry.clone();
                let add_btn_c = add_sub_btn.clone();
                let cancel_btn_c = cancel_edit_sub_btn.clone();
                let sync_c = sync_constraints.clone();
                let slot_c = render_slot_c.clone();
                del_btn.connect_clicked(move |_| {
                    draft_c.borrow_mut().retain(|s| s.id != sub_id);
                    if edit_id_c.borrow().as_deref() == Some(sub_id.as_str()) {
                        *edit_id_c.borrow_mut() = None;
                        entry_c.set_text("");
                        update_icon_only_button(&add_btn_c, "ram-add-symbolic", "Add subtask");
                        cancel_btn_c.set_visible(false);
                    }
                    sync_c();
                    if let Some(cb) = slot_c.borrow().as_ref() {
                        cb();
                    }
                });

                row.append(&lbl);
                if sub.has_take_time() {
                    let badge = Label::new(Some(&sub.formatted_take_time()));
                    badge.add_css_class("time-badge");
                    row.append(&badge);
                }
                row.append(&edit_btn);
                row.append(&del_btn);
                subtasks_list.append(&row);
            }
        }));
    }

    sync_constraints();
    if let Some(cb) = render_slot.borrow().as_ref() {
        cb();
    }
    if let Some(target_id) = initial_edit_subtask_id.as_deref() {
        let maybe_sub = draft_subtasks
            .borrow()
            .iter()
            .find(|s| s.id == target_id)
            .cloned();
        if let Some(sub) = maybe_sub {
            begin_edit_subtask(sub);
        }
    }

    {
        let suppress_main_signal = suppress_main_signal.clone();
        let is_main_manual = is_main_manual.clone();
        let last_valid_main = last_valid_main.clone();
        let main_time_options = main_time_options.clone();
        let draft_subtasks = draft_subtasks.clone();
        let error_lbl = error_lbl.clone();
        let sync_constraints = sync_constraints.clone();
        take_time_dropdown.connect_selected_notify(move |dd| {
            if *suppress_main_signal.borrow() {
                return;
            }
            let chosen = *main_time_options
                .borrow()
                .get(dd.selected() as usize)
                .unwrap_or(&0);
            let subs_sum: u32 = draft_subtasks
                .borrow()
                .iter()
                .map(|s| s.take_time_minutes)
                .sum();
            if chosen > 0 && subs_sum > 0 && chosen < subs_sum {
                error_lbl.set_text(&format!(
                    "Main task time cannot be less than subtasks total ({})",
                    format_minutes_label(subs_sum)
                ));
                error_lbl.set_visible(true);
                *suppress_main_signal.borrow_mut() = true;
                let prev = *last_valid_main.borrow();
                let revert_idx = main_time_options
                    .borrow()
                    .iter()
                    .position(|&m| m == prev)
                    .unwrap_or(0) as u32;
                dd.set_selected(revert_idx);
                *suppress_main_signal.borrow_mut() = false;
                return;
            }
            error_lbl.set_visible(false);
            *is_main_manual.borrow_mut() = chosen > 0;
            *last_valid_main.borrow_mut() = chosen;
            sync_constraints();
        });
    }

    let append_pending_subtask: Rc<dyn Fn() -> bool> = {
        let sub_title_entry = sub_title_entry.clone();
        let sub_time_dropdown = sub_time_dropdown.clone();
        let sub_time_options = sub_time_options.clone();
        let is_main_manual = is_main_manual.clone();
        let draft_subtasks = draft_subtasks.clone();
        let editing_subtask_id = editing_subtask_id.clone();
        let add_sub_btn = add_sub_btn.clone();
        let cancel_edit_sub_btn = cancel_edit_sub_btn.clone();
        let error_lbl = error_lbl.clone();
        let sync_constraints = sync_constraints.clone();
        let render_slot = render_slot.clone();
        let selected_main_minutes = selected_main_minutes.clone();

        Rc::new(move || {
            let title = sub_title_entry.text().trim().to_string();
            let active_edit_id = editing_subtask_id.borrow().clone();
            if active_edit_id.is_none() && title.is_empty() {
                return true;
            }
            if active_edit_id.is_some() && title.is_empty() {
                error_lbl.set_text("Enter a subtask title");
                error_lbl.set_visible(true);
                return false;
            }
            let chosen_mins = *sub_time_options
                .borrow()
                .get(sub_time_dropdown.selected() as usize)
                .unwrap_or(&0);
            let current_sum: u32 = draft_subtasks
                .borrow()
                .iter()
                .filter(|s| active_edit_id.as_deref() != Some(s.id.as_str()))
                .map(|s| s.take_time_minutes)
                .sum();
            let main_mins = selected_main_minutes();

            if *is_main_manual.borrow()
                && main_mins > 0
                && chosen_mins > 0
                && current_sum + chosen_mins > main_mins
            {
                let remaining = main_mins.saturating_sub(current_sum);
                error_lbl.set_text(&format!(
                    "Only {} remaining inside main task time ({})",
                    format_minutes_label(remaining),
                    format_minutes_label(main_mins)
                ));
                error_lbl.set_visible(true);
                return false;
            }

            error_lbl.set_visible(false);
            {
                let mut subs = draft_subtasks.borrow_mut();
                if let Some(edit_id) = active_edit_id {
                    if let Some(target) = subs.iter_mut().find(|s| s.id == edit_id) {
                        target.title = title;
                        target.take_time_minutes = chosen_mins;
                        target.updated_at_ms = now_ms();
                    }
                    *editing_subtask_id.borrow_mut() = None;
                    update_icon_only_button(&add_sub_btn, "ram-add-symbolic", "Add subtask");
                    cancel_edit_sub_btn.set_visible(false);
                } else {
                    subs.push(SubTask {
                        id: new_id("sub"),
                        title,
                        take_time_minutes: chosen_mins,
                        done: false,
                        created_at_ms: now_ms(),
                        ..Default::default()
                    });
                }
                sort_subtasks_in_place(&mut subs);
            }
            sub_title_entry.set_text("");
            sync_constraints();
            if let Some(cb) = render_slot.borrow().as_ref() {
                cb();
            }
            true
        })
    };

    {
        let cancel = cancel_edit_subtask.clone();
        cancel_edit_sub_btn.connect_clicked(move |_| {
            cancel();
        });
    }

    {
        let append = append_pending_subtask.clone();
        let sub_entry = sub_title_entry.clone();
        add_sub_btn.connect_clicked(move |_| {
            if append() {
                sub_entry.grab_focus();
            }
        });
    }
    {
        let append = append_pending_subtask.clone();
        let sub_entry = sub_title_entry.clone();
        sub_title_entry.connect_activate(move |_| {
            if append() {
                sub_entry.grab_focus();
            }
        });
    }

    scroll.set_child(Some(&root));
    outer.append(&scroll);

    // Bottom Cancel / Save bar
    let actions = GtkBox::new(Orientation::Horizontal, 8);
    actions.set_halign(Align::End);
    actions.set_margin_top(8);
    actions.set_margin_bottom(12);
    actions.set_margin_end(18);
    let cancel_btn = fixed_icon_button("ram-close-symbolic", 19, 36, "Cancel (Esc)");
    cancel_btn.add_css_class("header-icon-btn");
    let save_btn = fixed_icon_button(
        if is_edit {
            "ram-save-symbolic"
        } else {
            "ram-done-symbolic"
        },
        19,
        36,
        if is_edit {
            "Save task (Enter in title · Ctrl+Enter)"
        } else {
            "Add task (Enter in title · Ctrl+Enter)"
        },
    );
    save_btn.add_css_class("header-icon-btn-active");
    actions.append(&cancel_btn);
    actions.append(&save_btn);
    outer.append(&actions);

    let selected_sub_minutes = {
        let sub_time_dropdown = sub_time_dropdown.clone();
        let sub_time_options = sub_time_options.clone();
        move || -> u32 {
            let idx = sub_time_dropdown.selected() as usize;
            *sub_time_options.borrow().get(idx).unwrap_or(&0)
        }
    };

    let capture_snapshot = {
        let bucket_dropdown = bucket_dropdown.clone();
        let title_entry = title_entry.clone();
        let selected_main_minutes = selected_main_minutes.clone();
        let is_main_manual = is_main_manual.clone();
        let desc_view = desc_view.clone();
        let important_check = important_check.clone();
        let pinned_check = pinned_check.clone();
        let draft_subtasks = draft_subtasks.clone();
        let editing_subtask_id = editing_subtask_id.clone();
        let sub_title_entry = sub_title_entry.clone();
        let selected_sub_minutes = selected_sub_minutes.clone();
        let deadline_ms = deadline_ms.clone();

        Rc::new(move || -> EditorSnapshot {
            let buf = desc_view.buffer();
            let desc = buf
                .text(&buf.start_iter(), &buf.end_iter(), false)
                .trim()
                .to_string();
            EditorSnapshot {
                bucket_idx: bucket_dropdown.selected(),
                title: title_entry.text().trim().to_string(),
                main_mins: selected_main_minutes(),
                is_manual: *is_main_manual.borrow(),
                desc,
                is_important: important_check.is_active(),
                is_pinned: pinned_check.is_active(),
                subtasks: draft_subtasks.borrow().clone(),
                editing_sub_id: editing_subtask_id.borrow().clone(),
                sub_title: sub_title_entry.text().trim().to_string(),
                sub_mins: selected_sub_minutes(),
                deadline_ms: *deadline_ms.borrow(),
            }
        })
    };

    let initial_snapshot = capture_snapshot();
    let is_dirty: Rc<dyn Fn() -> bool> = Rc::new(move || capture_snapshot() != initial_snapshot);

    let popup_handle = popup_host.open_popup(
        &outer,
        560,
        is_dirty,
        "Unsaved task — click Save or Cancel",
        None,
    );

    {
        let handle = popup_handle.clone();
        top_close_btn.connect_clicked(move |_| handle.close());
    }
    {
        let handle = popup_handle.clone();
        cancel_btn.connect_clicked(move |_| handle.close());
    }

    let submit_task: Rc<dyn Fn()> = {
        let handle = popup_handle.clone();
        let title_entry = title_entry.clone();
        let desc_view = desc_view.clone();
        let draft_subtasks = draft_subtasks.clone();
        let is_main_manual = is_main_manual.clone();
        let deadline_ms = deadline_ms.clone();
        let error_lbl = error_lbl.clone();
        let append_pending_subtask = append_pending_subtask.clone();
        let selected_main_minutes = selected_main_minutes.clone();
        let buckets_owned: Vec<String> = buckets.iter().map(|b| b.id.clone()).collect();
        let bucket_dropdown = bucket_dropdown.clone();
        let fallback_bucket = initial_bucket_id.to_string();
        let important_check = important_check.clone();
        let pinned_check = pinned_check.clone();

        Rc::new(move || {
            let title = title_entry.text().trim().to_string();
            if title.is_empty() {
                error_lbl.set_text("Enter a task title");
                error_lbl.set_visible(true);
                title_entry.grab_focus();
                return;
            }
            if !append_pending_subtask() {
                return;
            }
            let buf = desc_view.buffer();
            let description = buf
                .text(&buf.start_iter(), &buf.end_iter(), false)
                .trim()
                .to_string();
            let target_bucket_id = buckets_owned
                .get(bucket_dropdown.selected() as usize)
                .cloned()
                .unwrap_or_else(|| fallback_bucket.clone());

            let ts = now_ms();
            let moved_bucket = existing.is_some() && target_bucket_id != fallback_bucket;
            let note = TaskNote::from_edit(
                existing.as_ref(),
                existing
                    .as_ref()
                    .map(|t| t.id.clone())
                    .unwrap_or_else(|| new_id("task")),
                title,
                description,
                selected_main_minutes(),
                *is_main_manual.borrow(),
                *deadline_ms.borrow(),
                moved_bucket,
                important_check.is_active(),
                pinned_check.is_active(),
                draft_subtasks.borrow().clone(),
                ts,
            );
            on_save(target_bucket_id, note);
            handle.close();
        })
    };

    {
        let submit = submit_task.clone();
        save_btn.connect_clicked(move |_| submit());
    }
    {
        let submit = submit_task.clone();
        title_entry.connect_activate(move |_| submit());
    }
    for chk in [&important_check, &pinned_check] {
        let submit = submit_task.clone();
        let key_ctrl = EventControllerKey::new();
        key_ctrl.connect_key_pressed(move |_, key, _, mods| {
            if !mods.contains(gdk::ModifierType::CONTROL_MASK)
                && !mods.contains(gdk::ModifierType::ALT_MASK)
                && (key == gdk::Key::Return || key == gdk::Key::KP_Enter)
            {
                submit();
                return glib::Propagation::Stop;
            }
            glib::Propagation::Proceed
        });
        chk.add_controller(key_ctrl);
    }

    {
        let editing_subtask_id = editing_subtask_id.clone();
        let cancel_edit_subtask = cancel_edit_subtask.clone();
        let sub_title_entry = sub_title_entry.clone();
        let picker_container = picker_container.clone();
        let calendar = calendar.clone();
        let time_picker_box = time_picker_box.clone();
        popup_handle.set_on_escape(Rc::new(move || {
            if editing_subtask_id.borrow().is_some() {
                cancel_edit_subtask();
                sub_title_entry.grab_focus();
                return true;
            }
            if picker_container.is_visible() {
                picker_container.set_visible(false);
                calendar.set_visible(false);
                time_picker_box.set_visible(false);
                return true;
            }
            false
        }));
    }

    {
        let key_ctrl = EventControllerKey::new();
        key_ctrl.set_propagation_phase(PropagationPhase::Capture);
        let submit = submit_task.clone();
        let important_check = important_check.clone();
        let pinned_check = pinned_check.clone();
        let sub_title_entry = sub_title_entry.clone();
        let date_btn = date_btn.clone();
        let time_btn = time_btn.clone();
        let clear_deadline_btn = clear_deadline_btn.clone();
        key_ctrl.connect_key_pressed(move |_, key, _, mods| {
            let ctrl = mods.contains(gdk::ModifierType::CONTROL_MASK);
            let alt = mods.contains(gdk::ModifierType::ALT_MASK);
            if ctrl {
                match key {
                    gdk::Key::s | gdk::Key::S | gdk::Key::Return | gdk::Key::KP_Enter => {
                        submit();
                        return glib::Propagation::Stop;
                    }
                    _ => {}
                }
            }
            if alt && !ctrl {
                match key {
                    gdk::Key::i | gdk::Key::I => {
                        important_check.set_active(!important_check.is_active());
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::p | gdk::Key::P => {
                        pinned_check.set_active(!pinned_check.is_active());
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::s | gdk::Key::S => {
                        sub_title_entry.grab_focus();
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::d | gdk::Key::D => {
                        date_btn.emit_clicked();
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::t | gdk::Key::T => {
                        time_btn.emit_clicked();
                        return glib::Propagation::Stop;
                    }
                    gdk::Key::x | gdk::Key::X | gdk::Key::BackSpace => {
                        if clear_deadline_btn.is_visible() {
                            clear_deadline_btn.emit_clicked();
                        }
                        return glib::Propagation::Stop;
                    }
                    _ => {
                        let chip_idx = match key {
                            gdk::Key::_1 | gdk::Key::KP_1 => Some(0),
                            gdk::Key::_2 | gdk::Key::KP_2 => Some(1),
                            gdk::Key::_3 | gdk::Key::KP_3 => Some(2),
                            gdk::Key::_4 | gdk::Key::KP_4 => Some(3),
                            gdk::Key::_5 | gdk::Key::KP_5 => Some(4),
                            _ => None,
                        };
                        if let Some(chip) = chip_idx.and_then(|i| quick_chips.get(i)) {
                            chip.emit_clicked();
                            return glib::Propagation::Stop;
                        }
                    }
                }
            }
            glib::Propagation::Proceed
        });
        outer.add_controller(key_ctrl);
    }

    if initial_edit_subtask_id.is_none() {
        title_entry.grab_focus();
        if is_edit {
            title_entry.set_position(-1);
        }
        let title_c = title_entry.clone();
        glib::idle_add_local_once(move || {
            title_c.grab_focus();
            if is_edit {
                title_c.set_position(-1);
            }
        });
    } else {
        let sub_c = sub_title_entry.clone();
        glib::idle_add_local_once(move || {
            sub_c.grab_focus();
        });
    }
}

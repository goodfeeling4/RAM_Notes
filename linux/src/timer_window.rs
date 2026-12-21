use crate::icons::icon_text_button;
use crate::models::{format_minutes_label, now_ms, HotState};
use crate::storage::{get_frequent_timer_presets, record_timer_usage, save_state};
use crate::tbar::{
    get_tbar_position, is_tbar_enabled, set_tbar_enabled, set_tbar_position, sync_tbar_process,
    TbarAnchor, TbarPosition,
};
use gtk4::prelude::*;
use gtk4::{
    Align, Application, Box as GtkBox, Button, EventControllerScroll, EventControllerScrollFlags,
    Label, Orientation, SpinButton, Window,
};
use std::cell::{Cell, RefCell};
use std::path::PathBuf;
use std::rc::Rc;

pub struct TimerWindowHandle {
    window: Window,
    refresh_fn: Rc<dyn Fn()>,
    init_from_state_fn: Rc<dyn Fn()>,
}

impl TimerWindowHandle {
    pub fn present(&self) {
        (self.init_from_state_fn)();
        (self.refresh_fn)();
        self.window.present();
    }

    pub fn refresh(&self) {
        if self.window.is_visible() {
            (self.refresh_fn)();
        }
    }
}

struct WheelColumn {
    container: GtkBox,
    value: Rc<Cell<u32>>,
    max: u32,
    prev_btn: Button,
    curr_btn: Button,
    next_btn: Button,
}

impl WheelColumn {
    fn new(unit_label: &str, max: u32, on_change: Rc<dyn Fn()>) -> Self {
        let container = GtkBox::new(Orientation::Vertical, 2);
        container.set_halign(Align::Center);

        let unit = Label::new(Some(unit_label));
        unit.add_css_class("wheel-unit");

        let prev_btn = Button::with_label("00");
        prev_btn.add_css_class("wheel-row-dim");

        let curr_btn = Button::with_label("00");
        curr_btn.add_css_class("wheel-row-active");

        let next_btn = Button::with_label("00");
        next_btn.add_css_class("wheel-row-dim");

        container.append(&unit);
        container.append(&prev_btn);
        container.append(&curr_btn);
        container.append(&next_btn);

        let value = Rc::new(Cell::new(0u32));

        {
            let value = value.clone();
            let on_change = on_change.clone();
            prev_btn.connect_clicked(move |_| {
                let v = value.get();
                value.set(if v == 0 { max } else { v - 1 });
                on_change();
            });
        }
        {
            let value = value.clone();
            let on_change = on_change.clone();
            next_btn.connect_clicked(move |_| {
                let v = value.get();
                value.set(if v >= max { 0 } else { v + 1 });
                on_change();
            });
        }

        let scroll_acc = Rc::new(Cell::new(0.0f64));
        let scroll_ctrl = EventControllerScroll::new(EventControllerScrollFlags::VERTICAL);
        {
            let value = value.clone();
            let on_change = on_change.clone();
            scroll_ctrl.connect_scroll(move |_, _dx, dy| {
                let mut acc = scroll_acc.get() + dy;
                let mut changed = false;
                while acc >= 0.8 {
                    let v = value.get();
                    value.set(if v >= max { 0 } else { v + 1 });
                    acc -= 1.0;
                    changed = true;
                }
                while acc <= -0.8 {
                    let v = value.get();
                    value.set(if v == 0 { max } else { v - 1 });
                    acc += 1.0;
                    changed = true;
                }
                scroll_acc.set(acc);
                if changed {
                    on_change();
                }
                gtk4::glib::Propagation::Stop
            });
        }
        container.add_controller(scroll_ctrl);

        Self {
            container,
            value,
            max,
            prev_btn,
            curr_btn,
            next_btn,
        }
    }

    fn update_labels(&self) {
        let v = self.value.get().min(self.max);
        let prev = if v == 0 { self.max } else { v - 1 };
        let next = if v >= self.max { 0 } else { v + 1 };
        self.prev_btn.set_label(&format!("{prev:02}"));
        self.curr_btn.set_label(&format!("{v:02}"));
        self.next_btn.set_label(&format!("{next:02}"));
    }
}

pub fn create_timer_window(
    app: &Application,
    state: Rc<RefCell<HotState>>,
    data_dir: PathBuf,
) -> TimerWindowHandle {
    let window = Window::builder()
        .application(app)
        .title("Set Timer")
        .default_width(326)
        .resizable(false)
        .build();
    window.set_hide_on_close(true);

    let root = GtkBox::new(Orientation::Vertical, 10);
    root.add_css_class("timer-window");
    root.set_margin_top(12);
    root.set_margin_bottom(12);
    root.set_margin_start(14);
    root.set_margin_end(14);

    // 1. Top-right time remain / selected duration pill
    let top_row = GtkBox::new(Orientation::Horizontal, 0);
    let top_spacer = GtkBox::new(Orientation::Horizontal, 0);
    top_spacer.set_hexpand(true);

    let time_pill = Label::new(Some("25m"));
    time_pill.add_css_class("timer-setter-preview");
    time_pill.set_halign(Align::End);

    top_row.append(&top_spacer);
    top_row.append(&time_pill);

    // 2. Scrollable hours & minutes wheel
    let wheel_box = GtkBox::new(Orientation::Horizontal, 4);
    wheel_box.add_css_class("wheel-box");
    wheel_box.set_halign(Align::Center);

    let frequent_minutes: Rc<RefCell<Vec<u32>>> =
        Rc::new(RefCell::new(get_frequent_timer_presets(&data_dir, 4)));

    let freq_buttons: Rc<RefCell<Vec<Button>>> = Rc::new(RefCell::new(Vec::new()));
    let hour_val_shared: Rc<Cell<u32>> = Rc::new(Cell::new(0));
    let min_val_shared: Rc<Cell<u32>> = Rc::new(Cell::new(25));
    let user_edited: Rc<Cell<bool>> = Rc::new(Cell::new(false));

    let update_preview_and_chips: Rc<dyn Fn()> = {
        let state = state.clone();
        let time_pill = time_pill.clone();
        let freq_buttons = freq_buttons.clone();
        let frequent_minutes = frequent_minutes.clone();
        let hour_val_shared = hour_val_shared.clone();
        let min_val_shared = min_val_shared.clone();
        let user_edited = user_edited.clone();
        Rc::new(move || {
            let total = hour_val_shared.get() * 60 + min_val_shared.get();
            let st = state.borrow();
            if st.timer.is_running && !user_edited.get() {
                time_pill.set_text(&st.timer.formatted_remaining(now_ms()));
            } else {
                time_pill.set_text(&if total > 0 {
                    format_minutes_label(total)
                } else {
                    "0m".to_string()
                });
            }

            let freqs = frequent_minutes.borrow();
            let btns = freq_buttons.borrow();
            for (idx, btn) in btns.iter().enumerate() {
                if let Some(&mins) = freqs.get(idx) {
                    btn.set_visible(true);
                    btn.set_label(&format_minutes_label(mins));
                    btn.remove_css_class("timer-preset");
                    btn.remove_css_class("timer-preset-active");
                    if mins == total {
                        btn.add_css_class("timer-preset-active");
                    } else {
                        btn.add_css_class("timer-preset");
                    }
                } else {
                    btn.set_visible(false);
                }
            }
        })
    };

    let hour_wheel_ref: Rc<RefCell<Option<Rc<WheelColumn>>>> = Rc::new(RefCell::new(None));
    let min_wheel_ref: Rc<RefCell<Option<Rc<WheelColumn>>>> = Rc::new(RefCell::new(None));

    let sync_wheels_and_chips: Rc<dyn Fn()> = {
        let hour_wheel_ref = hour_wheel_ref.clone();
        let min_wheel_ref = min_wheel_ref.clone();
        let hour_val_shared = hour_val_shared.clone();
        let min_val_shared = min_val_shared.clone();
        let update_preview_and_chips = update_preview_and_chips.clone();
        Rc::new(move || {
            if let Some(hw) = hour_wheel_ref.borrow().as_ref() {
                hour_val_shared.set(hw.value.get());
                hw.update_labels();
            }
            if let Some(mw) = min_wheel_ref.borrow().as_ref() {
                min_val_shared.set(mw.value.get());
                mw.update_labels();
            }
            update_preview_and_chips();
        })
    };

    let on_wheel_user_change: Rc<dyn Fn()> = {
        let user_edited = user_edited.clone();
        let sync_wheels_and_chips = sync_wheels_and_chips.clone();
        Rc::new(move || {
            user_edited.set(true);
            sync_wheels_and_chips();
        })
    };

    let hour_wheel = Rc::new(WheelColumn::new("HR", 23, on_wheel_user_change.clone()));
    let min_wheel = Rc::new(WheelColumn::new("MIN", 59, on_wheel_user_change.clone()));
    *hour_wheel_ref.borrow_mut() = Some(hour_wheel.clone());
    *min_wheel_ref.borrow_mut() = Some(min_wheel.clone());

    let colon = Label::new(Some(":"));
    colon.add_css_class("wheel-colon");
    colon.set_valign(Align::Center);
    colon.set_margin_top(12);

    wheel_box.append(&hour_wheel.container);
    wheel_box.append(&colon);
    wheel_box.append(&min_wheel.container);

    // 3. Frequently used 4-chip row
    let freq_row = GtkBox::new(Orientation::Horizontal, 6);
    freq_row.set_homogeneous(true);
    for idx in 0..4 {
        let btn = Button::with_label("");
        btn.add_css_class("timer-preset");
        btn.set_hexpand(true);
        let frequent_minutes = frequent_minutes.clone();
        let hour_wheel = hour_wheel.clone();
        let min_wheel = min_wheel.clone();
        let on_wheel_user_change = on_wheel_user_change.clone();
        btn.connect_clicked(move |_| {
            if let Some(&mins) = frequent_minutes.borrow().get(idx) {
                let clamped = mins.clamp(1, 23 * 60 + 59);
                hour_wheel.value.set(clamped / 60);
                min_wheel.value.set(clamped % 60);
                on_wheel_user_change();
            }
        });
        freq_row.append(&btn);
        freq_buttons.borrow_mut().push(btn);
    }

    // 4. Compact Top Bar position controls (Left/Center/Right + Top/Side px + Over Bar)
    let pos_box = GtkBox::new(Orientation::Vertical, 6);
    pos_box.set_margin_top(2);

    let pos_anchor_row = GtkBox::new(Orientation::Horizontal, 4);
    let pos_lbl = Label::new(Some("Bar"));
    pos_lbl.add_css_class("muted-label");
    pos_lbl.set_margin_end(4);

    let pos_left_btn = Button::with_label("Left");
    let pos_center_btn = Button::with_label("Center");
    let pos_right_btn = Button::with_label("Right");
    let pos_overlap_btn = Button::with_label("Over Panel");
    for b in [&pos_left_btn, &pos_center_btn, &pos_right_btn, &pos_overlap_btn] {
        b.add_css_class("timer-preset");
    }
    pos_anchor_row.append(&pos_lbl);
    pos_anchor_row.append(&pos_left_btn);
    pos_anchor_row.append(&pos_center_btn);
    pos_anchor_row.append(&pos_right_btn);
    pos_anchor_row.append(&pos_overlap_btn);

    let pos_offset_row = GtkBox::new(Orientation::Horizontal, 6);
    let top_lbl = Label::new(Some("Top"));
    top_lbl.add_css_class("muted-label");
    let top_spin = SpinButton::with_range(-24.0, 240.0, 2.0);
    top_spin.set_width_chars(4);
    let side_lbl = Label::new(Some("Side"));
    side_lbl.add_css_class("muted-label");
    let side_spin = SpinButton::with_range(0.0, 600.0, 4.0);
    side_spin.set_width_chars(4);
    pos_offset_row.append(&top_lbl);
    pos_offset_row.append(&top_spin);
    pos_offset_row.append(&side_lbl);
    pos_offset_row.append(&side_spin);

    pos_box.append(&pos_anchor_row);
    pos_box.append(&pos_offset_row);

    let pos_state: Rc<Cell<TbarPosition>> = Rc::new(Cell::new(get_tbar_position(&data_dir)));
    let suppress_pos_sync: Rc<Cell<bool>> = Rc::new(Cell::new(false));

    let sync_pos_ui: Rc<dyn Fn()> = {
        let pos_state = pos_state.clone();
        let suppress_pos_sync = suppress_pos_sync.clone();
        let pos_left_btn = pos_left_btn.clone();
        let pos_center_btn = pos_center_btn.clone();
        let pos_right_btn = pos_right_btn.clone();
        let pos_overlap_btn = pos_overlap_btn.clone();
        let top_spin = top_spin.clone();
        let side_spin = side_spin.clone();
        Rc::new(move || {
            let p = pos_state.get();
            suppress_pos_sync.set(true);
            top_spin.set_value(p.top_px as f64);
            side_spin.set_value(p.side_px as f64);
            side_spin.set_sensitive(p.anchor != TbarAnchor::Center);
            for (btn, active) in [
                (&pos_left_btn, p.anchor == TbarAnchor::Left),
                (&pos_center_btn, p.anchor == TbarAnchor::Center),
                (&pos_right_btn, p.anchor == TbarAnchor::Right),
                (&pos_overlap_btn, p.overlap_panel),
            ] {
                btn.remove_css_class("timer-preset");
                btn.remove_css_class("timer-preset-active");
                btn.add_css_class(if active {
                    "timer-preset-active"
                } else {
                    "timer-preset"
                });
            }
            suppress_pos_sync.set(false);
        })
    };

    for (btn, anchor_val) in [
        (&pos_left_btn, TbarAnchor::Left),
        (&pos_center_btn, TbarAnchor::Center),
        (&pos_right_btn, TbarAnchor::Right),
    ] {
        let pos_state = pos_state.clone();
        let data_dir = data_dir.clone();
        let sync_pos_ui = sync_pos_ui.clone();
        btn.connect_clicked(move |_| {
            let mut p = pos_state.get();
            p.anchor = anchor_val;
            pos_state.set(p);
            set_tbar_position(&data_dir, p);
            sync_pos_ui();
        });
    }

    {
        let pos_state = pos_state.clone();
        let data_dir = data_dir.clone();
        let sync_pos_ui = sync_pos_ui.clone();
        pos_overlap_btn.connect_clicked(move |_| {
            let mut p = pos_state.get();
            p.overlap_panel = !p.overlap_panel;
            pos_state.set(p);
            set_tbar_position(&data_dir, p);
            sync_pos_ui();
        });
    }

    {
        let pos_state = pos_state.clone();
        let data_dir = data_dir.clone();
        let suppress_pos_sync = suppress_pos_sync.clone();
        top_spin.connect_value_changed(move |sb| {
            if suppress_pos_sync.get() {
                return;
            }
            let mut p = pos_state.get();
            p.top_px = sb.value_as_int();
            pos_state.set(p);
            set_tbar_position(&data_dir, p);
        });
    }

    {
        let pos_state = pos_state.clone();
        let data_dir = data_dir.clone();
        let suppress_pos_sync = suppress_pos_sync.clone();
        side_spin.connect_value_changed(move |sb| {
            if suppress_pos_sync.get() {
                return;
            }
            let mut p = pos_state.get();
            p.side_px = sb.value_as_int();
            pos_state.set(p);
            set_tbar_position(&data_dir, p);
        });
    }

    // 5. Compact bottom row: Top Bar + Stop + Start (no Cancel)
    let action_row = GtkBox::new(Orientation::Horizontal, 6);
    action_row.set_margin_top(2);

    let tbar_btn = icon_text_button("ram-timer-symbolic", "Top Bar", 13);
    if is_tbar_enabled(&data_dir) {
        tbar_btn.add_css_class("timer-preset-active");
    } else {
        tbar_btn.add_css_class("timer-preset");
    }

    let spacer = GtkBox::new(Orientation::Horizontal, 0);
    spacer.set_hexpand(true);

    let stop_btn = icon_text_button("ram-stop-symbolic", "Stop", 13);
    stop_btn.add_css_class("danger-btn");

    let start_btn = icon_text_button("ram-play-symbolic", "Start", 13);
    start_btn.add_css_class("timer-preset-active");

    action_row.append(&tbar_btn);
    action_row.append(&spacer);
    action_row.append(&stop_btn);
    action_row.append(&start_btn);

    root.append(&top_row);
    root.append(&wheel_box);
    root.append(&freq_row);
    root.append(&pos_box);
    root.append(&action_row);
    window.set_child(Some(&root));

    sync_pos_ui();

    let init_from_state_fn: Rc<dyn Fn()> = {
        let state = state.clone();
        let data_dir = data_dir.clone();
        let frequent_minutes = frequent_minutes.clone();
        let hour_wheel = hour_wheel.clone();
        let min_wheel = min_wheel.clone();
        let user_edited = user_edited.clone();
        let sync_wheels_and_chips = sync_wheels_and_chips.clone();
        let pos_state = pos_state.clone();
        let sync_pos_ui = sync_pos_ui.clone();
        Rc::new(move || {
            user_edited.set(false);
            pos_state.set(get_tbar_position(&data_dir));
            sync_pos_ui();
            let current_minutes = state
                .borrow()
                .timer
                .duration_minutes
                .clamp(1, 23 * 60 + 59);
            *frequent_minutes.borrow_mut() = get_frequent_timer_presets(&data_dir, 4);
            hour_wheel.value.set(current_minutes / 60);
            min_wheel.value.set(current_minutes % 60);
            sync_wheels_and_chips();
        })
    };

    let refresh_fn: Rc<dyn Fn()> = {
        let state = state.clone();
        let data_dir = data_dir.clone();
        let stop_btn = stop_btn.clone();
        let tbar_btn = tbar_btn.clone();
        let update_preview_and_chips = update_preview_and_chips.clone();
        Rc::new(move || {
            let st = state.borrow();
            stop_btn.set_visible(st.timer.is_running || st.timer.has_started);

            tbar_btn.remove_css_class("timer-preset");
            tbar_btn.remove_css_class("timer-preset-active");
            if is_tbar_enabled(&data_dir) {
                tbar_btn.add_css_class("timer-preset-active");
            } else {
                tbar_btn.add_css_class("timer-preset");
            }
            drop(st);
            update_preview_and_chips();
        })
    };

    {
        let state = state.clone();
        let data_dir = data_dir.clone();
        let window = window.clone();
        let hour_val_shared = hour_val_shared.clone();
        let min_val_shared = min_val_shared.clone();
        start_btn.connect_clicked(move |_| {
            let total_minutes = hour_val_shared.get() * 60 + min_val_shared.get();
            if total_minutes == 0 {
                return;
            }
            record_timer_usage(&data_dir, total_minutes);
            let current_ms = now_ms();
            {
                let mut st = state.borrow_mut();
                st.timer = st
                    .timer
                    .reset_at(Some(total_minutes), current_ms)
                    .start(current_ms);
                let _ = save_state(&data_dir, &st);
                sync_tbar_process(&data_dir, &st.timer);
            }
            window.set_visible(false);
        });
    }

    {
        let state = state.clone();
        let data_dir = data_dir.clone();
        let user_edited = user_edited.clone();
        let refresh = refresh_fn.clone();
        stop_btn.connect_clicked(move |_| {
            user_edited.set(false);
            {
                let mut st = state.borrow_mut();
                st.timer = st.timer.reset(None);
                let _ = save_state(&data_dir, &st);
                sync_tbar_process(&data_dir, &st.timer);
            }
            refresh();
        });
    }

    {
        let state = state.clone();
        let data_dir = data_dir.clone();
        let refresh = refresh_fn.clone();
        tbar_btn.connect_clicked(move |_| {
            let next_enabled = !is_tbar_enabled(&data_dir);
            set_tbar_enabled(&data_dir, next_enabled);
            {
                let st = state.borrow();
                sync_tbar_process(&data_dir, &st.timer);
            }
            refresh();
        });
    }

    {
        let state = state.clone();
        let refresh = refresh_fn.clone();
        let window_weak = window.downgrade();
        gtk4::glib::timeout_add_local(std::time::Duration::from_millis(500), move || {
            let Some(win) = window_weak.upgrade() else {
                return gtk4::glib::ControlFlow::Break;
            };
            if win.is_visible() && state.borrow().timer.is_running {
                refresh();
            }
            gtk4::glib::ControlFlow::Continue
        });
    }

    (init_from_state_fn)();
    (refresh_fn)();

    TimerWindowHandle {
        window,
        refresh_fn,
        init_from_state_fn,
    }
}

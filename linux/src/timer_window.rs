use crate::models::{format_minutes_label, now_ms, HotState, TIMER_PRESETS_MINUTES};
use crate::storage::save_state;
use gtk4::prelude::*;
use gtk4::{
    Align, Application, Box as GtkBox, Button, Label, Orientation, ProgressBar, Window,
};
use std::cell::RefCell;
use std::path::PathBuf;
use std::rc::Rc;

pub struct TimerWindowHandle {
    window: Window,
    refresh_fn: Rc<dyn Fn()>,
}

impl TimerWindowHandle {
    pub fn present(&self) {
        (self.refresh_fn)();
        self.window.present();
    }

    pub fn refresh(&self) {
        if self.window.is_visible() {
            (self.refresh_fn)();
        }
    }
}

pub fn create_timer_window(
    app: &Application,
    state: Rc<RefCell<HotState>>,
    data_dir: PathBuf,
) -> TimerWindowHandle {
    let window = Window::builder()
        .application(app)
        .title("RAM-Notes · Runway Timer")
        .default_width(300)
        .default_height(175)
        .resizable(false)
        .build();
    window.set_hide_on_close(true);

    let root = GtkBox::new(Orientation::Vertical, 10);
    root.add_css_class("timer-window");
    root.set_margin_top(12);
    root.set_margin_bottom(12);
    root.set_margin_start(14);
    root.set_margin_end(14);

    let header = Label::new(Some("RUNWAY TIMER"));
    header.add_css_class("muted-label");
    header.set_halign(Align::Center);

    let digits = Label::new(Some("25:00"));
    digits.add_css_class("timer-digits");
    digits.set_halign(Align::Center);

    let progress = ProgressBar::new();
    progress.set_fraction(1.0);

    let status_label = Label::new(Some("Ready"));
    status_label.add_css_class("muted-label");
    status_label.set_halign(Align::Center);

    let presets_box = GtkBox::new(Orientation::Horizontal, 6);
    presets_box.set_halign(Align::Center);
    let mut preset_buttons: Vec<(u32, Button)> = Vec::new();
    for &mins in TIMER_PRESETS_MINUTES {
        let btn = Button::with_label(&format_minutes_label(mins));
        btn.add_css_class("timer-preset");
        presets_box.append(&btn);
        preset_buttons.push((mins, btn));
    }

    let controls_box = GtkBox::new(Orientation::Horizontal, 8);
    controls_box.set_halign(Align::Center);
    let play_btn = Button::with_label("Start");
    play_btn.add_css_class("pill-btn-active");
    let reset_btn = Button::with_label("Reset");
    reset_btn.add_css_class("pill-btn");
    controls_box.append(&play_btn);
    controls_box.append(&reset_btn);

    root.append(&header);
    root.append(&digits);
    root.append(&progress);
    root.append(&status_label);
    root.append(&presets_box);
    root.append(&controls_box);
    window.set_child(Some(&root));

    let notified_completion = Rc::new(RefCell::new(false));

    let refresh_fn: Rc<dyn Fn()> = {
        let state = state.clone();
        let digits = digits.clone();
        let progress = progress.clone();
        let status_label = status_label.clone();
        let play_btn = play_btn.clone();
        let presets_box = presets_box.clone();
        let preset_buttons = preset_buttons.clone();
        let notified_completion = notified_completion.clone();
        let data_dir = data_dir.clone();

        Rc::new(move || {
            let current_ms = now_ms();
            let mut st = state.borrow_mut();
            let mut changed = false;

            if st.timer.is_running && st.timer.effective_remaining_seconds(current_ms) == 0 {
                st.timer = st.timer.pause(current_ms);
                changed = true;
                if !*notified_completion.borrow() {
                    *notified_completion.borrow_mut() = true;
                    let _ = std::process::Command::new("notify-send")
                        .args(["RAM-Notes", "Runway timer finished!"])
                        .spawn();
                }
            }
            if changed {
                let _ = save_state(&data_dir, &st);
            }

            let timer = &st.timer;
            digits.set_text(&timer.formatted_remaining(current_ms));
            progress.set_fraction(timer.progress(current_ms));

            digits.remove_css_class("timer-digits");
            digits.remove_css_class("timer-digits-amber");
            if timer.is_final_five_minutes(current_ms) {
                digits.add_css_class("timer-digits-amber");
                status_label.set_text("Final 5 minutes · Wrap up");
            } else if timer.is_completed(current_ms) {
                digits.add_css_class("timer-digits-amber");
                status_label.set_text("Completed");
            } else if timer.is_running {
                digits.add_css_class("timer-digits");
                status_label.set_text("Running");
            } else if timer.has_started {
                digits.add_css_class("timer-digits");
                status_label.set_text("Paused");
            } else {
                digits.add_css_class("timer-digits");
                status_label.set_text("Ready");
            }

            play_btn.set_label(if timer.is_running { "Pause" } else { "Start" });
            presets_box.set_visible(!timer.is_running);

            for (mins, btn) in &preset_buttons {
                btn.remove_css_class("timer-preset");
                btn.remove_css_class("timer-preset-active");
                if timer.duration_minutes == *mins {
                    btn.add_css_class("timer-preset-active");
                } else {
                    btn.add_css_class("timer-preset");
                }
            }
        })
    };

    for (mins, btn) in &preset_buttons {
        let state = state.clone();
        let data_dir = data_dir.clone();
        let refresh = refresh_fn.clone();
        let notified = notified_completion.clone();
        let m = *mins;
        btn.connect_clicked(move |_| {
            {
                let mut st = state.borrow_mut();
                st.timer = st.timer.reset(Some(m));
                let _ = save_state(&data_dir, &st);
            }
            *notified.borrow_mut() = false;
            refresh();
        });
    }

    {
        let state = state.clone();
        let data_dir = data_dir.clone();
        let refresh = refresh_fn.clone();
        let notified = notified_completion.clone();
        play_btn.connect_clicked(move |_| {
            let current_ms = now_ms();
            {
                let mut st = state.borrow_mut();
                if st.timer.is_running {
                    st.timer = st.timer.pause(current_ms);
                } else {
                    *notified.borrow_mut() = false;
                    st.timer = st.timer.start(current_ms);
                }
                let _ = save_state(&data_dir, &st);
            }
            refresh();
        });
    }

    {
        let state = state.clone();
        let data_dir = data_dir.clone();
        let refresh = refresh_fn.clone();
        let notified = notified_completion.clone();
        reset_btn.connect_clicked(move |_| {
            {
                let mut st = state.borrow_mut();
                st.timer = st.timer.reset(None);
                let _ = save_state(&data_dir, &st);
            }
            *notified.borrow_mut() = false;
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

    TimerWindowHandle { window, refresh_fn }
}

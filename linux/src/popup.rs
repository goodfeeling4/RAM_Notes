use gtk4::prelude::*;
use gtk4::{Align, Box as GtkBox, EventControllerKey, GestureClick, Label, Orientation, Overlay};
use std::cell::{Cell, RefCell};
use std::rc::Rc;
use std::time::Duration;

const CARD_MARGIN: i32 = 20;

struct PopupEntry {
    id: u64,
    scrim: GtkBox,
    card: GtkBox,
    hint_lbl: Label,
    is_dirty: Rc<dyn Fn() -> bool>,
    dirty_message: String,
    on_close: Option<Rc<dyn Fn()>>,
    on_escape: Rc<RefCell<Option<Rc<dyn Fn() -> bool>>>>,
    shake_gen: Rc<Cell<u64>>,
}

#[derive(Clone)]
pub struct PopupHandle {
    id: u64,
    overlay: Overlay,
    stack: Rc<RefCell<Vec<PopupEntry>>>,
}

impl PopupHandle {
    pub fn close(&self) {
        close_popup_by_id(&self.overlay, &self.stack, self.id);
    }

    pub fn set_on_escape(&self, cb: Rc<dyn Fn() -> bool>) {
        if let Some(entry) = self.stack.borrow().iter().find(|e| e.id == self.id) {
            *entry.on_escape.borrow_mut() = Some(cb);
        }
    }

    #[allow(dead_code)]
    pub fn is_open(&self) -> bool {
        self.stack.borrow().iter().any(|e| e.id == self.id)
    }
}

#[derive(Clone)]
pub struct PopupHost {
    overlay: Overlay,
    stack: Rc<RefCell<Vec<PopupEntry>>>,
    next_id: Rc<Cell<u64>>,
}

impl PopupHost {
    pub fn new(
        base_child: &impl IsA<gtk4::Widget>,
        key_target: &impl IsA<gtk4::Widget>,
    ) -> Self {
        let overlay = Overlay::new();
        overlay.set_child(Some(base_child));

        let stack: Rc<RefCell<Vec<PopupEntry>>> = Rc::new(RefCell::new(Vec::new()));
        let key_ctrl = EventControllerKey::new();
        key_ctrl.set_propagation_phase(gtk4::PropagationPhase::Capture);
        {
            let overlay_c = overlay.clone();
            let stack_c = stack.clone();
            key_ctrl.connect_key_pressed(move |_, key, _, _| {
                if key == gtk4::gdk::Key::Escape && !stack_c.borrow().is_empty() {
                    let on_esc = stack_c
                        .borrow()
                        .last()
                        .and_then(|e| e.on_escape.borrow().clone());
                    if let Some(cb) = on_esc {
                        if cb() {
                            return gtk4::glib::Propagation::Stop;
                        }
                    }
                    try_dismiss_top(&overlay_c, &stack_c);
                    return gtk4::glib::Propagation::Stop;
                }
                gtk4::glib::Propagation::Proceed
            });
        }
        key_target.add_controller(key_ctrl);

        Self {
            overlay,
            stack,
            next_id: Rc::new(Cell::new(1)),
        }
    }

    pub fn widget(&self) -> &Overlay {
        &self.overlay
    }

    pub fn has_open_popup(&self) -> bool {
        !self.stack.borrow().is_empty()
    }

    pub fn max_popup_content_height(&self, reserved_chrome_px: i32) -> i32 {
        let host_h = self.overlay.height();
        if host_h > 0 {
            (host_h - CARD_MARGIN * 2 - reserved_chrome_px).max(360)
        } else {
            720
        }
    }

    pub fn open_popup(
        &self,
        content: &impl IsA<gtk4::Widget>,
        width: i32,
        is_dirty: Rc<dyn Fn() -> bool>,
        dirty_message: impl Into<String>,
        on_close: Option<Rc<dyn Fn()>>,
    ) -> PopupHandle {
        let id = self.next_id.get();
        self.next_id.set(id + 1);

        let scrim = GtkBox::new(Orientation::Vertical, 0);
        scrim.set_hexpand(true);
        scrim.set_vexpand(true);
        scrim.set_halign(Align::Fill);
        scrim.set_valign(Align::Fill);
        scrim.add_css_class("popup-scrim");

        let card = GtkBox::new(Orientation::Vertical, 0);
        card.set_halign(Align::Center);
        card.set_valign(Align::Center);
        card.set_hexpand(true);
        card.set_vexpand(true);
        card.set_size_request(width, -1);
        card.set_margin_top(CARD_MARGIN);
        card.set_margin_bottom(CARD_MARGIN);
        card.set_margin_start(CARD_MARGIN);
        card.set_margin_end(CARD_MARGIN);
        card.set_overflow(gtk4::Overflow::Hidden);
        card.add_css_class("popup-card");

        let hint_lbl = Label::new(None);
        hint_lbl.add_css_class("popup-unsaved-hint");
        hint_lbl.set_visible(false);
        hint_lbl.set_wrap(true);
        hint_lbl.set_wrap_mode(gtk4::pango::WrapMode::WordChar);
        hint_lbl.set_xalign(0.0);
        hint_lbl.set_margin_start(16);
        hint_lbl.set_margin_end(16);
        hint_lbl.set_margin_bottom(12);

        card.append(content);
        card.append(&hint_lbl);
        scrim.append(&card);

        let shake_gen = Rc::new(Cell::new(0u64));

        // Clicking on the dimmed scrim outside the card closes only when unchanged;
        // when dirty, it keeps the popup open and nudges the user to Save or Cancel.
        {
            let overlay_c = self.overlay.clone();
            let stack_c = self.stack.clone();
            let scrim_c = scrim.clone();
            let card_c = card.clone();
            let click = GestureClick::new();
            click.set_button(0);
            click.connect_pressed(move |gesture, _, x, y| {
                if let Some(bounds) = card_c.compute_bounds(&scrim_c) {
                    if bounds.contains_point(&gtk4::graphene::Point::new(x as f32, y as f32)) {
                        gesture.set_state(gtk4::EventSequenceState::Denied);
                        return;
                    }
                }
                let is_top = stack_c.borrow().last().map(|e| e.id) == Some(id);
                if is_top {
                    gesture.set_state(gtk4::EventSequenceState::Claimed);
                    try_dismiss_top(&overlay_c, &stack_c);
                }
            });
            scrim.add_controller(click);
        }

        self.stack.borrow_mut().push(PopupEntry {
            id,
            scrim: scrim.clone(),
            card,
            hint_lbl,
            is_dirty,
            dirty_message: dirty_message.into(),
            on_close,
            on_escape: Rc::new(RefCell::new(None)),
            shake_gen,
        });
        self.overlay.add_overlay(&scrim);

        PopupHandle {
            id,
            overlay: self.overlay.clone(),
            stack: self.stack.clone(),
        }
    }
}

fn close_popup_by_id(overlay: &Overlay, stack: &Rc<RefCell<Vec<PopupEntry>>>, id: u64) {
    let removed = {
        let mut guard = stack.borrow_mut();
        if let Some(pos) = guard.iter().position(|e| e.id == id) {
            Some(guard.remove(pos))
        } else {
            None
        }
    };
    if let Some(entry) = removed {
        overlay.remove_overlay(&entry.scrim);
        if let Some(on_close) = entry.on_close {
            on_close();
        }
    }
}

fn try_dismiss_top(overlay: &Overlay, stack: &Rc<RefCell<Vec<PopupEntry>>>) {
    let top_info = {
        let guard = stack.borrow();
        guard.last().map(|e| {
            (
                e.id,
                e.is_dirty.clone(),
                e.card.clone(),
                e.hint_lbl.clone(),
                e.dirty_message.clone(),
                e.shake_gen.clone(),
            )
        })
    };

    let Some((id, is_dirty, card, hint_lbl, dirty_message, shake_gen)) = top_info else {
        return;
    };

    if is_dirty() {
        nudge_popup(&card, &hint_lbl, &dirty_message, &shake_gen);
    } else {
        close_popup_by_id(overlay, stack, id);
    }
}

fn nudge_popup(card: &GtkBox, hint_lbl: &Label, message: &str, shake_gen: &Rc<Cell<u64>>) {
    if !message.is_empty() {
        hint_lbl.set_text(message);
        hint_lbl.set_visible(true);
    }
    card.add_css_class("popup-card-dirty-nudge");

    let gen = shake_gen.get().wrapping_add(1);
    shake_gen.set(gen);

    const OFFSETS: &[i32] = &[-10, 10, -7, 7, -3, 3, 0];
    let step = Rc::new(Cell::new(0usize));
    let card_c = card.clone();
    let gen_cell = shake_gen.clone();

    gtk4::glib::timeout_add_local(Duration::from_millis(32), move || {
        if gen_cell.get() != gen {
            return gtk4::glib::ControlFlow::Break;
        }
        let idx = step.get();
        if let Some(&dx) = OFFSETS.get(idx) {
            card_c.set_margin_start(CARD_MARGIN + dx);
            card_c.set_margin_end(CARD_MARGIN - dx);
            step.set(idx + 1);
            gtk4::glib::ControlFlow::Continue
        } else {
            card_c.set_margin_start(CARD_MARGIN);
            card_c.set_margin_end(CARD_MARGIN);
            gtk4::glib::ControlFlow::Break
        }
    });
}

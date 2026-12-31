use crate::models::{ThemePreference, URGENT_B, URGENT_G, URGENT_R};
use std::fmt::Write;

pub fn build_css(theme: ThemePreference) -> String {
    let (
        bg,
        card_bg,
        surface_alt,
        border,
        text,
        muted,
        accent,
        accent_soft,
        teal,
        amber,
        danger,
        danger_soft,
        danger_border,
    ) = match theme {
        ThemePreference::Paper => (
            "#F5F6F8",
            "#FFFFFF",
            "#E9EEF5",
            "#CBD5E1",
            "#0F172A",
            "#475569",
            "#2563EB",
            "#DBEAFE",
            "#0D9488",
            "#D97706",
            "#334155",
            "rgba(71, 85, 105, 0.12)",
            "rgba(71, 85, 105, 0.35)",
        ),
        ThemePreference::Ink => (
            "#0B1220",
            "#111B2E",
            "#1E293B",
            "#2B3B55",
            "#F8FAFC",
            "#94A3B8",
            "#3B82F6",
            "#1E3A5F",
            "#2DD4BF",
            "#F59E0B",
            "#CBD5E1",
            "rgba(148, 163, 184, 0.14)",
            "rgba(148, 163, 184, 0.38)",
        ),
    };

    let (main_input_bg, main_input_border, subtask_input_bg, subtask_input_border) = match theme {
        ThemePreference::Paper => ("#EFF6FF", "#93C5FD", "#ECFDF5", "#6EE7B7"),
        ThemePreference::Ink => ("#172554", "#3B82F6", "#064E3B", "#10B981"),
    };

    let (
        unlinked_bucket_bg,
        unlinked_bucket_border,
        unlinked_item_bg,
        unlinked_item_border,
        unlinked_badge_bg,
        unlinked_badge_fg,
    ) = match theme {
        ThemePreference::Paper => ("#F3EEFF", "#C4B5FD", "#FFFFFF", "#DDD6FE", "#EDE9FE", "#6D28D9"),
        ThemePreference::Ink => ("#1A1630", "#4C3F78", "#231E40", "#3E3363", "#2E2452", "#C4B5FD"),
    };

    let (restore_fg, restore_soft, restore_border) = match theme {
        ThemePreference::Paper => (
            "#047857",
            "rgba(16, 185, 129, 0.14)",
            "rgba(5, 150, 105, 0.42)",
        ),
        ThemePreference::Ink => (
            "#34D399",
            "rgba(52, 211, 153, 0.16)",
            "rgba(52, 211, 153, 0.45)",
        ),
    };

    let important_text = match theme {
        ThemePreference::Paper => "#B91C1C",
        ThemePreference::Ink => "#FCA5A5",
    };

    let bucket_bg = match theme {
        ThemePreference::Paper => "#E2E8F0",
        ThemePreference::Ink => "#111B2E",
    };

    let mut css = format!(
        r#"
window, .app-root {{
    background-color: {bg};
    color: {text};
}}

.header-bar {{
    background-color: {card_bg};
    border-bottom: 1px solid {border};
    padding: 8px 14px;
}}

.app-title {{
    font-size: 16px;
    font-weight: 800;
    color: {text};
}}

.muted-label {{
    color: {muted};
    font-size: 12px;
}}

button {{
    outline-style: none;
    box-shadow: none;
    transition: background-color 120ms ease, border-color 120ms ease, color 120ms ease;
}}

button.pill-btn {{
    background-color: {surface_alt};
    background-image: none;
    color: {text};
    border: 1px solid {border};
    border-radius: 10px;
    padding: 4px 12px;
    min-height: 30px;
    min-width: 0;
    font-size: 12px;
    font-weight: 700;
}}

button.pill-btn label,
button.pill-btn image {{
    color: {text};
}}

button.pill-btn:hover {{
    border-color: {accent};
    background-color: {accent_soft};
}}

button.pill-btn-active {{
    background-color: {accent};
    background-image: none;
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 10px;
    padding: 4px 12px;
    min-height: 30px;
    min-width: 0;
    font-size: 12px;
    font-weight: 700;
}}

button.pill-btn-active label,
button.pill-btn-active image {{
    color: #FFFFFF;
}}

button.header-icon-btn {{
    background-color: {surface_alt};
    background-image: none;
    color: {text};
    border: 1px solid {border};
    border-radius: 10px;
    padding: 0;
    min-width: 36px;
    min-height: 36px;
}}

button.header-icon-btn image,
button.header-icon-btn label {{
    color: {text};
}}

button.header-icon-btn:hover {{
    border-color: {accent};
    background-color: {accent_soft};
}}

button.header-icon-btn-active {{
    background-color: {accent};
    background-image: none;
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 10px;
    padding: 0;
    min-width: 36px;
    min-height: 36px;
}}

button.header-icon-btn-active image,
button.header-icon-btn-active label {{
    color: #FFFFFF;
}}

button.header-danger-btn {{
    background-color: {danger_soft};
    background-image: none;
    color: {danger};
    border: 1px solid {danger_border};
    border-radius: 10px;
    padding: 0;
    min-width: 36px;
    min-height: 36px;
}}

button.header-danger-btn image,
button.header-danger-btn label {{
    color: {danger};
}}

button.header-danger-btn:hover {{
    background-color: #475569;
    border-color: #475569;
    color: #FFFFFF;
}}

button.header-danger-btn:hover image,
button.header-danger-btn:hover label {{
    color: #FFFFFF;
}}

button.bucket-icon-btn {{
    background-color: {surface_alt};
    background-image: none;
    color: {text};
    border: 1px solid {border};
    border-radius: 8px;
    padding: 0;
    min-width: 32px;
    min-height: 32px;
}}

button.bucket-icon-btn image,
button.bucket-icon-btn label {{
    color: {text};
}}

button.bucket-icon-btn:hover {{
    border-color: {accent};
    background-color: {accent_soft};
}}

button.bucket-danger-btn {{
    background-color: {surface_alt};
    background-image: none;
    color: {muted};
    border: 1px solid {border};
    border-radius: 8px;
    padding: 0;
    min-width: 32px;
    min-height: 32px;
}}

button.bucket-danger-btn image,
button.bucket-danger-btn label {{
    color: {muted};
}}

button.bucket-danger-btn:hover {{
    background-color: {danger_soft};
    border-color: {danger_border};
    color: {danger};
}}

button.bucket-danger-btn:hover image,
button.bucket-danger-btn:hover label {{
    color: {danger};
}}

.icon-btn {{
    background-color: transparent;
    background-image: none;
    color: {muted};
    border: 1px solid transparent;
    border-radius: 8px;
    padding: 0;
    min-width: 26px;
    min-height: 26px;
}}

.icon-btn image,
.icon-btn label {{
    color: {muted};
}}

.icon-btn:hover {{
    background-color: {surface_alt};
    border-color: {border};
    color: {text};
}}

.icon-btn:hover image,
.icon-btn:hover label {{
    color: {text};
}}

.pin-btn-active {{
    background-color: {accent_soft};
    background-image: none;
    color: {accent};
    border: 1px solid {accent};
    border-radius: 8px;
    padding: 0;
    min-width: 26px;
    min-height: 26px;
}}

.pin-btn-active image,
.pin-btn-active label {{
    color: {accent};
}}

button.restore-icon-btn {{
    background-color: {restore_soft};
    background-image: none;
    color: {restore_fg};
    border: 1px solid {restore_border};
    border-radius: 8px;
    padding: 0;
    min-width: 26px;
    min-height: 26px;
}}

button.restore-icon-btn image,
button.restore-icon-btn label {{
    color: {restore_fg};
}}

button.restore-icon-btn:hover {{
    background-color: #059669;
    border-color: #059669;
    color: #FFFFFF;
}}

button.restore-icon-btn:hover image,
button.restore-icon-btn:hover label {{
    color: #FFFFFF;
}}

button.danger-icon-btn {{
    background-color: {danger_soft};
    background-image: none;
    color: {danger};
    border: 1px solid {danger_border};
    border-radius: 8px;
    padding: 0;
    min-width: 26px;
    min-height: 26px;
}}

button.danger-icon-btn image,
button.danger-icon-btn label {{
    color: {danger};
}}

button.danger-icon-btn:hover {{
    background-color: #475569;
    border-color: #475569;
    color: #FFFFFF;
}}

button.danger-icon-btn:hover image,
button.danger-icon-btn:hover label {{
    color: #FFFFFF;
}}

.bucket-card {{
    background-color: {bucket_bg};
    border: 1px solid {border};
    border-radius: 14px;
    padding: 10px;
}}

.bucket-card-focused {{
    border: 1.5px solid {accent};
}}

.bucket-card-dragging {{
    opacity: 0.48;
    border-color: {accent};
}}

.bucket-drop-left {{
    border-color: {accent};
    box-shadow: inset 4px 0 0 0 {accent};
}}

.bucket-drop-right {{
    border-color: {accent};
    box-shadow: inset -4px 0 0 0 {accent};
}}

.bucket-drag-handle {{
    background-color: {surface_alt};
    color: {muted};
    border: 1px solid {border};
    border-radius: 8px;
    min-width: 32px;
    min-height: 32px;
}}

.bucket-drag-handle image {{
    color: {muted};
}}

.bucket-drag-handle:hover {{
    border-color: {accent};
    background-color: {accent_soft};
    color: {text};
}}

.bucket-drag-handle:hover image {{
    color: {text};
}}

.bucket-title-entry {{
    background-color: transparent;
    color: {text};
    border: 1px solid transparent;
    border-radius: 8px;
    font-size: 15px;
    font-weight: 700;
    padding: 4px 8px;
}}

.bucket-title-entry:focus {{
    background-color: {surface_alt};
    border-color: {accent};
}}

.task-card {{
    border-radius: 11px;
    padding: 9px 11px;
    transition: background-color 150ms ease;
}}

label.important-text {{
    color: {important_text};
    font-weight: 700;
}}

.task-title {{
    font-size: 14px;
    font-weight: 700;
}}

.task-meta {{
    font-size: 11px;
    font-weight: 600;
}}

.task-desc {{
    font-size: 12px;
    margin-top: 4px;
}}

.time-badge {{
    background-color: rgba(128, 128, 128, 0.16);
    border-radius: 999px;
    padding: 2px 8px;
    font-size: 11px;
    font-weight: 700;
}}

.subtask-row {{
    padding: 2px 0;
}}

.subtask-done {{
    opacity: 0.45;
}}

.timer-window {{
    background-color: {card_bg};
    color: {text};
    padding: 14px;
}}

.timer-digits {{
    font-size: 32px;
    font-weight: 800;
    font-variant-numeric: tabular-nums;
    color: {teal};
}}

.timer-digits-amber {{
    font-size: 32px;
    font-weight: 800;
    font-variant-numeric: tabular-nums;
    color: {amber};
}}

button.timer-preset {{
    background-color: {surface_alt};
    background-image: none;
    color: {text};
    border: 1px solid {border};
    border-radius: 10px;
    padding: 4px 10px;
    min-height: 28px;
    min-width: 0;
    font-size: 12px;
    font-weight: 700;
}}

button.timer-preset label,
button.timer-preset image {{
    color: {text};
}}

button.timer-preset:hover {{
    border-color: {accent};
}}

button.timer-preset-active {{
    background-color: {accent};
    background-image: none;
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 10px;
    padding: 4px 10px;
    min-height: 28px;
    min-width: 0;
    font-size: 12px;
    font-weight: 700;
}}

button.timer-preset-active label,
button.timer-preset-active image {{
    color: #FFFFFF;
}}

.timer-setter-title {{
    font-size: 17px;
    font-weight: 700;
    color: {text};
}}

.timer-setter-preview {{
    background-color: {accent_soft};
    color: {accent};
    border: 1px solid {accent};
    border-radius: 10px;
    padding: 3px 10px;
    font-size: 12px;
    font-weight: 700;
}}

.wheel-box {{
    background-color: {surface_alt};
    border: 1px solid {border};
    border-radius: 12px;
    padding: 8px 16px;
}}

.wheel-row-dim {{
    background: transparent;
    border: none;
    box-shadow: none;
    color: {muted};
    font-size: 15px;
    font-weight: 500;
    font-variant-numeric: tabular-nums;
    padding: 2px 14px;
    min-height: 24px;
}}

.wheel-row-dim:hover {{
    color: {text};
}}

.wheel-row-active {{
    background-color: {card_bg};
    border: 1px solid {border};
    border-radius: 8px;
    box-shadow: none;
    color: {text};
    font-size: 22px;
    font-weight: 800;
    font-variant-numeric: tabular-nums;
    padding: 4px 14px;
    min-height: 32px;
}}

.wheel-colon {{
    font-size: 22px;
    font-weight: 800;
    color: {muted};
    padding: 0 6px;
}}

.wheel-unit {{
    font-size: 10px;
    font-weight: 700;
    color: {muted};
    letter-spacing: 0.5px;
}}

.history-banner {{
    background-color: {surface_alt};
    border: 1px solid {border};
    border-radius: 10px;
    padding: 8px 12px;
}}

.unlinked-md-bucket-card {{
    background-color: {unlinked_bucket_bg};
    border: 1px solid {unlinked_bucket_border};
    border-radius: 14px;
    padding: 10px 12px;
}}

.unlinked-md-bucket-title {{
    color: {text};
    font-size: 15px;
    font-weight: 800;
}}

.unlinked-md-badge {{
    background-color: {unlinked_badge_bg};
    color: {unlinked_badge_fg};
    border: 1px solid {unlinked_bucket_border};
    border-radius: 999px;
    padding: 2px 8px;
    font-size: 11px;
    font-weight: 700;
}}

.unlinked-md-item-card {{
    background-color: {unlinked_item_bg};
    border: 1px solid {unlinked_item_border};
    border-radius: 11px;
    padding: 9px 11px;
}}

button.danger-btn {{
    background-color: {danger_soft};
    background-image: none;
    color: {danger};
    border: 1px solid {danger_border};
    border-radius: 10px;
    padding: 4px 12px;
    min-height: 30px;
    min-width: 0;
    font-size: 12px;
    font-weight: 700;
}}

button.danger-btn label,
button.danger-btn image {{
    color: {danger};
}}

button.danger-btn:hover {{
    background-color: #475569;
    border-color: #475569;
    color: #FFFFFF;
}}

button.danger-btn:hover label,
button.danger-btn:hover image {{
    color: #FFFFFF;
}}

button.overdue-pill-btn {{
    background-color: {danger_soft};
    background-image: none;
    color: {danger};
    border: 1px solid {danger_border};
    border-radius: 999px;
    padding: 4px 10px;
    min-height: 30px;
    min-width: 30px;
    font-size: 12px;
    font-weight: 700;
}}

button.overdue-pill-btn label {{
    color: {accent};
}}

button.overdue-pill-btn image {{
    color: {danger};
}}

button.overdue-pill-btn:hover {{
    background-color: #475569;
    border-color: #475569;
    color: #FFFFFF;
}}

button.overdue-pill-btn:hover label,
button.overdue-pill-btn:hover image {{
    color: #FFFFFF;
}}

button.overdue-pill-btn-muted {{
    background-color: {surface_alt};
    background-image: none;
    color: {muted};
    border: 1px solid {border};
    border-radius: 999px;
    padding: 0;
    min-height: 30px;
    min-width: 30px;
}}

button.overdue-pill-btn-muted image {{
    color: {muted};
}}

button.overdue-pill-btn-muted:hover {{
    border-color: {accent};
    background-color: {accent_soft};
}}

button.overdue-pill-btn-muted:hover image {{
    color: {text};
}}

.overdue-badge-pill {{
    background-color: {danger_soft};
    color: {danger};
    border: 1px solid {danger_border};
    border-radius: 999px;
    padding: 3px 10px;
    font-size: 12px;
    font-weight: 700;
}}

entry.main-task-input {{
    background-color: {main_input_bg};
    background-image: none;
    color: {text};
    border: 1px solid {main_input_border};
    border-radius: 10px;
    padding: 8px 10px;
}}

entry.subtask-input {{
    background-color: {subtask_input_bg};
    background-image: none;
    color: {text};
    border: 1px solid {subtask_input_border};
    border-radius: 10px;
    padding: 6px 10px;
}}

.md-btn {{
    background-color: {surface_alt};
    background-image: none;
    color: {muted};
    border: 1px solid {border};
    border-radius: 8px;
    padding: 0;
    min-height: 26px;
    min-width: 26px;
}}

.md-btn label,
.md-btn image {{
    color: {muted};
}}

.md-btn:hover {{
    border-color: {accent};
    background-color: {accent_soft};
    color: {text};
}}

.md-btn:hover label,
.md-btn:hover image {{
    color: {text};
}}

.md-btn-linked {{
    background-color: {accent};
    background-image: none;
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 8px;
    padding: 0;
    min-height: 26px;
    min-width: 26px;
}}

.md-btn-linked label,
.md-btn-linked image {{
    color: #FFFFFF;
}}

.md-file-pill {{
    background-color: {accent};
    color: #FFFFFF;
    border-radius: 7px;
    padding: 3px 8px;
    font-size: 10px;
    font-weight: 800;
    letter-spacing: 0.4px;
}}

.md-filename-entry {{
    background-color: {surface_alt};
    color: {text};
    border: 1px solid {border};
    border-radius: 9px;
    padding: 4px 10px;
    min-height: 28px;
    font-size: 13px;
    font-weight: 700;
}}

.md-segmented {{
    background-color: {surface_alt};
    border: 1px solid {border};
    border-radius: 10px;
    padding: 3px;
}}

.md-seg-btn {{
    background-color: transparent;
    background-image: none;
    color: {muted};
    border: 1px solid transparent;
    border-radius: 7px;
    padding: 0;
    min-height: 32px;
    min-width: 32px;
}}

.md-seg-btn label,
.md-seg-btn image {{
    color: {muted};
}}

.md-seg-btn:hover,
.md-seg-btn:hover label,
.md-seg-btn:hover image {{
    color: {text};
}}

.md-seg-btn-active {{
    background-color: {accent};
    background-image: none;
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 7px;
    padding: 0;
    min-height: 32px;
    min-width: 32px;
}}

.md-seg-btn-active label,
.md-seg-btn-active image {{
    color: #FFFFFF;
}}

button.md-top-btn {{
    background-color: {surface_alt};
    background-image: none;
    color: {text};
    border: 1px solid {border};
    border-radius: 9px;
    padding: 0;
    min-height: 34px;
    min-width: 34px;
}}

button.md-top-btn label,
button.md-top-btn image {{
    color: {text};
}}

button.md-top-btn:hover {{
    border-color: {accent};
    background-color: {accent_soft};
}}

button.md-top-btn-active {{
    background-color: {accent};
    background-image: none;
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 9px;
    padding: 0;
    min-height: 34px;
    min-width: 34px;
}}

button.md-top-btn-active label,
button.md-top-btn-active image {{
    color: #FFFFFF;
}}

button.md-save-btn {{
    background-color: {accent};
    background-image: none;
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 9px;
    padding: 0;
    min-height: 34px;
    min-width: 34px;
}}

button.md-save-btn label,
button.md-save-btn image {{
    color: #FFFFFF;
}}

button.md-danger-btn {{
    background-color: {danger_soft};
    background-image: none;
    color: {danger};
    border: 1px solid {danger_border};
    border-radius: 9px;
    padding: 0;
    min-height: 34px;
    min-width: 34px;
}}

button.md-danger-btn label,
button.md-danger-btn image {{
    color: {danger};
}}

button.md-danger-btn:hover {{
    background-color: #475569;
    border-color: #475569;
    color: #FFFFFF;
}}

button.md-danger-btn:hover label,
button.md-danger-btn:hover image {{
    color: #FFFFFF;
}}

.md-toolbar {{
    background-color: {surface_alt};
    border-bottom: 1px solid {border};
    padding: 5px 10px;
}}

.md-tool-btn {{
    background-color: {card_bg};
    background-image: none;
    color: {text};
    border: 1px solid {border};
    border-radius: 7px;
    padding: 0;
    min-height: 30px;
    min-width: 30px;
}}

.md-tool-btn label,
.md-tool-btn image {{
    color: {text};
}}

.md-tool-btn:hover {{
    border-color: {accent};
    background-color: {accent_soft};
}}

.md-find-bar {{
    background-color: {surface_alt};
    border-bottom: 1px solid {border};
    padding: 6px 12px;
}}

.md-outline-pane {{
    background-color: {card_bg};
    border-right: 1px solid {border};
}}

.md-outline-item {{
    background: transparent;
    border: none;
    border-radius: 6px;
    padding: 4px 8px;
    font-size: 12px;
    color: {text};
}}

.md-outline-item:hover {{
    background-color: {surface_alt};
}}

.md-editor-view {{
    background-color: {card_bg};
    color: {text};
    font-size: 13.5px;
}}

.md-preview-canvas {{
    background-color: {bg};
}}

.md-preview-text,
.md-preview-text text {{
    background-color: transparent;
    color: {text};
    font-size: 13.5px;
}}

.md-blockquote {{
    border-left: 4px solid {accent};
    background-color: {surface_alt};
    border-radius: 0 8px 8px 0;
    padding: 8px 12px;
}}

.md-callout-note {{
    border-left-color: #2563EB;
}}

.md-callout-tip {{
    border-left-color: #16A34A;
}}

.md-callout-important {{
    border-left-color: #9333EA;
}}

.md-callout-warning {{
    border-left-color: #D97706;
}}

.md-callout-caution {{
    border-left-color: #64748B;
}}

.md-callout-title {{
    font-size: 11px;
    font-weight: 800;
    letter-spacing: 0.6px;
    color: {accent};
}}

.md-code-block {{
    background-color: {card_bg};
    border: 1px solid {border};
    border-radius: 10px;
}}

.md-code-header {{
    background-color: {surface_alt};
    border-bottom: 1px solid {border};
    border-radius: 10px 10px 0 0;
    padding: 4px 10px;
}}

.md-code-body,
.md-code-body text {{
    background-color: {card_bg};
    color: {text};
    font-size: 12.5px;
}}

.md-badge-label {{
    font-size: 11px;
    font-weight: 700;
    color: {muted};
}}

.md-list-marker {{
    font-weight: 700;
    color: {accent};
}}

.md-table {{
    border: 1px solid {border};
    border-radius: 8px;
}}

.md-table-head-cell {{
    background-color: {surface_alt};
    border: 1px solid {border};
    padding: 6px 10px;
}}

.md-table-cell {{
    background-color: {card_bg};
    border: 1px solid {border};
    padding: 5px 10px;
}}

.md-table-cell-alt {{
    background-color: {surface_alt};
    border: 1px solid {border};
    padding: 5px 10px;
}}

.md-frontmatter-card {{
    background-color: {surface_alt};
    border: 1px solid {border};
    border-radius: 10px;
    padding: 8px 12px;
}}

.md-math-block {{
    background-color: {card_bg};
    border: 1px solid {border};
    border-radius: 8px;
    padding: 10px 14px;
}}

.md-math-text {{
    font-family: monospace;
    font-size: 14px;
    font-weight: 600;
    color: {text};
}}

.md-status-bar {{
    background-color: {card_bg};
    border-top: 1px solid {border};
    padding: 4px 14px;
}}
"#
    );

    for level in 0..=10u8 {
        let fill_alpha = (level as f32) / 10.0;
        let border_css = match theme {
            ThemePreference::Paper => {
                let b_alpha = 0.12 + fill_alpha * 0.14;
                format!("rgba(15, 23, 42, {b_alpha:.2})")
            }
            ThemePreference::Ink => {
                let b_alpha = 0.20 + fill_alpha * 0.80;
                format!("rgba({URGENT_R}, {URGENT_G}, {URGENT_B}, {b_alpha:.2})")
            }
        };
        let _ = writeln!(
            css,
            ".deadline-level-{level} {{\n  background-color: rgba({URGENT_R}, {URGENT_G}, {URGENT_B}, {fill_alpha:.2});\n  border: 1px solid {border_css};\n}}"
        );
    }

    css.push_str(
        r#"
.deadline-dark-text,
.deadline-dark-text label,
.deadline-dark-text button,
.deadline-dark-text button image,
.deadline-dark-text checkbutton {
    color: #0F172A;
}

.deadline-dark-text label.important-text {
    color: #B91C1C;
}

.deadline-dark-text .task-meta,
.deadline-dark-text .task-desc {
    color: #475569;
}

.deadline-dark-text .time-badge {
    background-color: rgba(15, 23, 42, 0.10);
    color: #0F172A;
}

.deadline-dark-text .icon-btn,
.deadline-dark-text .icon-btn image,
.deadline-dark-text .icon-btn label {
    color: #334155;
}

.deadline-dark-text .icon-btn:hover {
    background-color: rgba(15, 23, 42, 0.08);
    border-color: rgba(15, 23, 42, 0.28);
    color: #0F172A;
}

.deadline-dark-text .icon-btn:hover image,
.deadline-dark-text .icon-btn:hover label {
    color: #0F172A;
}

.deadline-dark-text .pin-btn-active {
    background-color: #DBEAFE;
    border-color: #2563EB;
    color: #2563EB;
}

.deadline-dark-text .pin-btn-active image,
.deadline-dark-text .pin-btn-active label {
    color: #2563EB;
}

.deadline-dark-text .md-btn {
    background-color: rgba(37, 99, 235, 0.08);
    border-color: rgba(37, 99, 235, 0.35);
    color: #2563EB;
}

.deadline-dark-text .md-btn label,
.deadline-dark-text .md-btn image {
    color: #2563EB;
}

.deadline-dark-text .md-btn:hover {
    background-color: #DBEAFE;
    border-color: #2563EB;
    color: #1D4ED8;
}

.deadline-dark-text .md-btn:hover label,
.deadline-dark-text .md-btn:hover image {
    color: #1D4ED8;
}

.deadline-dark-text .md-btn-linked {
    background-color: #2563EB;
    border-color: #2563EB;
    color: #FFFFFF;
}

.deadline-dark-text .md-btn-linked label,
.deadline-dark-text .md-btn-linked image {
    color: #FFFFFF;
}

.deadline-dark-text button.restore-icon-btn {
    background-color: rgba(16, 185, 129, 0.14);
    border-color: rgba(5, 150, 105, 0.42);
    color: #047857;
}

.deadline-dark-text button.restore-icon-btn image,
.deadline-dark-text button.restore-icon-btn label {
    color: #047857;
}

.deadline-dark-text button.restore-icon-btn:hover {
    background-color: #059669;
    border-color: #059669;
    color: #FFFFFF;
}

.deadline-dark-text button.restore-icon-btn:hover image,
.deadline-dark-text button.restore-icon-btn:hover label {
    color: #FFFFFF;
}

.deadline-dark-text button.danger-icon-btn {
    background-color: rgba(15, 23, 42, 0.08);
    border-color: rgba(15, 23, 42, 0.28);
    color: #334155;
}

.deadline-dark-text button.danger-icon-btn image,
.deadline-dark-text button.danger-icon-btn label {
    color: #334155;
}

.deadline-dark-text button.danger-icon-btn:hover {
    background-color: #475569;
    border-color: #475569;
    color: #FFFFFF;
}

.deadline-dark-text button.danger-icon-btn:hover image,
.deadline-dark-text button.danger-icon-btn:hover label {
    color: #FFFFFF;
}
"#,
    );

    let _ = write!(
        css,
        r#"
.popup-scrim {{
    background-color: rgba(15, 23, 42, 0.50);
}}

.popup-card {{
    background-color: {bg};
    border: 1px solid {border};
    border-radius: 16px;
    box-shadow: 0 18px 48px rgba(0, 0, 0, 0.36);
}}

.popup-card-dirty-nudge {{
    border: 1.5px solid {danger};
}}

.popup-unsaved-hint {{
    background-color: {danger_soft};
    color: {danger};
    border: 1px solid {danger_border};
    border-radius: 8px;
    padding: 6px 10px;
    font-size: 12px;
    font-weight: 700;
}}

.task-card:focus-visible {{
    outline: 2px solid {accent};
    outline-offset: -2px;
}}

button:focus-visible,
dropdown:focus-visible > button,
checkbutton:focus-visible > check {{
    outline: 2px solid {accent};
    outline-offset: 2px;
}}
"#,
    );

    css
}

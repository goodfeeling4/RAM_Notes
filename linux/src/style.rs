use crate::models::{ThemePreference, BLUE_B, BLUE_G, BLUE_R};
use std::fmt::Write;

pub fn build_css(theme: ThemePreference) -> String {
    let (bg, card_bg, surface_alt, border, text, muted, accent, teal, amber) = match theme {
        ThemePreference::Paper => (
            "#F6F4EF",
            "#FFFDF9",
            "#EDE9E0",
            "#DCD6CA",
            "#181A18",
            "#646860",
            "#D96B27",
            "#2E7D6B",
            "#D9822B",
        ),
        ThemePreference::Ink => (
            "#151715",
            "#1E211E",
            "#262A26",
            "#323732",
            "#ECEEE9",
            "#9BA098",
            "#E88B52",
            "#58B09C",
            "#E5A44D",
        ),
    };

    let (main_input_bg, main_input_border, subtask_input_bg, subtask_input_border) = match theme {
        ThemePreference::Paper => ("#DBEAFE", "#93C5FD", "#D1FAE5", "#6EE7B7"),
        ThemePreference::Ink => ("#1E3A5F", "#3B82F6", "#13362F", "#10B981"),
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

.pill-btn {{
    background-color: {surface_alt};
    color: {text};
    border: 1px solid {border};
    border-radius: 999px;
    padding: 4px 12px;
    font-size: 12px;
    font-weight: 600;
}}

.pill-btn:hover {{
    border-color: {accent};
}}

.pill-btn-active {{
    background-color: {accent};
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 999px;
    padding: 4px 12px;
    font-size: 12px;
    font-weight: 700;
}}

.icon-btn {{
    background-color: transparent;
    color: {text};
    border: 1px solid transparent;
    border-radius: 7px;
    padding: 2px 7px;
    min-width: 24px;
    min-height: 24px;
}}

.icon-btn:hover {{
    background-color: {surface_alt};
    border-color: {border};
}}

.pin-btn-active {{
    background-color: {surface_alt};
    color: {accent};
    border: 1px solid {accent};
    border-radius: 7px;
    padding: 2px 7px;
    min-width: 24px;
    min-height: 24px;
}}

.bucket-card {{
    background-color: {card_bg};
    border: 1px solid {border};
    border-radius: 14px;
    padding: 12px;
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
    padding: 10px 12px;
    transition: background-color 150ms ease;
}}

.important-dot {{
    background-color: #EF4444;
    border-radius: 999px;
    min-width: 8px;
    min-height: 8px;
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

.timer-preset {{
    background-color: {surface_alt};
    color: {text};
    border: 1px solid {border};
    border-radius: 8px;
    padding: 4px 10px;
    font-size: 12px;
    font-weight: 600;
}}

.timer-preset-active {{
    background-color: {teal};
    color: #FFFFFF;
    border: 1px solid {teal};
    border-radius: 8px;
    padding: 4px 10px;
    font-size: 12px;
    font-weight: 700;
}}

.timer-setter-title {{
    font-size: 17px;
    font-weight: 700;
    color: {text};
}}

.timer-setter-preview {{
    background-color: {surface_alt};
    color: {teal};
    border: 1px solid {teal};
    border-radius: 999px;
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

.danger-btn {{
    color: #DC2626;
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
    background-color: transparent;
    color: {muted};
    border: 1px solid {border};
    border-radius: 6px;
    padding: 2px 8px;
    font-size: 10.5px;
    font-weight: 700;
    min-height: 22px;
    min-width: 0;
}}

.md-btn label {{
    color: {muted};
}}

.md-btn:hover {{
    border-color: {accent};
    background-color: {surface_alt};
    color: {text};
}}

.md-btn:hover label {{
    color: {text};
}}

.md-btn-linked {{
    background-color: {accent};
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 6px;
    padding: 2px 8px;
    font-size: 10.5px;
    font-weight: 800;
    min-height: 22px;
    min-width: 0;
}}

.md-btn-linked label {{
    color: #FFFFFF;
}}

.md-file-pill {{
    background-color: {accent};
    color: #FFFFFF;
    border-radius: 5px;
    padding: 2px 7px;
    font-size: 10px;
    font-weight: 800;
    letter-spacing: 0.4px;
}}

.md-filename-entry {{
    background-color: {surface_alt};
    color: {text};
    border: 1px solid {border};
    border-radius: 8px;
    padding: 3px 9px;
    min-height: 26px;
    font-size: 13px;
    font-weight: 700;
}}

.md-segmented {{
    background-color: {surface_alt};
    border: 1px solid {border};
    border-radius: 9px;
    padding: 2px;
}}

.md-seg-btn {{
    background-color: transparent;
    background-image: none;
    color: {muted};
    border: none;
    border-radius: 7px;
    padding: 3px 11px;
    min-height: 24px;
    min-width: 0;
    font-size: 12px;
    font-weight: 600;
}}

.md-seg-btn:hover {{
    color: {text};
}}

.md-seg-btn-active {{
    background-color: {accent};
    background-image: none;
    color: #FFFFFF;
    border: none;
    border-radius: 7px;
    padding: 3px 11px;
    min-height: 24px;
    min-width: 0;
    font-size: 12px;
    font-weight: 700;
}}

.md-seg-btn-active label {{
    color: #FFFFFF;
}}

.md-top-btn {{
    background-color: {surface_alt};
    background-image: none;
    color: {text};
    border: 1px solid {border};
    border-radius: 8px;
    padding: 3px 10px;
    min-height: 26px;
    min-width: 0;
    font-size: 12px;
    font-weight: 600;
}}

.md-top-btn:hover {{
    border-color: {accent};
}}

.md-top-btn-active {{
    background-color: {teal};
    background-image: none;
    color: #FFFFFF;
    border: 1px solid {teal};
    border-radius: 8px;
    padding: 3px 10px;
    min-height: 26px;
    min-width: 0;
    font-size: 12px;
    font-weight: 700;
}}

.md-top-btn-active label {{
    color: #FFFFFF;
}}

.md-save-btn {{
    background-color: {accent};
    background-image: none;
    color: #FFFFFF;
    border: 1px solid {accent};
    border-radius: 8px;
    padding: 3px 14px;
    min-height: 26px;
    min-width: 0;
    font-size: 12px;
    font-weight: 700;
}}

.md-save-btn label {{
    color: #FFFFFF;
}}

.md-danger-btn {{
    background-color: transparent;
    background-image: none;
    color: #EF4444;
    border: 1px solid rgba(239, 68, 68, 0.45);
    border-radius: 8px;
    padding: 3px 10px;
    min-height: 26px;
    min-width: 0;
    font-size: 12px;
    font-weight: 600;
}}

.md-danger-btn label {{
    color: #EF4444;
}}

.md-danger-btn:hover {{
    background-color: #DC2626;
    border-color: #DC2626;
    color: #FFFFFF;
}}

.md-danger-btn:hover label {{
    color: #FFFFFF;
}}

.md-toolbar {{
    background-color: {surface_alt};
    border-bottom: 1px solid {border};
    padding: 5px 10px;
}}

.md-tool-btn {{
    background-color: {card_bg};
    color: {text};
    border: 1px solid {border};
    border-radius: 6px;
    padding: 3px 9px;
    font-size: 11px;
    font-weight: 700;
    min-height: 24px;
    min-width: 0;
}}

.md-tool-btn:hover {{
    border-color: {accent};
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
    border-left-color: #DC2626;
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
        let stroke_alpha = 0.30 + fill_alpha * 0.70;
        let _ = writeln!(
            css,
            ".deadline-level-{level} {{\n  background-color: rgba({BLUE_R}, {BLUE_G}, {BLUE_B}, {fill_alpha:.2});\n  border: 1px solid rgba({BLUE_R}, {BLUE_G}, {BLUE_B}, {stroke_alpha:.2});\n}}"
        );
    }

    css.push_str(
        r#"
.deadline-light-text,
.deadline-light-text label,
.deadline-light-text button,
.deadline-light-text checkbutton {
    color: #FFFFFF;
}

.deadline-light-text .task-meta,
.deadline-light-text .task-desc {
    color: rgba(255, 255, 255, 0.88);
}

.deadline-light-text .time-badge {
    background-color: rgba(255, 255, 255, 0.22);
    color: #FFFFFF;
}

.deadline-light-text .pin-btn-active {{
    background-color: rgba(255, 255, 255, 0.22);
    border-color: rgba(255, 255, 255, 0.78);
    color: #FFFFFF;
}}

.deadline-light-text .md-btn,
.deadline-light-text .md-btn label {{
    background-color: rgba(255, 255, 255, 0.14);
    border-color: rgba(255, 255, 255, 0.45);
    color: #FFFFFF;
}}

.deadline-light-text .md-btn:hover,
.deadline-light-text .md-btn:hover label {{
    background-color: rgba(255, 255, 255, 0.26);
    border-color: #FFFFFF;
    color: #FFFFFF;
}}

.deadline-light-text .md-btn-linked,
.deadline-light-text .md-btn-linked label {{
    background-color: #FFFFFF;
    border-color: #FFFFFF;
    color: #1D4ED8;
}}
"#,
    );

    css
}

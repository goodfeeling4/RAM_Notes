use gtk4::prelude::*;
use gtk4::{Box as GtkBox, Button, IconTheme, Image, Label, Orientation};
use std::fs;
use std::path::Path;

/// Embedded 24x24 symbolic SVG icons (automatically tinted by GTK4 CSS `color`).
const ICONS: &[(&str, &str)] = &[
    ("ram-add-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>"#),
    ("ram-sync-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M12 4V1L8 5l4 4V6c3.31 0 6 2.69 6 6 0 1.01-.25 1.97-.7 2.8l1.46 1.46A7.93 7.93 0 0 0 20 12c0-4.42-3.58-8-8-8zm0 14c-3.31 0-6-2.69-6-6 0-1.01.25-1.97.7-2.8L5.24 7.74A7.93 7.93 0 0 0 4 12c0 4.42 3.58 8 8 8v3l4-4-4-4v3z"/></svg>"#),
    ("ram-history-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M13 3a9 9 0 0 0-9 9H1l3.89 3.89.07.14L9 12H6c0-3.87 3.13-7 7-7s7 3.13 7 7-3.13 7-7 7c-1.93 0-3.68-.79-4.94-2.06l-1.42 1.42A8.954 8.954 0 0 0 13 21a9 9 0 0 0 0-18zm-1 5v5l4.28 2.54.72-1.21-3.5-2.08V8H12z"/></svg>"#),
    ("ram-timer-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M15 1H9v2h6V1zm-4 13h2V8h-2v6zm8.03-6.61 1.42-1.42c-.43-.51-.9-.99-1.41-1.41l-1.42 1.42A8.962 8.962 0 0 0 12 4c-4.97 0-9 4.03-9 9s4.02 9 9 9a8.994 8.994 0 0 0 7.03-14.61zM12 20c-3.87 0-7-3.13-7-7s3.13-7 7-7 7 3.13 7 7-3.13 7-7 7z"/></svg>"#),
    ("ram-theme-dark-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M12 3a9 9 0 1 0 9 9c0-.46-.04-.92-.1-1.36a5.389 5.389 0 0 1-4.4 2.26 5.403 5.403 0 0 1-3.14-9.8c-.44-.06-.9-.1-1.36-.1z"/></svg>"#),
    ("ram-theme-light-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M12 7c-2.76 0-5 2.24-5 5s2.24 5 5 5 5-2.24 5-5-2.24-5-5-5zM2 13h2c.55 0 1-.45 1-1s-.45-1-1-1H2c-.55 0-1 .45-1 1s.45 1 1 1zm18 0h2c.55 0 1-.45 1-1s-.45-1-1-1h-2c-.55 0-1 .45-1 1s.45 1 1 1zM11 2v2c0 .55.45 1 1 1s1-.45 1-1V2c0-.55-.45-1-1-1s-1 .45-1 1zm0 18v2c0 .55.45 1 1 1s1-.45 1-1v-2c0-.55-.45-1-1-1s-1 .45-1 1zM5.99 4.58a.996.996 0 0 0-1.41 0 .996.996 0 0 0 0 1.41l1.06 1.06c.39.39 1.03.39 1.41 0s.39-1.03 0-1.41L5.99 4.58zm12.37 12.37a.996.996 0 0 0-1.41 0 .996.996 0 0 0 0 1.41l1.06 1.06c.39.39 1.03.39 1.41 0a.996.996 0 0 0 0-1.41l-1.06-1.06zm1.06-10.96a.996.996 0 0 0 0-1.41.996.996 0 0 0-1.41 0l-1.06 1.06c-.39.39-.39 1.03 0 1.41s1.03.39 1.41 0l1.06-1.06zM7.05 18.36a.996.996 0 0 0 0-1.41.996.996 0 0 0-1.41 0l-1.06 1.06c-.39.39-.39 1.03 0 1.41s1.03.39 1.41 0l1.06-1.06z"/></svg>"#),
    ("ram-edit-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04a.996.996 0 0 0 0-1.41l-2.34-2.34a.996.996 0 0 0-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z"/></svg>"#),
    ("ram-pin-off-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" fill-rule="evenodd" transform="rotate(45 12 12)" d="M8 2h8a1 1 0 0 1 1 1v1a1 1 0 0 1-1 1h-1v6l2.5 2.5V15H13v5.5L12 22l-1-1.5V15H6.5v-1.5L9 11V5H8a1 1 0 0 1-1-1V3a1 1 0 0 1 1-1zm2.8 3v6.6l-1.7 1.7h5.8l-1.7-1.7V5h-2.4z"/></svg>"#),
    ("ram-pin-on-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" transform="rotate(45 12 12)" d="M8 2h8a1 1 0 0 1 1 1v1a1 1 0 0 1-1 1h-1v6l2.5 2.5V15H13v5.5L12 22l-1-1.5V15H6.5v-1.5L9 11V5H8a1 1 0 0 1-1-1V3a1 1 0 0 1 1-1z"/></svg>"#),
    ("ram-done-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M9 16.17 4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41L9 16.17z"/></svg>"#),
    ("ram-close-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M19 6.41 17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12 19 6.41z"/></svg>"#),
    ("ram-delete-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z"/></svg>"#),
    ("ram-restore-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M13 3a9 9 0 0 0-9 9H1l3.89 3.89.07.14L9 12H6c0-3.87 3.13-7 7-7s7 3.13 7 7-3.13 7-7 7c-1.93 0-3.68-.79-4.94-2.06l-1.42 1.42A8.954 8.954 0 0 0 13 21a9 9 0 0 0 0-18zm-1 5v5l4.28 2.54.72-1.21-3.5-2.08V8H12z"/></svg>"#),
    ("ram-chevron-down-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M7.41 8.59 12 13.17l4.59-4.58L18 10l-6 6-6-6 1.41-1.41z"/></svg>"#),
    ("ram-chevron-right-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M8.59 16.59 13.17 12 8.59 7.41 10 6l6 6-6 6-1.41-1.41z"/></svg>"#),
    ("ram-md-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M2 19V5h2.6L8 10.6 11.4 5H14v14h-2.6v-8.8L8 15.6l-3.4-5.4V19H2zm15.3-14h2.6v8.5h2.3L18.6 19 15 13.5h2.3V5z"/></svg>"#),
    ("ram-md-linked-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M2 18V4h2.6L8 9.6 11.4 4H14v14h-2.6V9.2L8 14.6 4.6 9.2V18H2zm15.3-14h2.6v8.5h2.3L18.6 18 15 12.5h2.3V4zM2 20h20v2H2v-2z"/></svg>"#),
    ("ram-import-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M19 9h-4V3H9v6H5l7 7 7-7zM5 18v2h14v-2H5z"/></svg>"#),
    ("ram-export-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M9 16h6v-6h4l-7-7-7 7h4v6zm-4 2h14v2H5v-2z"/></svg>"#),
    ("ram-find-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M15.5 14h-.79l-.28-.27A6.471 6.471 0 0 0 16 9.5 6.5 6.5 0 1 0 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zm-6 0C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z"/></svg>"#),
    ("ram-outline-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M3 13h2v-2H3v2zm0 4h2v-2H3v2zm0-8h2V7H3v2zm4 4h14v-2H7v2zm0 4h14v-2H7v2zM7 7v2h14V7H7z"/></svg>"#),
    ("ram-unlink-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M17 7h-4v1.9h4c1.71 0 3.1 1.39 3.1 3.1 0 1.43-.98 2.63-2.31 2.98l1.46 1.46C20.88 15.61 22 13.95 22 12c0-2.76-2.24-5-5-5zm-1 4h-2.19l2 2H16v-2zM2 4.27l3.11 3.11A4.991 4.991 0 0 0 2 12c0 2.76 2.24 5 5 5h4v-1.9H7c-1.71 0-3.1-1.39-3.1-3.1 0-1.59 1.21-2.9 2.76-3.07L8.73 11H8v2h2.73L13 15.27V17h1.73l4.01 4.01 1.41-1.41L3.41 2.86 2 4.27z"/></svg>"#),
    ("ram-save-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M17 3H5a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14c1.1 0 2-.9 2-2V7l-4-4zm-5 16c-1.66 0-3-1.34-3-3s1.34-3 3-3 3 1.34 3 3-1.34 3-3 3zm3-10H5V5h10v4z"/></svg>"#),
    ("ram-mode-edit-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M9.4 16.6 4.8 12l4.6-4.6L8 6l-6 6 6 6 1.4-1.4zm5.2 0 4.6-4.6-4.6-4.6L16 6l6 6-6 6-1.4-1.4z"/></svg>"#),
    ("ram-mode-split-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M3 5v14h18V5H3zm8 12H5V7h6v10zm8 0h-6V7h6v10z"/></svg>"#),
    ("ram-mode-preview-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M12 4.5C7 4.5 2.73 7.61 1 12c1.73 4.39 6 7.5 11 7.5s9.27-3.11 11-7.5c-1.73-4.39-6-7.5-11-7.5zM12 17c-2.76 0-5-2.24-5-5s2.24-5 5-5 5 2.24 5 5-2.24 5-5 5zm0-8c-1.66 0-3 1.34-3 3s1.34 3 3 3 3-1.34 3-3-1.34-3-3-3z"/></svg>"#),
    ("ram-folder-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M10 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z"/></svg>"#),
    ("ram-copy-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z"/></svg>"#),
    ("ram-calendar-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M19 3h-1V1h-2v2H8V1H6v2H5c-1.11 0-1.99.9-1.99 2L3 19a2 2 0 0 0 2 2h14c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm0 16H5V8h14v11z"/></svg>"#),
    ("ram-clock-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M11.99 2C6.47 2 2 6.48 2 12s4.47 10 9.99 10C17.52 22 22 17.52 22 12S17.52 2 11.99 2zM12 20c-4.42 0-8-3.58-8-8s3.58-8 8-8 8 3.58 8 8-3.58 8-8 8zm.5-13H11v6l5.25 3.15.75-1.23-4.5-2.67z"/></svg>"#),
    ("ram-play-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M8 5v14l11-7z"/></svg>"#),
    ("ram-stop-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M6 6h12v12H6z"/></svg>"#),
    ("ram-undo-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M12.5 8c-2.65 0-5.05.99-6.9 2.6L2 7v9h9l-3.62-3.62c1.39-1.16 3.16-1.88 5.12-1.88 3.54 0 6.55 2.31 7.6 5.5l2.37-.78C21.08 11.03 17.15 8 12.5 8z"/></svg>"#),
    ("ram-redo-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M18.4 10.6C16.55 8.99 14.15 8 11.5 8c-4.65 0-8.58 3.03-9.96 7.22L3.9 16c1.05-3.19 4.05-5.5 7.6-5.5 1.95 0 3.73.72 5.12 1.88L13 16h9V7l-3.6 3.6z"/></svg>"#),
    ("ram-up-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M7.41 15.41 12 10.83l4.59 4.58L18 14l-6-6-6 6z"/></svg>"#),
    ("ram-down-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M7.41 8.59 12 13.17l4.59-4.58L18 10l-6 6-6-6z"/></svg>"#),
    ("ram-link-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M3.9 12c0-1.71 1.39-3.1 3.1-3.1h4V7H7c-2.76 0-5 2.24-5 5s2.24 5 5 5h4v-1.9H7c-1.71 0-3.1-1.39-3.1-3.1zM8 13h8v-2H8v2zm9-6h-4v1.9h4c1.71 0 3.1 1.39 3.1 3.1s-1.39 3.1-3.1 3.1h-4V17h4c2.76 0 5-2.24 5-5s-2.24-5-5-5z"/></svg>"#),
    ("ram-image-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M21 19V5c0-1.1-.9-2-2-2H5c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h14c1.1 0 2-.9 2-2zM8.5 13.5l2.5 3.01L14.5 12l4.5 6H5l3.5-4.5z"/></svg>"#),
    ("ram-table-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M3 3v18h18V3H3zm8 16H5v-4h6v4zm0-6H5V9h6v4zm8 6h-6v-4h6v4zm0-6h-6V9h6v4zm0-6H5V5h14v2z"/></svg>"#),
    ("ram-checklist-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M19 3H5a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2V5a2 2 0 0 0-2-2zm-9 14-5-5 1.41-1.41L10 14.17l7.59-7.59L19 8l-9 9z"/></svg>"#),
    ("ram-list-bullet-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M4 10.5c-.83 0-1.5.67-1.5 1.5s.67 1.5 1.5 1.5 1.5-.67 1.5-1.5-.67-1.5-1.5-1.5zm0-6c-.83 0-1.5.67-1.5 1.5S3.17 7.5 4 7.5 5.5 6.83 5.5 6 4.83 4.5 4 4.5zm0 12c-.83 0-1.5.68-1.5 1.5s.68 1.5 1.5 1.5 1.5-.68 1.5-1.5-.67-1.5-1.5-1.5zM7 19h14v-2H7v2zm0-6h14v-2H7v2zm0-8v2h14V5H7z"/></svg>"#),
    ("ram-list-num-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M2 17h2v.5H3v1h1v.5H2v1h3v-4H2v1zm1-9h1V4H2v1h1v3zm-1 3h1.8L2 13.1v.9h3v-1H3.2L5 10.9V10H2v1zm5-6v2h14V5H7zm0 14h14v-2H7v2zm0-6h14v-2H7v2z"/></svg>"#),
    ("ram-quote-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M6 17h3l2-4V7H5v6h3zm8 0h3l2-4V7h-6v6h3z"/></svg>"#),
    ("ram-note-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>"#),
    ("ram-bucket-add-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M4 5a2 2 0 0 1 2-2h6v2H6v14h6v2H6a2 2 0 0 1-2-2V5zm13 2v4h4v2h-4v4h-2v-4h-4v-2h4V7h2z"/></svg>"#),
    ("ram-tbar-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M4 3h16a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2zm0 2v14h16V5H4zm2 2h12v3H6V7z"/></svg>"#),
    ("ram-h1-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M3 5h2.5v5.5h5V5H13v14h-2.5v-6h-5v6H3V5zm15.5 0H21v14h-2.5V8.3l-2.3 1.4-1-1.9L18.5 5z"/></svg>"#),
    ("ram-h2-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M2 5h2.5v5.5h5V5H12v14H9.5v-6h-5v6H2V5zm12.5 4.2C14.5 6.7 16.4 5 18.8 5c2.2 0 3.7 1.4 3.7 3.5 0 1.6-.9 2.9-2.8 4.6l-2 1.8h4.9V17H14.2v-1.8l3.7-3.4c1.5-1.3 2.1-2.2 2.1-3.2 0-.9-.6-1.5-1.5-1.5s-1.6.7-1.7 1.9l-2.3.2z"/></svg>"#),
    ("ram-h3-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M2 5h2.5v5.5h5V5H12v14H9.5v-6h-5v6H2V5zm12.3 3.6C14.7 6.4 16.4 5 18.6 5c2.2 0 3.8 1.3 3.8 3.3 0 1.4-.8 2.4-2 2.9 1.4.4 2.3 1.5 2.3 3.1 0 2.3-1.8 3.9-4.3 3.9-2.3 0-4.1-1.3-4.5-3.4l2.3-.5c.3 1.1 1.1 1.8 2.2 1.8 1.1 0 1.9-.7 1.9-1.7s-.8-1.7-2.1-1.7h-1.1v-2h1c1.1 0 1.8-.6 1.8-1.5 0-.8-.7-1.4-1.6-1.4-1 0-1.7.6-1.9 1.5l-2-.8z"/></svg>"#),
    ("ram-bold-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M15.6 10.79c.97-.67 1.65-1.77 1.65-2.79 0-2.26-1.75-4-4-4H7v14h7.04c2.09 0 3.71-1.7 3.71-3.79 0-1.52-.86-2.82-2.15-3.42zM10 6.5h3c.83 0 1.5.67 1.5 1.5s-.67 1.5-1.5 1.5h-3v-3zm3.5 9H10v-3h3.5c.83 0 1.5.67 1.5 1.5s-.67 1.5-1.5 1.5z"/></svg>"#),
    ("ram-italic-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M10 4v3h2.21l-3.42 8H6v3h8v-3h-2.21l3.42-8H18V4z"/></svg>"#),
    ("ram-strike-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M10 19h4v-3h-4v3zM5 4v3h5v3h4V7h5V4H5zM3 14h18v-2H3v2z"/></svg>"#),
    ("ram-code-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M9.4 16.6 4.8 12l4.6-4.6L8 6l-6 6 6 6 1.4-1.4zm5.2 0 4.6-4.6-4.6-4.6L16 6l6 6-6 6-1.4-1.4z"/></svg>"#),
    ("ram-code-block-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M9.5 4C7.84 4 7 4.84 7 6.5V9c0 1.1-.9 2-2 2v2c1.1 0 2 .9 2 2v2.5C7 19.16 7.84 20 9.5 20H11v-2H9.8c-.44 0-.8-.36-.8-.8V14c0-1.1-.52-1.82-1.35-2 .83-.18 1.35-.9 1.35-2V6.8c0-.44.36-.8.8-.8H11V4H9.5zm5 0H13v2h1.2c.44 0 .8.36.8.8V10c0 1.1.52 1.82 1.35 2-.83.18-1.35.9-1.35 2v3.2c0 .44-.36.8-.8.8H13v2h1.5c1.66 0 2.5-.84 2.5-2.5V15c0-1.1.9-2 2-2v-2c-1.1 0-2-.9-2-2V6.5C17 4.84 16.16 4 14.5 4z"/></svg>"#),
    ("ram-math-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M18 4H6v2l6.5 6L6 18v2h12v-3h-7l5-5-5-5h7V4z"/></svg>"#),
    ("ram-hr-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M3 11h18v2H3v-2z"/></svg>"#),
    ("ram-replace-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M11 6c1.38 0 2.63.56 3.54 1.46L12 10h6V4l-2.05 2.05A6.976 6.976 0 0 0 11 4c-3.53 0-6.43 2.61-6.92 6H6.1A4.996 4.996 0 0 1 11 6zm5.64 9.14A6.985 6.985 0 0 0 17.92 12H15.9a4.996 4.996 0 0 1-4.9 4c-1.38 0-2.63-.56-3.54-1.46L10 12H4v6l2.05-2.05A6.976 6.976 0 0 0 11 18c1.55 0 2.98-.51 4.14-1.36L20 21.49 21.49 20l-4.85-4.86z"/></svg>"#),
    ("ram-replace-all-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M4 6h10v2H4V6zm0 4h10v2H4v-2zm0 4h7v2H4v-2zm13-3v2.5l3-3-3-3V10h-2v4h2zm-2 4v2.5l3-3-3-3V14h-2v4h2z"/></svg>"#),
    ("ram-drag-handle-symbolic", r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="currentColor" d="M9 5a2 2 0 1 1-4 0 2 2 0 0 1 4 0zm0 7a2 2 0 1 1-4 0 2 2 0 0 1 4 0zm0 7a2 2 0 1 1-4 0 2 2 0 0 1 4 0zm10-14a2 2 0 1 1-4 0 2 2 0 0 1 4 0zm0 7a2 2 0 1 1-4 0 2 2 0 0 1 4 0zm0 7a2 2 0 1 1-4 0 2 2 0 0 1 4 0z"/></svg>"#),
];

/// Writes the unified `-symbolic.svg` icon theme and app icon under `<data_dir>/icons` and registers it with GTK4.
pub fn register_icons(data_dir: &Path) {
    let icons_root = data_dir.join("icons");
    let hicolor_dir = icons_root.join("hicolor");
    let actions_dir = hicolor_dir.join("scalable/actions");
    let apps_dir = hicolor_dir.join("scalable/apps");
    let _ = fs::create_dir_all(&actions_dir);
    let _ = fs::create_dir_all(&apps_dir);

    let index_path = hicolor_dir.join("index.theme");
    let index_content = "[Icon Theme]\nName=Hicolor\nDirectories=scalable/actions,scalable/apps\n\n[scalable/actions]\nSize=24\nType=Scalable\nMinSize=8\nMaxSize=512\n\n[scalable/apps]\nSize=64\nType=Scalable\nMinSize=16\nMaxSize=512\n";
    if fs::read_to_string(&index_path).ok().as_deref() != Some(index_content) {
        let _ = fs::write(&index_path, index_content);
    }

    for (name, svg) in ICONS {
        let target = actions_dir.join(format!("{name}.svg"));
        if fs::read_to_string(&target).ok().as_deref() != Some(*svg) {
            let _ = fs::write(&target, svg.as_bytes());
        }
    }

    let app_icon_path = apps_dir.join(format!("{}.svg", crate::install::APP_ID));
    if fs::read_to_string(&app_icon_path).ok().as_deref() != Some(crate::install::APP_ICON_SVG) {
        let _ = fs::write(&app_icon_path, crate::install::APP_ICON_SVG.as_bytes());
    }

    if let Some(display) = gtk4::gdk::Display::default() {
        let theme = IconTheme::for_display(&display);
        theme.add_search_path(&icons_root);
    }
}

pub fn make_icon(icon_name: &str, pixel_size: i32) -> Image {
    let img = Image::from_icon_name(icon_name);
    img.set_pixel_size(pixel_size);
    img
}

/// Builds a button with a crisp symbolic icon + text label (matching unified design system).
pub fn icon_text_button(icon_name: &str, text: &str, pixel_size: i32) -> Button {
    let btn = Button::new();
    let row = GtkBox::new(Orientation::Horizontal, 6);
    row.set_halign(gtk4::Align::Center);
    row.set_valign(gtk4::Align::Center);
    let img = make_icon(icon_name, pixel_size);
    let lbl = Label::new(Some(text));
    row.append(&img);
    row.append(&lbl);
    btn.set_child(Some(&row));
    btn
}

/// Updates an existing `icon_text_button`'s icon & label without recreating the button.
pub fn update_icon_text_button(btn: &Button, icon_name: &str, text: &str) {
    if let Some(row) = btn.child().and_then(|c| c.downcast::<GtkBox>().ok()) {
        if let Some(img) = row.first_child().and_then(|c| c.downcast::<Image>().ok()) {
            img.set_icon_name(Some(icon_name));
            if let Some(lbl) = img.next_sibling().and_then(|c| c.downcast::<Label>().ok()) {
                lbl.set_text(text);
            }
        }
    }
}

/// Builds a compact square icon-only button.
pub fn icon_only_button(icon_name: &str, pixel_size: i32, tooltip: &str) -> Button {
    let btn = Button::new();
    let img = make_icon(icon_name, pixel_size);
    img.set_halign(gtk4::Align::Center);
    img.set_valign(gtk4::Align::Center);
    btn.set_child(Some(&img));
    btn.set_tooltip_text(Some(tooltip));
    btn
}

/// Builds a fixed-dimension square icon-only button that never changes size or shape across states.
pub fn fixed_icon_button(icon_name: &str, pixel_size: i32, box_size: i32, tooltip: &str) -> Button {
    let btn = icon_only_button(icon_name, pixel_size, tooltip);
    btn.set_size_request(box_size, box_size);
    btn.set_halign(gtk4::Align::Center);
    btn.set_valign(gtk4::Align::Center);
    btn.set_hexpand(false);
    btn.set_vexpand(false);
    btn
}

/// Updates an existing icon-only button's icon name and tooltip without changing its size or shape.
pub fn update_icon_only_button(btn: &Button, icon_name: &str, tooltip: &str) {
    if let Some(img) = btn.child().and_then(|c| c.downcast::<Image>().ok()) {
        img.set_icon_name(Some(icon_name));
    }
    btn.set_tooltip_text(Some(tooltip));
}

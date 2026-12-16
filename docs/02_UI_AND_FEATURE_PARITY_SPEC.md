# 02 — UI & ADHD-First Design Spec

Pure classic Android Views with warm Paper (`#F6F4EF` / `#FFFDF9`) and Ink (`#151715` / `#1E211E`) palettes, accent `#D96B27`/`#E88B52`, runway teal `#2E7D6B`/`#58B09C`, amber `#D9822B`/`#E5A44D`, keeper `#2B6F63`/`#65BAA7`.

## Screens & Behavior
- **Header (`MainActivity`):** `RAM-Notes`, quiet `X/5` pill (accent only at `5/5`), `Focus | Study` toggle, Search & Setup icons, dismissible OEM battery banner.
- **Focus View (`view_focus.xml`):**
  - **NOW Card:** `NOW` pill, contextual `Clear` (hidden when empty), inline goal `EditText`, silent Runway (`MM:SS` `tnum`, shrinking progress bar, preset chips hidden while running, amber exit cue in final 5m), max 3 step checkboxes, 1-line Resume Strip dialog.
  - **Quick Capture:** Single-line input (`!`/`keep:` tints icon to `keeper_tint` + shows archive hint).
  - **Parking Lot:** Max 4 visible cards (`+N queued` badge), quiet `"Parking lot clear"` empty state, 1-tap Promote / Keep / Dismiss.
- **Study View (`view_study.xml`):** 1-Card Synthesis (topic + max 5 lines + Keep/Clear), Active Recall (max 2 tap-to-reveal Q/A cards), Understanding Gap Dump (max 4), Temporary Scaffold (max 1 active).
- **Dialogs & Native Surfaces:** `SearchKeepersDialog` (lazy DB, search-only, Copy/Restore/Delete), `OemSetupDialog` (System/Paper/Ink theme + battery/MIUI autostart + widget status), `RamNotesWidgetProvider`, `QuickCaptureActivity` (translucent overlay), `QuickCaptureTileService`.

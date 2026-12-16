# RAM-Notes

Pure native Kotlin + classic Android Views working-memory app for ADHD focus (capped at 1 `NOW` card + 4 Parking Lot items).

- **Stack:** Kotlin (JVM 17), `android.app.Activity`, `android.widget.*`, `SQLiteOpenHelper`, `AppWidgetProvider`, `TileService`. Zero Flutter/Compose/AndroidX/Coroutines.
- **Storage:** `<4 KB` atomic `hot_state.json` + lazy `archive.db` (SQLite).
- **Build & Test:**
  ```bash
  cd android
  ./gradlew :app:testDebugUnitTest
  ./gradlew :app:assembleRelease
  ```
- **Docs:** [Architecture](docs/00_ARCHITECTURE_DECISION_RECORD.md) · [Data & Lifecycle](docs/01_DATA_AND_STORAGE_SPEC.md) · [UI Spec](docs/02_UI_AND_FEATURE_PARITY_SPEC.md) · [Archive](docs/archive/)

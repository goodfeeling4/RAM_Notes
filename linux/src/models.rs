use chrono::{DateTime, Local, TimeZone};
use serde::{Deserialize, Serialize};
use std::cmp::Ordering;
use std::collections::{BTreeMap, HashMap};

pub const DEADLINE_HORIZON_MS: i64 = 7 * 24 * 60 * 60 * 1000; // 7 days
pub const HISTORY_RETENTION_DAYS: i64 = 30;
pub const HISTORY_RETENTION_MS: i64 = HISTORY_RETENTION_DAYS * 24 * 60 * 60 * 1000;

pub const URGENT_R: u8 = 255;
pub const URGENT_G: u8 = 255;
pub const URGENT_B: u8 = 255;

pub const TAKE_TIME_PRESETS: &[u32] = &[5, 10, 15, 20, 25, 30, 45, 60, 90, 120];
pub const TIMER_PRESETS_MINUTES: &[u32] = &[15, 25, 45, 60];
pub const FINAL_EXIT_CUE_SECONDS: u32 = 300; // 5 minutes

pub fn now_ms() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

pub fn new_id(prefix: &str) -> String {
    use std::sync::atomic::{AtomicU64, Ordering as AtomicOrdering};
    static COUNTER: AtomicU64 = AtomicU64::new(1);
    let seq = COUNTER.fetch_add(1, AtomicOrdering::Relaxed);
    format!("{prefix}_{}_{seq}", now_ms())
}

pub fn format_minutes_label(minutes: u32) -> String {
    let mins = minutes.max(1);
    if mins < 60 {
        format!("{mins}m")
    } else if mins % 60 == 0 {
        format!("{}h", mins / 60)
    } else {
        format!("{}h {}m", mins / 60, mins % 60)
    }
}

pub fn format_timestamp_local(ms: i64) -> String {
    match Local.timestamp_millis_opt(ms).single() {
        Some(dt) => dt.format("%b %-d, %-I:%M %p").to_string(),
        None => "Unknown".to_string(),
    }
}

pub fn retention_days_remaining(created_ms: i64, current_ms: i64) -> i64 {
    let elapsed = (current_ms - created_ms).max(0);
    let remaining_ms = (HISTORY_RETENTION_MS - elapsed).max(0);
    (remaining_ms + 86_399_999) / 86_400_000
}

pub fn format_retention_meta(prefix: &str, timestamp_ms: i64, is_pinned: bool, current_ms: i64) -> String {
    let dt_str = format_timestamp_local(timestamp_ms);
    if is_pinned {
        format!("{prefix} {dt_str} · Pinned")
    } else {
        let days = retention_days_remaining(timestamp_ms, current_ms);
        format!("{prefix} {dt_str} · {days}d left")
    }
}

pub fn default_md_filename(title: &str) -> String {
    let mut slug: String = title
        .trim()
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c
            } else if c.is_whitespace() {
                '-'
            } else {
                '_'
            }
        })
        .collect();
    while slug.contains("--") {
        slug = slug.replace("--", "-");
    }
    let slug = slug.trim_matches(|c| c == '-' || c == '_');
    if slug.is_empty() {
        "note.md".to_string()
    } else if slug.to_ascii_lowercase().ends_with(".md") {
        slug.to_string()
    } else {
        format!("{slug}.md")
    }
}

pub fn sanitize_md_filename(raw: &str, fallback_title: &str) -> String {
    let cleaned: String = raw
        .trim()
        .replace(['/', '\\', '\0'], "_")
        .trim_start_matches('.')
        .to_string();
    if cleaned.is_empty() {
        return default_md_filename(fallback_title);
    }
    let lower = cleaned.to_ascii_lowercase();
    if lower.ends_with(".md") || lower.ends_with(".markdown") {
        cleaned
    } else {
        format!("{cleaned}.md")
    }
}

fn md_filename_stem(file_name: &str) -> String {
    let trimmed = file_name.trim();
    let lower = trimmed.to_ascii_lowercase();
    let stem = if lower.ends_with(".markdown") {
        &trimmed[..trimmed.len() - ".markdown".len()]
    } else if lower.ends_with(".md") {
        &trimmed[..trimmed.len() - ".md".len()]
    } else {
        trimmed
    };
    let clean = stem.trim();
    if clean.is_empty() {
        "Restored Note".to_string()
    } else {
        clean.to_string()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub enum ThemePreference {
    #[default]
    Paper,
    Ink,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct RunwayTimerState {
    pub duration_minutes: u32,
    pub remaining_seconds: u32,
    pub is_running: bool,
    pub ends_at_ms: Option<i64>,
    pub has_started: bool,
    #[serde(default)]
    pub updated_at_ms: i64,
}

impl Default for RunwayTimerState {
    fn default() -> Self {
        Self::initial(25)
    }
}

impl RunwayTimerState {
    pub fn initial(duration_minutes: u32) -> Self {
        let mins = duration_minutes.max(1);
        Self {
            duration_minutes: mins,
            remaining_seconds: mins * 60,
            is_running: false,
            ends_at_ms: None,
            has_started: false,
            updated_at_ms: 0,
        }
    }

    pub fn total_seconds(&self) -> u32 {
        self.duration_minutes.max(1) * 60
    }

    pub fn effective_remaining_seconds(&self, current_ms: i64) -> u32 {
        let total = self.total_seconds();
        if self.is_running {
            if let Some(ends_at) = self.ends_at_ms {
                let diff_ms = ends_at - current_ms;
                if diff_ms <= 0 {
                    return 0;
                }
                return (((diff_ms + 999) / 1000) as u32).min(total);
            }
        }
        self.remaining_seconds.min(total)
    }

    pub fn progress(&self, current_ms: i64) -> f64 {
        let total = self.total_seconds();
        if total == 0 {
            return 0.0;
        }
        self.effective_remaining_seconds(current_ms) as f64 / total as f64
    }

    pub fn is_final_five_minutes(&self, current_ms: i64) -> bool {
        if !self.has_started {
            return false;
        }
        let rem = self.effective_remaining_seconds(current_ms);
        rem > 0 && rem <= FINAL_EXIT_CUE_SECONDS
    }

    pub fn is_completed(&self, current_ms: i64) -> bool {
        self.has_started && self.effective_remaining_seconds(current_ms) == 0
    }

    pub fn formatted_remaining(&self, current_ms: i64) -> String {
        let sec = self.effective_remaining_seconds(current_ms);
        let hours = sec / 3600;
        let minutes = (sec % 3600) / 60;
        let seconds = sec % 60;
        if hours > 0 {
            format!("{hours}:{minutes:02}:{seconds:02}")
        } else {
            format!("{minutes:02}:{seconds:02}")
        }
    }

    pub fn start(&self, current_ms: i64) -> Self {
        let mut current_remaining = self.effective_remaining_seconds(current_ms);
        if current_remaining == 0 {
            current_remaining = self.total_seconds();
        }
        Self {
            duration_minutes: self.duration_minutes,
            remaining_seconds: current_remaining,
            is_running: true,
            ends_at_ms: Some(current_ms + (current_remaining as i64) * 1000),
            has_started: true,
            updated_at_ms: current_ms,
        }
    }

    pub fn pause(&self, current_ms: i64) -> Self {
        let current_remaining = self.effective_remaining_seconds(current_ms);
        Self {
            duration_minutes: self.duration_minutes,
            remaining_seconds: current_remaining,
            is_running: false,
            ends_at_ms: None,
            has_started: self.has_started,
            updated_at_ms: current_ms,
        }
    }

    pub fn reset(&self, new_duration_minutes: Option<u32>) -> Self {
        self.reset_at(new_duration_minutes, now_ms())
    }

    pub fn reset_at(&self, new_duration_minutes: Option<u32>, current_ms: i64) -> Self {
        let mins = new_duration_minutes.unwrap_or(self.duration_minutes).max(1);
        Self {
            duration_minutes: mins,
            remaining_seconds: mins * 60,
            is_running: false,
            ends_at_ms: None,
            has_started: false,
            updated_at_ms: current_ms,
        }
    }

    pub fn extend_by_minutes(&self, extra_minutes: u32, current_ms: i64) -> Self {
        let add_mins = extra_minutes.max(1);
        let add_secs = add_mins * 60;
        let current_remaining = self.effective_remaining_seconds(current_ms);
        let next_remaining = current_remaining + add_secs;
        let next_duration = (self.duration_minutes + add_mins).max((next_remaining + 59) / 60);
        if self.is_running {
            Self {
                duration_minutes: next_duration,
                remaining_seconds: next_remaining,
                is_running: true,
                ends_at_ms: Some(current_ms + (next_remaining as i64) * 1000),
                has_started: true,
                updated_at_ms: current_ms,
            }
        } else {
            Self {
                duration_minutes: next_duration,
                remaining_seconds: next_remaining,
                is_running: false,
                ends_at_ms: None,
                has_started: self.has_started,
                updated_at_ms: current_ms,
            }
        }
    }

    pub fn merge_with(&self, other: &Self) -> Self {
        let pick_self = match self.updated_at_ms.cmp(&other.updated_at_ms) {
            Ordering::Greater => true,
            Ordering::Less => false,
            Ordering::Equal => (
                self.is_running,
                self.has_started,
                self.ends_at_ms.unwrap_or(0),
                self.duration_minutes,
                self.remaining_seconds,
            ) >= (
                other.is_running,
                other.has_started,
                other.ends_at_ms.unwrap_or(0),
                other.duration_minutes,
                other.remaining_seconds,
            ),
        };
        if pick_self {
            self.clone()
        } else {
            other.clone()
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "camelCase")]
pub struct SubTask {
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub take_time_minutes: u32,
    #[serde(default)]
    pub done: bool,
    #[serde(default)]
    pub created_at_ms: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub title_updated_at_ms: i64,
    #[serde(default)]
    pub take_time_updated_at_ms: i64,
    #[serde(default)]
    pub done_updated_at_ms: i64,
    #[serde(default)]
    pub md_file_name: String,
    #[serde(default)]
    pub md_content: String,
    #[serde(default)]
    pub md_updated_at_ms: i64,
}

fn pick_field_ts(explicit: i64, fallback_a: i64, fallback_b: i64) -> i64 {
    if explicit > 0 {
        explicit
    } else {
        fallback_a.max(fallback_b)
    }
}

fn min_nonzero(a: i64, b: i64) -> i64 {
    match (a > 0, b > 0) {
        (true, true) => a.min(b),
        (true, false) => a,
        (false, true) => b,
        (false, false) => 0,
    }
}

impl SubTask {
    pub fn has_take_time(&self) -> bool {
        self.take_time_minutes > 0
    }

    pub fn formatted_take_time(&self) -> String {
        if self.take_time_minutes == 0 {
            String::new()
        } else {
            format_minutes_label(self.take_time_minutes)
        }
    }

    pub fn effective_title_ts(&self) -> i64 {
        pick_field_ts(self.title_updated_at_ms, self.updated_at_ms, self.created_at_ms)
    }

    pub fn effective_take_time_ts(&self) -> i64 {
        pick_field_ts(
            self.take_time_updated_at_ms,
            self.updated_at_ms,
            self.created_at_ms,
        )
    }

    pub fn effective_done_ts(&self) -> i64 {
        pick_field_ts(self.done_updated_at_ms, self.updated_at_ms, self.created_at_ms)
    }

    pub fn has_markdown(&self) -> bool {
        !self.md_content.trim().is_empty() || !self.md_file_name.trim().is_empty()
    }

    pub fn effective_md_ts(&self) -> i64 {
        self.md_updated_at_ms
    }

    pub fn effective_updated_at_ms(&self) -> i64 {
        self.updated_at_ms
            .max(self.created_at_ms)
            .max(self.title_updated_at_ms)
            .max(self.take_time_updated_at_ms)
            .max(self.done_updated_at_ms)
            .max(self.md_updated_at_ms)
    }

    pub fn merge_with(&self, other: &Self) -> Self {
        let a_title_ts = self.effective_title_ts();
        let b_title_ts = other.effective_title_ts();
        let (title, title_updated_at_ms) = if a_title_ts > b_title_ts
            || (a_title_ts == b_title_ts && self.title >= other.title)
        {
            (self.title.clone(), a_title_ts)
        } else {
            (other.title.clone(), b_title_ts)
        };

        let a_time_ts = self.effective_take_time_ts();
        let b_time_ts = other.effective_take_time_ts();
        let (take_time_minutes, take_time_updated_at_ms) = if a_time_ts > b_time_ts
            || (a_time_ts == b_time_ts && self.take_time_minutes >= other.take_time_minutes)
        {
            (self.take_time_minutes, a_time_ts)
        } else {
            (other.take_time_minutes, b_time_ts)
        };

        let a_done_ts = self.effective_done_ts();
        let b_done_ts = other.effective_done_ts();
        let (done, done_updated_at_ms) = if a_done_ts > b_done_ts
            || (a_done_ts == b_done_ts && (self.done || !other.done))
        {
            (self.done, a_done_ts)
        } else {
            (other.done, b_done_ts)
        };

        let a_md_ts = self.effective_md_ts();
        let b_md_ts = other.effective_md_ts();
        let (md_file_name, md_content, md_updated_at_ms) = if a_md_ts > b_md_ts
            || (a_md_ts == b_md_ts
                && (&self.md_content, &self.md_file_name)
                    >= (&other.md_content, &other.md_file_name))
        {
            (self.md_file_name.clone(), self.md_content.clone(), a_md_ts)
        } else {
            (other.md_file_name.clone(), other.md_content.clone(), b_md_ts)
        };

        let created_at_ms = min_nonzero(self.created_at_ms, other.created_at_ms);
        let updated_at_ms = self
            .updated_at_ms
            .max(other.updated_at_ms)
            .max(title_updated_at_ms)
            .max(take_time_updated_at_ms)
            .max(done_updated_at_ms)
            .max(md_updated_at_ms);

        Self {
            id: self.id.clone(),
            title,
            take_time_minutes,
            done,
            created_at_ms,
            updated_at_ms,
            title_updated_at_ms,
            take_time_updated_at_ms,
            done_updated_at_ms,
            md_file_name,
            md_content,
            md_updated_at_ms,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DeletedSubTaskTombstone {
    pub id: String,
    pub deleted_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "camelCase")]
pub struct TaskNote {
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub take_time_minutes: u32,
    #[serde(default)]
    pub manual_take_time: bool,
    pub deadline_at_ms: i64,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
    #[serde(default)]
    pub title_updated_at_ms: i64,
    #[serde(default)]
    pub description_updated_at_ms: i64,
    #[serde(default)]
    pub take_time_updated_at_ms: i64,
    #[serde(default)]
    pub deadline_updated_at_ms: i64,
    #[serde(default)]
    pub bucket_updated_at_ms: i64,
    #[serde(default)]
    pub is_important: bool,
    #[serde(default)]
    pub important_updated_at_ms: i64,
    #[serde(default)]
    pub is_pinned: bool,
    #[serde(default)]
    pub pinned_updated_at_ms: i64,
    #[serde(default)]
    pub is_sub_notes_visible: bool,
    #[serde(default)]
    pub sub_notes_visible_updated_at_ms: i64,
    #[serde(default)]
    pub md_file_name: String,
    #[serde(default)]
    pub md_content: String,
    #[serde(default)]
    pub md_updated_at_ms: i64,
    #[serde(default)]
    pub subtasks: Vec<SubTask>,
    #[serde(default)]
    pub deleted_subtasks: Vec<DeletedSubTaskTombstone>,
}

impl TaskNote {
    pub fn has_take_time(&self) -> bool {
        self.take_time_minutes > 0
    }

    pub fn has_deadline(&self) -> bool {
        self.deadline_at_ms > 0
    }

    pub fn has_sub_notes(&self) -> bool {
        !self.description.trim().is_empty() || !self.subtasks.is_empty()
    }

    pub fn total_subtasks_minutes(&self) -> u32 {
        self.subtasks.iter().map(|s| s.take_time_minutes).sum()
    }

    pub fn max_allowed_for_subtask(&self, exclude_subtask_id: Option<&str>) -> Option<u32> {
        if !self.manual_take_time || self.take_time_minutes == 0 {
            return None;
        }
        let used: u32 = self
            .subtasks
            .iter()
            .filter(|s| exclude_subtask_id != Some(s.id.as_str()))
            .map(|s| s.take_time_minutes)
            .sum();
        Some(self.take_time_minutes.saturating_sub(used))
    }

    pub fn ordered_subtasks(&self) -> Vec<SubTask> {
        let mut out = self.subtasks.clone();
        sort_subtasks_in_place(&mut out);
        out
    }

    pub fn formatted_take_time(&self) -> String {
        if self.take_time_minutes == 0 {
            String::new()
        } else {
            format_minutes_label(self.take_time_minutes)
        }
    }

    pub fn is_overdue(&self, current_ms: i64) -> bool {
        self.deadline_at_ms > 0 && self.deadline_at_ms <= current_ms
    }

    pub fn formatted_deadline(&self, current_ms: i64) -> String {
        if self.deadline_at_ms <= 0 {
            return String::new();
        }
        let formatted = format_timestamp_local(self.deadline_at_ms);
        if self.is_overdue(current_ms) {
            formatted
        } else {
            format!("Due {formatted}")
        }
    }

    /// 0.0 (no deadline or far from deadline -> clear) to 1.0 (at/past deadline -> full white).
    pub fn deadline_urgency(&self, current_ms: i64) -> f32 {
        if self.deadline_at_ms <= 0 {
            return 0.0;
        }
        let remaining_ms = self.deadline_at_ms - current_ms;
        if remaining_ms <= 0 {
            return 1.0;
        }
        let ratio = (remaining_ms as f64 / DEADLINE_HORIZON_MS as f64).clamp(0.0, 1.0);
        (1.0 - ratio.powf(0.45)).clamp(0.0, 1.0) as f32
    }

    pub fn deadline_color_level(&self, current_ms: i64) -> u8 {
        (self.deadline_urgency(current_ms) * 10.0)
            .round()
            .clamp(0.0, 10.0) as u8
    }

    pub fn uses_dark_text(&self, current_ms: i64) -> bool {
        self.deadline_color_level(current_ms) >= 5
    }

    pub fn effective_title_ts(&self) -> i64 {
        pick_field_ts(self.title_updated_at_ms, self.updated_at_ms, self.created_at_ms)
    }

    pub fn effective_description_ts(&self) -> i64 {
        pick_field_ts(
            self.description_updated_at_ms,
            self.updated_at_ms,
            self.created_at_ms,
        )
    }

    pub fn effective_take_time_ts(&self) -> i64 {
        pick_field_ts(
            self.take_time_updated_at_ms,
            self.updated_at_ms,
            self.created_at_ms,
        )
    }

    pub fn effective_deadline_ts(&self) -> i64 {
        pick_field_ts(
            self.deadline_updated_at_ms,
            self.updated_at_ms,
            self.created_at_ms,
        )
    }

    pub fn effective_bucket_ts(&self) -> i64 {
        pick_field_ts(
            self.bucket_updated_at_ms,
            self.updated_at_ms,
            self.created_at_ms,
        )
    }

    pub fn effective_important_ts(&self) -> i64 {
        pick_field_ts(
            self.important_updated_at_ms,
            self.updated_at_ms,
            self.created_at_ms,
        )
    }

    pub fn effective_pinned_ts(&self) -> i64 {
        pick_field_ts(
            self.pinned_updated_at_ms,
            self.updated_at_ms,
            self.created_at_ms,
        )
    }

    pub fn has_markdown(&self) -> bool {
        !self.md_content.trim().is_empty() || !self.md_file_name.trim().is_empty()
    }

    pub fn effective_md_ts(&self) -> i64 {
        self.md_updated_at_ms
    }

    pub fn effective_sub_notes_visible_ts(&self) -> i64 {
        self.sub_notes_visible_updated_at_ms
    }

    pub fn effective_updated_at_ms(&self) -> i64 {
        let mut max_ts = self
            .updated_at_ms
            .max(self.created_at_ms)
            .max(self.title_updated_at_ms)
            .max(self.description_updated_at_ms)
            .max(self.take_time_updated_at_ms)
            .max(self.deadline_updated_at_ms)
            .max(self.bucket_updated_at_ms)
            .max(self.important_updated_at_ms)
            .max(self.pinned_updated_at_ms)
            .max(self.sub_notes_visible_updated_at_ms)
            .max(self.md_updated_at_ms);
        for sub in &self.subtasks {
            max_ts = max_ts.max(sub.effective_updated_at_ms());
        }
        for ds in &self.deleted_subtasks {
            max_ts = max_ts.max(ds.deleted_at_ms);
        }
        max_ts
    }

    /// Build an updated `TaskNote` from an edit, preserving timestamps of unchanged fields
    /// and emitting `DeletedSubTaskTombstone` entries for removed subtasks.
    pub fn from_edit(
        existing: Option<&TaskNote>,
        id: String,
        title: String,
        description: String,
        take_time_minutes: u32,
        manual_take_time: bool,
        deadline_at_ms: i64,
        moved_bucket: bool,
        is_important: bool,
        is_pinned: bool,
        raw_subtasks: Vec<SubTask>,
        now: i64,
    ) -> Self {
        let Some(prev) = existing else {
            let subtasks = raw_subtasks
                .into_iter()
                .map(|mut s| {
                    if s.created_at_ms <= 0 {
                        s.created_at_ms = now;
                    }
                    s.updated_at_ms = s.updated_at_ms.max(now);
                    s.title_updated_at_ms = now;
                    s.take_time_updated_at_ms = now;
                    s.done_updated_at_ms = now;
                    s
                })
                .collect();
            return Self {
                id,
                title,
                description,
                take_time_minutes,
                manual_take_time,
                deadline_at_ms,
                created_at_ms: now,
                updated_at_ms: now,
                title_updated_at_ms: now,
                description_updated_at_ms: now,
                take_time_updated_at_ms: now,
                deadline_updated_at_ms: now,
                bucket_updated_at_ms: now,
                is_important,
                important_updated_at_ms: now,
                is_pinned,
                pinned_updated_at_ms: now,
                is_sub_notes_visible: false,
                sub_notes_visible_updated_at_ms: 0,
                md_file_name: String::new(),
                md_content: String::new(),
                md_updated_at_ms: 0,
                subtasks,
                deleted_subtasks: Vec::new(),
            };
        };

        let title_ts = if title != prev.title {
            now
        } else {
            prev.effective_title_ts()
        };
        let desc_ts = if description != prev.description {
            now
        } else {
            prev.effective_description_ts()
        };
        let time_ts = if take_time_minutes != prev.take_time_minutes
            || manual_take_time != prev.manual_take_time
        {
            now
        } else {
            prev.effective_take_time_ts()
        };
        let deadline_ts = if deadline_at_ms != prev.deadline_at_ms {
            now
        } else {
            prev.effective_deadline_ts()
        };
        let bucket_ts = if moved_bucket {
            now
        } else {
            prev.effective_bucket_ts()
        };
        let important_ts = if is_important != prev.is_important {
            now
        } else {
            prev.effective_important_ts()
        };
        let pinned_ts = if is_pinned != prev.is_pinned {
            now
        } else {
            prev.effective_pinned_ts()
        };

        let prev_subs: HashMap<&str, &SubTask> =
            prev.subtasks.iter().map(|s| (s.id.as_str(), s)).collect();
        let mut subtasks = Vec::with_capacity(raw_subtasks.len());
        let mut kept_ids = std::collections::HashSet::new();
        for mut s in raw_subtasks {
            kept_ids.insert(s.id.clone());
            if let Some(old) = prev_subs.get(s.id.as_str()) {
                let s_title_ts = if s.title != old.title {
                    now
                } else {
                    old.effective_title_ts()
                };
                let s_time_ts = if s.take_time_minutes != old.take_time_minutes {
                    now
                } else {
                    old.effective_take_time_ts()
                };
                let s_done_ts = if s.done != old.done {
                    now
                } else {
                    old.effective_done_ts()
                };
                s.created_at_ms = min_nonzero(old.created_at_ms, s.created_at_ms);
                s.title_updated_at_ms = s_title_ts;
                s.take_time_updated_at_ms = s_time_ts;
                s.done_updated_at_ms = s_done_ts;
                if old.md_updated_at_ms >= s.md_updated_at_ms {
                    s.md_file_name = old.md_file_name.clone();
                    s.md_content = old.md_content.clone();
                    s.md_updated_at_ms = old.md_updated_at_ms;
                }
                s.updated_at_ms = old
                    .updated_at_ms
                    .max(s_title_ts)
                    .max(s_time_ts)
                    .max(s_done_ts)
                    .max(s.md_updated_at_ms);
            } else {
                if s.created_at_ms <= 0 {
                    s.created_at_ms = now;
                }
                s.title_updated_at_ms = now;
                s.take_time_updated_at_ms = now;
                s.done_updated_at_ms = now;
                s.updated_at_ms = now;
            }
            subtasks.push(s);
        }

        let mut del_subs_map: HashMap<String, i64> = prev
            .deleted_subtasks
            .iter()
            .filter(|ds| !kept_ids.contains(&ds.id))
            .map(|ds| (ds.id.clone(), ds.deleted_at_ms))
            .collect();
        for old_sub in &prev.subtasks {
            if !kept_ids.contains(&old_sub.id) {
                del_subs_map
                    .entry(old_sub.id.clone())
                    .and_modify(|prev_ts| *prev_ts = (*prev_ts).max(now))
                    .or_insert(now);
            }
        }
        let mut deleted_subtasks: Vec<DeletedSubTaskTombstone> = del_subs_map
            .into_iter()
            .map(|(id, deleted_at_ms)| DeletedSubTaskTombstone { id, deleted_at_ms })
            .collect();
        deleted_subtasks.sort_by(|a, b| a.id.cmp(&b.id));

        let mut updated_at_ms = prev
            .updated_at_ms
            .max(title_ts)
            .max(desc_ts)
            .max(time_ts)
            .max(deadline_ts)
            .max(bucket_ts)
            .max(important_ts)
            .max(pinned_ts)
            .max(prev.sub_notes_visible_updated_at_ms)
            .max(prev.md_updated_at_ms);
        for s in &subtasks {
            updated_at_ms = updated_at_ms.max(s.effective_updated_at_ms());
        }
        for ds in &deleted_subtasks {
            updated_at_ms = updated_at_ms.max(ds.deleted_at_ms);
        }

        Self {
            id,
            title,
            description,
            take_time_minutes,
            manual_take_time,
            deadline_at_ms,
            created_at_ms: prev.created_at_ms,
            updated_at_ms,
            title_updated_at_ms: title_ts,
            description_updated_at_ms: desc_ts,
            take_time_updated_at_ms: time_ts,
            deadline_updated_at_ms: deadline_ts,
            bucket_updated_at_ms: bucket_ts,
            is_important,
            important_updated_at_ms: important_ts,
            is_pinned,
            pinned_updated_at_ms: pinned_ts,
            is_sub_notes_visible: prev.is_sub_notes_visible,
            sub_notes_visible_updated_at_ms: prev.sub_notes_visible_updated_at_ms,
            md_file_name: prev.md_file_name.clone(),
            md_content: prev.md_content.clone(),
            md_updated_at_ms: prev.md_updated_at_ms,
            subtasks,
            deleted_subtasks,
        }
    }

    pub fn merge_fields_with(&self, other: &Self, current_ms: i64) -> Self {
        let a_title_ts = self.effective_title_ts();
        let b_title_ts = other.effective_title_ts();
        let (title, title_updated_at_ms) = if a_title_ts > b_title_ts
            || (a_title_ts == b_title_ts && self.title >= other.title)
        {
            (self.title.clone(), a_title_ts)
        } else {
            (other.title.clone(), b_title_ts)
        };

        let a_desc_ts = self.effective_description_ts();
        let b_desc_ts = other.effective_description_ts();
        let (description, description_updated_at_ms) = if a_desc_ts > b_desc_ts
            || (a_desc_ts == b_desc_ts && self.description >= other.description)
        {
            (self.description.clone(), a_desc_ts)
        } else {
            (other.description.clone(), b_desc_ts)
        };

        let a_time_ts = self.effective_take_time_ts();
        let b_time_ts = other.effective_take_time_ts();
        let (take_time_minutes, manual_take_time, take_time_updated_at_ms) = if a_time_ts > b_time_ts
            || (a_time_ts == b_time_ts
                && (self.take_time_minutes, self.manual_take_time)
                    >= (other.take_time_minutes, other.manual_take_time))
        {
            (
                self.take_time_minutes,
                self.manual_take_time,
                a_time_ts,
            )
        } else {
            (
                other.take_time_minutes,
                other.manual_take_time,
                b_time_ts,
            )
        };

        let a_dl_ts = self.effective_deadline_ts();
        let b_dl_ts = other.effective_deadline_ts();
        let (deadline_at_ms, deadline_updated_at_ms) = if a_dl_ts > b_dl_ts
            || (a_dl_ts == b_dl_ts && self.deadline_at_ms >= other.deadline_at_ms)
        {
            (self.deadline_at_ms, a_dl_ts)
        } else {
            (other.deadline_at_ms, b_dl_ts)
        };

        let bucket_updated_at_ms = self.effective_bucket_ts().max(other.effective_bucket_ts());

        let a_imp_ts = self.effective_important_ts();
        let b_imp_ts = other.effective_important_ts();
        let (is_important, important_updated_at_ms) = if a_imp_ts > b_imp_ts
            || (a_imp_ts == b_imp_ts && (self.is_important || !other.is_important))
        {
            (self.is_important, a_imp_ts)
        } else {
            (other.is_important, b_imp_ts)
        };

        let a_pin_ts = self.effective_pinned_ts();
        let b_pin_ts = other.effective_pinned_ts();
        let (is_pinned, pinned_updated_at_ms) = if a_pin_ts > b_pin_ts
            || (a_pin_ts == b_pin_ts && (self.is_pinned || !other.is_pinned))
        {
            (self.is_pinned, a_pin_ts)
        } else {
            (other.is_pinned, b_pin_ts)
        };

        let a_sub_vis_ts = self.effective_sub_notes_visible_ts();
        let b_sub_vis_ts = other.effective_sub_notes_visible_ts();
        let (is_sub_notes_visible, sub_notes_visible_updated_at_ms) = if a_sub_vis_ts > b_sub_vis_ts
            || (a_sub_vis_ts == b_sub_vis_ts
                && (self.is_sub_notes_visible || !other.is_sub_notes_visible))
        {
            (self.is_sub_notes_visible, a_sub_vis_ts)
        } else {
            (other.is_sub_notes_visible, b_sub_vis_ts)
        };

        let a_md_ts = self.effective_md_ts();
        let b_md_ts = other.effective_md_ts();
        let (md_file_name, md_content, md_updated_at_ms) = if a_md_ts > b_md_ts
            || (a_md_ts == b_md_ts
                && (&self.md_content, &self.md_file_name)
                    >= (&other.md_content, &other.md_file_name))
        {
            (self.md_file_name.clone(), self.md_content.clone(), a_md_ts)
        } else {
            (other.md_file_name.clone(), other.md_content.clone(), b_md_ts)
        };

        // Merge subtasks + deleted_subtasks tombstones
        let mut del_subs: HashMap<String, i64> = HashMap::new();
        for src in [self, other] {
            for ds in &src.deleted_subtasks {
                if current_ms - ds.deleted_at_ms >= HISTORY_RETENTION_MS {
                    continue;
                }
                del_subs
                    .entry(ds.id.clone())
                    .and_modify(|prev| *prev = (*prev).max(ds.deleted_at_ms))
                    .or_insert(ds.deleted_at_ms);
            }
        }

        let mut merged_subs_map: HashMap<String, SubTask> = HashMap::new();
        for src in [self, other] {
            for sub in &src.subtasks {
                merged_subs_map
                    .entry(sub.id.clone())
                    .and_modify(|existing| *existing = existing.merge_with(sub))
                    .or_insert_with(|| sub.clone());
            }
        }

        let mut subtasks: Vec<SubTask> = Vec::new();
        for (sub_id, sub) in merged_subs_map {
            if let Some(&del_at) = del_subs.get(&sub_id) {
                if del_at > sub.effective_updated_at_ms() {
                    continue;
                }
                del_subs.remove(&sub_id);
            }
            subtasks.push(sub);
        }
        subtasks.sort_by(|a, b| {
            a.created_at_ms
                .cmp(&b.created_at_ms)
                .then_with(|| a.id.cmp(&b.id))
        });

        let mut deleted_subtasks: Vec<DeletedSubTaskTombstone> = del_subs
            .into_iter()
            .map(|(id, deleted_at_ms)| DeletedSubTaskTombstone { id, deleted_at_ms })
            .collect();
        deleted_subtasks.sort_by(|a, b| a.id.cmp(&b.id));

        let created_at_ms = min_nonzero(self.created_at_ms, other.created_at_ms);
        let mut updated_at_ms = self
            .updated_at_ms
            .max(other.updated_at_ms)
            .max(title_updated_at_ms)
            .max(description_updated_at_ms)
            .max(take_time_updated_at_ms)
            .max(deadline_updated_at_ms)
            .max(bucket_updated_at_ms)
            .max(important_updated_at_ms)
            .max(pinned_updated_at_ms)
            .max(sub_notes_visible_updated_at_ms)
            .max(md_updated_at_ms);
        for sub in &subtasks {
            updated_at_ms = updated_at_ms.max(sub.effective_updated_at_ms());
        }
        for ds in &deleted_subtasks {
            updated_at_ms = updated_at_ms.max(ds.deleted_at_ms);
        }

        Self {
            id: self.id.clone(),
            title,
            description,
            take_time_minutes,
            manual_take_time,
            deadline_at_ms,
            created_at_ms,
            updated_at_ms,
            title_updated_at_ms,
            description_updated_at_ms,
            take_time_updated_at_ms,
            deadline_updated_at_ms,
            bucket_updated_at_ms,
            is_important,
            important_updated_at_ms,
            is_pinned,
            pinned_updated_at_ms,
            is_sub_notes_visible,
            sub_notes_visible_updated_at_ms,
            md_file_name,
            md_content,
            md_updated_at_ms,
            subtasks,
            deleted_subtasks,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "camelCase")]
pub struct TaskBucket {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub tasks: Vec<TaskNote>,
    #[serde(default)]
    pub created_at_ms: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub name_updated_at_ms: i64,
    #[serde(default)]
    pub sort_order: i32,
    #[serde(default)]
    pub order_updated_at_ms: i64,
}

impl TaskBucket {
    pub const DEFAULT_ID: &'static str = "bucket_default";
    pub const DEFAULT_NAME: &'static str = "Task Bucket";

    pub fn default_bucket() -> Self {
        Self {
            id: Self::DEFAULT_ID.to_string(),
            name: Self::DEFAULT_NAME.to_string(),
            tasks: Vec::new(),
            created_at_ms: 0,
            updated_at_ms: 0,
            name_updated_at_ms: 0,
            sort_order: 0,
            order_updated_at_ms: 0,
        }
    }

    pub fn effective_name_ts(&self) -> i64 {
        pick_field_ts(self.name_updated_at_ms, self.updated_at_ms, self.created_at_ms)
    }

    /// Ordered with pinned tasks first, then required time ascending (unset last), then deadline (unset last), then creation time.
    pub fn ordered_tasks(&self) -> Vec<TaskNote> {
        let mut out = self.tasks.clone();
        out.sort_by(|a, b| {
            let a_time = if a.take_time_minutes == 0 {
                u32::MAX
            } else {
                a.take_time_minutes
            };
            let b_time = if b.take_time_minutes == 0 {
                u32::MAX
            } else {
                b.take_time_minutes
            };
            let a_dl = if a.deadline_at_ms <= 0 {
                i64::MAX
            } else {
                a.deadline_at_ms
            };
            let b_dl = if b.deadline_at_ms <= 0 {
                i64::MAX
            } else {
                b.deadline_at_ms
            };
            b.is_pinned
                .cmp(&a.is_pinned)
                .then_with(|| a_time.cmp(&b_time))
                .then_with(|| a_dl.cmp(&b_dl))
                .then_with(|| a.created_at_ms.cmp(&b.created_at_ms))
        });
        out
    }

    pub fn active_tasks(&self, current_ms: i64) -> Vec<TaskNote> {
        self.ordered_tasks()
            .into_iter()
            .filter(|t| !t.is_overdue(current_ms))
            .collect()
    }

    pub fn overdue_tasks(&self, current_ms: i64) -> Vec<TaskNote> {
        self.ordered_tasks()
            .into_iter()
            .filter(|t| t.is_overdue(current_ms))
            .collect()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DeletedTaskEntry {
    pub task: TaskNote,
    #[serde(default = "default_bucket_id")]
    pub bucket_id: String,
    #[serde(default = "default_bucket_name")]
    pub bucket_name: String,
    pub deleted_at_ms: i64,
}

fn default_bucket_id() -> String {
    TaskBucket::DEFAULT_ID.to_string()
}

fn default_bucket_name() -> String {
    TaskBucket::DEFAULT_NAME.to_string()
}

impl DeletedTaskEntry {
    pub fn is_expired(&self, current_ms: i64) -> bool {
        !self.task.is_pinned && current_ms - self.deleted_at_ms >= HISTORY_RETENTION_MS
    }

    pub fn days_remaining(&self, current_ms: i64) -> i64 {
        retention_days_remaining(self.deleted_at_ms, current_ms)
    }

    pub fn formatted_deleted_meta(&self, current_ms: i64) -> String {
        format_retention_meta("Deleted", self.deleted_at_ms, self.task.is_pinned, current_ms)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct UnlinkedMdEntry {
    pub id: String,
    pub file_name: String,
    #[serde(default)]
    pub content: String,
    #[serde(default = "default_bucket_id")]
    pub bucket_id: String,
    #[serde(default = "default_bucket_name")]
    pub bucket_name: String,
    #[serde(default)]
    pub task_id: String,
    #[serde(default)]
    pub task_title: String,
    #[serde(default)]
    pub subtask_id: String,
    #[serde(default)]
    pub subtask_title: String,
    #[serde(default)]
    pub is_pinned: bool,
    #[serde(default)]
    pub pinned_updated_at_ms: i64,
    pub unlinked_at_ms: i64,
}

impl UnlinkedMdEntry {
    pub fn is_expired(&self, current_ms: i64) -> bool {
        !self.is_pinned && current_ms - self.unlinked_at_ms >= HISTORY_RETENTION_MS
    }

    pub fn days_remaining(&self, current_ms: i64) -> i64 {
        retention_days_remaining(self.unlinked_at_ms, current_ms)
    }

    pub fn formatted_unlinked_meta(&self, current_ms: i64) -> String {
        format_retention_meta("Unlinked", self.unlinked_at_ms, self.is_pinned, current_ms)
    }

    pub fn effective_updated_at_ms(&self) -> i64 {
        self.unlinked_at_ms.max(self.pinned_updated_at_ms)
    }

    pub fn source_label(&self) -> String {
        if !self.subtask_title.trim().is_empty() {
            if self.task_title.trim().is_empty() {
                format!("Subtask: {}", self.subtask_title)
            } else {
                format!("{} › {}", self.task_title, self.subtask_title)
            }
        } else if !self.task_title.trim().is_empty() {
            format!("Task: {}", self.task_title)
        } else {
            self.bucket_name.clone()
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PurgedUnlinkedMdTombstone {
    pub id: String,
    pub purged_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DeletedBucketTombstone {
    pub id: String,
    pub deleted_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PurgedTaskTombstone {
    pub task_id: String,
    pub purged_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct HotState {
    #[serde(default = "default_version")]
    pub version: u32,
    #[serde(default)]
    pub theme: ThemePreference,
    #[serde(default = "default_buckets")]
    pub buckets: Vec<TaskBucket>,
    #[serde(default)]
    pub widget_bindings: BTreeMap<String, String>,
    #[serde(default)]
    pub timer: RunwayTimerState,
    #[serde(default)]
    pub deleted_history: Vec<DeletedTaskEntry>,
    #[serde(default)]
    pub deleted_buckets: Vec<DeletedBucketTombstone>,
    #[serde(default)]
    pub purged_tasks: Vec<PurgedTaskTombstone>,
    #[serde(default)]
    pub unlinked_md_history: Vec<UnlinkedMdEntry>,
    #[serde(default)]
    pub purged_unlinked_md: Vec<PurgedUnlinkedMdTombstone>,
}

fn default_version() -> u32 {
    4
}

fn default_buckets() -> Vec<TaskBucket> {
    vec![TaskBucket::default_bucket()]
}

impl Default for HotState {
    fn default() -> Self {
        Self {
            version: 4,
            theme: ThemePreference::Paper,
            buckets: default_buckets(),
            widget_bindings: BTreeMap::new(),
            timer: RunwayTimerState::default(),
            deleted_history: Vec::new(),
            deleted_buckets: Vec::new(),
            purged_tasks: Vec::new(),
            unlinked_md_history: Vec::new(),
            purged_unlinked_md: Vec::new(),
        }
    }
}

impl HotState {
    pub fn ensure_default_bucket(&mut self) {
        if self.buckets.is_empty() {
            self.buckets.push(TaskBucket::default_bucket());
        }
    }

    pub fn purge_expired_history(&mut self, current_ms: i64) -> bool {
        let before = self.deleted_history.len()
            + self.deleted_buckets.len()
            + self.purged_tasks.len()
            + self.unlinked_md_history.len()
            + self.purged_unlinked_md.len();
        self.deleted_history.retain(|e| !e.is_expired(current_ms));
        self.deleted_buckets
            .retain(|b| current_ms - b.deleted_at_ms < HISTORY_RETENTION_MS);
        self.purged_tasks
            .retain(|p| current_ms - p.purged_at_ms < HISTORY_RETENTION_MS);
        self.unlinked_md_history.retain(|e| !e.is_expired(current_ms));
        self.purged_unlinked_md
            .retain(|p| current_ms - p.purged_at_ms < HISTORY_RETENTION_MS);
        let mut sub_pruned = false;
        for b in &mut self.buckets {
            for t in &mut b.tasks {
                let b_len = t.deleted_subtasks.len();
                t.deleted_subtasks
                    .retain(|ds| current_ms - ds.deleted_at_ms < HISTORY_RETENTION_MS);
                if t.deleted_subtasks.len() != b_len {
                    sub_pruned = true;
                }
            }
        }
        let after = self.deleted_history.len()
            + self.deleted_buckets.len()
            + self.purged_tasks.len()
            + self.unlinked_md_history.len()
            + self.purged_unlinked_md.len();
        before != after || sub_pruned
    }

    pub fn delete_bucket(&mut self, bucket_id: &str, current_ms: i64) -> bool {
        if self.buckets.len() <= 1 {
            return false;
        }
        let Some(pos) = self.buckets.iter().position(|b| b.id == bucket_id) else {
            return false;
        };
        if self.buckets[pos].tasks.iter().any(|t| t.is_pinned) {
            return false;
        }
        let removed = self.buckets.remove(pos);
        for task in removed.tasks {
            self.deleted_history.insert(
                0,
                DeletedTaskEntry {
                    task,
                    bucket_id: removed.id.clone(),
                    bucket_name: removed.name.clone(),
                    deleted_at_ms: current_ms,
                },
            );
        }
        self.deleted_buckets.retain(|b| b.id != removed.id);
        self.deleted_buckets.push(DeletedBucketTombstone {
            id: removed.id,
            deleted_at_ms: current_ms,
        });
        self.ensure_default_bucket();
        true
    }

    /// Reorders `self.buckets` to match `ordered_bucket_ids` (appending any remaining buckets in existing order)
    /// and stamps LWW `sort_order` / `order_updated_at_ms` metadata for cross-device sync.
    pub fn reorder_buckets(&mut self, ordered_bucket_ids: &[String], current_ms: i64) -> bool {
        if self.buckets.len() <= 1 {
            return false;
        }
        let prev_ids: Vec<String> = self.buckets.iter().map(|b| b.id.clone()).collect();
        let mut by_id: HashMap<String, TaskBucket> = self
            .buckets
            .drain(..)
            .map(|b| (b.id.clone(), b))
            .collect();
        let mut next = Vec::with_capacity(by_id.len());
        let mut seen = std::collections::HashSet::new();
        for id in ordered_bucket_ids {
            if seen.insert(id.clone()) {
                if let Some(b) = by_id.remove(id) {
                    next.push(b);
                }
            }
        }
        // Preserve any buckets not named in `ordered_bucket_ids` deterministically
        let mut leftovers: Vec<TaskBucket> = by_id.into_values().collect();
        leftovers.sort_by(|a, b| a.created_at_ms.cmp(&b.created_at_ms).then_with(|| a.id.cmp(&b.id)));
        next.extend(leftovers);
        let next_ids: Vec<String> = next.iter().map(|b| b.id.clone()).collect();
        if next_ids == prev_ids {
            self.buckets = next;
            return false;
        }
        for (idx, b) in next.iter_mut().enumerate() {
            b.sort_order = idx as i32;
            b.order_updated_at_ms = current_ms;
            b.updated_at_ms = b.updated_at_ms.max(current_ms);
        }
        self.buckets = next;
        true
    }

    pub fn delete_task(&mut self, bucket_id: &str, task_id: &str, current_ms: i64) -> bool {
        let Some(bucket) = self.buckets.iter_mut().find(|b| b.id == bucket_id) else {
            return false;
        };
        let Some(pos) = bucket.tasks.iter().position(|t| t.id == task_id) else {
            return false;
        };
        if bucket.tasks[pos].is_pinned {
            return false;
        }
        let task = bucket.tasks.remove(pos);
        let entry = DeletedTaskEntry {
            task,
            bucket_id: bucket.id.clone(),
            bucket_name: bucket.name.clone(),
            deleted_at_ms: current_ms,
        };
        self.deleted_history.insert(0, entry);
        true
    }

    fn ensure_or_recreate_bucket(
        &mut self,
        bucket_id: &str,
        bucket_name: &str,
        current_ms: i64,
    ) -> usize {
        self.deleted_buckets.retain(|b| b.id != bucket_id);
        if let Some(idx) = self.buckets.iter().position(|b| b.id == bucket_id) {
            self.buckets[idx].updated_at_ms = self.buckets[idx].updated_at_ms.max(current_ms);
            return idx;
        }
        let has_explicit_order = self.buckets.iter().any(|b| b.order_updated_at_ms > 0);
        let next_sort_order = if has_explicit_order {
            self.buckets.iter().map(|b| b.sort_order).max().unwrap_or(-1) + 1
        } else {
            0
        };
        let resolved_id = if bucket_id.trim().is_empty() {
            new_id("bucket")
        } else {
            bucket_id.to_string()
        };
        let resolved_name = if bucket_name.trim().is_empty() {
            TaskBucket::DEFAULT_NAME.to_string()
        } else {
            bucket_name.trim().to_string()
        };
        self.buckets.push(TaskBucket {
            id: resolved_id,
            name: resolved_name,
            tasks: Vec::new(),
            created_at_ms: current_ms,
            updated_at_ms: current_ms,
            name_updated_at_ms: current_ms,
            sort_order: next_sort_order,
            order_updated_at_ms: if has_explicit_order { current_ms } else { 0 },
        });
        self.buckets.len() - 1
    }

    pub fn restore_deleted_task(&mut self, task_id: &str, deleted_at_ms: i64, current_ms: i64) -> bool {
        let Some(pos) = self
            .deleted_history
            .iter()
            .position(|d| d.task.id == task_id && d.deleted_at_ms == deleted_at_ms)
        else {
            return false;
        };
        let entry = self.deleted_history.remove(pos);
        let mut task = entry.task;
        task.updated_at_ms = task.updated_at_ms.max(current_ms);
        task.bucket_updated_at_ms = task.bucket_updated_at_ms.max(current_ms);

        let b_idx = self.ensure_or_recreate_bucket(&entry.bucket_id, &entry.bucket_name, current_ms);
        self.buckets[b_idx].tasks.push(task);
        true
    }

    pub fn permanently_delete_history(&mut self, task_id: &str, deleted_at_ms: i64, current_ms: i64) -> bool {
        let before = self.deleted_history.len();
        self.deleted_history.retain(|d| {
            !(d.task.id == task_id && d.deleted_at_ms == deleted_at_ms && !d.task.is_pinned)
        });
        if self.deleted_history.len() != before {
            self.purged_tasks.retain(|p| p.task_id != task_id);
            self.purged_tasks.push(PurgedTaskTombstone {
                task_id: task_id.to_string(),
                purged_at_ms: current_ms,
            });
            true
        } else {
            false
        }
    }

    pub fn toggle_task_pinned(&mut self, bucket_id: &str, task_id: &str, current_ms: i64) -> bool {
        let Some(bucket) = self.buckets.iter_mut().find(|b| b.id == bucket_id) else {
            return false;
        };
        let Some(task) = bucket.tasks.iter_mut().find(|t| t.id == task_id) else {
            return false;
        };
        task.is_pinned = !task.is_pinned;
        task.pinned_updated_at_ms = current_ms;
        task.updated_at_ms = task.updated_at_ms.max(current_ms);
        bucket.updated_at_ms = bucket.updated_at_ms.max(current_ms);
        self.deleted_buckets.retain(|db| db.id != bucket_id);
        true
    }

    pub fn toggle_deleted_task_pinned(
        &mut self,
        task_id: &str,
        deleted_at_ms: i64,
        current_ms: i64,
    ) -> bool {
        let Some(entry) = self
            .deleted_history
            .iter_mut()
            .find(|d| d.task.id == task_id && d.deleted_at_ms == deleted_at_ms)
        else {
            return false;
        };
        entry.task.is_pinned = !entry.task.is_pinned;
        entry.task.pinned_updated_at_ms = current_ms;
        entry.task.updated_at_ms = entry.task.updated_at_ms.max(current_ms);
        true
    }

    pub fn toggle_deleted_task_sub_notes(
        &mut self,
        task_id: &str,
        deleted_at_ms: i64,
        current_ms: i64,
    ) -> bool {
        let Some(entry) = self
            .deleted_history
            .iter_mut()
            .find(|d| d.task.id == task_id && d.deleted_at_ms == deleted_at_ms)
        else {
            return false;
        };
        entry.task.is_sub_notes_visible = !entry.task.is_sub_notes_visible;
        entry.task.sub_notes_visible_updated_at_ms = current_ms;
        entry.task.updated_at_ms = entry.task.updated_at_ms.max(current_ms);
        true
    }

    pub fn toggle_deleted_subtask_done(
        &mut self,
        task_id: &str,
        deleted_at_ms: i64,
        subtask_id: &str,
        done: bool,
        current_ms: i64,
    ) -> bool {
        let Some(entry) = self
            .deleted_history
            .iter_mut()
            .find(|d| d.task.id == task_id && d.deleted_at_ms == deleted_at_ms)
        else {
            return false;
        };
        let Some(sub) = entry.task.subtasks.iter_mut().find(|s| s.id == subtask_id) else {
            return false;
        };
        sub.done = done;
        sub.done_updated_at_ms = current_ms;
        sub.updated_at_ms = sub.updated_at_ms.max(current_ms);
        sort_subtasks_in_place(&mut entry.task.subtasks);
        entry.task.updated_at_ms = entry.task.updated_at_ms.max(current_ms);
        true
    }

    pub fn update_deleted_task_markdown(
        &mut self,
        task_id: &str,
        deleted_at_ms: i64,
        file_name: String,
        content: String,
        current_ms: i64,
    ) -> bool {
        let is_unlink = file_name.trim().is_empty() && content.trim().is_empty();
        let archived: Option<(String, String, String, String, String, String)> = {
            let Some(entry) = self
                .deleted_history
                .iter_mut()
                .find(|d| d.task.id == task_id && d.deleted_at_ms == deleted_at_ms)
            else {
                return false;
            };
            let prev = if is_unlink && entry.task.has_markdown() {
                Some((
                    entry.task.md_file_name.clone(),
                    entry.task.md_content.clone(),
                    entry.bucket_id.clone(),
                    entry.bucket_name.clone(),
                    entry.task.id.clone(),
                    entry.task.title.clone(),
                ))
            } else {
                None
            };
            entry.task.md_file_name = file_name;
            entry.task.md_content = content;
            entry.task.md_updated_at_ms = current_ms;
            entry.task.updated_at_ms = entry.task.updated_at_ms.max(current_ms);
            prev
        };
        if let Some((old_name, old_content, b_id, b_name, t_id, t_title)) = archived {
            self.archive_unlinked_md(
                &old_name,
                old_content,
                b_id,
                b_name,
                t_id,
                t_title,
                String::new(),
                String::new(),
                current_ms,
            );
        }
        true
    }

    pub fn update_deleted_subtask_markdown(
        &mut self,
        task_id: &str,
        deleted_at_ms: i64,
        subtask_id: &str,
        file_name: String,
        content: String,
        current_ms: i64,
    ) -> bool {
        let is_unlink = file_name.trim().is_empty() && content.trim().is_empty();
        let archived: Option<(String, String, String, String, String, String, String)> = {
            let Some(entry) = self
                .deleted_history
                .iter_mut()
                .find(|d| d.task.id == task_id && d.deleted_at_ms == deleted_at_ms)
            else {
                return false;
            };
            let b_id = entry.bucket_id.clone();
            let b_name = entry.bucket_name.clone();
            let t_title = entry.task.title.clone();
            let Some(sub) = entry.task.subtasks.iter_mut().find(|s| s.id == subtask_id) else {
                return false;
            };
            let prev = if is_unlink && sub.has_markdown() {
                Some((
                    sub.md_file_name.clone(),
                    sub.md_content.clone(),
                    b_id,
                    b_name,
                    t_title,
                    sub.id.clone(),
                    sub.title.clone(),
                ))
            } else {
                None
            };
            sub.md_file_name = file_name;
            sub.md_content = content;
            sub.md_updated_at_ms = current_ms;
            sub.updated_at_ms = sub.updated_at_ms.max(current_ms);
            entry.task.updated_at_ms = entry.task.updated_at_ms.max(current_ms);
            prev
        };
        if let Some((old_name, old_content, b_id, b_name, t_title, s_id, s_title)) = archived {
            self.archive_unlinked_md(
                &old_name,
                old_content,
                b_id,
                b_name,
                task_id.to_string(),
                t_title,
                s_id,
                s_title,
                current_ms,
            );
        }
        true
    }

    #[allow(clippy::too_many_arguments)]
    fn archive_unlinked_md(
        &mut self,
        file_name: &str,
        content: String,
        bucket_id: String,
        bucket_name: String,
        task_id: String,
        task_title: String,
        subtask_id: String,
        subtask_title: String,
        current_ms: i64,
    ) {
        let fallback_title = if subtask_title.trim().is_empty() {
            &task_title
        } else {
            &subtask_title
        };
        let resolved_name = sanitize_md_filename(file_name, fallback_title);
        self.unlinked_md_history.insert(
            0,
            UnlinkedMdEntry {
                id: new_id("umd"),
                file_name: resolved_name,
                content,
                bucket_id,
                bucket_name,
                task_id,
                task_title,
                subtask_id,
                subtask_title,
                is_pinned: false,
                pinned_updated_at_ms: 0,
                unlinked_at_ms: current_ms,
            },
        );
    }

    pub fn update_task_markdown(
        &mut self,
        bucket_id: &str,
        task_id: &str,
        file_name: String,
        content: String,
        current_ms: i64,
    ) -> bool {
        let is_unlink = file_name.trim().is_empty() && content.trim().is_empty();
        let archived: Option<(String, String, String, String, String)> = {
            let Some(bucket) = self.buckets.iter_mut().find(|b| b.id == bucket_id) else {
                return false;
            };
            let b_name = bucket.name.clone();
            let Some(task) = bucket.tasks.iter_mut().find(|t| t.id == task_id) else {
                return false;
            };
            let prev = if is_unlink && task.has_markdown() {
                Some((
                    task.md_file_name.clone(),
                    task.md_content.clone(),
                    b_name,
                    task.id.clone(),
                    task.title.clone(),
                ))
            } else {
                None
            };
            task.md_file_name = file_name;
            task.md_content = content;
            task.md_updated_at_ms = current_ms;
            task.updated_at_ms = task.updated_at_ms.max(current_ms);
            bucket.updated_at_ms = bucket.updated_at_ms.max(current_ms);
            prev
        };
        if let Some((old_name, old_content, b_name, t_id, t_title)) = archived {
            self.archive_unlinked_md(
                &old_name,
                old_content,
                bucket_id.to_string(),
                b_name,
                t_id,
                t_title,
                String::new(),
                String::new(),
                current_ms,
            );
        }
        self.deleted_buckets.retain(|db| db.id != bucket_id);
        true
    }

    pub fn update_subtask_markdown(
        &mut self,
        bucket_id: &str,
        task_id: &str,
        subtask_id: &str,
        file_name: String,
        content: String,
        current_ms: i64,
    ) -> bool {
        let is_unlink = file_name.trim().is_empty() && content.trim().is_empty();
        let archived: Option<(String, String, String, String, String, String)> = {
            let Some(bucket) = self.buckets.iter_mut().find(|b| b.id == bucket_id) else {
                return false;
            };
            let b_name = bucket.name.clone();
            let Some(task) = bucket.tasks.iter_mut().find(|t| t.id == task_id) else {
                return false;
            };
            let t_title = task.title.clone();
            let Some(sub) = task.subtasks.iter_mut().find(|s| s.id == subtask_id) else {
                return false;
            };
            let prev = if is_unlink && sub.has_markdown() {
                Some((
                    sub.md_file_name.clone(),
                    sub.md_content.clone(),
                    b_name,
                    t_title,
                    sub.id.clone(),
                    sub.title.clone(),
                ))
            } else {
                None
            };
            sub.md_file_name = file_name;
            sub.md_content = content;
            sub.md_updated_at_ms = current_ms;
            sub.updated_at_ms = sub.updated_at_ms.max(current_ms);
            task.updated_at_ms = task.updated_at_ms.max(current_ms);
            bucket.updated_at_ms = bucket.updated_at_ms.max(current_ms);
            prev
        };
        if let Some((old_name, old_content, b_name, t_title, s_id, s_title)) = archived {
            self.archive_unlinked_md(
                &old_name,
                old_content,
                bucket_id.to_string(),
                b_name,
                task_id.to_string(),
                t_title,
                s_id,
                s_title,
                current_ms,
            );
        }
        self.deleted_buckets.retain(|db| db.id != bucket_id);
        true
    }

    pub fn toggle_unlinked_md_pinned(&mut self, id: &str, current_ms: i64) -> bool {
        let Some(entry) = self.unlinked_md_history.iter_mut().find(|e| e.id == id) else {
            return false;
        };
        entry.is_pinned = !entry.is_pinned;
        entry.pinned_updated_at_ms = current_ms;
        true
    }

    pub fn permanently_delete_unlinked_md(&mut self, id: &str, current_ms: i64) -> bool {
        let before = self.unlinked_md_history.len();
        self.unlinked_md_history
            .retain(|e| !(e.id == id && !e.is_pinned));
        if self.unlinked_md_history.len() != before {
            self.purged_unlinked_md.retain(|p| p.id != id);
            self.purged_unlinked_md.push(PurgedUnlinkedMdTombstone {
                id: id.to_string(),
                purged_at_ms: current_ms,
            });
            true
        } else {
            false
        }
    }

    pub fn restore_unlinked_md(&mut self, id: &str, current_ms: i64) -> bool {
        let Some(pos) = self.unlinked_md_history.iter().position(|e| e.id == id) else {
            return false;
        };
        let entry = self.unlinked_md_history.remove(pos);
        self.purged_unlinked_md.retain(|p| p.id != entry.id);
        self.purged_unlinked_md.push(PurgedUnlinkedMdTombstone {
            id: entry.id.clone(),
            purged_at_ms: current_ms,
        });

        let target_pos = self
            .buckets
            .iter()
            .position(|b| b.id == entry.bucket_id && b.tasks.iter().any(|t| t.id == entry.task_id))
            .and_then(|bi| {
                self.buckets[bi]
                    .tasks
                    .iter()
                    .position(|t| t.id == entry.task_id)
                    .map(|ti| (bi, ti))
            })
            .or_else(|| {
                self.buckets.iter().enumerate().find_map(|(bi, b)| {
                    b.tasks
                        .iter()
                        .position(|t| t.id == entry.task_id)
                        .map(|ti| (bi, ti))
                })
            });

        if let Some((bi, ti)) = target_pos {
            let b_id = self.buckets[bi].id.clone();
            let b_name = self.buckets[bi].name.clone();
            let mut displaced: Option<(String, String, String, String, String, String)> = None;
            {
                let bucket = &mut self.buckets[bi];
                bucket.updated_at_ms = bucket.updated_at_ms.max(current_ms);
                let task = &mut bucket.tasks[ti];
                task.updated_at_ms = task.updated_at_ms.max(current_ms);
                if entry.subtask_id.is_empty() {
                    if task.has_markdown() {
                        displaced = Some((
                            task.md_file_name.clone(),
                            task.md_content.clone(),
                            task.id.clone(),
                            task.title.clone(),
                            String::new(),
                            String::new(),
                        ));
                    }
                    task.md_file_name = entry.file_name;
                    task.md_content = entry.content;
                    task.md_updated_at_ms = current_ms;
                } else if let Some(sub) = task.subtasks.iter_mut().find(|s| s.id == entry.subtask_id)
                {
                    if sub.has_markdown() {
                        displaced = Some((
                            sub.md_file_name.clone(),
                            sub.md_content.clone(),
                            task.id.clone(),
                            task.title.clone(),
                            sub.id.clone(),
                            sub.title.clone(),
                        ));
                    }
                    sub.md_file_name = entry.file_name;
                    sub.md_content = entry.content;
                    sub.md_updated_at_ms = current_ms;
                    sub.updated_at_ms = sub.updated_at_ms.max(current_ms);
                } else {
                    let sub_title = if entry.subtask_title.trim().is_empty() {
                        md_filename_stem(&entry.file_name)
                    } else {
                        entry.subtask_title.trim().to_string()
                    };
                    task.deleted_subtasks.retain(|ds| ds.id != entry.subtask_id);
                    task.subtasks.push(SubTask {
                        id: entry.subtask_id,
                        title: sub_title,
                        take_time_minutes: 0,
                        done: false,
                        created_at_ms: current_ms,
                        updated_at_ms: current_ms,
                        title_updated_at_ms: current_ms,
                        take_time_updated_at_ms: current_ms,
                        done_updated_at_ms: current_ms,
                        md_file_name: entry.file_name,
                        md_content: entry.content,
                        md_updated_at_ms: current_ms,
                    });
                    sort_subtasks_in_place(&mut task.subtasks);
                }
            }
            self.deleted_buckets.retain(|db| db.id != b_id);
            if let Some((old_name, old_content, t_id, t_title, s_id, s_title)) = displaced {
                self.archive_unlinked_md(
                    &old_name,
                    old_content,
                    b_id,
                    b_name,
                    t_id,
                    t_title,
                    s_id,
                    s_title,
                    current_ms,
                );
            }
            return true;
        }

        let b_idx = self.ensure_or_recreate_bucket(&entry.bucket_id, &entry.bucket_name, current_ms);
        let fallback_title = if !entry.subtask_title.trim().is_empty() {
            entry.subtask_title.trim().to_string()
        } else if !entry.task_title.trim().is_empty() {
            entry.task_title.trim().to_string()
        } else {
            md_filename_stem(&entry.file_name)
        };
        self.buckets[b_idx].tasks.push(TaskNote {
            id: new_id("task"),
            title: fallback_title,
            description: String::new(),
            take_time_minutes: 0,
            manual_take_time: false,
            deadline_at_ms: 0,
            created_at_ms: current_ms,
            updated_at_ms: current_ms,
            title_updated_at_ms: current_ms,
            description_updated_at_ms: current_ms,
            take_time_updated_at_ms: current_ms,
            deadline_updated_at_ms: current_ms,
            bucket_updated_at_ms: current_ms,
            is_important: false,
            important_updated_at_ms: current_ms,
            is_pinned: false,
            pinned_updated_at_ms: current_ms,
            is_sub_notes_visible: false,
            sub_notes_visible_updated_at_ms: current_ms,
            md_file_name: entry.file_name,
            md_content: entry.content,
            md_updated_at_ms: current_ms,
            subtasks: Vec::new(),
            deleted_subtasks: Vec::new(),
        });
        true
    }

    pub fn active_unlinked_md_history(&self, current_ms: i64) -> Vec<&UnlinkedMdEntry> {
        let mut active: Vec<&UnlinkedMdEntry> = self
            .unlinked_md_history
            .iter()
            .filter(|e| !e.is_expired(current_ms))
            .collect();
        active.sort_by(|a, b| {
            b.unlinked_at_ms
                .cmp(&a.unlinked_at_ms)
                .then_with(|| a.id.cmp(&b.id))
        });
        active
    }

    pub fn same_sync_content(&self, other: &HotState) -> bool {
        self.buckets == other.buckets
            && self.widget_bindings == other.widget_bindings
            && self.timer == other.timer
            && self.deleted_history == other.deleted_history
            && self.deleted_buckets == other.deleted_buckets
            && self.purged_tasks == other.purged_tasks
            && self.unlinked_md_history == other.unlinked_md_history
            && self.purged_unlinked_md == other.purged_unlinked_md
    }

    /// Fine-grained CRDT / per-field LWW merge for direct LAN / hotspot sync between Android and Linux.
    pub fn merge_with(&self, remote: &HotState, current_ms: i64) -> HotState {
        #[derive(Clone)]
        struct BucketMeta {
            name: String,
            created_at_ms: i64,
            updated_at_ms: i64,
            name_updated_at_ms: i64,
            sort_order: i32,
            order_updated_at_ms: i64,
        }

        struct ActiveCandidate {
            bucket_id: String,
            bucket_name: String,
            bucket_ts: i64,
            task: TaskNote,
        }

        // 1. Merge deleted bucket tombstones
        let mut del_buckets_map: HashMap<String, i64> = HashMap::new();
        for src in [self, remote] {
            for db in &src.deleted_buckets {
                if current_ms - db.deleted_at_ms >= HISTORY_RETENTION_MS {
                    continue;
                }
                del_buckets_map
                    .entry(db.id.clone())
                    .and_modify(|prev| *prev = (*prev).max(db.deleted_at_ms))
                    .or_insert(db.deleted_at_ms);
            }
        }

        // 2. Merge purged task tombstones
        let mut purged_map: HashMap<String, i64> = HashMap::new();
        for src in [self, remote] {
            for pt in &src.purged_tasks {
                if current_ms - pt.purged_at_ms >= HISTORY_RETENTION_MS {
                    continue;
                }
                purged_map
                    .entry(pt.task_id.clone())
                    .and_modify(|prev| *prev = (*prev).max(pt.purged_at_ms))
                    .or_insert(pt.purged_at_ms);
            }
        }

        // 3. Merge bucket metadata with per-field name and order LWW
        let mut bucket_meta: HashMap<String, BucketMeta> = HashMap::new();
        for src in [self, remote] {
            for b in &src.buckets {
                let b_name_ts = b.effective_name_ts();
                let b_eff_updated = b
                    .updated_at_ms
                    .max(b.created_at_ms)
                    .max(b_name_ts)
                    .max(b.order_updated_at_ms);
                bucket_meta
                    .entry(b.id.clone())
                    .and_modify(|existing| {
                        let ex_name_ts = existing.name_updated_at_ms;
                        if b_name_ts > ex_name_ts
                            || (b_name_ts == ex_name_ts && b.name >= existing.name)
                        {
                            existing.name = b.name.clone();
                            existing.name_updated_at_ms = b_name_ts;
                        }
                        if b.order_updated_at_ms > existing.order_updated_at_ms
                            || (b.order_updated_at_ms == existing.order_updated_at_ms
                                && b.sort_order < existing.sort_order)
                        {
                            existing.sort_order = b.sort_order;
                            existing.order_updated_at_ms = b.order_updated_at_ms;
                        }
                        existing.created_at_ms =
                            min_nonzero(existing.created_at_ms, b.created_at_ms);
                        existing.updated_at_ms = existing
                            .updated_at_ms
                            .max(b_eff_updated)
                            .max(existing.name_updated_at_ms)
                            .max(existing.order_updated_at_ms);
                    })
                    .or_insert(BucketMeta {
                        name: b.name.clone(),
                        created_at_ms: b.created_at_ms,
                        updated_at_ms: b_eff_updated,
                        name_updated_at_ms: b_name_ts,
                        sort_order: b.sort_order,
                        order_updated_at_ms: b.order_updated_at_ms,
                    });
            }
        }

        // 4. Merge active tasks field-by-field and deleted_history entries per task ID
        let mut active_candidates: HashMap<String, ActiveCandidate> = HashMap::new();
        for src in [self, remote] {
            for b in &src.buckets {
                for t in &b.tasks {
                    let t_bucket_ts = t.effective_bucket_ts();
                    match active_candidates.get_mut(&t.id) {
                        None => {
                            active_candidates.insert(
                                t.id.clone(),
                                ActiveCandidate {
                                    bucket_id: b.id.clone(),
                                    bucket_name: b.name.clone(),
                                    bucket_ts: t_bucket_ts,
                                    task: t.clone(),
                                },
                            );
                        }
                        Some(existing) => {
                            let merged_task = existing.task.merge_fields_with(t, current_ms);
                            let pick_new_bucket = t_bucket_ts > existing.bucket_ts
                                || (t_bucket_ts == existing.bucket_ts
                                    && (&b.id, &b.name)
                                        >= (&existing.bucket_id, &existing.bucket_name));
                            if pick_new_bucket {
                                existing.bucket_id = b.id.clone();
                                existing.bucket_name = b.name.clone();
                                existing.bucket_ts = t_bucket_ts;
                            }
                            existing.task = merged_task;
                        }
                    }
                }
            }
        }

        let mut deleted_candidates: HashMap<String, DeletedTaskEntry> = HashMap::new();
        for src in [self, remote] {
            for d in &src.deleted_history {
                if d.is_expired(current_ms) {
                    continue;
                }
                match deleted_candidates.get_mut(&d.task.id) {
                    None => {
                        deleted_candidates.insert(d.task.id.clone(), d.clone());
                    }
                    Some(existing) => {
                        let merged_inner = existing.task.merge_fields_with(&d.task, current_ms);
                        let pick_new = d.deleted_at_ms > existing.deleted_at_ms
                            || (d.deleted_at_ms == existing.deleted_at_ms
                                && (&d.bucket_id, &d.bucket_name)
                                    >= (&existing.bucket_id, &existing.bucket_name));
                        if pick_new {
                            *existing = DeletedTaskEntry {
                                task: merged_inner,
                                bucket_id: d.bucket_id.clone(),
                                bucket_name: d.bucket_name.clone(),
                                deleted_at_ms: d.deleted_at_ms,
                            };
                        } else {
                            existing.task = merged_inner;
                        }
                    }
                }
            }
        }

        // 5. Resolve Active vs Deleted vs Purged per task ID
        let mut all_task_ids: std::collections::BTreeSet<String> = std::collections::BTreeSet::new();
        all_task_ids.extend(active_candidates.keys().cloned());
        all_task_ids.extend(deleted_candidates.keys().cloned());

        let mut active_by_bucket: HashMap<String, Vec<TaskNote>> = HashMap::new();
        let mut active_bucket_names: HashMap<String, String> = HashMap::new();
        let mut max_task_ts_by_bucket: HashMap<String, i64> = HashMap::new();
        let mut merged_history: Vec<DeletedTaskEntry> = Vec::new();

        for task_id in all_task_ids {
            let active_opt = active_candidates.remove(&task_id);
            let deleted_opt = deleted_candidates.remove(&task_id);
            let purged_at = purged_map.get(&task_id).copied();

            match (active_opt, deleted_opt) {
                (Some(act), Some(del)) => {
                    let act_ts = act.task.effective_updated_at_ms();
                    let del_ts = del.deleted_at_ms;
                    let top_ts = act_ts.max(del_ts);
                    if let Some(p_ts) = purged_at {
                        if p_ts >= top_ts {
                            continue;
                        }
                    }
                    if act_ts >= del_ts {
                        active_bucket_names
                            .entry(act.bucket_id.clone())
                            .or_insert(act.bucket_name);
                        max_task_ts_by_bucket
                            .entry(act.bucket_id.clone())
                            .and_modify(|prev| *prev = (*prev).max(act_ts))
                            .or_insert(act_ts);
                        active_by_bucket
                            .entry(act.bucket_id)
                            .or_default()
                            .push(act.task);
                    } else {
                        merged_history.push(del);
                    }
                }
                (Some(act), None) => {
                    let act_ts = act.task.effective_updated_at_ms();
                    if let Some(p_ts) = purged_at {
                        if p_ts >= act_ts {
                            continue;
                        }
                    }
                    active_bucket_names
                        .entry(act.bucket_id.clone())
                        .or_insert(act.bucket_name);
                    max_task_ts_by_bucket
                        .entry(act.bucket_id.clone())
                        .and_modify(|prev| *prev = (*prev).max(act_ts))
                        .or_insert(act_ts);
                    active_by_bucket
                        .entry(act.bucket_id)
                        .or_default()
                        .push(act.task);
                }
                (None, Some(del)) => {
                    if let Some(p_ts) = purged_at {
                        if p_ts >= del.deleted_at_ms {
                            continue;
                        }
                    }
                    merged_history.push(del);
                }
                (None, None) => {}
            }
        }

        // 6. Reconstruct buckets, keeping any bucket with surviving active tasks or newer update
        let mut merged_buckets: Vec<TaskBucket> = Vec::new();
        for (id, meta) in bucket_meta {
            let mut tasks = active_by_bucket.remove(&id).unwrap_or_default();
            tasks.sort_by(|a, b| {
                a.created_at_ms
                    .cmp(&b.created_at_ms)
                    .then_with(|| a.id.cmp(&b.id))
            });
            let has_tasks = !tasks.is_empty();
            let eff_updated = meta.updated_at_ms.max(meta.created_at_ms);
            if let Some(&del_at) = del_buckets_map.get(&id) {
                if del_at >= eff_updated && !has_tasks {
                    continue;
                }
                del_buckets_map.remove(&id);
                let max_task_ts = max_task_ts_by_bucket.get(&id).copied().unwrap_or(0);
                let revived_updated = eff_updated.max(max_task_ts).max(del_at + 1);
                merged_buckets.push(TaskBucket {
                    id,
                    name: meta.name,
                    tasks,
                    created_at_ms: meta.created_at_ms,
                    updated_at_ms: revived_updated,
                    name_updated_at_ms: meta.name_updated_at_ms,
                    sort_order: meta.sort_order,
                    order_updated_at_ms: meta.order_updated_at_ms,
                });
            } else {
                merged_buckets.push(TaskBucket {
                    id,
                    name: meta.name,
                    tasks,
                    created_at_ms: meta.created_at_ms,
                    updated_at_ms: meta.updated_at_ms,
                    name_updated_at_ms: meta.name_updated_at_ms,
                    sort_order: meta.sort_order,
                    order_updated_at_ms: meta.order_updated_at_ms,
                });
            }
        }

        for (b_id, mut tasks) in active_by_bucket {
            if tasks.is_empty() {
                continue;
            }
            tasks.sort_by(|a, b| {
                a.created_at_ms
                    .cmp(&b.created_at_ms)
                    .then_with(|| a.id.cmp(&b.id))
            });
            del_buckets_map.remove(&b_id);
            let b_name = active_bucket_names
                .remove(&b_id)
                .unwrap_or_else(|| TaskBucket::DEFAULT_NAME.to_string());
            let max_task_ts = max_task_ts_by_bucket.get(&b_id).copied().unwrap_or(current_ms);
            merged_buckets.push(TaskBucket {
                id: b_id,
                name: b_name,
                tasks,
                created_at_ms: current_ms,
                updated_at_ms: max_task_ts.max(current_ms),
                name_updated_at_ms: current_ms,
                sort_order: 0,
                order_updated_at_ms: 0,
            });
        }

        merged_buckets.sort_by(|a, b| {
            let a_ord = if a.order_updated_at_ms > 0 { 0 } else { 1 };
            let b_ord = if b.order_updated_at_ms > 0 { 0 } else { 1 };
            let a_pos = if a.order_updated_at_ms > 0 { a.sort_order } else { 0 };
            let b_pos = if b.order_updated_at_ms > 0 { b.sort_order } else { 0 };
            a_ord
                .cmp(&b_ord)
                .then_with(|| a_pos.cmp(&b_pos))
                .then_with(|| a.created_at_ms.cmp(&b.created_at_ms))
                .then_with(|| a.id.cmp(&b.id))
        });

        merged_history.sort_by(|a, b| {
            b.deleted_at_ms
                .cmp(&a.deleted_at_ms)
                .then_with(|| a.task.id.cmp(&b.task.id))
        });

        let mut merged_del_buckets: Vec<DeletedBucketTombstone> = del_buckets_map
            .into_iter()
            .map(|(id, deleted_at_ms)| DeletedBucketTombstone { id, deleted_at_ms })
            .collect();
        merged_del_buckets.sort_by(|a, b| a.id.cmp(&b.id));

        let mut merged_purged: Vec<PurgedTaskTombstone> = purged_map
            .into_iter()
            .map(|(task_id, purged_at_ms)| PurgedTaskTombstone {
                task_id,
                purged_at_ms,
            })
            .collect();
        merged_purged.sort_by(|a, b| a.task_id.cmp(&b.task_id));

        let mut purged_unlinked_map: HashMap<String, i64> = HashMap::new();
        for src in [self, remote] {
            for pu in &src.purged_unlinked_md {
                if current_ms - pu.purged_at_ms >= HISTORY_RETENTION_MS {
                    continue;
                }
                purged_unlinked_map
                    .entry(pu.id.clone())
                    .and_modify(|prev| *prev = (*prev).max(pu.purged_at_ms))
                    .or_insert(pu.purged_at_ms);
            }
        }

        let mut unlinked_candidates: HashMap<String, UnlinkedMdEntry> = HashMap::new();
        for src in [self, remote] {
            for u in &src.unlinked_md_history {
                if u.is_expired(current_ms) {
                    continue;
                }
                match unlinked_candidates.get_mut(&u.id) {
                    None => {
                        unlinked_candidates.insert(u.id.clone(), u.clone());
                    }
                    Some(existing) => {
                        let a_pin_ts = existing.pinned_updated_at_ms;
                        let b_pin_ts = u.pinned_updated_at_ms;
                        let (merged_pinned, merged_pin_ts) = if b_pin_ts > a_pin_ts
                            || (b_pin_ts == a_pin_ts && (u.is_pinned && !existing.is_pinned))
                        {
                            (u.is_pinned, b_pin_ts)
                        } else {
                            (existing.is_pinned, a_pin_ts)
                        };
                        let pick_new = u.unlinked_at_ms > existing.unlinked_at_ms
                            || (u.unlinked_at_ms == existing.unlinked_at_ms
                                && (&u.content, &u.file_name)
                                    >= (&existing.content, &existing.file_name));
                        if pick_new {
                            *existing = u.clone();
                        }
                        existing.is_pinned = merged_pinned;
                        existing.pinned_updated_at_ms = merged_pin_ts;
                    }
                }
            }
        }

        let mut merged_unlinked_md: Vec<UnlinkedMdEntry> = unlinked_candidates
            .into_values()
            .filter(|u| {
                purged_unlinked_map
                    .get(&u.id)
                    .map_or(true, |&p_ts| p_ts < u.effective_updated_at_ms())
            })
            .collect();
        merged_unlinked_md.sort_by(|a, b| {
            b.unlinked_at_ms
                .cmp(&a.unlinked_at_ms)
                .then_with(|| a.id.cmp(&b.id))
        });

        let mut merged_purged_unlinked: Vec<PurgedUnlinkedMdTombstone> = purged_unlinked_map
            .into_iter()
            .map(|(id, purged_at_ms)| PurgedUnlinkedMdTombstone { id, purged_at_ms })
            .collect();
        merged_purged_unlinked.sort_by(|a, b| a.id.cmp(&b.id));

        let mut bindings = remote.widget_bindings.clone();
        for (k, v) in &self.widget_bindings {
            bindings.insert(k.clone(), v.clone());
        }

        let timer = self.timer.merge_with(&remote.timer);

        let mut out = HotState {
            version: self.version.max(remote.version).max(4),
            theme: self.theme,
            buckets: merged_buckets,
            widget_bindings: bindings,
            timer,
            deleted_history: merged_history,
            deleted_buckets: merged_del_buckets,
            purged_tasks: merged_purged,
            unlinked_md_history: merged_unlinked_md,
            purged_unlinked_md: merged_purged_unlinked,
        };
        out.ensure_default_bucket();
        out
    }

    pub fn deleted_grouped_by_bucket(&self) -> Vec<(String, String, Vec<&DeletedTaskEntry>)> {
        let mut groups: Vec<(String, String, Vec<&DeletedTaskEntry>)> = Vec::new();
        for entry in &self.deleted_history {
            if let Some(g) = groups.iter_mut().find(|(id, _, _)| id == &entry.bucket_id) {
                g.2.push(entry);
            } else {
                groups.push((
                    entry.bucket_id.clone(),
                    entry.bucket_name.clone(),
                    vec![entry],
                ));
            }
        }
        for (_, _, entries) in &mut groups {
            entries.sort_by(|a, b| b.deleted_at_ms.cmp(&a.deleted_at_ms));
        }
        groups
    }
}

/// Helper to parse a `YYYY-MM-DD HH:MM` local datetime string into epoch ms.
pub fn parse_local_datetime_input(date_str: &str, time_str: &str) -> Option<i64> {
    let combined = format!("{} {}", date_str.trim(), time_str.trim());
    let naive = chrono::NaiveDateTime::parse_from_str(&combined, "%Y-%m-%d %H:%M").ok()?;
    Local
        .from_local_datetime(&naive)
        .single()
        .or_else(|| Local.from_local_datetime(&naive).earliest())
        .map(|dt: DateTime<Local>| dt.timestamp_millis())
}

pub fn format_date_time_inputs(ms: i64) -> (String, String) {
    match Local.timestamp_millis_opt(ms).single() {
        Some(dt) => (
            dt.format("%Y-%m-%d").to_string(),
            dt.format("%H:%M").to_string(),
        ),
        None => {
            let now = Local::now();
            (
                now.format("%Y-%m-%d").to_string(),
                now.format("%H:%M").to_string(),
            )
        }
    }
}

pub fn sort_subtasks_in_place(subtasks: &mut [SubTask]) {
    subtasks.sort_by(|a, b| {
        let a_time = if a.take_time_minutes == 0 {
            u32::MAX
        } else {
            a.take_time_minutes
        };
        let b_time = if b.take_time_minutes == 0 {
            u32::MAX
        } else {
            b.take_time_minutes
        };
        a.done
            .cmp(&b.done)
            .then_with(|| a_time.cmp(&b_time))
            .then_with(|| a.created_at_ms.cmp(&b.created_at_ms))
            .then_with(|| a.title.to_lowercase().cmp(&b.title.to_lowercase()))
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_task(id: &str, title: &str, take_mins: u32, deadline: i64) -> TaskNote {
        TaskNote {
            id: id.to_string(),
            title: title.to_string(),
            take_time_minutes: take_mins,
            deadline_at_ms: deadline,
            created_at_ms: 1000,
            updated_at_ms: 1000,
            ..Default::default()
        }
    }

    fn sample_sub(id: &str, title: &str, take_mins: u32, done: bool, created_at_ms: i64) -> SubTask {
        SubTask {
            id: id.into(),
            title: title.into(),
            take_time_minutes: take_mins,
            done,
            created_at_ms,
            ..Default::default()
        }
    }

    #[test]
    fn bucket_orders_tasks_by_take_time_then_deadline() {
        let mut bucket = TaskBucket::default_bucket();
        bucket.tasks.push(sample_task("t1", "Long", 60, 5000));
        bucket.tasks.push(sample_task("t2", "Short later", 15, 9000));
        bucket.tasks.push(sample_task("t3", "Short sooner", 15, 4000));

        let ordered_tasks = bucket.ordered_tasks();
        let ordered: Vec<&str> = ordered_tasks.iter().map(|t| t.id.as_str()).collect();
        assert_eq!(ordered, vec!["t3", "t2", "t1"]);
    }

    #[test]
    fn subtasks_sort_unchecked_first_then_by_time() {
        let mut task = sample_task("t1", "Main", 60, 10_000);
        task.subtasks = vec![
            sample_sub("s1", "Done short", 5, true, 1),
            sample_sub("s2", "Todo long", 25, false, 2),
            sample_sub("s3", "Todo short", 10, false, 3),
        ];
        let ordered_subs = task.ordered_subtasks();
        let ordered: Vec<&str> = ordered_subs.iter().map(|s| s.id.as_str()).collect();
        assert_eq!(ordered, vec!["s3", "s2", "s1"]);
    }

    #[test]
    fn deadline_urgency_scales_from_clear_to_full_white() {
        let now = 1_000_000_000;
        let far = sample_task("far", "Far", 15, now + DEADLINE_HORIZON_MS + 10_000);
        let overdue = sample_task("due", "Due", 15, now - 1000);

        assert_eq!(far.deadline_color_level(now), 0);
        assert!(!far.uses_dark_text(now));
        assert_eq!(overdue.deadline_color_level(now), 10);
        assert!(overdue.uses_dark_text(now));
    }

    #[test]
    fn overdue_tasks_partitioned_and_formatted_without_overdue_or_due_tag() {
        let now = 1_764_579_600_000i64;
        let upcoming = sample_task("u1", "Upcoming", 20, now + 86_400_000);
        let overdue = sample_task("o1", "Late", 10, now - 60_000);
        let mut bucket = TaskBucket::default_bucket();
        bucket.tasks = vec![upcoming.clone(), overdue.clone()];

        let active = bucket.active_tasks(now);
        let overdue_list = bucket.overdue_tasks(now);
        assert_eq!(active.iter().map(|t| t.title.as_str()).collect::<Vec<_>>(), vec!["Upcoming"]);
        assert_eq!(overdue_list.iter().map(|t| t.title.as_str()).collect::<Vec<_>>(), vec!["Late"]);

        let up_label = upcoming.formatted_deadline(now);
        let ov_label = overdue.formatted_deadline(now);
        assert!(up_label.starts_with("Due "));
        assert!(!ov_label.contains("Overdue"));
        assert!(!ov_label.starts_with("Due "));
    }

    #[test]
    fn unset_duration_and_deadline_stay_empty_and_not_auto_calculated() {
        let now = 1_764_579_600_000i64;
        let sub_a = sample_sub("s1", "A", 15, false, 1);
        let sub_b = sample_sub("s2", "B", 0, false, 2);
        let task = TaskNote::from_edit(
            None,
            "t1".into(),
            "Main".into(),
            String::new(),
            0,
            false,
            0,
            false,
            false,
            false,
            vec![sub_a, sub_b],
            now,
        );

        assert_eq!(task.take_time_minutes, 0);
        assert!(!task.has_take_time());
        assert_eq!(task.formatted_take_time(), "");
        assert_eq!(task.deadline_at_ms, 0);
        assert!(!task.has_deadline());
        assert_eq!(task.formatted_deadline(now), "");
        assert!(!task.is_overdue(now));
        assert_eq!(task.deadline_color_level(now), 0);

        let ordered_subs = task.ordered_subtasks();
        assert_eq!(ordered_subs[0].id, "s1");
        assert!(ordered_subs[0].has_take_time());
        assert_eq!(ordered_subs[1].id, "s2");
        assert!(!ordered_subs[1].has_take_time());
        assert_eq!(ordered_subs[1].formatted_take_time(), "");

        // Merging must not re-attach a duration or overwrite cleared 0 values
        let merged = task.merge_fields_with(&task, now);
        assert_eq!(merged.take_time_minutes, 0);
        assert_eq!(merged.deadline_at_ms, 0);
        assert_eq!(merged.subtasks.iter().find(|s| s.id == "s2").unwrap().take_time_minutes, 0);
    }

    #[test]
    fn bucket_sorts_unset_duration_and_deadline_after_explicit_values() {
        let now = 1_764_579_600_000i64;
        let mut bucket = TaskBucket::default_bucket();
        bucket.tasks.push(sample_task("unset", "No details", 0, 0));
        bucket.tasks.push(sample_task("timed", "Timed", 15, 0));
        bucket.tasks.push(sample_task("dl_only", "Deadline only", 0, now + 86_400_000));

        let active = bucket.active_tasks(now);
        let ordered_ids: Vec<&str> = active.iter().map(|t| t.id.as_str()).collect();
        assert_eq!(ordered_ids, vec!["timed", "dl_only", "unset"]);
    }

    #[test]
    fn deleted_history_30_day_retention_and_restore() {
        let now = 10_000_000_000i64;
        let mut st = HotState::default();
        st.buckets[0].tasks.push(sample_task("t1", "Recover me", 25, now + 100_000));

        assert!(st.delete_task(TaskBucket::DEFAULT_ID, "t1", now));
        assert!(st.buckets[0].tasks.is_empty());
        assert_eq!(st.deleted_history.len(), 1);

        let del_task_id = st.deleted_history[0].task.id.clone();
        let del_at = st.deleted_history[0].deleted_at_ms;
        assert!(st.restore_deleted_task(&del_task_id, del_at, now + 5000));
        assert_eq!(st.buckets[0].tasks.len(), 1);
        assert!(st.deleted_history.is_empty());

        // Expiry after 30 days
        st.buckets[0].tasks.push(sample_task("t2", "Old", 15, now + 100_000));
        assert!(st.delete_task(TaskBucket::DEFAULT_ID, "t2", now));
        assert!(!st.purge_expired_history(now + HISTORY_RETENTION_MS - 1000));
        assert!(st.purge_expired_history(now + HISTORY_RETENTION_MS + 1));
        assert!(st.deleted_history.is_empty());
    }

    #[test]
    fn android_hot_state_json_roundtrip_and_merge() {
        let android_json = r#"{
            "version": 4,
            "buckets": [{
                "id": "bucket_default",
                "name": "Task Bucket",
                "createdAtMs": 0,
                "tasks": [{
                    "id": "t_android",
                    "title": "From Android",
                    "description": "Synced note",
                    "takeTimeMinutes": 25,
                    "deadlineAtMs": 2000000000000,
                    "createdAtMs": 1000,
                    "updatedAtMs": 5000,
                    "isSubNotesVisible": false,
                    "subtasks": [{
                        "id": "s1",
                        "title": "Sub 1",
                        "takeTimeMinutes": 10,
                        "done": false,
                        "createdAtMs": 1000
                    }]
                }]
            }],
            "widgetBindings": {"12": "bucket_default"},
            "timer": {
                "durationMinutes": 25,
                "remainingSeconds": 1500,
                "isRunning": false,
                "endsAtMs": null,
                "hasStarted": false
            },
            "deletedHistory": [{
                "task": {
                    "id": "t_del",
                    "title": "Deleted on Android",
                    "description": "",
                    "takeTimeMinutes": 15,
                    "deadlineAtMs": 2000000000000,
                    "createdAtMs": 1000,
                    "updatedAtMs": 2000,
                    "isSubNotesVisible": false,
                    "subtasks": []
                },
                "bucketId": "bucket_default",
                "bucketName": "Task Bucket",
                "deletedAtMs": 9000
            }]
        }"#;

        let remote: HotState = serde_json::from_str(android_json).expect("parse Android JSON");
        assert_eq!(remote.widget_bindings.get("12").map(String::as_str), Some("bucket_default"));
        assert_eq!(remote.buckets[0].tasks[0].id, "t_android");
        assert_eq!(remote.deleted_history[0].task.id, "t_del");

        let mut local = HotState::default();
        local.buckets[0].tasks.push(sample_task("t_linux", "From Linux", 15, 2_000_000_000_000));
        let merged = local.merge_with(&remote, 10_000);
        assert_eq!(merged.buckets[0].tasks.len(), 2);
        assert_eq!(merged.deleted_history.len(), 1);
        assert_eq!(merged.widget_bindings.get("12").map(String::as_str), Some("bucket_default"));
    }

    #[test]
    fn merge_preserves_other_devices_default_bucket_tasks_even_if_local_deleted_default_bucket() {
        let now = 50_000;

        // Device A created a custom bucket "Work" and deleted its empty "Task Bucket" (bucket_default)
        let mut dev_a = HotState::default();
        dev_a.buckets.push(TaskBucket {
            id: "bucket_work".to_string(),
            name: "Work".to_string(),
            tasks: vec![sample_task("t_work", "Work task", 25, now + 100_000)],
            created_at_ms: 10_000,
            updated_at_ms: 10_000,
            name_updated_at_ms: 10_000,
            ..Default::default()
        });
        assert!(dev_a.delete_bucket(TaskBucket::DEFAULT_ID, 20_000));
        assert_eq!(dev_a.buckets.len(), 1);

        // Device B still uses its default "Task Bucket" (created_at=0, updated_at=0) and has an active task
        let mut dev_b = HotState::default();
        dev_b.buckets[0]
            .tasks
            .push(sample_task("t_b", "Phone task", 15, now + 100_000));

        // Sync in both directions must keep BOTH buckets and BOTH tasks without wiping Device B's bucket
        let merged_a = dev_a.merge_with(&dev_b, now);
        let merged_b = dev_b.merge_with(&dev_a, now);

        for merged in [&merged_a, &merged_b] {
            assert_eq!(merged.buckets.len(), 2);
            let def_b = merged
                .buckets
                .iter()
                .find(|b| b.id == TaskBucket::DEFAULT_ID)
                .expect("default bucket preserved");
            assert_eq!(def_b.tasks.len(), 1);
            assert_eq!(def_b.tasks[0].id, "t_b");
            assert!(def_b.updated_at_ms > 20_000);

            let work_b = merged
                .buckets
                .iter()
                .find(|b| b.id == "bucket_work")
                .expect("work bucket preserved");
            assert_eq!(work_b.tasks.len(), 1);
            assert_eq!(work_b.tasks[0].id, "t_work");
            assert!(merged.deleted_buckets.is_empty());
        }
    }

    #[test]
    fn merge_respects_bucket_delete_when_no_unsynced_active_tasks_remain() {
        let now = 50_000;
        let shared_task = sample_task("t_shared", "Shared", 20, now + 100_000);

        let mut dev_a = HotState::default();
        dev_a.buckets.push(TaskBucket {
            id: "bucket_custom".to_string(),
            name: "Custom".to_string(),
            tasks: vec![shared_task.clone()],
            created_at_ms: 5_000,
            updated_at_ms: 5_000,
            name_updated_at_ms: 5_000,
            ..Default::default()
        });
        let dev_b = dev_a.clone();

        // Device A deletes the custom bucket (moving shared_task to deleted_history)
        assert!(dev_a.delete_bucket("bucket_custom", 20_000));

        let merged_a = dev_a.merge_with(&dev_b, now);
        let merged_b = dev_b.merge_with(&dev_a, now);

        for merged in [&merged_a, &merged_b] {
            assert_eq!(merged.buckets.len(), 1);
            assert_eq!(merged.buckets[0].id, TaskBucket::DEFAULT_ID);
            assert_eq!(merged.deleted_history.len(), 1);
            assert_eq!(merged.deleted_history[0].task.id, "t_shared");
            assert_eq!(merged.deleted_buckets.len(), 1);
            assert_eq!(merged.deleted_buckets[0].id, "bucket_custom");
        }
    }

    #[test]
    fn fine_grained_crdt_merges_fields_subtasks_moves_and_bucket_names_commutatively() {
        let base_ts = 10_000i64;
        let now = 50_000i64;

        let base_sub1 = SubTask {
            id: "s1".into(),
            title: "Sub 1".into(),
            take_time_minutes: 10,
            done: false,
            created_at_ms: base_ts,
            updated_at_ms: base_ts,
            title_updated_at_ms: base_ts,
            take_time_updated_at_ms: base_ts,
            done_updated_at_ms: base_ts,
            ..Default::default()
        };
        let base_sub2 = SubTask {
            id: "s2".into(),
            title: "Sub 2 (to delete)".into(),
            take_time_minutes: 15,
            done: false,
            created_at_ms: base_ts + 1,
            updated_at_ms: base_ts,
            title_updated_at_ms: base_ts,
            take_time_updated_at_ms: base_ts,
            done_updated_at_ms: base_ts,
            ..Default::default()
        };
        let base_task = TaskNote::from_edit(
            None,
            "t1".into(),
            "Original Title".into(),
            "Original Desc".into(),
            25,
            false,
            base_ts + 500_000,
            false,
            false,
            false,
            vec![base_sub1.clone(), base_sub2.clone()],
            base_ts,
        );

        let b1 = TaskBucket {
            id: "b1".into(),
            name: "Inbox".into(),
            tasks: vec![base_task.clone()],
            created_at_ms: base_ts,
            updated_at_ms: base_ts,
            name_updated_at_ms: base_ts,
            ..Default::default()
        };
        let b2 = TaskBucket {
            id: "b2".into(),
            name: "Deep Work".into(),
            tasks: vec![],
            created_at_ms: base_ts + 5,
            updated_at_ms: base_ts,
            name_updated_at_ms: base_ts,
            ..Default::default()
        };

        // Device A offline: edits description at 20_000, checks s1 at 21_000, deletes s2 at 22_000,
        // and renames b1 to "Inbox Renamed" at 20_000.
        let mut s1_checked = base_sub1.clone();
        s1_checked.done = true;
        s1_checked.done_updated_at_ms = 21_000;
        s1_checked.updated_at_ms = 21_000;
        let task_a = TaskNote::from_edit(
            Some(&base_task),
            "t1".into(),
            "Original Title".into(),
            "Updated Desc from A".into(),
            25,
            false,
            base_ts + 500_000,
            false,
            true,
            false,
            vec![s1_checked],
            22_000,
        );
        let mut dev_a = HotState::default();
        dev_a.buckets = vec![
            TaskBucket {
                id: "b1".into(),
                name: "Inbox Renamed".into(),
                tasks: vec![task_a],
                created_at_ms: base_ts,
                updated_at_ms: 22_000,
                name_updated_at_ms: 20_000,
                ..Default::default()
            },
            b2.clone(),
        ];
        dev_a.timer = dev_a.timer.start(23_000);

        // Device B offline: edits title at 19_000, edits deadline at 24_000, adds s3 at 20_500,
        // moves t1 to b2 at 25_000, and adds another task to b1 at 25_000 (without touching b1 name).
        let sub3 = SubTask {
            id: "s3".into(),
            title: "Sub 3 from B".into(),
            take_time_minutes: 10,
            done: false,
            created_at_ms: 20_500,
            updated_at_ms: 20_500,
            title_updated_at_ms: 20_500,
            take_time_updated_at_ms: 20_500,
            done_updated_at_ms: 20_500,
            ..Default::default()
        };
        let task_b = TaskNote::from_edit(
            Some(&base_task),
            "t1".into(),
            "New Title from B".into(),
            "Original Desc".into(),
            25,
            false,
            base_ts + 900_000,
            true,
            false,
            false,
            vec![base_sub1, base_sub2, sub3],
            25_000,
        );
        let mut dev_b = HotState::default();
        dev_b.buckets = vec![
            TaskBucket {
                id: "b1".into(),
                name: "Inbox".into(),
                tasks: vec![sample_task("t2", "Extra B1", 15, now + 100_000)],
                created_at_ms: base_ts,
                updated_at_ms: 25_000,
                name_updated_at_ms: base_ts,
                ..Default::default()
            },
            TaskBucket {
                id: "b2".into(),
                name: "Deep Work".into(),
                tasks: vec![task_b],
                created_at_ms: base_ts + 5,
                updated_at_ms: 25_000,
                name_updated_at_ms: base_ts,
                ..Default::default()
            },
        ];
        dev_b.timer = dev_b.timer.reset_at(Some(45), 18_000);

        let ab = dev_a.merge_with(&dev_b, now);
        let ba = dev_b.merge_with(&dev_a, now);
        assert_eq!(ab, ba, "CRDT merge must be strictly commutative");

        let merged_b1 = ab.buckets.iter().find(|b| b.id == "b1").unwrap();
        assert_eq!(merged_b1.name, "Inbox Renamed");
        assert_eq!(merged_b1.tasks.len(), 1);
        assert_eq!(merged_b1.tasks[0].id, "t2");

        let merged_b2 = ab.buckets.iter().find(|b| b.id == "b2").unwrap();
        assert_eq!(merged_b2.tasks.len(), 1);
        let merged_t1 = &merged_b2.tasks[0];
        assert_eq!(merged_t1.title, "New Title from B");
        assert_eq!(merged_t1.description, "Updated Desc from A");
        assert_eq!(merged_t1.deadline_at_ms, base_ts + 900_000);

        let sub_ids: Vec<&str> = merged_t1.subtasks.iter().map(|s| s.id.as_str()).collect();
        assert_eq!(sub_ids, vec!["s1", "s3"]);
        assert!(merged_t1.subtasks.iter().find(|s| s.id == "s1").unwrap().done);
        assert_eq!(merged_t1.deleted_subtasks.len(), 1);
        assert_eq!(merged_t1.deleted_subtasks[0].id, "s2");
        assert_eq!(ab.timer.updated_at_ms, 23_000);
        assert!(ab.timer.is_running);
    }

    #[test]
    fn pinned_task_sorts_first_blocks_delete_and_30_day_expiry_until_unpinned() {
        let now = 1_764_579_600_000;
        let mut st = HotState::default();
        st.buckets.push(TaskBucket {
            id: "b_work".into(),
            name: "Work".into(),
            tasks: vec![
                TaskNote::from_edit(
                    None,
                    "t_quick".into(),
                    "Quick".into(),
                    "".into(),
                    10,
                    true,
                    now + 86_400_000,
                    false,
                    false,
                    false,
                    vec![],
                    now,
                ),
                TaskNote::from_edit(
                    None,
                    "t_pinned".into(),
                    "Long Pinned".into(),
                    "".into(),
                    90,
                    true,
                    now + 86_400_000,
                    false,
                    false,
                    true,
                    vec![],
                    now,
                ),
            ],
            created_at_ms: now,
            updated_at_ms: now,
            name_updated_at_ms: now,
            ..Default::default()
        });

        let ordered = st.buckets[1].ordered_tasks();
        assert_eq!(ordered[0].id, "t_pinned");
        assert_eq!(ordered[1].id, "t_quick");

        // Pinned task & its bucket cannot be deleted while pinned
        assert!(!st.delete_task("b_work", "t_pinned", now + 100));
        assert!(!st.delete_bucket("b_work", now + 100));

        // Unpinning allows deleting
        assert!(st.toggle_task_pinned("b_work", "t_pinned", now + 200));
        assert!(st.delete_task("b_work", "t_pinned", now + 300));
        assert_eq!(st.deleted_history.len(), 1);

        // Pin inside deleted history -> survives permanent delete and 35-day auto-purge
        assert!(st.toggle_deleted_task_pinned("t_pinned", now + 300, now + 400));
        assert!(st.deleted_history[0].formatted_deleted_meta(now + 400).ends_with("Pinned"));
        assert!(!st.permanently_delete_history("t_pinned", now + 300, now + 500));
        assert!(!st.purge_expired_history(now + HISTORY_RETENTION_MS + 5 * 86_400_000));
        assert_eq!(st.deleted_history.len(), 1);

        // Unpin after 35 days -> expires on next purge
        assert!(st.toggle_deleted_task_pinned("t_pinned", now + 300, now + HISTORY_RETENTION_MS + 5 * 86_400_000 + 1));
        assert!(st.purge_expired_history(now + HISTORY_RETENTION_MS + 5 * 86_400_000 + 2));
        assert!(st.deleted_history.is_empty());
    }

    #[test]
    fn markdown_fields_preserve_on_edit_merge_commutatively_and_mirror_to_disk() {
        let base_ts = 100_000i64;
        let sub = SubTask {
            id: "s1".into(),
            title: "Sub".into(),
            take_time_minutes: 10,
            created_at_ms: base_ts,
            updated_at_ms: base_ts,
            ..Default::default()
        };
        let mut dev_a = HotState::default();
        dev_a.buckets[0].tasks.push(TaskNote::from_edit(
            None,
            "t1".into(),
            "Spec Task".into(),
            "".into(),
            25,
            false,
            base_ts + 86_400_000,
            false,
            false,
            false,
            vec![sub],
            base_ts,
        ));
        let dev_b = dev_a.clone();

        // Device A attaches .md to task and subtask at t=110_000
        assert!(dev_a.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            "spec.md".into(),
            "# Architecture\n\n- [ ] Step 1".into(),
            110_000
        ));
        assert!(dev_a.update_subtask_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            "s1",
            "sub-notes.md".into(),
            "## Subtask Details".into(),
            111_000
        ));

        // Device B edits task title & deadline later at t=120_000 without touching markdown
        let edited_b = TaskNote::from_edit(
            Some(&dev_b.buckets[0].tasks[0]),
            "t1".into(),
            "Spec Task Renamed".into(),
            "".into(),
            25,
            false,
            base_ts + 172_800_000,
            false,
            true,
            false,
            dev_b.buckets[0].tasks[0].subtasks.clone(),
            120_000,
        );
        let mut dev_b_edited = dev_b.clone();
        dev_b_edited.buckets[0].tasks[0] = edited_b;

        let ab = dev_a.merge_with(&dev_b_edited, 130_000);
        let ba = dev_b_edited.merge_with(&dev_a, 130_000);
        assert_eq!(ab, ba);

        let merged_t = &ab.buckets[0].tasks[0];
        assert_eq!(merged_t.title, "Spec Task Renamed");
        assert!(merged_t.is_important);
        assert_eq!(merged_t.md_file_name, "spec.md");
        assert_eq!(merged_t.md_content, "# Architecture\n\n- [ ] Step 1");
        assert_eq!(merged_t.subtasks[0].md_file_name, "sub-notes.md");
        assert_eq!(merged_t.subtasks[0].md_content, "## Subtask Details");

        // Save to SQLite + disk mirror and reload
        let dir = std::env::temp_dir().join(format!("ram_notes_md_test_{}", now_ms()));
        let _ = std::fs::remove_dir_all(&dir);
        crate::storage::save_state(&dir, &ab).expect("save state");
        let reloaded = crate::storage::load_state(&dir);
        assert_eq!(reloaded.buckets[0].tasks[0].md_file_name, "spec.md");
        assert_eq!(
            reloaded.buckets[0].tasks[0].subtasks[0].md_file_name,
            "sub-notes.md"
        );
        let task_md_file = crate::storage::md_doc_disk_path(&dir, "t1", "spec.md", "Spec Task");
        let sub_md_file = crate::storage::md_doc_disk_path(&dir, "s1", "sub-notes.md", "Sub");
        assert_eq!(
            std::fs::read_to_string(&task_md_file).unwrap(),
            "# Architecture\n\n- [ ] Step 1"
        );
        assert_eq!(
            std::fs::read_to_string(&sub_md_file).unwrap(),
            "## Subtask Details"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn reorder_buckets_moves_and_preserves_all_buckets() {
        let mut st = HotState::default();
        st.buckets.push(TaskBucket {
            id: "b2".into(),
            name: "Bucket 2".into(),
            ..Default::default()
        });
        st.buckets.push(TaskBucket {
            id: "b3".into(),
            name: "Bucket 3".into(),
            ..Default::default()
        });
        let order = vec!["b3".to_string(), TaskBucket::DEFAULT_ID.to_string(), "b2".to_string()];
        assert!(st.reorder_buckets(&order, 5_000));
        let ids: Vec<&str> = st.buckets.iter().map(|b| b.id.as_str()).collect();
        assert_eq!(ids, vec!["b3", TaskBucket::DEFAULT_ID, "b2"]);
        assert_eq!(st.buckets[0].sort_order, 0);
        assert_eq!(st.buckets[1].sort_order, 1);
        assert_eq!(st.buckets[2].sort_order, 2);
        assert_eq!(st.buckets[0].order_updated_at_ms, 5_000);
        assert!(!st.reorder_buckets(&order, 6_000));
    }

    #[test]
    fn merge_syncs_bucket_order_and_subtask_visibility_commutatively() {
        let now = 100_000;
        let base_sub = sample_sub("s1", "Sub 1", 10, false, 1_000);
        let base_task = TaskNote::from_edit(
            None,
            "t1".into(),
            "Main Task".into(),
            "".into(),
            25,
            false,
            now + 86_400_000,
            false,
            false,
            false,
            vec![base_sub],
            1_000,
        );

        let b1 = TaskBucket {
            id: "b1".into(),
            name: "First".into(),
            tasks: vec![base_task.clone()],
            created_at_ms: 1_000,
            updated_at_ms: 1_000,
            name_updated_at_ms: 1_000,
            ..Default::default()
        };
        let b2 = TaskBucket {
            id: "b2".into(),
            name: "Second".into(),
            tasks: vec![],
            created_at_ms: 2_000,
            updated_at_ms: 2_000,
            name_updated_at_ms: 2_000,
            ..Default::default()
        };
        let b3 = TaskBucket {
            id: "b3".into(),
            name: "Third".into(),
            tasks: vec![],
            created_at_ms: 3_000,
            updated_at_ms: 3_000,
            name_updated_at_ms: 3_000,
            ..Default::default()
        };

        // Device A reorders buckets to [b3, b1, b2] at 20_000 and opens t1 subtasks at 21_000.
        let mut dev_a = HotState {
            buckets: vec![b1.clone(), b2.clone(), b3.clone()],
            ..Default::default()
        };
        assert!(dev_a.reorder_buckets(&["b3".into(), "b1".into(), "b2".into()], 20_000));
        dev_a.buckets[1].tasks[0].is_sub_notes_visible = true;
        dev_a.buckets[1].tasks[0].sub_notes_visible_updated_at_ms = 21_000;
        dev_a.buckets[1].tasks[0].updated_at_ms = 21_000;

        // Device B keeps creation order (order_updated_at_ms = 0) and edits task title at 25_000
        // without touching sub_notes_visible_updated_at_ms (remains 0).
        let mut task_b = base_task;
        task_b.title = "Edited Title on B".into();
        task_b.title_updated_at_ms = 25_000;
        task_b.updated_at_ms = 25_000;
        let dev_b = HotState {
            buckets: vec![
                TaskBucket {
                    tasks: vec![task_b],
                    ..b1
                },
                b2,
                b3,
            ],
            ..Default::default()
        };

        let ab = dev_a.merge_with(&dev_b, now);
        let ba = dev_b.merge_with(&dev_a, now);
        assert_eq!(ab, ba);
        let ids: Vec<&str> = ab.buckets.iter().map(|b| b.id.as_str()).collect();
        assert_eq!(ids, vec!["b3", "b1", "b2"]);
        let merged_t1 = &ab.buckets[1].tasks[0];
        assert_eq!(merged_t1.title, "Edited Title on B");
        assert!(merged_t1.is_sub_notes_visible);
        assert_eq!(merged_t1.sub_notes_visible_updated_at_ms, 21_000);

        // Now Device B collapses subtasks later at 30_000 and reorders to [b2, b3, b1] at 31_000.
        let mut dev_b2 = ab.clone();
        assert!(dev_b2.reorder_buckets(&["b2".into(), "b3".into(), "b1".into()], 31_000));
        dev_b2.buckets[2].tasks[0].is_sub_notes_visible = false;
        dev_b2.buckets[2].tasks[0].sub_notes_visible_updated_at_ms = 30_000;
        dev_b2.buckets[2].tasks[0].updated_at_ms = 30_000;

        let ab2 = dev_a.merge_with(&dev_b2, now);
        let ba2 = dev_b2.merge_with(&dev_a, now);
        assert_eq!(ab2, ba2);
        let ids2: Vec<&str> = ab2.buckets.iter().map(|b| b.id.as_str()).collect();
        assert_eq!(ids2, vec!["b2", "b3", "b1"]);
        assert!(!ab2.buckets[2].tasks[0].is_sub_notes_visible);
        assert_eq!(ab2.buckets[2].tasks[0].sub_notes_visible_updated_at_ms, 30_000);
    }

    #[test]
    fn unlinked_md_bucket_archive_pin_delete_restore_and_30_day_retention() {
        let now = 1_764_579_600_000i64;
        let mut st = HotState::default();
        let mut t1 = sample_task("t1", "Design Spec", 25, now + 86_400_000);
        t1.subtasks.push(sample_sub("s1", "Sub Design", 10, false, now));
        st.buckets[0].tasks.push(t1);

        // Unlinking when no markdown exists does not create history entry
        assert!(st.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            String::new(),
            String::new(),
            now + 100
        ));
        assert!(st.unlinked_md_history.is_empty());

        // Link task & subtask markdown, then unlink both
        assert!(st.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            "spec.md".into(),
            "# Main Spec".into(),
            now + 200
        ));
        assert!(st.update_subtask_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            "s1",
            "sub-notes.md".into(),
            "## Sub Notes".into(),
            now + 300
        ));

        assert!(st.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            String::new(),
            String::new(),
            now + 1000
        ));
        assert!(st.update_subtask_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            "s1",
            String::new(),
            String::new(),
            now + 2000
        ));

        assert_eq!(st.unlinked_md_history.len(), 2);
        let active = st.active_unlinked_md_history(now + 2000);
        assert_eq!(active[0].file_name, "sub-notes.md");
        assert_eq!(active[1].file_name, "spec.md");

        let sub_entry_id = active[0].id.clone();
        let task_entry_id = active[1].id.clone();

        // Pinning prevents permanent delete and prevents 30-day expiry
        assert!(st.toggle_unlinked_md_pinned(&task_entry_id, now + 3000));
        assert!(!st.permanently_delete_unlinked_md(&task_entry_id, now + 4000));
        assert_eq!(st.unlinked_md_history.len(), 2);

        // After 30 days, unpinned sub_entry expires while pinned task_entry survives
        assert!(st.purge_expired_history(now + 2000 + HISTORY_RETENTION_MS + 1));
        assert_eq!(st.unlinked_md_history.len(), 1);
        assert_eq!(st.unlinked_md_history[0].id, task_entry_id);

        // Unpinning allows permanent delete and records tombstone
        assert!(st.toggle_unlinked_md_pinned(&task_entry_id, now + 5000));
        assert!(st.permanently_delete_unlinked_md(&task_entry_id, now + 6000));
        assert!(st.unlinked_md_history.is_empty());
        assert_eq!(st.purged_unlinked_md.len(), 1);

        // Re-link, unlink, then delete the original task and verify restore recreates a task with the .md
        assert!(st.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            "orphan.md".into(),
            "# Orphaned Content".into(),
            now + 7000
        ));
        assert!(st.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            String::new(),
            String::new(),
            now + 8000
        ));
        let orphan_id = st.unlinked_md_history[0].id.clone();
        assert!(st.delete_task(TaskBucket::DEFAULT_ID, "t1", now + 9000));
        assert!(st.buckets[0].tasks.is_empty());

        assert!(st.restore_unlinked_md(&orphan_id, now + 10_000));
        assert!(st.unlinked_md_history.is_empty());
        assert_eq!(st.buckets[0].tasks.len(), 1);
        assert_eq!(st.buckets[0].tasks[0].md_file_name, "orphan.md");
        assert_eq!(st.buckets[0].tasks[0].md_content, "# Orphaned Content");

        // Unused sub_entry_id check
        assert!(!sub_entry_id.is_empty());
    }

    #[test]
    fn unlinked_md_sync_merge_pin_and_purge_tombstones() {
        let now = 1_764_579_600_000i64;
        let mut dev_a = HotState::default();
        dev_a.buckets[0].tasks.push(sample_task("t1", "Task", 25, now + 86_400_000));
        dev_a.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            "notes.md".into(),
            "# Shared".into(),
            now + 100,
        );
        dev_a.update_task_markdown(
            TaskBucket::DEFAULT_ID,
            "t1",
            String::new(),
            String::new(),
            now + 200,
        );
        let entry_id = dev_a.unlinked_md_history[0].id.clone();

        // Sync to device B
        let mut dev_b = dev_a.merge_with(&HotState::default(), now + 300);
        assert_eq!(dev_b.unlinked_md_history.len(), 1);

        // Device A pins, Device B does not -> pin wins
        assert!(dev_a.toggle_unlinked_md_pinned(&entry_id, now + 400));
        let merged_pin = dev_a.merge_with(&dev_b, now + 500);
        assert_eq!(merged_pin, dev_b.merge_with(&dev_a, now + 500));
        assert!(merged_pin.unlinked_md_history[0].is_pinned);

        // Sync pinned state to dev_b, then dev_b unpins and permanently deletes -> purge tombstone wins
        dev_b = merged_pin.clone();
        assert!(dev_b.toggle_unlinked_md_pinned(&entry_id, now + 600));
        assert!(dev_b.permanently_delete_unlinked_md(&entry_id, now + 700));
        let merged_purged = dev_a.merge_with(&dev_b, now + 800);
        assert_eq!(merged_purged, dev_b.merge_with(&dev_a, now + 800));
        assert!(merged_purged.unlinked_md_history.is_empty());
    }

    #[test]
    fn deleted_history_sub_notes_subtask_and_markdown_helpers() {
        let now = 1_764_579_600_000i64;
        let mut st = HotState::default();
        let mut task = sample_task("t1", "Deleted with details", 30, now + 86_400_000);
        task.description = "Subtitle description".into();
        task.is_sub_notes_visible = false;
        task.subtasks.push(SubTask {
            id: "s1".into(),
            title: "First sub".into(),
            take_time_minutes: 10,
            take_time_updated_at_ms: now,
            title_updated_at_ms: now,
            done: false,
            done_updated_at_ms: now,
            md_file_name: "sub.md".into(),
            md_content: "# Sub".into(),
            md_updated_at_ms: now,
            created_at_ms: now,
            updated_at_ms: now,
        });
        st.buckets[0].tasks.push(task);
        assert!(st.delete_task(TaskBucket::DEFAULT_ID, "t1", now + 100));
        let del_at = st.deleted_history[0].deleted_at_ms;

        assert!(st.toggle_deleted_task_sub_notes("t1", del_at, now + 200));
        assert!(st.deleted_history[0].task.is_sub_notes_visible);

        assert!(st.toggle_deleted_subtask_done("t1", del_at, "s1", true, now + 300));
        assert!(st.deleted_history[0].task.subtasks[0].done);

        assert!(st.update_deleted_task_markdown(
            "t1",
            del_at,
            "task.md".into(),
            "# Deleted Task".into(),
            now + 400
        ));
        assert_eq!(st.deleted_history[0].task.md_file_name, "task.md");

        assert!(st.update_deleted_subtask_markdown(
            "t1",
            del_at,
            "s1",
            "sub_updated.md".into(),
            "# Sub Updated".into(),
            now + 500
        ));
        assert_eq!(
            st.deleted_history[0].task.subtasks[0].md_file_name,
            "sub_updated.md"
        );
    }
}

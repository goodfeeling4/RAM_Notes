use chrono::{DateTime, Local, TimeZone};
use serde::{Deserialize, Serialize};
use std::cmp::Ordering;
use std::collections::{BTreeMap, HashMap};

pub const DEFAULT_SUBTASK_MINUTES: u32 = 10;
pub const DEFAULT_TASK_MINUTES: u32 = 25;
pub const DEADLINE_HORIZON_MS: i64 = 7 * 24 * 60 * 60 * 1000; // 7 days
pub const HISTORY_RETENTION_DAYS: i64 = 30;
pub const HISTORY_RETENTION_MS: i64 = HISTORY_RETENTION_DAYS * 24 * 60 * 60 * 1000;

pub const BLUE_R: u8 = 37;
pub const BLUE_G: u8 = 99;
pub const BLUE_B: u8 = 235;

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
        }
    }

    pub fn reset(&self, new_duration_minutes: Option<u32>) -> Self {
        let mins = new_duration_minutes.unwrap_or(self.duration_minutes).max(1);
        Self::initial(mins)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SubTask {
    pub id: String,
    pub title: String,
    #[serde(default = "default_subtask_minutes")]
    pub take_time_minutes: u32,
    #[serde(default)]
    pub done: bool,
    #[serde(default)]
    pub created_at_ms: i64,
}

fn default_subtask_minutes() -> u32 {
    DEFAULT_SUBTASK_MINUTES
}

impl SubTask {
    pub fn formatted_take_time(&self) -> String {
        format_minutes_label(self.take_time_minutes)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TaskNote {
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub description: String,
    #[serde(default = "default_task_minutes")]
    pub take_time_minutes: u32,
    #[serde(default)]
    pub manual_take_time: bool,
    pub deadline_at_ms: i64,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
    #[serde(default)]
    pub is_sub_notes_visible: bool,
    #[serde(default)]
    pub subtasks: Vec<SubTask>,
}

fn default_task_minutes() -> u32 {
    DEFAULT_TASK_MINUTES
}

impl TaskNote {
    pub fn has_sub_notes(&self) -> bool {
        !self.description.trim().is_empty() || !self.subtasks.is_empty()
    }

    pub fn total_subtasks_minutes(&self) -> u32 {
        self.subtasks.iter().map(|s| s.take_time_minutes).sum()
    }

    pub fn max_allowed_for_subtask(&self, exclude_subtask_id: Option<&str>) -> Option<u32> {
        if !self.manual_take_time {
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

    pub fn enforce_time_constraints(&mut self) {
        let sum = self.total_subtasks_minutes();
        if !self.manual_take_time && sum > self.take_time_minutes {
            self.take_time_minutes = sum.max(1);
        }
    }

    pub fn ordered_subtasks(&self) -> Vec<SubTask> {
        let mut out = self.subtasks.clone();
        out.sort_by(|a, b| {
            a.done
                .cmp(&b.done)
                .then_with(|| a.take_time_minutes.cmp(&b.take_time_minutes))
                .then_with(|| a.created_at_ms.cmp(&b.created_at_ms))
                .then_with(|| a.title.to_lowercase().cmp(&b.title.to_lowercase()))
        });
        out
    }

    pub fn formatted_take_time(&self) -> String {
        format_minutes_label(self.take_time_minutes)
    }

    pub fn formatted_deadline(&self, current_ms: i64) -> String {
        let formatted = format_timestamp_local(self.deadline_at_ms);
        if self.deadline_at_ms <= current_ms {
            format!("Overdue · {formatted}")
        } else {
            format!("Due {formatted}")
        }
    }

    /// 0.0 (far from deadline -> clear) to 1.0 (at/past deadline -> full blue).
    pub fn deadline_urgency(&self, current_ms: i64) -> f32 {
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

    pub fn uses_light_text(&self, current_ms: i64) -> bool {
        self.deadline_color_level(current_ms) >= 5
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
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
        }
    }

    /// Ordered by required time ascending, then deadline, then creation time.
    pub fn ordered_tasks(&self) -> Vec<TaskNote> {
        let mut out = self.tasks.clone();
        out.sort_by(|a, b| {
            a.take_time_minutes
                .cmp(&b.take_time_minutes)
                .then_with(|| a.deadline_at_ms.cmp(&b.deadline_at_ms))
                .then_with(|| a.created_at_ms.cmp(&b.created_at_ms))
        });
        out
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
        current_ms - self.deleted_at_ms >= HISTORY_RETENTION_MS
    }

    pub fn days_remaining(&self, current_ms: i64) -> i64 {
        let elapsed = (current_ms - self.deleted_at_ms).max(0);
        let remaining_ms = (HISTORY_RETENTION_MS - elapsed).max(0);
        (remaining_ms + 86_399_999) / 86_400_000
    }

    pub fn formatted_deleted_meta(&self, current_ms: i64) -> String {
        let dt_str = format_timestamp_local(self.deleted_at_ms);
        let days = self.days_remaining(current_ms);
        format!("Deleted {dt_str} · {days}d left")
    }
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
        let before = self.deleted_history.len() + self.deleted_buckets.len() + self.purged_tasks.len();
        self.deleted_history.retain(|e| !e.is_expired(current_ms));
        self.deleted_buckets
            .retain(|b| current_ms - b.deleted_at_ms < HISTORY_RETENTION_MS);
        self.purged_tasks
            .retain(|p| current_ms - p.purged_at_ms < HISTORY_RETENTION_MS);
        let after = self.deleted_history.len() + self.deleted_buckets.len() + self.purged_tasks.len();
        before != after
    }

    pub fn delete_bucket(&mut self, bucket_id: &str, current_ms: i64) -> bool {
        if self.buckets.len() <= 1 {
            return false;
        }
        let Some(pos) = self.buckets.iter().position(|b| b.id == bucket_id) else {
            return false;
        };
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

    pub fn delete_task(&mut self, bucket_id: &str, task_id: &str, current_ms: i64) -> bool {
        let Some(bucket) = self.buckets.iter_mut().find(|b| b.id == bucket_id) else {
            return false;
        };
        let Some(pos) = bucket.tasks.iter().position(|t| t.id == task_id) else {
            return false;
        };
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
        task.updated_at_ms = current_ms;

        self.deleted_buckets.retain(|b| b.id != entry.bucket_id);
        if let Some(bucket) = self.buckets.iter_mut().find(|b| b.id == entry.bucket_id) {
            bucket.tasks.push(task);
        } else {
            self.buckets.push(TaskBucket {
                id: entry.bucket_id,
                name: entry.bucket_name,
                tasks: vec![task],
                created_at_ms: current_ms,
                updated_at_ms: current_ms,
            });
        }
        true
    }

    pub fn permanently_delete_history(&mut self, task_id: &str, deleted_at_ms: i64, current_ms: i64) -> bool {
        let before = self.deleted_history.len();
        self.deleted_history
            .retain(|d| !(d.task.id == task_id && d.deleted_at_ms == deleted_at_ms));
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

    pub fn same_sync_content(&self, other: &HotState) -> bool {
        self.buckets == other.buckets
            && self.widget_bindings == other.widget_bindings
            && self.timer == other.timer
            && self.deleted_history == other.deleted_history
            && self.deleted_buckets == other.deleted_buckets
            && self.purged_tasks == other.purged_tasks
    }

    /// Last-write-wins merge for direct LAN / hotspot sync between Android and Linux.
    pub fn merge_with(&self, remote: &HotState, current_ms: i64) -> HotState {
        #[derive(Clone)]
        enum Winner {
            Active(String, String, TaskNote, i64),
            Deleted(DeletedTaskEntry, i64),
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

        // 3. Merge bucket metadata (latest updated_at_ms wins for name, skip deleted buckets)
        let mut bucket_meta: Vec<(String, String, i64, i64)> = Vec::new();
        let mut register_bucket = |id: &str, name: &str, created: i64, updated: i64| {
            let eff_updated = updated.max(created);
            if let Some(&del_at) = del_buckets_map.get(id) {
                if del_at >= eff_updated {
                    return;
                }
            }
            if let Some(existing) = bucket_meta.iter_mut().find(|(bid, _, _, _)| bid == id) {
                if eff_updated > existing.3 {
                    existing.1 = name.to_string();
                    existing.3 = eff_updated;
                }
            } else {
                bucket_meta.push((id.to_string(), name.to_string(), created, eff_updated));
            }
        };

        for b in &self.buckets {
            register_bucket(&b.id, &b.name, b.created_at_ms, b.updated_at_ms);
        }
        for b in &remote.buckets {
            register_bucket(&b.id, &b.name, b.created_at_ms, b.updated_at_ms);
        }

        let mut winners: HashMap<String, Winner> = HashMap::new();

        for src in [self, remote] {
            for b in &src.buckets {
                if let Some(&del_at) = del_buckets_map.get(&b.id) {
                    if del_at >= b.updated_at_ms.max(b.created_at_ms) {
                        continue;
                    }
                }
                for t in &b.tasks {
                    let ts = t.updated_at_ms.max(t.created_at_ms);
                    if let Some(&purged_at) = purged_map.get(&t.id) {
                        if purged_at >= ts {
                            continue;
                        }
                    }
                    let replace = match winners.get(&t.id) {
                        None => true,
                        Some(Winner::Active(_, _, _, prev_ts)) => ts > *prev_ts,
                        Some(Winner::Deleted(_, prev_ts)) => ts >= *prev_ts,
                    };
                    if replace {
                        winners.insert(
                            t.id.clone(),
                            Winner::Active(b.id.clone(), b.name.clone(), t.clone(), ts),
                        );
                    }
                }
            }
            for d in &src.deleted_history {
                if d.is_expired(current_ms) {
                    continue;
                }
                let ts = d.deleted_at_ms;
                if let Some(&purged_at) = purged_map.get(&d.task.id) {
                    if purged_at >= ts {
                        continue;
                    }
                }
                let replace = match winners.get(&d.task.id) {
                    None => true,
                    Some(Winner::Active(_, _, _, prev_ts)) => ts > *prev_ts,
                    Some(Winner::Deleted(_, prev_ts)) => ts > *prev_ts,
                };
                if replace {
                    winners.insert(d.task.id.clone(), Winner::Deleted(d.clone(), ts));
                }
            }
        }

        let mut merged_buckets: Vec<TaskBucket> = bucket_meta
            .into_iter()
            .map(|(id, name, created_at_ms, updated_at_ms)| TaskBucket {
                id,
                name,
                tasks: Vec::new(),
                created_at_ms,
                updated_at_ms,
            })
            .collect();
        let mut merged_history: Vec<DeletedTaskEntry> = Vec::new();

        for winner in winners.into_values() {
            match winner {
                Winner::Active(b_id, b_name, task, _) => {
                    if let Some(b) = merged_buckets.iter_mut().find(|b| b.id == b_id) {
                        b.tasks.push(task);
                    } else {
                        merged_buckets.push(TaskBucket {
                            id: b_id,
                            name: b_name,
                            tasks: vec![task],
                            created_at_ms: current_ms,
                            updated_at_ms: current_ms,
                        });
                    }
                }
                Winner::Deleted(entry, _) => {
                    merged_history.push(entry);
                }
            }
        }

        merged_history.sort_by(|a, b| b.deleted_at_ms.cmp(&a.deleted_at_ms));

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

        let mut bindings = remote.widget_bindings.clone();
        for (k, v) in &self.widget_bindings {
            bindings.insert(k.clone(), v.clone());
        }

        let timer = if self.timer.is_running && !remote.timer.is_running {
            self.timer.clone()
        } else if remote.timer.is_running && !self.timer.is_running {
            remote.timer.clone()
        } else {
            self.timer.clone()
        };

        let mut out = HotState {
            version: self.version.max(remote.version).max(4),
            theme: self.theme,
            buckets: merged_buckets,
            widget_bindings: bindings,
            timer,
            deleted_history: merged_history,
            deleted_buckets: merged_del_buckets,
            purged_tasks: merged_purged,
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
        a.done
            .cmp(&b.done)
            .then_with(|| a.take_time_minutes.cmp(&b.take_time_minutes))
            .then_with(|| a.created_at_ms.cmp(&b.created_at_ms))
            .then_with(|| Ordering::Equal)
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_task(id: &str, title: &str, take_mins: u32, deadline: i64) -> TaskNote {
        TaskNote {
            id: id.to_string(),
            title: title.to_string(),
            description: String::new(),
            take_time_minutes: take_mins,
            manual_take_time: false,
            deadline_at_ms: deadline,
            created_at_ms: 1000,
            updated_at_ms: 1000,
            is_sub_notes_visible: false,
            subtasks: Vec::new(),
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
            SubTask { id: "s1".into(), title: "Done short".into(), take_time_minutes: 5, done: true, created_at_ms: 1 },
            SubTask { id: "s2".into(), title: "Todo long".into(), take_time_minutes: 25, done: false, created_at_ms: 2 },
            SubTask { id: "s3".into(), title: "Todo short".into(), take_time_minutes: 10, done: false, created_at_ms: 3 },
        ];
        let ordered_subs = task.ordered_subtasks();
        let ordered: Vec<&str> = ordered_subs.iter().map(|s| s.id.as_str()).collect();
        assert_eq!(ordered, vec!["s3", "s2", "s1"]);
    }

    #[test]
    fn deadline_urgency_scales_from_clear_to_full_blue() {
        let now = 1_000_000_000;
        let far = sample_task("far", "Far", 15, now + DEADLINE_HORIZON_MS + 10_000);
        let overdue = sample_task("due", "Due", 15, now - 1000);

        assert_eq!(far.deadline_color_level(now), 0);
        assert!(!far.uses_light_text(now));
        assert_eq!(overdue.deadline_color_level(now), 10);
        assert!(overdue.uses_light_text(now));
    }

    #[test]
    fn auto_expand_main_time_when_not_manual() {
        let mut task = sample_task("t1", "Main", 10, 5000);
        task.subtasks = vec![
            SubTask { id: "s1".into(), title: "A".into(), take_time_minutes: 15, done: false, created_at_ms: 1 },
            SubTask { id: "s2".into(), title: "B".into(), take_time_minutes: 15, done: false, created_at_ms: 2 },
        ];
        task.enforce_time_constraints();
        assert_eq!(task.take_time_minutes, 30);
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
}

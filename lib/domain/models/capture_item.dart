import 'dart:math' as math;

enum LifecycleStage {
  active,
  coldBuffer,
  keeper,
}

enum CaptureKind {
  parkingLot,
  studyGap,
  studyScaffold,
}

/// Parses inline `!` or `keep:` prefixes used for opt-in permanent archiving.
({String text, bool isKeeper}) parseCaptureInput(String raw) {
  final trimmed = raw.trim();
  if (trimmed.isEmpty) {
    return (text: '', isKeeper: false);
  }
  if (trimmed.startsWith('!')) {
    return (text: trimmed.substring(1).trim(), isKeeper: true);
  }
  final keepMatch = RegExp(
    r'^keep\s*:\s*',
    caseSensitive: false,
  ).firstMatch(trimmed);
  if (keepMatch != null) {
    return (text: trimmed.substring(keepMatch.end).trim(), isKeeper: true);
  }
  return (text: trimmed, isKeeper: false);
}

/// Unified working-memory item with 3-stage auto-expire and opt-in Keeper state.
class CaptureItem {
  const CaptureItem({
    required this.id,
    required this.kind,
    required this.text,
    required this.createdAtMs,
    required this.updatedAtMs,
    required this.stage,
    this.title = '',
    this.archivedAtMs,
  });

  static const int dimStartElapsedDays = 2; // Day 3 (0-indexed: Day 1=0, Day 2=1, Day 3=2)
  static const int coldBufferStartElapsedDays = 5; // Day 6
  static const int autoPurgeElapsedDays = 30; // Day 31

  final String id;
  final CaptureKind kind;
  final String title;
  final String text;
  final int createdAtMs;
  final int updatedAtMs;
  final LifecycleStage stage;
  final int? archivedAtMs;

  int elapsedDays(DateTime now) {
    final created = DateTime.fromMillisecondsSinceEpoch(createdAtMs);
    return math.max(0, now.difference(created).inDays);
  }

  int displayDay(DateTime now) => elapsedDays(now) + 1;

  bool isDimmed(DateTime now) {
    if (stage != LifecycleStage.active) return false;
    final days = elapsedDays(now);
    return days >= dimStartElapsedDays && days < coldBufferStartElapsedDays;
  }

  bool shouldMoveToColdBuffer(DateTime now) {
    return stage == LifecycleStage.active &&
        elapsedDays(now) >= coldBufferStartElapsedDays;
  }

  bool shouldAutoPurge(DateTime now) {
    return stage != LifecycleStage.keeper &&
        elapsedDays(now) >= autoPurgeElapsedDays;
  }

  int daysUntilPurge(DateTime now) {
    return (autoPurgeElapsedDays - elapsedDays(now)).clamp(0, autoPurgeElapsedDays);
  }

  String ageLabel(DateTime now) {
    if (stage == LifecycleStage.keeper) return 'Keeper';
    final elapsed = elapsedDays(now);
    if (elapsed == 0) return 'Today';
    if (elapsed == 1) return 'Day 2';
    if (elapsed < coldBufferStartElapsedDays) {
      return 'Day ${elapsed + 1} · Fading';
    }
    if (elapsed < autoPurgeElapsedDays) {
      return 'Cold · ${daysUntilPurge(now)}d left';
    }
    return 'Purging';
  }

  bool matchesQuery(String normalizedQuery) {
    if (normalizedQuery.isEmpty) return false;
    return title.toLowerCase().contains(normalizedQuery) ||
        text.toLowerCase().contains(normalizedQuery);
  }

  CaptureItem copyWith({
    String? id,
    CaptureKind? kind,
    String? title,
    String? text,
    int? createdAtMs,
    int? updatedAtMs,
    LifecycleStage? stage,
    int? Function()? archivedAtMs,
  }) {
    return CaptureItem(
      id: id ?? this.id,
      kind: kind ?? this.kind,
      title: title ?? this.title,
      text: text ?? this.text,
      createdAtMs: createdAtMs ?? this.createdAtMs,
      updatedAtMs: updatedAtMs ?? this.updatedAtMs,
      stage: stage ?? this.stage,
      archivedAtMs: archivedAtMs != null ? archivedAtMs() : this.archivedAtMs,
    );
  }

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'id': id,
      'kind': kind.name,
      'title': title,
      'text': text,
      'createdAtMs': createdAtMs,
      'updatedAtMs': updatedAtMs,
      'stage': stage.name,
      'archivedAtMs': archivedAtMs,
    };
  }

  factory CaptureItem.fromJson(Map<String, dynamic> json) {
    return CaptureItem(
      id: json['id'] as String? ?? '',
      kind: CaptureKind.values.firstWhere(
        (v) => v.name == json['kind'],
        orElse: () => CaptureKind.parkingLot,
      ),
      title: json['title'] as String? ?? '',
      text: json['text'] as String? ?? '',
      createdAtMs: (json['createdAtMs'] as num?)?.toInt() ?? 0,
      updatedAtMs: (json['updatedAtMs'] as num?)?.toInt() ?? 0,
      stage: LifecycleStage.values.firstWhere(
        (v) => v.name == json['stage'],
        orElse: () => LifecycleStage.active,
      ),
      archivedAtMs: (json['archivedAtMs'] as num?)?.toInt(),
    );
  }
}

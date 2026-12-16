import 'capture_item.dart';
import 'now_card.dart';
import 'study_state.dart';

enum AppMode { focus, study }

enum AppThemePreference { system, light, dark }

/// Root persisted application state stored in `ram_notes_db.json`.
class RamNotesState {
  const RamNotesState({
    required this.version,
    required this.mode,
    required this.themePreference,
    required this.nowCard,
    required this.items,
    required this.study,
    required this.processedOpIds,
    required this.hasDismissedOemHint,
  });

  static const int currentVersion = 1;
  static const int maxProcessedOps = 500;
  static const int maxVisibleParkingItems = 4; // 1 NOW + 4 Parking Lot = 5 max visible cards
  static const int maxVisibleStudyGaps = 4;
  static const int maxVisibleStudyScaffolds = 1;

  factory RamNotesState.initial(DateTime now) {
    return RamNotesState(
      version: currentVersion,
      mode: AppMode.focus,
      themePreference: AppThemePreference.system,
      nowCard: NowCard.empty(now),
      items: const <CaptureItem>[],
      study: StudyState.initial(now),
      processedOpIds: const <String>[],
      hasDismissedOemHint: false,
    );
  }

  final int version;
  final AppMode mode;
  final AppThemePreference themePreference;
  final NowCard nowCard;
  final List<CaptureItem> items;
  final StudyState study;
  final List<String> processedOpIds;
  final bool hasDismissedOemHint;

  List<CaptureItem> activeItemsOfKind(CaptureKind kind) {
    return items
        .where((i) => i.kind == kind && i.stage == LifecycleStage.active)
        .toList()
      ..sort((a, b) => b.createdAtMs.compareTo(a.createdAtMs));
  }

  List<CaptureItem> get activeParkingLot =>
      activeItemsOfKind(CaptureKind.parkingLot);

  List<CaptureItem> get visibleParkingLot =>
      activeParkingLot.take(maxVisibleParkingItems).toList();

  int get parkingOverflowCount =>
      (activeParkingLot.length - maxVisibleParkingItems).clamp(0, 9999);

  List<CaptureItem> get activeStudyGaps =>
      activeItemsOfKind(CaptureKind.studyGap);

  List<CaptureItem> get activeStudyScaffolds =>
      activeItemsOfKind(CaptureKind.studyScaffold);

  List<CaptureItem> get keepers =>
      items.where((i) => i.stage == LifecycleStage.keeper).toList()
        ..sort((a, b) => b.updatedAtMs.compareTo(a.updatedAtMs));

  List<CaptureItem> get coldBuffer =>
      items.where((i) => i.stage == LifecycleStage.coldBuffer).toList()
        ..sort((a, b) => b.updatedAtMs.compareTo(a.updatedAtMs));

  int get visibleFocusCardCount {
    final nowCount = nowCard.isEmpty ? 0 : 1;
    return nowCount + visibleParkingLot.length;
  }

  RamNotesState copyWith({
    int? version,
    AppMode? mode,
    AppThemePreference? themePreference,
    NowCard? nowCard,
    List<CaptureItem>? items,
    StudyState? study,
    List<String>? processedOpIds,
    bool? hasDismissedOemHint,
  }) {
    final rawOps = processedOpIds ?? this.processedOpIds;
    final boundedOps = rawOps.length > maxProcessedOps
        ? rawOps.sublist(rawOps.length - maxProcessedOps)
        : rawOps;
    return RamNotesState(
      version: version ?? this.version,
      mode: mode ?? this.mode,
      themePreference: themePreference ?? this.themePreference,
      nowCard: nowCard ?? this.nowCard,
      items: List<CaptureItem>.unmodifiable(items ?? this.items),
      study: study ?? this.study,
      processedOpIds: List<String>.unmodifiable(boundedOps),
      hasDismissedOemHint: hasDismissedOemHint ?? this.hasDismissedOemHint,
    );
  }

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'version': version,
      'mode': mode.name,
      'themePreference': themePreference.name,
      'nowCard': nowCard.toJson(),
      'items': items.map((i) => i.toJson()).toList(),
      'study': study.toJson(),
      'processedOpIds': processedOpIds,
      'hasDismissedOemHint': hasDismissedOemHint,
    };
  }

  factory RamNotesState.fromJson(Map<String, dynamic> json, DateTime now) {
    final nowJson = json['nowCard'] as Map<String, dynamic>?;
    final studyJson = json['study'] as Map<String, dynamic>?;
    final rawItems = json['items'] as List<dynamic>? ?? const <dynamic>[];
    final rawOps =
        json['processedOpIds'] as List<dynamic>? ?? const <dynamic>[];

    return RamNotesState(
      version: (json['version'] as num?)?.toInt() ?? currentVersion,
      mode: AppMode.values.firstWhere(
        (m) => m.name == json['mode'],
        orElse: () => AppMode.focus,
      ),
      themePreference: AppThemePreference.values.firstWhere(
        (t) => t.name == json['themePreference'],
        orElse: () => AppThemePreference.system,
      ),
      nowCard: nowJson != null ? NowCard.fromJson(nowJson) : NowCard.empty(now),
      items: List<CaptureItem>.unmodifiable(
        rawItems
            .whereType<Map<String, dynamic>>()
            .map(CaptureItem.fromJson)
            .toList(),
      ),
      study: studyJson != null
          ? StudyState.fromJson(studyJson, now)
          : StudyState.initial(now),
      processedOpIds: List<String>.unmodifiable(
        rawOps.whereType<String>().toList(),
      ),
      hasDismissedOemHint: json['hasDismissedOemHint'] as bool? ?? false,
    );
  }
}

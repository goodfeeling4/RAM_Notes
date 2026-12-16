import 'now_card.dart';

/// Tiny JSON snapshot shared with native Android RemoteViews widget (`widget_snapshot.json`).
class WidgetSnapshot {
  const WidgetSnapshot({
    required this.version,
    required this.updatedAtMs,
    required this.now,
    required this.parkingLot,
    required this.totalActiveCount,
  });

  static const int maxParkingItems = 4;

  final int version;
  final int updatedAtMs;
  final WidgetNowSnapshot? now;
  final List<WidgetParkingItemSnapshot> parkingLot;
  final int totalActiveCount;

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'version': version,
      'updatedAtMs': updatedAtMs,
      'now': now?.toJson(),
      'parkingLot': parkingLot.take(maxParkingItems).map((e) => e.toJson()).toList(),
      'totalActiveCount': totalActiveCount,
    };
  }

  factory WidgetSnapshot.fromJson(Map<String, dynamic> json) {
    final nowJson = json['now'] as Map<String, dynamic>?;
    final rawParking =
        json['parkingLot'] as List<dynamic>? ?? const <dynamic>[];
    return WidgetSnapshot(
      version: (json['version'] as num?)?.toInt() ?? 1,
      updatedAtMs: (json['updatedAtMs'] as num?)?.toInt() ?? 0,
      now: nowJson != null ? WidgetNowSnapshot.fromJson(nowJson) : null,
      parkingLot: rawParking
          .whereType<Map<String, dynamic>>()
          .take(maxParkingItems)
          .map(WidgetParkingItemSnapshot.fromJson)
          .toList(),
      totalActiveCount: (json['totalActiveCount'] as num?)?.toInt() ?? 0,
    );
  }
}

class WidgetNowSnapshot {
  const WidgetNowSnapshot({
    required this.id,
    required this.title,
    required this.resumeLine,
    required this.timerDurationSec,
    required this.timerRemainingSec,
    required this.timerEndsAtMs,
    required this.timerRunning,
    required this.timerHasStarted,
    required this.steps,
  });

  final String id;
  final String title;
  final String resumeLine;
  final int timerDurationSec;
  final int timerRemainingSec;
  final int? timerEndsAtMs;
  final bool timerRunning;
  final bool timerHasStarted;
  final List<NowStep> steps;

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'id': id,
      'title': title,
      'resumeLine': resumeLine,
      'timerDurationSec': timerDurationSec,
      'timerRemainingSec': timerRemainingSec,
      'timerEndsAtMs': timerEndsAtMs,
      'timerRunning': timerRunning,
      'timerHasStarted': timerHasStarted,
      'steps': steps.take(NowCard.maxSteps).map((s) => s.toJson()).toList(),
    };
  }

  factory WidgetNowSnapshot.fromJson(Map<String, dynamic> json) {
    final rawSteps = json['steps'] as List<dynamic>? ?? const <dynamic>[];
    return WidgetNowSnapshot(
      id: json['id'] as String? ?? 'now_active',
      title: json['title'] as String? ?? '',
      resumeLine: json['resumeLine'] as String? ?? '',
      timerDurationSec: (json['timerDurationSec'] as num?)?.toInt() ?? 1500,
      timerRemainingSec: (json['timerRemainingSec'] as num?)?.toInt() ?? 1500,
      timerEndsAtMs: (json['timerEndsAtMs'] as num?)?.toInt(),
      timerRunning: json['timerRunning'] as bool? ?? false,
      timerHasStarted: json['timerHasStarted'] as bool? ?? false,
      steps: rawSteps
          .whereType<Map<String, dynamic>>()
          .take(NowCard.maxSteps)
          .map(NowStep.fromJson)
          .toList(),
    );
  }
}

class WidgetParkingItemSnapshot {
  const WidgetParkingItemSnapshot({
    required this.id,
    required this.text,
    required this.createdAtMs,
    required this.dimmed,
    required this.ageLabel,
  });

  final String id;
  final String text;
  final int createdAtMs;
  final bool dimmed;
  final String ageLabel;

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'id': id,
      'text': text,
      'createdAtMs': createdAtMs,
      'dimmed': dimmed,
      'ageLabel': ageLabel,
    };
  }

  factory WidgetParkingItemSnapshot.fromJson(Map<String, dynamic> json) {
    return WidgetParkingItemSnapshot(
      id: json['id'] as String? ?? '',
      text: json['text'] as String? ?? '',
      createdAtMs: (json['createdAtMs'] as num?)?.toInt() ?? 0,
      dimmed: json['dimmed'] as bool? ?? false,
      ageLabel: json['ageLabel'] as String? ?? 'Today',
    );
  }
}

/// One pending mutation line appended by native Kotlin in `widget_pending_ops.jsonl`.
class WidgetPendingOp {
  const WidgetPendingOp({
    required this.id,
    required this.op,
    required this.ts,
    this.slot,
    this.index,
    this.stepId,
    this.itemId,
    this.done,
    this.text,
  });

  final String id;
  final String op;
  final int ts;
  final String? slot;
  final int? index;
  final String? stepId;
  final String? itemId;
  final bool? done;
  final String? text;

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'id': id,
      'op': op,
      'ts': ts,
      if (slot != null) 'slot': slot,
      if (index != null) 'index': index,
      if (stepId != null) 'stepId': stepId,
      if (itemId != null) 'itemId': itemId,
      if (done != null) 'done': done,
      if (text != null) 'text': text,
    };
  }

  factory WidgetPendingOp.fromJson(Map<String, dynamic> json) {
    return WidgetPendingOp(
      id: json['id'] as String? ?? '',
      op: json['op'] as String? ?? '',
      ts: (json['ts'] as num?)?.toInt() ?? 0,
      slot: json['slot'] as String?,
      index: (json['index'] as num?)?.toInt(),
      stepId: json['stepId'] as String?,
      itemId: json['itemId'] as String?,
      done: json['done'] as bool?,
      text: json['text'] as String?,
    );
  }
}

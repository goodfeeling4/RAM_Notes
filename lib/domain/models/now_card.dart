/// Domain models for the fixed-slot NOW card and its silent visual runway timer.
class NowStep {
  const NowStep({
    required this.id,
    required this.text,
    required this.done,
  });

  final String id;
  final String text;
  final bool done;

  NowStep copyWith({
    String? id,
    String? text,
    bool? done,
  }) {
    return NowStep(
      id: id ?? this.id,
      text: text ?? this.text,
      done: done ?? this.done,
    );
  }

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'id': id,
      'text': text,
      'done': done,
    };
  }

  factory NowStep.fromJson(Map<String, dynamic> json) {
    return NowStep(
      id: json['id'] as String? ?? '',
      text: json['text'] as String? ?? '',
      done: json['done'] as bool? ?? false,
    );
  }

  @override
  bool operator ==(Object other) {
    return identical(this, other) ||
        other is NowStep &&
            runtimeType == other.runtimeType &&
            id == other.id &&
            text == other.text &&
            done == other.done;
  }

  @override
  int get hashCode => Object.hash(id, text, done);
}

/// Silent visual landing runway timer with no jarring alarms.
class RunwayTimerState {
  const RunwayTimerState({
    required this.durationMinutes,
    required this.remainingSeconds,
    required this.isRunning,
    this.endsAtMs,
    this.hasStarted = false,
  });

  static const List<int> presetsMinutes = <int>[15, 25, 45, 60];
  static const int finalExitCueSeconds = 300; // Final 5 minutes

  factory RunwayTimerState.initial({int durationMinutes = 25}) {
    return RunwayTimerState(
      durationMinutes: durationMinutes,
      remainingSeconds: durationMinutes * 60,
      isRunning: false,
      endsAtMs: null,
      hasStarted: false,
    );
  }

  final int durationMinutes;
  final int remainingSeconds;
  final bool isRunning;
  final int? endsAtMs;
  final bool hasStarted;

  int get totalSeconds => durationMinutes * 60;

  int effectiveRemainingSeconds(DateTime now) {
    if (isRunning && endsAtMs != null) {
      final diffMs = endsAtMs! - now.millisecondsSinceEpoch;
      if (diffMs <= 0) return 0;
      return ((diffMs + 999) ~/ 1000).clamp(0, totalSeconds);
    }
    return remainingSeconds.clamp(0, totalSeconds);
  }

  double progress(DateTime now) {
    if (totalSeconds <= 0) return 0;
    return effectiveRemainingSeconds(now) / totalSeconds;
  }

  bool isFinalFiveMinutes(DateTime now) {
    if (!hasStarted) return false;
    final remaining = effectiveRemainingSeconds(now);
    return remaining > 0 && remaining <= finalExitCueSeconds;
  }

  bool isCompleted(DateTime now) {
    return hasStarted && effectiveRemainingSeconds(now) == 0;
  }

  String formattedRemaining(DateTime now) {
    final sec = effectiveRemainingSeconds(now);
    final minutes = sec ~/ 60;
    final seconds = sec % 60;
    final mm = minutes.toString().padLeft(2, '0');
    final ss = seconds.toString().padLeft(2, '0');
    return '$mm:$ss';
  }

  RunwayTimerState start(DateTime now) {
    var currentRemaining = effectiveRemainingSeconds(now);
    if (currentRemaining <= 0) {
      currentRemaining = totalSeconds;
    }
    return RunwayTimerState(
      durationMinutes: durationMinutes,
      remainingSeconds: currentRemaining,
      isRunning: true,
      endsAtMs: now.millisecondsSinceEpoch + currentRemaining * 1000,
      hasStarted: true,
    );
  }

  RunwayTimerState pause(DateTime now) {
    final currentRemaining = effectiveRemainingSeconds(now);
    return RunwayTimerState(
      durationMinutes: durationMinutes,
      remainingSeconds: currentRemaining,
      isRunning: false,
      endsAtMs: null,
      hasStarted: hasStarted,
    );
  }

  RunwayTimerState reset({int? newDurationMinutes}) {
    final minutes = newDurationMinutes ?? durationMinutes;
    return RunwayTimerState(
      durationMinutes: minutes,
      remainingSeconds: minutes * 60,
      isRunning: false,
      endsAtMs: null,
      hasStarted: false,
    );
  }

  RunwayTimerState copyWith({
    int? durationMinutes,
    int? remainingSeconds,
    bool? isRunning,
    int? Function()? endsAtMs,
    bool? hasStarted,
  }) {
    return RunwayTimerState(
      durationMinutes: durationMinutes ?? this.durationMinutes,
      remainingSeconds: remainingSeconds ?? this.remainingSeconds,
      isRunning: isRunning ?? this.isRunning,
      endsAtMs: endsAtMs != null ? endsAtMs() : this.endsAtMs,
      hasStarted: hasStarted ?? this.hasStarted,
    );
  }

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'durationMinutes': durationMinutes,
      'remainingSeconds': remainingSeconds,
      'isRunning': isRunning,
      'endsAtMs': endsAtMs,
      'hasStarted': hasStarted,
    };
  }

  factory RunwayTimerState.fromJson(Map<String, dynamic> json) {
    final duration = (json['durationMinutes'] as num?)?.toInt() ?? 25;
    final safeDuration = duration > 0 ? duration : 25;
    return RunwayTimerState(
      durationMinutes: safeDuration,
      remainingSeconds:
          (json['remainingSeconds'] as num?)?.toInt() ?? safeDuration * 60,
      isRunning: json['isRunning'] as bool? ?? false,
      endsAtMs: (json['endsAtMs'] as num?)?.toInt(),
      hasStarted: json['hasStarted'] as bool? ?? false,
    );
  }
}

/// Fixed overwrite slot for the user's current micro-goal (max 3 steps).
class NowCard {
  const NowCard({
    required this.id,
    required this.title,
    required this.steps,
    required this.resumeStoppedAt,
    required this.resumeNextStep,
    required this.timer,
    required this.updatedAtMs,
  });

  static const int maxSteps = 3;

  factory NowCard.empty(DateTime now) {
    return NowCard(
      id: 'now_active',
      title: '',
      steps: const <NowStep>[],
      resumeStoppedAt: '',
      resumeNextStep: '',
      timer: RunwayTimerState.initial(),
      updatedAtMs: now.millisecondsSinceEpoch,
    );
  }

  final String id;
  final String title;
  final List<NowStep> steps;
  final String resumeStoppedAt;
  final String resumeNextStep;
  final RunwayTimerState timer;
  final int updatedAtMs;

  bool get isEmpty =>
      title.trim().isEmpty &&
      steps.isEmpty &&
      resumeStoppedAt.trim().isEmpty &&
      resumeNextStep.trim().isEmpty;

  String get formattedResumeLine {
    final stopped = resumeStoppedAt.trim();
    final next = resumeNextStep.trim();
    if (stopped.isEmpty && next.isEmpty) return '';
    if (stopped.isNotEmpty && next.isNotEmpty) {
      return 'Stopped at $stopped → Next tiny step: $next';
    }
    if (stopped.isNotEmpty) {
      return 'Stopped at $stopped';
    }
    return 'Next tiny step: $next';
  }

  /// Parses either a formatted `Stopped at X → Next tiny step: Y` line or free text.
  static ({String stoppedAt, String nextStep}) parseResumeLine(String raw) {
    final trimmed = raw.trim();
    if (trimmed.isEmpty) {
      return (stoppedAt: '', nextStep: '');
    }
    final arrowIdx = trimmed.indexOf('→');
    final asciiArrowIdx = trimmed.indexOf('->');
    final splitIdx = arrowIdx >= 0 ? arrowIdx : asciiArrowIdx;
    if (splitIdx >= 0) {
      final sepLen = arrowIdx >= 0 ? 1 : 2;
      var left = trimmed.substring(0, splitIdx).trim();
      var right = trimmed.substring(splitIdx + sepLen).trim();
      left = left.replaceFirst(
        RegExp(r'^stopped\s+at\s*:?\s*', caseSensitive: false),
        '',
      );
      right = right.replaceFirst(
        RegExp(r'^next(\s+tiny)?\s+step\s*:?\s*', caseSensitive: false),
        '',
      );
      return (stoppedAt: left.trim(), nextStep: right.trim());
    }
    return (stoppedAt: trimmed, nextStep: '');
  }

  NowCard copyWith({
    String? id,
    String? title,
    List<NowStep>? steps,
    String? resumeStoppedAt,
    String? resumeNextStep,
    RunwayTimerState? timer,
    int? updatedAtMs,
  }) {
    final cappedSteps = (steps ?? this.steps).take(maxSteps).toList();
    return NowCard(
      id: id ?? this.id,
      title: title ?? this.title,
      steps: List<NowStep>.unmodifiable(cappedSteps),
      resumeStoppedAt: resumeStoppedAt ?? this.resumeStoppedAt,
      resumeNextStep: resumeNextStep ?? this.resumeNextStep,
      timer: timer ?? this.timer,
      updatedAtMs: updatedAtMs ?? this.updatedAtMs,
    );
  }

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'id': id,
      'title': title,
      'steps': steps.take(maxSteps).map((s) => s.toJson()).toList(),
      'resumeStoppedAt': resumeStoppedAt,
      'resumeNextStep': resumeNextStep,
      'timer': timer.toJson(),
      'updatedAtMs': updatedAtMs,
    };
  }

  factory NowCard.fromJson(Map<String, dynamic> json) {
    final rawSteps = json['steps'] as List<dynamic>? ?? const <dynamic>[];
    final parsedSteps = rawSteps
        .whereType<Map<String, dynamic>>()
        .take(maxSteps)
        .map(NowStep.fromJson)
        .toList();
    final timerJson = json['timer'] as Map<String, dynamic>?;
    return NowCard(
      id: json['id'] as String? ?? 'now_active',
      title: json['title'] as String? ?? '',
      steps: List<NowStep>.unmodifiable(parsedSteps),
      resumeStoppedAt: json['resumeStoppedAt'] as String? ?? '',
      resumeNextStep: json['resumeNextStep'] as String? ?? '',
      timer: timerJson != null
          ? RunwayTimerState.fromJson(timerJson)
          : RunwayTimerState.initial(),
      updatedAtMs: (json['updatedAtMs'] as num?)?.toInt() ?? 0,
    );
  }
}

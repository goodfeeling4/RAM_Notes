import 'dart:async';

import '../../domain/models/app_state.dart';
import '../../domain/models/capture_item.dart';
import '../../domain/models/now_card.dart';
import '../../domain/models/study_state.dart';
import '../../domain/models/widget_snapshot.dart';
import '../services/android_widget_bridge.dart';
import '../services/clock.dart';
import '../services/json_storage_service.dart';

class CaptureResult {
  const CaptureResult({
    required this.state,
    required this.savedItem,
    required this.savedAsKeeper,
  });

  final RamNotesState state;
  final CaptureItem? savedItem;
  final bool savedAsKeeper;
}

/// Single source of truth for working-memory storage, lifecycle rules, search, and widget sync.
class RamNotesRepository {
  RamNotesRepository({
    required this._storage,
    required this._widgetBridge,
    this._clock = const SystemClock(),
  });

  final NotesStorage _storage;
  final WidgetPlatformBridge _widgetBridge;
  final Clock _clock;

  RamNotesState? _cachedState;
  Future<void>? _inFlight;
  int _idCounter = 0;

  String _nextId(String prefix, DateTime now) {
    _idCounter += 1;
    return '${prefix}_${now.millisecondsSinceEpoch}_$_idCounter';
  }

  Future<T> _enqueue<T>(Future<T> Function() action) async {
    final prev = _inFlight;
    final completer = Completer<void>();
    _inFlight = completer.future;
    try {
      if (prev != null) {
        await prev.catchError((_) {});
      }
      return await action();
    } finally {
      completer.complete();
      if (identical(_inFlight, completer.future)) {
        _inFlight = null;
      }
    }
  }

  /// Loads state from disk, drains Kotlin pending ops idempotently, sweeps aging items,
  /// and refreshes `widget_snapshot.json`.
  Future<RamNotesState> loadAndSync() {
    return _enqueue(() async {
      final now = _clock.now();
      final hadDb = await _storage.hasDatabaseFile();
      var state = _cachedState ?? await _storage.readState(now) ?? RamNotesState.initial(now);
      var dirty = !hadDb || _cachedState == null;

      final pendingOps = await _widgetBridge.readPendingOps();
      final committedOpIds = <String>{};

      if (pendingOps.isNotEmpty) {
        final appliedResult = _applyPendingOps(state, pendingOps, now);
        state = appliedResult.state;
        committedOpIds.addAll(appliedResult.acknowledgedIds);
        if (appliedResult.mutated) {
          dirty = true;
        }
      }

      final swept = applyLifecycleSweep(state, now);
      if (swept.changed) {
        state = swept.state;
        dirty = true;
      }

      if (dirty) {
        await _storage.writeState(state);
      }

      if (committedOpIds.isNotEmpty) {
        await _widgetBridge.commitPendingOps(committedOpIds);
      }

      _cachedState = state;
      await _widgetBridge.writeSnapshotAndRefresh(
        buildWidgetSnapshot(state, now),
      );
      return state;
    });
  }

  Future<RamNotesState> _mutate(
    RamNotesState Function(RamNotesState current, DateTime now) transform,
  ) {
    return _enqueue(() async {
      final now = _clock.now();
      final base = _cachedState ?? await _storage.readState(now) ?? RamNotesState.initial(now);
      var next = transform(base, now);
      next = applyLifecycleSweep(next, now).state;
      await _storage.writeState(next);
      _cachedState = next;
      await _widgetBridge.writeSnapshotAndRefresh(
        buildWidgetSnapshot(next, now),
      );
      return next;
    });
  }

  /// Runs the 3-stage auto-expire sweep deterministically:
  /// - Days 1-5: Active (dimming starts Day 3 via UI/snapshot helpers)
  /// - Days 6-30: Cold Buffer (hidden from active screen/widget & default search)
  /// - Day 31+: Permanently deleted automatically (except Keepers)
  ({RamNotesState state, bool changed}) applyLifecycleSweep(
    RamNotesState state,
    DateTime now,
  ) {
    var changed = false;
    final nextItems = <CaptureItem>[];
    for (final item in state.items) {
      if (item.shouldAutoPurge(now)) {
        changed = true;
        continue;
      }
      if (item.shouldMoveToColdBuffer(now)) {
        changed = true;
        nextItems.add(
          item.copyWith(
            stage: LifecycleStage.coldBuffer,
            updatedAtMs: now.millisecondsSinceEpoch,
          ),
        );
        continue;
      }
      nextItems.add(item);
    }
    if (!changed) return (state: state, changed: false);
    return (state: state.copyWith(items: nextItems), changed: true);
  }

  ({RamNotesState state, Set<String> acknowledgedIds, bool mutated})
      _applyPendingOps(
    RamNotesState state,
    List<WidgetPendingOp> ops,
    DateTime now,
  ) {
    var current = state;
    final seenIds = state.processedOpIds.toSet();
    final acknowledged = <String>{};
    var mutated = false;

    for (final op in ops) {
      if (op.id.isNotEmpty) {
        acknowledged.add(op.id);
        if (seenIds.contains(op.id)) {
          continue; // Idempotent replay protection
        }
        seenIds.add(op.id);
      }

      switch (op.op) {
        case 'toggle':
          if (op.slot == null || op.slot == 'now') {
            final steps = List<NowStep>.from(current.nowCard.steps);
            var targetIdx = -1;
            if (op.stepId != null && op.stepId!.isNotEmpty) {
              targetIdx = steps.indexWhere((s) => s.id == op.stepId);
            }
            if (targetIdx < 0 && op.index != null) {
              if (op.index! >= 0 && op.index! < steps.length) {
                targetIdx = op.index!;
              }
            }
            if (targetIdx >= 0) {
              final existing = steps[targetIdx];
              steps[targetIdx] = existing.copyWith(
                done: op.done ?? !existing.done,
              );
              current = current.copyWith(
                nowCard: current.nowCard.copyWith(
                  steps: steps,
                  updatedAtMs: op.ts > 0 ? op.ts : now.millisecondsSinceEpoch,
                ),
              );
              mutated = true;
            }
          }
        case 'capture':
          final parsed = parseCaptureInput(op.text ?? '');
          if (parsed.text.isNotEmpty) {
            final itemId = (op.itemId != null && op.itemId!.isNotEmpty)
                ? op.itemId!
                : _nextId('cap', now);
            final alreadyExists = current.items.any((i) => i.id == itemId);
            if (!alreadyExists) {
              final ts = op.ts > 0 ? op.ts : now.millisecondsSinceEpoch;
              final item = CaptureItem(
                id: itemId,
                kind: CaptureKind.parkingLot,
                text: parsed.text,
                createdAtMs: ts,
                updatedAtMs: ts,
                stage: parsed.isKeeper
                    ? LifecycleStage.keeper
                    : LifecycleStage.active,
                archivedAtMs: parsed.isKeeper ? ts : null,
              );
              current = current.copyWith(
                items: <CaptureItem>[item, ...current.items],
              );
              mutated = true;
            }
          }
        case 'keep':
          final targetId = op.itemId;
          if (targetId != null && targetId.isNotEmpty) {
            final ts = op.ts > 0 ? op.ts : now.millisecondsSinceEpoch;
            final updated = _updateItemStage(
              current.items,
              targetId,
              LifecycleStage.keeper,
              ts,
            );
            if (updated != null) {
              current = current.copyWith(items: updated);
              mutated = true;
            }
          }
        case 'dismiss':
          final targetId = op.itemId;
          if (targetId != null && targetId.isNotEmpty) {
            final ts = op.ts > 0 ? op.ts : now.millisecondsSinceEpoch;
            final updated = _updateItemStage(
              current.items,
              targetId,
              LifecycleStage.coldBuffer,
              ts,
            );
            if (updated != null) {
              current = current.copyWith(items: updated);
              mutated = true;
            }
          }
      }
    }

    if (acknowledged.isNotEmpty) {
      final combinedIds = <String>[
        ...state.processedOpIds,
        for (final op in ops)
          if (op.id.isNotEmpty && !state.processedOpIds.contains(op.id)) op.id,
      ];
      current = current.copyWith(processedOpIds: combinedIds);
      mutated = true;
    }

    return (state: current, acknowledgedIds: acknowledged, mutated: mutated);
  }

  List<CaptureItem>? _updateItemStage(
    List<CaptureItem> items,
    String itemId,
    LifecycleStage targetStage,
    int ts,
  ) {
    final idx = items.indexWhere((i) => i.id == itemId);
    if (idx < 0) return null;
    final next = List<CaptureItem>.from(items);
    final existing = next[idx];
    next[idx] = existing.copyWith(
      stage: targetStage,
      updatedAtMs: ts,
      archivedAtMs: () =>
          targetStage == LifecycleStage.keeper ? ts : existing.archivedAtMs,
    );
    return next;
  }

  WidgetSnapshot buildWidgetSnapshot(RamNotesState state, DateTime now) {
    final nowCard = state.nowCard;
    final WidgetNowSnapshot? nowSnap = nowCard.isEmpty
        ? null
        : WidgetNowSnapshot(
            id: nowCard.id,
            title: nowCard.title,
            resumeLine: nowCard.formattedResumeLine,
            timerDurationSec: nowCard.timer.totalSeconds,
            timerRemainingSec: nowCard.timer.effectiveRemainingSeconds(now),
            timerEndsAtMs: nowCard.timer.endsAtMs,
            timerRunning: nowCard.timer.isRunning,
            timerHasStarted: nowCard.timer.hasStarted,
            steps: nowCard.steps,
          );

    final parkingSnaps = state.visibleParkingLot
        .take(WidgetSnapshot.maxParkingItems)
        .map(
          (item) => WidgetParkingItemSnapshot(
            id: item.id,
            text: item.text,
            createdAtMs: item.createdAtMs,
            dimmed: item.isDimmed(now),
            ageLabel: item.ageLabel(now),
          ),
        )
        .toList();

    return WidgetSnapshot(
      version: 1,
      updatedAtMs: now.millisecondsSinceEpoch,
      now: nowSnap,
      parkingLot: parkingSnaps,
      totalActiveCount: state.visibleFocusCardCount,
    );
  }

  // --- Mode & Preferences ---

  Future<RamNotesState> setMode(AppMode mode) {
    return _mutate((s, _) => s.copyWith(mode: mode));
  }

  Future<RamNotesState> setThemePreference(AppThemePreference preference) {
    return _mutate((s, _) => s.copyWith(themePreference: preference));
  }

  Future<RamNotesState> dismissOemHint() {
    return _mutate((s, _) => s.copyWith(hasDismissedOemHint: true));
  }

  // --- NOW Card & Runway Timer ---

  Future<RamNotesState> updateNowTitle(String title) {
    return _mutate(
      (s, now) => s.copyWith(
        nowCard: s.nowCard.copyWith(
          title: title.trim(),
          updatedAtMs: now.millisecondsSinceEpoch,
        ),
      ),
    );
  }

  Future<RamNotesState> addNowStep(String text) {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return loadAndSync();
    return _mutate((s, now) {
      if (s.nowCard.steps.length >= NowCard.maxSteps) return s;
      final step = NowStep(
        id: _nextId('step', now),
        text: trimmed,
        done: false,
      );
      return s.copyWith(
        nowCard: s.nowCard.copyWith(
          steps: <NowStep>[...s.nowCard.steps, step],
          updatedAtMs: now.millisecondsSinceEpoch,
        ),
      );
    });
  }

  Future<RamNotesState> toggleNowStep(String stepId) {
    return _mutate((s, now) {
      final steps = s.nowCard.steps
          .map((st) => st.id == stepId ? st.copyWith(done: !st.done) : st)
          .toList();
      return s.copyWith(
        nowCard: s.nowCard.copyWith(
          steps: steps,
          updatedAtMs: now.millisecondsSinceEpoch,
        ),
      );
    });
  }

  Future<RamNotesState> removeNowStep(String stepId) {
    return _mutate((s, now) {
      final steps = s.nowCard.steps.where((st) => st.id != stepId).toList();
      return s.copyWith(
        nowCard: s.nowCard.copyWith(
          steps: steps,
          updatedAtMs: now.millisecondsSinceEpoch,
        ),
      );
    });
  }

  Future<RamNotesState> updateResumeStrip({
    required String stoppedAt,
    required String nextStep,
  }) {
    return _mutate(
      (s, now) => s.copyWith(
        nowCard: s.nowCard.copyWith(
          resumeStoppedAt: stoppedAt.trim(),
          resumeNextStep: nextStep.trim(),
          updatedAtMs: now.millisecondsSinceEpoch,
        ),
      ),
    );
  }

  Future<RamNotesState> overwriteNowCard({
    String title = '',
    List<String> stepTexts = const <String>[],
    String? resumeStoppedAt,
    String? resumeNextStep,
    bool resetTimer = true,
  }) {
    return _mutate((s, now) {
      final steps = stepTexts
          .map((t) => t.trim())
          .where((t) => t.isNotEmpty)
          .take(NowCard.maxSteps)
          .map(
            (t) => NowStep(id: _nextId('step', now), text: t, done: false),
          )
          .toList();
      return s.copyWith(
        nowCard: NowCard(
          id: 'now_active',
          title: title.trim(),
          steps: steps,
          resumeStoppedAt: resumeStoppedAt ?? s.nowCard.resumeStoppedAt,
          resumeNextStep: resumeNextStep ?? s.nowCard.resumeNextStep,
          timer: resetTimer
              ? RunwayTimerState.initial(
                  durationMinutes: s.nowCard.timer.durationMinutes,
                )
              : s.nowCard.timer,
          updatedAtMs: now.millisecondsSinceEpoch,
        ),
      );
    });
  }

  Future<RamNotesState> setTimerPreset(int minutes) {
    return _mutate(
      (s, now) => s.copyWith(
        nowCard: s.nowCard.copyWith(
          timer: s.nowCard.timer.reset(newDurationMinutes: minutes),
          updatedAtMs: now.millisecondsSinceEpoch,
        ),
      ),
    );
  }

  Future<RamNotesState> toggleTimerRunning() {
    return _mutate((s, now) {
      final timer = s.nowCard.timer;
      final nextTimer = timer.isRunning ? timer.pause(now) : timer.start(now);
      return s.copyWith(
        nowCard: s.nowCard.copyWith(
          timer: nextTimer,
          updatedAtMs: now.millisecondsSinceEpoch,
        ),
      );
    });
  }

  Future<RamNotesState> resetTimer() {
    return _mutate(
      (s, now) => s.copyWith(
        nowCard: s.nowCard.copyWith(
          timer: s.nowCard.timer.reset(),
          updatedAtMs: now.millisecondsSinceEpoch,
        ),
      ),
    );
  }

  // --- Captures (Parking Lot, Study Gap Dump, Temporary Scaffolds) ---

  Future<CaptureResult> addCapture(
    String rawText, {
    CaptureKind kind = CaptureKind.parkingLot,
    String title = '',
  }) async {
    final parsed = parseCaptureInput(rawText);
    if (parsed.text.isEmpty) {
      final current = _cachedState ?? await loadAndSync();
      return CaptureResult(
        state: current,
        savedItem: null,
        savedAsKeeper: false,
      );
    }

    CaptureItem? created;
    final nextState = await _mutate((s, now) {
      final ts = now.millisecondsSinceEpoch;
      final item = CaptureItem(
        id: _nextId('item', now),
        kind: kind,
        title: title.trim(),
        text: parsed.text,
        createdAtMs: ts,
        updatedAtMs: ts,
        stage: parsed.isKeeper ? LifecycleStage.keeper : LifecycleStage.active,
        archivedAtMs: parsed.isKeeper ? ts : null,
      );
      created = item;
      return s.copyWith(items: <CaptureItem>[item, ...s.items]);
    });

    return CaptureResult(
      state: nextState,
      savedItem: created,
      savedAsKeeper: parsed.isKeeper,
    );
  }

  Future<RamNotesState> keepItem(String itemId) {
    return _mutate((s, now) {
      final updated = _updateItemStage(
        s.items,
        itemId,
        LifecycleStage.keeper,
        now.millisecondsSinceEpoch,
      );
      return updated == null ? s : s.copyWith(items: updated);
    });
  }

  Future<RamNotesState> dismissItem(String itemId) {
    return _mutate((s, now) {
      final updated = _updateItemStage(
        s.items,
        itemId,
        LifecycleStage.coldBuffer,
        now.millisecondsSinceEpoch,
      );
      return updated == null ? s : s.copyWith(items: updated);
    });
  }

  Future<RamNotesState> restoreColdItem(String itemId) {
    return _mutate((s, now) {
      final idx = s.items.indexWhere((i) => i.id == itemId);
      if (idx < 0) return s;
      final next = List<CaptureItem>.from(s.items);
      final ts = now.millisecondsSinceEpoch;
      // Restoring resets active creation clock so it gets a fresh 5-day active window.
      next[idx] = next[idx].copyWith(
        stage: LifecycleStage.active,
        createdAtMs: ts,
        updatedAtMs: ts,
        archivedAtMs: () => null,
      );
      return s.copyWith(items: next);
    });
  }

  Future<RamNotesState> deleteItemPermanently(String itemId) {
    return _mutate(
      (s, _) => s.copyWith(
        items: s.items.where((i) => i.id != itemId).toList(),
      ),
    );
  }

  /// Promotes a Parking Lot item into the fixed NOW overwrite slot and moves it out of active Parking Lot.
  Future<RamNotesState> promoteToNow(String itemId) {
    return _mutate((s, now) {
      final idx = s.items.indexWhere((i) => i.id == itemId);
      if (idx < 0) return s;
      final item = s.items[idx];
      final ts = now.millisecondsSinceEpoch;
      final remaining = List<CaptureItem>.from(s.items);
      remaining[idx] = item.copyWith(
        stage: LifecycleStage.coldBuffer,
        updatedAtMs: ts,
      );
      return s.copyWith(
        items: remaining,
        nowCard: NowCard(
          id: 'now_active',
          title: item.text,
          steps: const <NowStep>[],
          resumeStoppedAt: s.nowCard.resumeStoppedAt,
          resumeNextStep: s.nowCard.resumeNextStep,
          timer: s.nowCard.timer,
          updatedAtMs: ts,
        ),
      );
    });
  }

  // --- Study Mode ---

  Future<RamNotesState> updateSynthesis({
    required String topic,
    required List<String> lines,
  }) {
    return _mutate(
      (s, now) => s.copyWith(
        study: s.study.copyWith(
          synthesis: s.study.synthesis.copyWith(
            topic: topic.trim(),
            lines: lines,
            updatedAtMs: now.millisecondsSinceEpoch,
          ),
        ),
      ),
    );
  }

  Future<RamNotesState> keepSynthesis() {
    return _mutate((s, now) {
      final synth = s.study.synthesis;
      if (synth.isEmpty) return s;
      final ts = now.millisecondsSinceEpoch;
      final item = CaptureItem(
        id: _nextId('synth', now),
        kind: CaptureKind.parkingLot,
        title: synth.topic.isEmpty ? 'Synthesis' : synth.topic,
        text: synth.lines.join('\n'),
        createdAtMs: ts,
        updatedAtMs: ts,
        stage: LifecycleStage.keeper,
        archivedAtMs: ts,
      );
      return s.copyWith(items: <CaptureItem>[item, ...s.items]);
    });
  }

  Future<RamNotesState> clearSynthesis() {
    return _mutate(
      (s, now) => s.copyWith(
        study: s.study.copyWith(synthesis: SynthesisCard.empty(now)),
      ),
    );
  }

  Future<RamNotesState> upsertRecallPrompt({
    String? id,
    required String question,
    required String answer,
  }) {
    final q = question.trim();
    final a = answer.trim();
    if (q.isEmpty || a.isEmpty) return loadAndSync();
    return _mutate((s, now) {
      final existing = List<RecallPrompt>.from(s.study.recallPrompts);
      final ts = now.millisecondsSinceEpoch;
      if (id != null) {
        final idx = existing.indexWhere((p) => p.id == id);
        if (idx >= 0) {
          existing[idx] = existing[idx].copyWith(
            question: q,
            answer: a,
            updatedAtMs: ts,
          );
          return s.copyWith(study: s.study.copyWith(recallPrompts: existing));
        }
      }
      if (existing.length >= StudyState.maxRecallPrompts) return s;
      existing.add(
        RecallPrompt(
          id: _nextId('recall', now),
          question: q,
          answer: a,
          updatedAtMs: ts,
        ),
      );
      return s.copyWith(study: s.study.copyWith(recallPrompts: existing));
    });
  }

  Future<RamNotesState> removeRecallPrompt(String promptId) {
    return _mutate((s, _) {
      final next =
          s.study.recallPrompts.where((p) => p.id != promptId).toList();
      return s.copyWith(study: s.study.copyWith(recallPrompts: next));
    });
  }

  // --- Search (Keepers Search-Only + Opt-In Cold Buffer Recovery) ---

  List<CaptureItem> searchKeepers(RamNotesState state, String query) {
    final q = query.trim().toLowerCase();
    if (q.isEmpty) {
      // Strictly search-only archive: never dump a wall of old cards.
      return const <CaptureItem>[];
    }
    return state.keepers.where((i) => i.matchesQuery(q)).toList();
  }

  List<CaptureItem> searchColdBuffer(RamNotesState state, String query) {
    final q = query.trim().toLowerCase();
    if (q.isEmpty) return state.coldBuffer;
    return state.coldBuffer.where((i) => i.matchesQuery(q)).toList();
  }
}

import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:ram_notes/data/repositories/ram_notes_repository.dart';
import 'package:ram_notes/data/services/android_widget_bridge.dart';
import 'package:ram_notes/data/services/clock.dart';
import 'package:ram_notes/data/services/json_storage_service.dart';
import 'package:ram_notes/domain/models/app_state.dart';
import 'package:ram_notes/domain/models/capture_item.dart';

class FakeClock implements Clock {
  FakeClock(this.current);
  DateTime current;

  @override
  DateTime now() => current;

  void advance(Duration duration) {
    current = current.add(duration);
  }
}

void main() {
  late Directory tempDir;
  late FakeClock clock;
  late JsonStorageService storage;
  late MethodChannelWidgetBridge bridge;
  late RamNotesRepository repo;

  setUp(() async {
    tempDir = await Directory.systemTemp.createTemp('ram_notes_test_');
    clock = FakeClock(DateTime(2026, 12, 1, 9, 0));
    storage = JsonStorageService(directoryResolver: () async => tempDir);
    bridge = MethodChannelWidgetBridge(
      storage: storage,
      isAndroidOverride: false,
    );
    repo = RamNotesRepository(
      storage: storage,
      widgetBridge: bridge,
      clock: clock,
    );
    await repo.loadAndSync();
  });

  tearDown(() async {
    if (await tempDir.exists()) {
      await tempDir.delete(recursive: true);
    }
  });

  group('NOW card, Runway timer & Resume Strip', () {
    test('enforces max 3 checkboxes and formats 1-line Resume Strip', () async {
      await repo.updateNowTitle('Ship widget sync');
      await repo.addNowStep('Step 1');
      await repo.addNowStep('Step 2');
      await repo.addNowStep('Step 3');
      final stateAfter4 = await repo.addNowStep('Step 4 should be ignored');

      expect(stateAfter4.nowCard.steps.length, 3);
      expect(
        stateAfter4.nowCard.steps.map((s) => s.text).toList(),
        <String>['Step 1', 'Step 2', 'Step 3'],
      );

      final toggled = await repo.toggleNowStep(stateAfter4.nowCard.steps[1].id);
      expect(toggled.nowCard.steps[1].done, isTrue);

      final resumed = await repo.updateResumeStrip(
        stoppedAt: 'pending ops test',
        nextStep: 'run flutter test',
      );
      expect(
        resumed.nowCard.formattedResumeLine,
        'Stopped at pending ops test → Next tiny step: run flutter test',
      );

      // Overwrite NOW card clears title/steps without polluting Keepers or Cold Buffer.
      final cleared = await repo.overwriteNowCard();
      expect(cleared.nowCard.isEmpty, isFalse); // Resume strip remains unless overwritten
      expect(cleared.nowCard.title, isEmpty);
      expect(cleared.nowCard.steps, isEmpty);
      expect(cleared.items, isEmpty);
    });

    test('runway timer shifts subtly in final 5 minutes and stops cleanly at zero', () async {
      await repo.setTimerPreset(15);
      final started = await repo.toggleTimerRunning();
      expect(started.nowCard.timer.isRunning, isTrue);
      expect(started.nowCard.timer.isFinalFiveMinutes(clock.now()), isFalse);

      clock.advance(const Duration(minutes: 10));
      expect(started.nowCard.timer.effectiveRemainingSeconds(clock.now()), 300);
      expect(started.nowCard.timer.isFinalFiveMinutes(clock.now()), isTrue);
      expect(started.nowCard.timer.isCompleted(clock.now()), isFalse);

      clock.advance(const Duration(minutes: 5));
      expect(started.nowCard.timer.effectiveRemainingSeconds(clock.now()), 0);
      expect(started.nowCard.timer.isCompleted(clock.now()), isTrue);
    });
  });

  group('Capture parsing & 3-stage auto-expire lifecycle', () {
    test('inline ! and keep: prefixes route directly to Keepers', () {
      expect(parseCaptureInput('!buy SSD'), (text: 'buy SSD', isKeeper: true));
      expect(
        parseCaptureInput('KEEP: prod endpoint'),
        (text: 'prod endpoint', isKeeper: true),
      );
      expect(
        parseCaptureInput('check logs'),
        (text: 'check logs', isKeeper: false),
      );
    });

    test('transitions items through Active -> Dimmed (Day 3) -> Cold Buffer (Day 6) -> Purge (Day 31)', () async {
      final normalRes = await repo.addCapture('Temporary thought');
      final keeperRes = await repo.addCapture('!Permanent fact');
      expect(normalRes.savedAsKeeper, isFalse);
      expect(keeperRes.savedAsKeeper, isTrue);

      final item = normalRes.savedItem!;
      expect(item.isDimmed(clock.now()), isFalse);

      // Day 3 (elapsed 2 days): visibly dimmed in active stream
      clock.advance(const Duration(days: 2));
      var state = await repo.loadAndSync();
      expect(state.activeParkingLot.length, 1);
      expect(state.activeParkingLot.first.isDimmed(clock.now()), isTrue);
      expect(state.activeParkingLot.first.displayDay(clock.now()), 3);

      // Day 6 (elapsed 5 days): moves to Cold Buffer, hidden from active & default search
      clock.advance(const Duration(days: 3));
      state = await repo.loadAndSync();
      expect(state.activeParkingLot, isEmpty);
      expect(state.coldBuffer.length, 1);
      expect(repo.searchKeepers(state, 'Temporary'), isEmpty);
      expect(repo.searchColdBuffer(state, 'Temporary').length, 1);

      // Day 31 (elapsed 30 days): non-keepers auto-purge permanently, Keepers survive
      clock.advance(const Duration(days: 25));
      state = await repo.loadAndSync();
      expect(state.coldBuffer, isEmpty);
      expect(state.items.length, 1);
      expect(state.keepers.single.text, 'Permanent fact');
      expect(repo.searchKeepers(state, ''), isEmpty); // Search-only: empty query shows nothing
      expect(repo.searchKeepers(state, 'fact').length, 1);
    });

    test('caps visible Parking Lot at 4 cards while keeping overflow queued', () async {
      for (var i = 1; i <= 6; i++) {
        clock.advance(const Duration(seconds: 1));
        await repo.addCapture('Thought $i');
      }
      final state = await repo.loadAndSync();
      expect(state.activeParkingLot.length, 6);
      expect(state.visibleParkingLot.length, RamNotesState.maxVisibleParkingItems);
      expect(state.parkingOverflowCount, 2);
      expect(state.visibleParkingLot.first.text, 'Thought 6');
    });
  });

  group('Study Mode constraints', () {
    test('caps synthesis at 5 lines and active recall at 2 prompts', () async {
      await repo.updateSynthesis(
        topic: 'File Locking',
        lines: <String>['1', '2', '3', '4', '5', '6'],
      );
      await repo.upsertRecallPrompt(question: 'Q1', answer: 'A1');
      await repo.upsertRecallPrompt(question: 'Q2', answer: 'A2');
      final state = await repo.upsertRecallPrompt(question: 'Q3', answer: 'A3');

      expect(state.study.synthesis.lines.length, 5);
      expect(state.study.recallPrompts.length, 2);
    });
  });

  group('Pending-Ops Queue drain & Snapshot sync', () {
    test('drains toggle, capture, keep, dismiss ops idempotently and updates snapshot', () async {
      await repo.updateNowTitle('Focus target');
      await repo.addNowStep('Initial step');
      final p1 = (await repo.addCapture('Keep me from widget')).savedItem!;
      final p2 = (await repo.addCapture('Dismiss me from widget')).savedItem!;

      final pendingFile = File(
        '${tempDir.path}${Platform.pathSeparator}${JsonStorageService.pendingOpsFileName}',
      );
      final opsLines = <String>[
        jsonEncode(<String, dynamic>{
          'id': 'op_1',
          'op': 'toggle',
          'slot': 'now',
          'index': 0,
          'done': true,
          'ts': clock.now().millisecondsSinceEpoch,
        }),
        jsonEncode(<String, dynamic>{
          'id': 'op_2',
          'op': 'capture',
          'itemId': 'cap_widget_1',
          'text': 'Captured via + overlay',
          'ts': clock.now().millisecondsSinceEpoch + 10,
        }),
        jsonEncode(<String, dynamic>{
          'id': 'op_3',
          'op': 'capture',
          'itemId': 'cap_widget_2',
          'text': '!Instant keeper from overlay',
          'ts': clock.now().millisecondsSinceEpoch + 20,
        }),
        jsonEncode(<String, dynamic>{
          'id': 'op_4',
          'op': 'keep',
          'slot': 'parking',
          'itemId': p1.id,
          'ts': clock.now().millisecondsSinceEpoch + 30,
        }),
        jsonEncode(<String, dynamic>{
          'id': 'op_5',
          'op': 'dismiss',
          'slot': 'parking',
          'itemId': p2.id,
          'ts': clock.now().millisecondsSinceEpoch + 40,
        }),
      ];
      await pendingFile.writeAsString('${opsLines.join('\n')}\n');

      final synced = await repo.loadAndSync();
      expect(synced.nowCard.steps.first.done, isTrue);
      expect(
        synced.activeParkingLot.map((e) => e.text).toList(),
        <String>['Captured via + overlay'],
      );
      expect(
        synced.keepers.map((e) => e.text).toSet(),
        <String>{'Instant keeper from overlay', 'Keep me from widget'},
      );
      expect(synced.coldBuffer.map((e) => e.id).toList(), <String>[p2.id]);

      // Queue file must be cleared after commit
      expect((await pendingFile.readAsString()).trim(), isEmpty);

      // Snapshot file must reflect updated state
      final snapshotFile = File(
        '${tempDir.path}${Platform.pathSeparator}${JsonStorageService.snapshotFileName}',
      );
      final snapshotJson =
          jsonDecode(await snapshotFile.readAsString()) as Map<String, dynamic>;
      expect(
        ((snapshotJson['now'] as Map<String, dynamic>)['steps'] as List<dynamic>)
            .first['done'],
        isTrue,
      );
      expect(
        (snapshotJson['parkingLot'] as List<dynamic>).length,
        1,
      );

      // Replaying duplicate op_2 must be idempotent (zero duplicate items)
      await pendingFile.writeAsString('${opsLines[1]}\n');
      final replayed = await repo.loadAndSync();
      expect(replayed.activeParkingLot.length, 1);
    });
  });
}

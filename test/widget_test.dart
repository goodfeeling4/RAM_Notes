import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:ram_notes/app.dart';
import 'package:ram_notes/data/repositories/ram_notes_repository.dart';
import 'package:ram_notes/data/services/android_widget_bridge.dart';
import 'package:ram_notes/data/services/clock.dart';
import 'package:ram_notes/data/services/json_storage_service.dart';
import 'package:ram_notes/domain/models/app_state.dart';
import 'package:ram_notes/domain/models/widget_snapshot.dart';
import 'package:ram_notes/ui/features/home/view_models/ram_notes_view_model.dart';

class _MutableClock implements Clock {
  _MutableClock(this.current);
  DateTime current;

  @override
  DateTime now() => current;
}

class _InMemoryNotesStorage implements NotesStorage {
  RamNotesState? _state;
  WidgetSnapshot? lastSnapshot;
  final List<WidgetPendingOp> _pendingOps = <WidgetPendingOp>[];

  @override
  Future<bool> hasDatabaseFile() async => _state != null;

  @override
  Future<RamNotesState?> readState(DateTime now) async => _state;

  @override
  Future<void> writeState(RamNotesState state) async {
    _state = state;
  }

  @override
  Future<void> writeSnapshot(WidgetSnapshot snapshot) async {
    lastSnapshot = snapshot;
  }

  @override
  Future<List<WidgetPendingOp>> readPendingOps() async =>
      List<WidgetPendingOp>.from(_pendingOps);

  @override
  Future<void> removePendingOpsByIds(Set<String> committedIds) async {
    _pendingOps.removeWhere((op) => committedIds.contains(op.id));
  }
}

Future<RamNotesViewModel> _createInitializedViewModel() async {
  final storage = _InMemoryNotesStorage();
  final clock = _MutableClock(DateTime(2026, 12, 1, 10, 0));
  final bridge = MethodChannelWidgetBridge(
    storage: storage,
    isAndroidOverride: false,
  );
  final repo = RamNotesRepository(
    storage: storage,
    widgetBridge: bridge,
    clock: clock,
  );
  final viewModel = RamNotesViewModel(
    repository: repo,
    widgetBridge: bridge,
    clock: clock,
  );
  await viewModel.initialize();
  return viewModel;
}

void main() {
  testWidgets(
      'Focus mode enforces NOW 3-step cap, !keeper prefix, and Search-only archive',
      (WidgetTester tester) async {
    final viewModel = await _createInitializedViewModel();
    addTearDown(viewModel.dispose);

    await tester.pumpWidget(RamNotesApp(viewModel: viewModel));
    await tester.pumpAndSettle();

    // Set NOW micro-goal
    await tester.tap(find.byKey(const Key('now_title_tap')));
    await tester.pump();
    await tester.enterText(
      find.byKey(const Key('now_title_input')),
      'Finish API adapter',
    );
    await tester.testTextInput.receiveAction(TextInputAction.done);
    await tester.pumpAndSettle();
    expect(find.text('Finish API adapter'), findsOneWidget);

    // Add 3 micro-steps and verify input hides once 3/3 reached
    for (var i = 1; i <= 3; i++) {
      await tester.enterText(
        find.byKey(const Key('now_add_step_input')),
        'Tiny step $i',
      );
      await tester.tap(find.byKey(const Key('now_add_step_btn')));
      await tester.pumpAndSettle();
    }
    expect(find.text('1 micro-goal · 3/3 steps'), findsOneWidget);
    expect(find.byKey(const Key('now_add_step_input')), findsNothing);

    // Quick capture: 1 regular item + 1 !keeper item
    await tester.enterText(
      find.byKey(const Key('quick_capture_input')),
      'Check battery whitelist',
    );
    await tester.tap(find.byKey(const Key('quick_capture_submit')));
    await tester.pumpAndSettle();
    expect(find.text('Check battery whitelist'), findsOneWidget);

    await tester.enterText(
      find.byKey(const Key('quick_capture_input')),
      '!DNS migration note',
    );
    await tester.tap(find.byKey(const Key('quick_capture_submit')));
    await tester.pumpAndSettle();
    // Goes directly to Keepers, not Parking Lot
    expect(find.text('DNS migration note'), findsNothing);

    // Dismiss Parking Lot item into Cold Buffer
    final activeId = viewModel.state.activeParkingLot.single.id;
    await tester.ensureVisible(find.byKey(Key('dismiss_$activeId')));
    await tester.tap(find.byKey(Key('dismiss_$activeId')));
    await tester.pumpAndSettle();
    expect(find.text('Check battery whitelist'), findsNothing);

    // Open Search Keepers: empty query shows NO wall of cards
    await tester.tap(find.byKey(const Key('open_search_btn')));
    await tester.pumpAndSettle();
    expect(find.text('DNS migration note'), findsNothing);

    // Search reveals Keeper
    await tester.enterText(find.byKey(const Key('search_keepers_input')), 'DNS');
    await tester.pumpAndSettle();
    expect(find.text('DNS migration note'), findsOneWidget);

    // Opt-in Cold Buffer recovery toggle reveals dismissed item when query cleared or matching
    await tester.enterText(find.byKey(const Key('search_keepers_input')), '');
    await tester.tap(find.byKey(const Key('toggle_cold_buffer_chip')));
    await tester.pumpAndSettle();
    expect(find.text('Check battery whitelist'), findsOneWidget);
  });

  testWidgets(
      'Study mode supports synthesis lines and tap-to-reveal active recall',
      (WidgetTester tester) async {
    final viewModel = await _createInitializedViewModel();
    addTearDown(viewModel.dispose);

    await tester.pumpWidget(RamNotesApp(viewModel: viewModel));
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const Key('mode_study_btn')));
    await tester.pumpAndSettle();

    await tester.enterText(
      find.byKey(const Key('synthesis_line_input')),
      'Atomic rename prevents torn JSON writes',
    );
    await tester.tap(find.byKey(const Key('synthesis_line_add_btn')));
    await tester.pumpAndSettle();
    expect(find.text('Atomic rename prevents torn JSON writes'), findsOneWidget);
    expect(find.text('1/5 lines'), findsOneWidget);

    await tester.tap(find.byKey(const Key('add_recall_prompt_btn')));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.byKey(const Key('recall_question_input')),
      'Why avoid WorkManager for widget taps?',
    );
    await tester.enterText(
      find.byKey(const Key('recall_answer_input')),
      'Cold-booting Flutter adds 0.5-1.5s lag',
    );
    await tester.tap(find.byKey(const Key('recall_save_btn')));
    await tester.pumpAndSettle();

    expect(find.text('Why avoid WorkManager for widget taps?'), findsOneWidget);
    expect(find.text('Cold-booting Flutter adds 0.5-1.5s lag'), findsNothing);

    await tester.tap(find.text('Tap to reveal answer'));
    await tester.pumpAndSettle();
    expect(find.text('Cold-booting Flutter adds 0.5-1.5s lag'), findsOneWidget);
  });

  testWidgets('Resume Strip editor and Day 3 dimming work in UI',
      (WidgetTester tester) async {
    final storage = _InMemoryNotesStorage();
    final clock = _MutableClock(DateTime(2026, 12, 1, 10, 0));
    final bridge = MethodChannelWidgetBridge(
      storage: storage,
      isAndroidOverride: false,
    );
    final repo = RamNotesRepository(
      storage: storage,
      widgetBridge: bridge,
      clock: clock,
    );
    await repo.loadAndSync();
    await repo.addCapture('Old untouched note');

    // Advance 2 days -> Day 3 dimming
    clock.current = clock.current.add(const Duration(days: 2));

    final viewModel = RamNotesViewModel(
      repository: repo,
      widgetBridge: bridge,
      clock: clock,
    );
    await viewModel.initialize();
    addTearDown(viewModel.dispose);

    await tester.pumpWidget(RamNotesApp(viewModel: viewModel));
    await tester.pumpAndSettle();

    expect(find.text('Day 3 · Fading'), findsOneWidget);

    await tester.tap(find.byKey(const Key('resume_strip_tap')));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.byKey(const Key('resume_stopped_input')),
      'API parser',
    );
    await tester.enterText(
      find.byKey(const Key('resume_next_input')),
      'add null check',
    );
    await tester.tap(find.byKey(const Key('resume_save_btn')));
    await tester.pumpAndSettle();

    expect(
      find.text('Stopped at API parser → Next tiny step: add null check'),
      findsOneWidget,
    );
  });
}

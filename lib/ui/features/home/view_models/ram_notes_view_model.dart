import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:ram_notes/data/repositories/ram_notes_repository.dart';
import 'package:ram_notes/data/services/android_widget_bridge.dart';
import 'package:ram_notes/data/services/clock.dart';
import 'package:ram_notes/domain/models/app_state.dart';
import 'package:ram_notes/domain/models/capture_item.dart';

/// Presentation ViewModel managing RAM-Notes state, runway ticker, and lifecycle sync.
class RamNotesViewModel extends ChangeNotifier {
  RamNotesViewModel({
    required this._repository,
    required this._widgetBridge,
    this._clock = const SystemClock(),
  });

  final RamNotesRepository _repository;
  final WidgetPlatformBridge _widgetBridge;
  final Clock _clock;

  RamNotesState? _state;
  RamNotesState get state => _state ?? RamNotesState.initial(_clock.now());

  AndroidDiagnostics _diagnostics = const AndroidDiagnostics.nonAndroid();
  AndroidDiagnostics get diagnostics => _diagnostics;

  bool _isLoading = true;
  bool get isLoading => _isLoading;

  final Set<String> _revealedPromptIds = <String>{};
  bool isPromptRevealed(String promptId) => _revealedPromptIds.contains(promptId);

  Timer? _runwayTicker;
  Timer? _lifecycleTicker;

  DateTime get now => _clock.now();

  Future<void> initialize() async {
    _isLoading = true;
    notifyListeners();
    try {
      await refreshFromStorage();
      _diagnostics = await _widgetBridge.getDiagnostics();
    } finally {
      _isLoading = false;
      _syncTickers();
      notifyListeners();
    }
  }

  Future<void> refreshFromStorage() async {
    _state = await _repository.loadAndSync();
    _diagnostics = await _widgetBridge.getDiagnostics();
    _syncTickers();
    notifyListeners();
  }

  void _syncTickers() {
    final running = _state?.nowCard.timer.isRunning ?? false;
    if (running && _runwayTicker == null) {
      _runwayTicker = Timer.periodic(const Duration(seconds: 1), (_) {
        _onRunwayTick();
      });
    } else if (!running && _runwayTicker != null) {
      _runwayTicker?.cancel();
      _runwayTicker = null;
    }

    _lifecycleTicker ??= Timer.periodic(const Duration(minutes: 5), (_) {
      unawaited(refreshFromStorage());
    });
  }

  void _onRunwayTick() {
    final current = _state;
    if (current == null) return;
    final timer = current.nowCard.timer;
    if (timer.isRunning && timer.effectiveRemainingSeconds(now) <= 0) {
      // Gently pause at 00:00 without jarring alarms.
      unawaited(toggleTimerRunning());
      return;
    }
    notifyListeners();
  }

  Future<void> setMode(AppMode mode) async {
    _state = await _repository.setMode(mode);
    notifyListeners();
  }

  Future<void> setThemePreference(AppThemePreference preference) async {
    _state = await _repository.setThemePreference(preference);
    notifyListeners();
  }

  Future<void> dismissOemHint() async {
    _state = await _repository.dismissOemHint();
    notifyListeners();
  }

  // --- NOW Card ---

  Future<void> updateNowTitle(String title) async {
    _state = await _repository.updateNowTitle(title);
    notifyListeners();
  }

  Future<void> addNowStep(String text) async {
    _state = await _repository.addNowStep(text);
    notifyListeners();
  }

  Future<void> toggleNowStep(String stepId) async {
    _state = await _repository.toggleNowStep(stepId);
    notifyListeners();
  }

  Future<void> removeNowStep(String stepId) async {
    _state = await _repository.removeNowStep(stepId);
    notifyListeners();
  }

  Future<void> updateResumeStrip(String stoppedAt, String nextStep) async {
    _state = await _repository.updateResumeStrip(
      stoppedAt: stoppedAt,
      nextStep: nextStep,
    );
    notifyListeners();
  }

  Future<void> overwriteNowCard({
    String title = '',
    List<String> stepTexts = const <String>[],
  }) async {
    _state = await _repository.overwriteNowCard(
      title: title,
      stepTexts: stepTexts,
    );
    _syncTickers();
    notifyListeners();
  }

  Future<void> setTimerPreset(int minutes) async {
    _state = await _repository.setTimerPreset(minutes);
    _syncTickers();
    notifyListeners();
  }

  Future<void> toggleTimerRunning() async {
    _state = await _repository.toggleTimerRunning();
    _syncTickers();
    notifyListeners();
  }

  Future<void> resetTimer() async {
    _state = await _repository.resetTimer();
    _syncTickers();
    notifyListeners();
  }

  // --- Captures & Lifecycle ---

  Future<CaptureResult> addCapture(
    String rawText, {
    CaptureKind kind = CaptureKind.parkingLot,
    String title = '',
  }) async {
    final result = await _repository.addCapture(rawText, kind: kind, title: title);
    _state = result.state;
    notifyListeners();
    return result;
  }

  Future<void> keepItem(String itemId) async {
    _state = await _repository.keepItem(itemId);
    notifyListeners();
  }

  Future<void> dismissItem(String itemId) async {
    _state = await _repository.dismissItem(itemId);
    notifyListeners();
  }

  Future<void> restoreColdItem(String itemId) async {
    _state = await _repository.restoreColdItem(itemId);
    notifyListeners();
  }

  Future<void> deleteItemPermanently(String itemId) async {
    _state = await _repository.deleteItemPermanently(itemId);
    notifyListeners();
  }

  Future<void> promoteToNow(String itemId) async {
    _state = await _repository.promoteToNow(itemId);
    notifyListeners();
  }

  // --- Study Mode ---

  Future<void> updateSynthesis(String topic, List<String> lines) async {
    _state = await _repository.updateSynthesis(topic: topic, lines: lines);
    notifyListeners();
  }

  Future<void> keepSynthesis() async {
    _state = await _repository.keepSynthesis();
    notifyListeners();
  }

  Future<void> clearSynthesis() async {
    _state = await _repository.clearSynthesis();
    notifyListeners();
  }

  Future<void> upsertRecallPrompt({
    String? id,
    required String question,
    required String answer,
  }) async {
    _state = await _repository.upsertRecallPrompt(
      id: id,
      question: question,
      answer: answer,
    );
    notifyListeners();
  }

  Future<void> removeRecallPrompt(String promptId) async {
    _revealedPromptIds.remove(promptId);
    _state = await _repository.removeRecallPrompt(promptId);
    notifyListeners();
  }

  void toggleRevealPrompt(String promptId) {
    if (_revealedPromptIds.contains(promptId)) {
      _revealedPromptIds.remove(promptId);
    } else {
      _revealedPromptIds.add(promptId);
    }
    notifyListeners();
  }

  // --- Search ---

  List<CaptureItem> searchKeepers(String query) {
    return _repository.searchKeepers(state, query);
  }

  List<CaptureItem> searchColdBuffer(String query) {
    return _repository.searchColdBuffer(state, query);
  }

  // --- Android OEM helpers ---

  Future<void> openBatterySettings() => _widgetBridge.openBatterySettings();

  Future<void> openAutostartSettings() => _widgetBridge.openAutostartSettings();

  @override
  void dispose() {
    _runwayTicker?.cancel();
    _lifecycleTicker?.cancel();
    super.dispose();
  }
}

import 'package:material_ui/material_ui.dart';
import 'package:ram_notes/domain/models/capture_item.dart';
import 'package:ram_notes/ui/core/theme.dart';
import 'package:ram_notes/ui/features/home/view_models/ram_notes_view_model.dart';
import 'package:ram_notes/ui/features/home/views/widgets/now_card_widget.dart';
import 'package:ram_notes/ui/features/home/views/widgets/parking_lot_card.dart';

/// Default Task/Focus view: 1 NOW slot + 1-line Quick Capture + capped Parking Lot.
class FocusView extends StatefulWidget {
  const FocusView({
    super.key,
    required this.viewModel,
    required this.onShowToast,
  });

  final RamNotesViewModel viewModel;
  final ValueChanged<String> onShowToast;

  @override
  State<FocusView> createState() => _FocusViewState();
}

class _FocusViewState extends State<FocusView> {
  final TextEditingController _captureController = TextEditingController();
  bool _looksLikeKeeper = false;

  @override
  void initState() {
    super.initState();
    _captureController.addListener(_onCaptureChanged);
  }

  @override
  void dispose() {
    _captureController.removeListener(_onCaptureChanged);
    _captureController.dispose();
    super.dispose();
  }

  void _onCaptureChanged() {
    final parsed = parseCaptureInput(_captureController.text);
    final nextIsKeeper = parsed.isKeeper;
    if (nextIsKeeper != _looksLikeKeeper) {
      setState(() => _looksLikeKeeper = nextIsKeeper);
    }
  }

  Future<void> _submitCapture() async {
    final raw = _captureController.text;
    if (raw.trim().isEmpty) return;
    _captureController.clear();
    final result = await widget.viewModel.addCapture(raw);
    if (result.savedAsKeeper && result.savedItem != null) {
      widget.onShowToast('Saved straight to Keepers · search anytime');
    }
  }

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    final state = widget.viewModel.state;
    final now = widget.viewModel.now;
    final visibleParking = state.visibleParkingLot;
    final overflowCount = state.parkingOverflowCount;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        NowCardWidget(
          nowCard: state.nowCard,
          now: now,
          onTitleSubmitted: widget.viewModel.updateNowTitle,
          onAddStep: widget.viewModel.addNowStep,
          onToggleStep: widget.viewModel.toggleNowStep,
          onRemoveStep: widget.viewModel.removeNowStep,
          onUpdateResumeStrip: widget.viewModel.updateResumeStrip,
          onOverwriteClear: () => widget.viewModel.overwriteNowCard(),
          onSelectTimerPreset: widget.viewModel.setTimerPreset,
          onToggleTimerRunning: widget.viewModel.toggleTimerRunning,
          onResetTimer: widget.viewModel.resetTimer,
        ),
        const SizedBox(height: 14),
        TextField(
          key: const Key('quick_capture_input'),
          controller: _captureController,
          textInputAction: TextInputAction.done,
          onSubmitted: (_) => _submitCapture(),
          decoration: InputDecoration(
            hintText: 'Parking lot capture… (! or keep: saves to Keepers)',
            prefixIcon: Icon(
              _looksLikeKeeper
                  ? Icons.bookmark_added_outlined
                  : Icons.bolt_rounded,
              color: _looksLikeKeeper ? palette.keeperTint : palette.accent,
              size: 20,
            ),
            suffixIcon: IconButton(
              key: const Key('quick_capture_submit'),
              icon: const Icon(Icons.arrow_upward_rounded, size: 20),
              tooltip: 'Capture thought',
              onPressed: _submitCapture,
            ),
          ),
        ),
        if (_looksLikeKeeper)
          Padding(
            padding: const EdgeInsets.only(top: 6, left: 6),
            child: Text(
              'Keeper prefix detected — goes straight to Clean Archive (search-only)',
              style: TextStyle(
                fontSize: 11.5,
                fontWeight: FontWeight.w600,
                color: palette.keeperTint,
              ),
            ),
          ),
        const SizedBox(height: 16),
        Row(
          children: [
            Text(
              'PARKING LOT',
              style: TextStyle(
                fontSize: 11.5,
                fontWeight: FontWeight.w800,
                letterSpacing: 0.9,
                color: palette.textSecondary,
              ),
            ),
            const SizedBox(width: 8),
            Text(
              '${visibleParking.length}/4 shown · auto-fades Day 3–5',
              style: TextStyle(fontSize: 11.5, color: palette.textSecondary),
            ),
          ],
        ),
        const SizedBox(height: 8),
        if (visibleParking.isEmpty)
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 20),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: palette.border),
            ),
            child: Text(
              'Working memory is clear. Dump stray thoughts above so they do not hijack NOW.',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 13, color: palette.textSecondary),
            ),
          )
        else ...[
          for (final item in visibleParking) ...[
            ParkingLotCard(
              item: item,
              now: now,
              onKeep: () async {
                await widget.viewModel.keepItem(item.id);
                widget.onShowToast('Saved to Keepers');
              },
              onDismiss: () async {
                await widget.viewModel.dismissItem(item.id);
                widget.onShowToast('Moved to Cold Buffer (30-day recovery)');
              },
              onPromoteToNow: () async {
                await widget.viewModel.promoteToNow(item.id);
                widget.onShowToast('Promoted to NOW slot');
              },
            ),
            const SizedBox(height: 10),
          ],
          if (overflowCount > 0)
            Padding(
              padding: const EdgeInsets.only(top: 2),
              child: Text(
                '+$overflowCount older active item${overflowCount == 1 ? '' : 's'} queued (clear a card above to surface)',
                textAlign: TextAlign.center,
                style: TextStyle(
                  fontSize: 12,
                  color: palette.textSecondary,
                ),
              ),
            ),
        ],
      ],
    );
  }
}

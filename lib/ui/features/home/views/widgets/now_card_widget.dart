import 'package:material_ui/material_ui.dart';
import 'package:ram_notes/domain/models/now_card.dart';
import 'package:ram_notes/ui/core/theme.dart';
import 'package:ram_notes/ui/core/widgets/surface_card.dart';
import 'package:ram_notes/ui/features/home/views/widgets/runway_timer_bar.dart';

/// Fixed overwrite slot holding 1 concrete micro-goal, max 3 checkboxes,
/// silent visual landing runway, and 1-line Resume Strip.
class NowCardWidget extends StatefulWidget {
  const NowCardWidget({
    super.key,
    required this.nowCard,
    required this.now,
    required this.onTitleSubmitted,
    required this.onAddStep,
    required this.onToggleStep,
    required this.onRemoveStep,
    required this.onUpdateResumeStrip,
    required this.onOverwriteClear,
    required this.onSelectTimerPreset,
    required this.onToggleTimerRunning,
    required this.onResetTimer,
  });

  final NowCard nowCard;
  final DateTime now;
  final ValueChanged<String> onTitleSubmitted;
  final ValueChanged<String> onAddStep;
  final ValueChanged<String> onToggleStep;
  final ValueChanged<String> onRemoveStep;
  final Future<void> Function(String stoppedAt, String nextStep)
      onUpdateResumeStrip;
  final VoidCallback onOverwriteClear;
  final ValueChanged<int> onSelectTimerPreset;
  final VoidCallback onToggleTimerRunning;
  final VoidCallback onResetTimer;

  @override
  State<NowCardWidget> createState() => _NowCardWidgetState();
}

class _NowCardWidgetState extends State<NowCardWidget> {
  bool _editingTitle = false;
  late final TextEditingController _titleController;
  final TextEditingController _newStepController = TextEditingController();

  @override
  void initState() {
    super.initState();
    _titleController = TextEditingController(text: widget.nowCard.title);
  }

  @override
  void didUpdateWidget(covariant NowCardWidget oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!_editingTitle && widget.nowCard.title != _titleController.text) {
      _titleController.text = widget.nowCard.title;
    }
  }

  @override
  void dispose() {
    _titleController.dispose();
    _newStepController.dispose();
    super.dispose();
  }

  void _commitTitle() {
    final text = _titleController.text.trim();
    setState(() => _editingTitle = false);
    if (text != widget.nowCard.title) {
      widget.onTitleSubmitted(text);
    }
  }

  void _submitNewStep() {
    final text = _newStepController.text.trim();
    if (text.isEmpty) return;
    _newStepController.clear();
    widget.onAddStep(text);
  }

  Future<void> _openResumeEditor() async {
    final result = await showModalBottomSheet<({String stoppedAt, String nextStep})>(
      context: context,
      isScrollControlled: true,
      builder: (_) => _ResumeEditorSheet(
        initialStoppedAt: widget.nowCard.resumeStoppedAt,
        initialNextStep: widget.nowCard.resumeNextStep,
      ),
    );
    if (result != null) {
      await widget.onUpdateResumeStrip(result.stoppedAt, result.nextStep);
    }
  }

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    final card = widget.nowCard;

    return SurfaceCard(
      backgroundColor: palette.nowCard,
      borderColor: palette.accent.withValues(alpha: 0.35),
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 3),
                decoration: BoxDecoration(
                  color: palette.accentSoft,
                  borderRadius: BorderRadius.circular(999),
                ),
                child: Text(
                  'NOW',
                  style: TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.w800,
                    letterSpacing: 0.8,
                    color: palette.accent,
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Text(
                '1 micro-goal · ${card.steps.length}/${NowCard.maxSteps} steps',
                style: TextStyle(fontSize: 12, color: palette.textSecondary),
              ),
              const Spacer(),
              if (!card.isEmpty)
                TextButton.icon(
                  key: const Key('now_overwrite_btn'),
                  onPressed: widget.onOverwriteClear,
                  style: TextButton.styleFrom(
                    foregroundColor: palette.textSecondary,
                    visualDensity: VisualDensity.compact,
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                  ),
                  icon: const Icon(Icons.refresh_rounded, size: 15),
                  label: const Text('New', style: TextStyle(fontSize: 12)),
                ),
            ],
          ),
          const SizedBox(height: 10),
          if (_editingTitle)
            TextField(
              key: const Key('now_title_input'),
              controller: _titleController,
              autofocus: true,
              textInputAction: TextInputAction.done,
              style: TextStyle(
                fontSize: 18,
                fontWeight: FontWeight.w700,
                color: palette.textPrimary,
              ),
              decoration: const InputDecoration(
                hintText: 'What is the 1 concrete thing right now?',
                isDense: true,
              ),
              onSubmitted: (_) => _commitTitle(),
              onTapOutside: (_) => _commitTitle(),
            )
          else
            InkWell(
              key: const Key('now_title_tap'),
              onTap: () {
                _titleController.text = card.title;
                setState(() => _editingTitle = true);
              },
              borderRadius: BorderRadius.circular(10),
              child: Padding(
                padding: const EdgeInsets.symmetric(vertical: 4),
                child: Text(
                  card.title.isEmpty
                      ? 'Tap to set 1 concrete micro-goal…'
                      : card.title,
                  style: TextStyle(
                    fontSize: 18,
                    fontWeight:
                        card.title.isEmpty ? FontWeight.w500 : FontWeight.w700,
                    color: card.title.isEmpty
                        ? palette.textSecondary
                        : palette.textPrimary,
                  ),
                ),
              ),
            ),
          if (card.steps.isNotEmpty) ...[
            const SizedBox(height: 8),
            for (final step in card.steps)
              _StepRow(
                step: step,
                onToggle: () => widget.onToggleStep(step.id),
                onRemove: () => widget.onRemoveStep(step.id),
              ),
          ],
          if (card.steps.length < NowCard.maxSteps) ...[
            const SizedBox(height: 6),
            TextField(
              key: const Key('now_add_step_input'),
              controller: _newStepController,
              textInputAction: TextInputAction.done,
              style: TextStyle(fontSize: 13.5, color: palette.textPrimary),
              decoration: InputDecoration(
                hintText: '+ Tiny step (${card.steps.length}/${NowCard.maxSteps})',
                isDense: true,
                contentPadding:
                    const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
                suffixIcon: IconButton(
                  key: const Key('now_add_step_btn'),
                  icon: const Icon(Icons.add_rounded, size: 18),
                  onPressed: _submitNewStep,
                  tooltip: 'Add step',
                ),
              ),
              onSubmitted: (_) => _submitNewStep(),
            ),
          ],
          const SizedBox(height: 14),
          RunwayTimerBar(
            timer: card.timer,
            now: widget.now,
            onSelectPreset: widget.onSelectTimerPreset,
            onTogglePlayPause: widget.onToggleTimerRunning,
            onReset: widget.onResetTimer,
          ),
          const SizedBox(height: 12),
          InkWell(
            key: const Key('resume_strip_tap'),
            onTap: _openResumeEditor,
            borderRadius: BorderRadius.circular(10),
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 9),
              decoration: BoxDecoration(
                color: palette.cardMuted,
                borderRadius: BorderRadius.circular(10),
              ),
              child: Row(
                children: [
                  Icon(
                    Icons.subdirectory_arrow_right_rounded,
                    size: 16,
                    color: palette.accent,
                  ),
                  const SizedBox(width: 6),
                  Expanded(
                    child: Text(
                      card.formattedResumeLine.isEmpty
                          ? 'Resume strip: Stopped at X → Next tiny step: Y'
                          : card.formattedResumeLine,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: card.formattedResumeLine.isEmpty
                            ? FontWeight.w400
                            : FontWeight.w600,
                        color: card.formattedResumeLine.isEmpty
                            ? palette.textSecondary
                            : palette.textPrimary,
                      ),
                    ),
                  ),
                  Icon(
                    Icons.edit_outlined,
                    size: 14,
                    color: palette.textSecondary,
                  ),
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _StepRow extends StatelessWidget {
  const _StepRow({
    required this.step,
    required this.onToggle,
    required this.onRemove,
  });

  final NowStep step;
  final VoidCallback onToggle;
  final VoidCallback onRemove;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return InkWell(
      onTap: onToggle,
      borderRadius: BorderRadius.circular(10),
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 4),
        child: Row(
          children: [
            Icon(
              step.done
                  ? Icons.check_circle_rounded
                  : Icons.radio_button_unchecked_rounded,
              size: 20,
              color: step.done ? palette.runwayTeal : palette.textSecondary,
            ),
            const SizedBox(width: 10),
            Expanded(
              child: Text(
                step.text,
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(
                  fontSize: 14,
                  decoration: step.done ? TextDecoration.lineThrough : null,
                  color: step.done ? palette.textSecondary : palette.textPrimary,
                ),
              ),
            ),
            IconButton(
              onPressed: onRemove,
              visualDensity: VisualDensity.compact,
              tooltip: 'Remove step',
              style: IconButton.styleFrom(
                minimumSize: const Size(28, 28),
                padding: EdgeInsets.zero,
                foregroundColor: palette.textSecondary,
              ),
              icon: const Icon(Icons.close_rounded, size: 15),
            ),
          ],
        ),
      ),
    );
  }
}

class _ResumeEditorSheet extends StatefulWidget {
  const _ResumeEditorSheet({
    required this.initialStoppedAt,
    required this.initialNextStep,
  });

  final String initialStoppedAt;
  final String initialNextStep;

  @override
  State<_ResumeEditorSheet> createState() => _ResumeEditorSheetState();
}

class _ResumeEditorSheetState extends State<_ResumeEditorSheet> {
  late final TextEditingController _stoppedController;
  late final TextEditingController _nextController;

  @override
  void initState() {
    super.initState();
    _stoppedController = TextEditingController(text: widget.initialStoppedAt);
    _nextController = TextEditingController(text: widget.initialNextStep);
  }

  @override
  void dispose() {
    _stoppedController.dispose();
    _nextController.dispose();
    super.dispose();
  }

  void _save() {
    Navigator.of(context).pop((
      stoppedAt: _stoppedController.text,
      nextStep: _nextController.text,
    ));
  }

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return Padding(
      padding: EdgeInsets.fromLTRB(
        20,
        20,
        20,
        MediaQuery.of(context).viewInsets.bottom + 24,
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            '1-Line Resume Strip',
            style: TextStyle(
              fontSize: 16,
              fontWeight: FontWeight.w700,
              color: palette.textPrimary,
            ),
          ),
          const SizedBox(height: 4),
          Text(
            'Leave a breadcrumb so picking back up takes zero willpower.',
            style: TextStyle(fontSize: 12, color: palette.textSecondary),
          ),
          const SizedBox(height: 14),
          TextField(
            key: const Key('resume_stopped_input'),
            controller: _stoppedController,
            autofocus: true,
            textInputAction: TextInputAction.next,
            decoration: const InputDecoration(
              labelText: 'Stopped at',
              hintText: 'e.g. token expiry helper',
            ),
          ),
          const SizedBox(height: 10),
          TextField(
            key: const Key('resume_next_input'),
            controller: _nextController,
            textInputAction: TextInputAction.done,
            onSubmitted: (_) => _save(),
            decoration: const InputDecoration(
              labelText: 'Next tiny step',
              hintText: 'e.g. run unit test',
            ),
          ),
          const SizedBox(height: 14),
          Row(
            mainAxisAlignment: MainAxisAlignment.end,
            children: [
              TextButton(
                onPressed: () {
                  _stoppedController.clear();
                  _nextController.clear();
                  _save();
                },
                child: const Text('Clear'),
              ),
              const SizedBox(width: 8),
              FilledButton(
                key: const Key('resume_save_btn'),
                onPressed: _save,
                child: const Text('Overwrite strip'),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

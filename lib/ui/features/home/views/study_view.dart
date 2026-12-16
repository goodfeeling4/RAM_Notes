import 'package:material_ui/material_ui.dart';
import 'package:ram_notes/domain/models/capture_item.dart';
import 'package:ram_notes/domain/models/study_state.dart';
import 'package:ram_notes/ui/core/theme.dart';
import 'package:ram_notes/ui/core/widgets/surface_card.dart';
import 'package:ram_notes/ui/features/home/view_models/ram_notes_view_model.dart';
import 'package:ram_notes/ui/features/home/views/widgets/parking_lot_card.dart';

/// Lightweight Study Mode:
/// 1) 1-Card Synthesis (3-5 short lines)
/// 2) Micro Active-Recall (1-2 prompts with tap-to-reveal)
/// 3) Understanding Gap Dump
/// 4) Temporary Scaffolds (standard auto-fade lifecycle)
class StudyView extends StatefulWidget {
  const StudyView({
    super.key,
    required this.viewModel,
    required this.onShowToast,
  });

  final RamNotesViewModel viewModel;
  final ValueChanged<String> onShowToast;

  @override
  State<StudyView> createState() => _StudyViewState();
}

class _StudyViewState extends State<StudyView> {
  final TextEditingController _topicController = TextEditingController();
  final TextEditingController _synthLineController = TextEditingController();
  final TextEditingController _gapController = TextEditingController();
  bool _editingTopic = false;

  @override
  void initState() {
    super.initState();
    _topicController.text = widget.viewModel.state.study.synthesis.topic;
  }

  @override
  void didUpdateWidget(covariant StudyView oldWidget) {
    super.didUpdateWidget(oldWidget);
    final topic = widget.viewModel.state.study.synthesis.topic;
    if (!_editingTopic && _topicController.text != topic) {
      _topicController.text = topic;
    }
  }

  @override
  void dispose() {
    _topicController.dispose();
    _synthLineController.dispose();
    _gapController.dispose();
    super.dispose();
  }

  Future<void> _commitTopic() async {
    final synth = widget.viewModel.state.study.synthesis;
    setState(() => _editingTopic = false);
    final nextTopic = _topicController.text.trim();
    if (nextTopic != synth.topic) {
      await widget.viewModel.updateSynthesis(nextTopic, synth.lines);
    }
  }

  Future<void> _addSynthLine() async {
    final line = _synthLineController.text.trim();
    if (line.isEmpty) return;
    final synth = widget.viewModel.state.study.synthesis;
    if (synth.lines.length >= SynthesisCard.maxLines) return;
    _synthLineController.clear();
    await widget.viewModel.updateSynthesis(
      synth.topic,
      <String>[...synth.lines, line],
    );
  }

  Future<void> _removeSynthLine(int index) async {
    final synth = widget.viewModel.state.study.synthesis;
    final nextLines = List<String>.from(synth.lines)..removeAt(index);
    await widget.viewModel.updateSynthesis(synth.topic, nextLines);
  }

  Future<void> _submitGap() async {
    final raw = _gapController.text;
    if (raw.trim().isEmpty) return;
    _gapController.clear();
    final res = await widget.viewModel.addCapture(
      raw,
      kind: CaptureKind.studyGap,
    );
    if (res.savedAsKeeper) {
      widget.onShowToast('Saved gap note to Keepers');
    }
  }

  Future<void> _openAddRecallDialog() async {
    final result = await showModalBottomSheet<({String question, String answer})>(
      context: context,
      isScrollControlled: true,
      builder: (_) => const _RecallPromptSheet(),
    );
    if (result != null) {
      await widget.viewModel.upsertRecallPrompt(
        question: result.question,
        answer: result.answer,
      );
    }
  }

  Future<void> _openAddScaffoldDialog() async {
    final result = await showModalBottomSheet<({String title, String body})>(
      context: context,
      isScrollControlled: true,
      builder: (_) => const _ScaffoldEditorSheet(),
    );
    if (result != null && result.body.trim().isNotEmpty) {
      await widget.viewModel.addCapture(
        result.body,
        kind: CaptureKind.studyScaffold,
        title: result.title,
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    final state = widget.viewModel.state;
    final now = widget.viewModel.now;
    final synth = state.study.synthesis;
    final prompts = state.study.recallPrompts;
    final gaps = state.activeStudyGaps.take(4).toList();
    final scaffolds = state.activeStudyScaffolds.take(1).toList();

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        // 1. 1-Card Synthesis (capped 3-5 lines)
        SurfaceCard(
          backgroundColor: palette.nowCard,
          borderColor: palette.runwayTeal.withValues(alpha: 0.35),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  Container(
                    padding:
                        const EdgeInsets.symmetric(horizontal: 9, vertical: 3),
                    decoration: BoxDecoration(
                      color: palette.runwayTeal.withValues(alpha: 0.14),
                      borderRadius: BorderRadius.circular(999),
                    ),
                    child: Text(
                      'SYNTHESIS',
                      style: TextStyle(
                        fontSize: 11,
                        fontWeight: FontWeight.w800,
                        letterSpacing: 0.8,
                        color: palette.runwayTeal,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Text(
                    '${synth.lines.length}/${SynthesisCard.maxLines} lines',
                    style: TextStyle(fontSize: 12, color: palette.textSecondary),
                  ),
                  const Spacer(),
                  if (!synth.isEmpty) ...[
                    TextButton(
                      onPressed: () async {
                        await widget.viewModel.keepSynthesis();
                        widget.onShowToast('Synthesis saved to Keepers');
                      },
                      style: TextButton.styleFrom(
                        visualDensity: VisualDensity.compact,
                        foregroundColor: palette.keeperTint,
                      ),
                      child: const Text('Keep', style: TextStyle(fontSize: 12)),
                    ),
                    TextButton(
                      onPressed: widget.viewModel.clearSynthesis,
                      style: TextButton.styleFrom(
                        visualDensity: VisualDensity.compact,
                        foregroundColor: palette.textSecondary,
                      ),
                      child: const Text('Clear', style: TextStyle(fontSize: 12)),
                    ),
                  ],
                ],
              ),
              const SizedBox(height: 8),
              if (_editingTopic)
                TextField(
                  key: const Key('synthesis_topic_input'),
                  controller: _topicController,
                  autofocus: true,
                  textInputAction: TextInputAction.done,
                  decoration: const InputDecoration(
                    hintText: 'Topic synthesized from memory…',
                    isDense: true,
                  ),
                  onSubmitted: (_) => _commitTopic(),
                  onTapOutside: (_) => _commitTopic(),
                )
              else
                InkWell(
                  key: const Key('synthesis_topic_tap'),
                  onTap: () {
                    _topicController.text = synth.topic;
                    setState(() => _editingTopic = true);
                  },
                  child: Text(
                    synth.topic.isEmpty
                        ? 'Tap to set synthesis topic (3–5 short lines max)…'
                        : synth.topic,
                    style: TextStyle(
                      fontSize: 16.5,
                      fontWeight:
                          synth.topic.isEmpty ? FontWeight.w500 : FontWeight.w700,
                      color: synth.topic.isEmpty
                          ? palette.textSecondary
                          : palette.textPrimary,
                    ),
                  ),
                ),
              const SizedBox(height: 10),
              for (var i = 0; i < synth.lines.length; i++)
                Padding(
                  padding: const EdgeInsets.only(bottom: 5),
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        '${i + 1}.',
                        style: TextStyle(
                          fontSize: 13,
                          fontWeight: FontWeight.w700,
                          color: palette.runwayTeal,
                        ),
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          synth.lines[i],
                          style: TextStyle(
                            fontSize: 13.5,
                            color: palette.textPrimary,
                          ),
                        ),
                      ),
                      InkWell(
                        onTap: () => _removeSynthLine(i),
                        child: Icon(
                          Icons.close_rounded,
                          size: 16,
                          color: palette.textSecondary,
                        ),
                      ),
                    ],
                  ),
                ),
              if (synth.lines.length < SynthesisCard.maxLines) ...[
                const SizedBox(height: 4),
                TextField(
                  key: const Key('synthesis_line_input'),
                  controller: _synthLineController,
                  textInputAction: TextInputAction.done,
                  style: TextStyle(fontSize: 13.5, color: palette.textPrimary),
                  decoration: InputDecoration(
                    hintText:
                        '+ Add short memory line (${synth.lines.length}/${SynthesisCard.maxLines})',
                    isDense: true,
                    contentPadding:
                        const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
                    suffixIcon: IconButton(
                      key: const Key('synthesis_line_add_btn'),
                      icon: const Icon(Icons.add_rounded, size: 18),
                      onPressed: _addSynthLine,
                    ),
                  ),
                  onSubmitted: (_) => _addSynthLine(),
                ),
              ],
            ],
          ),
        ),
        const SizedBox(height: 14),

        // 2. Micro Active-Recall (1-2 prompts with tap-to-reveal)
        Row(
          children: [
            Text(
              'MICRO ACTIVE-RECALL',
              style: TextStyle(
                fontSize: 11.5,
                fontWeight: FontWeight.w800,
                letterSpacing: 0.9,
                color: palette.textSecondary,
              ),
            ),
            const SizedBox(width: 8),
            Text(
              '${prompts.length}/${StudyState.maxRecallPrompts} prompts',
              style: TextStyle(fontSize: 11.5, color: palette.textSecondary),
            ),
            const Spacer(),
            if (prompts.length < StudyState.maxRecallPrompts)
              TextButton.icon(
                key: const Key('add_recall_prompt_btn'),
                onPressed: _openAddRecallDialog,
                style: TextButton.styleFrom(visualDensity: VisualDensity.compact),
                icon: const Icon(Icons.add_rounded, size: 16),
                label: const Text('Add prompt', style: TextStyle(fontSize: 12)),
              ),
          ],
        ),
        const SizedBox(height: 6),
        if (prompts.isEmpty)
          SurfaceCard(
            backgroundColor: palette.studyTint,
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 14),
            child: Text(
              'Add 1–2 quick Q&A prompts to test yourself with tap-to-reveal answers.',
              style: TextStyle(fontSize: 13, color: palette.textSecondary),
            ),
          )
        else
          for (final prompt in prompts) ...[
            _RecallCard(
              prompt: prompt,
              revealed: widget.viewModel.isPromptRevealed(prompt.id),
              onTapReveal: () => widget.viewModel.toggleRevealPrompt(prompt.id),
              onSendToGap: () async {
                await widget.viewModel.addCapture(
                  '${prompt.question} → ${prompt.answer}',
                  kind: CaptureKind.studyGap,
                );
                widget.onShowToast('Added to Understanding Gap Dump');
              },
              onDelete: () => widget.viewModel.removeRecallPrompt(prompt.id),
            ),
            const SizedBox(height: 8),
          ],
        const SizedBox(height: 12),

        // 3. Understanding Gap Dump (grouped inside 1 card to stay within 3-5 visible cards)
        Row(
          children: [
            Text(
              'UNDERSTANDING GAP DUMP',
              style: TextStyle(
                fontSize: 11.5,
                fontWeight: FontWeight.w800,
                letterSpacing: 0.9,
                color: palette.textSecondary,
              ),
            ),
            const SizedBox(width: 8),
            Text(
              '${gaps.length} open',
              style: TextStyle(fontSize: 11.5, color: palette.textSecondary),
            ),
          ],
        ),
        const SizedBox(height: 8),
        SurfaceCard(
          backgroundColor: palette.studyTint,
          padding: const EdgeInsets.all(12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              TextField(
                key: const Key('gap_capture_input'),
                controller: _gapController,
                textInputAction: TextInputAction.done,
                onSubmitted: (_) => _submitGap(),
                decoration: InputDecoration(
                  hintText: 'Log a confusing point to batch-clear later…',
                  isDense: true,
                  prefixIcon: Icon(
                    Icons.help_outline_rounded,
                    color: palette.runwayAmber,
                    size: 19,
                  ),
                  suffixIcon: IconButton(
                    key: const Key('gap_capture_submit'),
                    icon: const Icon(Icons.arrow_upward_rounded, size: 18),
                    onPressed: _submitGap,
                  ),
                ),
              ),
              if (gaps.isEmpty)
                Padding(
                  padding: const EdgeInsets.only(top: 10, bottom: 2),
                  child: Text(
                    'No confusing points logged yet.',
                    style: TextStyle(fontSize: 12.5, color: palette.textSecondary),
                  ),
                )
              else ...[
                const SizedBox(height: 8),
                for (final gap in gaps) ...[
                  _GapRow(
                    item: gap,
                    now: now,
                    onKeep: () async {
                      await widget.viewModel.keepItem(gap.id);
                      widget.onShowToast('Saved to Keepers');
                    },
                    onDismiss: () => widget.viewModel.dismissItem(gap.id),
                  ),
                ],
              ],
            ],
          ),
        ),
        const SizedBox(height: 12),

        // 4. Temporary Scaffolds (standard auto-fade lifecycle)
        Row(
          children: [
            Text(
              'TEMPORARY SCAFFOLD',
              style: TextStyle(
                fontSize: 11.5,
                fontWeight: FontWeight.w800,
                letterSpacing: 0.9,
                color: palette.textSecondary,
              ),
            ),
            const Spacer(),
            if (scaffolds.isEmpty)
              TextButton.icon(
                key: const Key('add_scaffold_btn'),
                onPressed: _openAddScaffoldDialog,
                style: TextButton.styleFrom(visualDensity: VisualDensity.compact),
                icon: const Icon(Icons.push_pin_outlined, size: 15),
                label: const Text('Pin formula', style: TextStyle(fontSize: 12)),
              ),
          ],
        ),
        const SizedBox(height: 6),
        if (scaffolds.isEmpty)
          SurfaceCard(
            backgroundColor: palette.studyTint,
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 14),
            child: Text(
              'Pin 1 temporary formula or syntax card here (auto-fades in 5 days unless kept).',
              style: TextStyle(fontSize: 13, color: palette.textSecondary),
            ),
          )
        else
          ParkingLotCard(
            item: scaffolds.first,
            now: now,
            cardColor: palette.studyTint,
            onKeep: () async {
              await widget.viewModel.keepItem(scaffolds.first.id);
              widget.onShowToast('Scaffold saved to Keepers');
            },
            onDismiss: () => widget.viewModel.dismissItem(scaffolds.first.id),
          ),
      ],
    );
  }
}

class _GapRow extends StatelessWidget {
  const _GapRow({
    required this.item,
    required this.now,
    required this.onKeep,
    required this.onDismiss,
  });

  final CaptureItem item;
  final DateTime now;
  final VoidCallback onKeep;
  final VoidCallback onDismiss;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    final dimmed = item.isDimmed(now);
    return Opacity(
      opacity: dimmed ? 0.58 : 1.0,
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 4),
        child: Row(
          children: [
            Expanded(
              child: Text(
                item.text,
                style: TextStyle(fontSize: 13.5, color: palette.textPrimary),
              ),
            ),
            const SizedBox(width: 6),
            Text(
              item.ageLabel(now),
              style: TextStyle(
                fontSize: 11,
                color: dimmed ? palette.runwayAmber : palette.textSecondary,
              ),
            ),
            IconButton(
              onPressed: onKeep,
              tooltip: 'Keep',
              visualDensity: VisualDensity.compact,
              style: IconButton.styleFrom(
                minimumSize: const Size(28, 28),
                padding: EdgeInsets.zero,
                foregroundColor: palette.keeperTint,
              ),
              icon: const Icon(Icons.bookmark_add_outlined, size: 16),
            ),
            IconButton(
              onPressed: onDismiss,
              tooltip: 'Dismiss',
              visualDensity: VisualDensity.compact,
              style: IconButton.styleFrom(
                minimumSize: const Size(28, 28),
                padding: EdgeInsets.zero,
                foregroundColor: palette.textSecondary,
              ),
              icon: const Icon(Icons.check_rounded, size: 16),
            ),
          ],
        ),
      ),
    );
  }
}

class _RecallCard extends StatelessWidget {
  const _RecallCard({
    required this.prompt,
    required this.revealed,
    required this.onTapReveal,
    required this.onSendToGap,
    required this.onDelete,
  });

  final RecallPrompt prompt;
  final bool revealed;
  final VoidCallback onTapReveal;
  final VoidCallback onSendToGap;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return InkWell(
      key: Key('recall_card_${prompt.id}'),
      onTap: onTapReveal,
      borderRadius: BorderRadius.circular(18),
      child: SurfaceCard(
        backgroundColor: palette.studyTint,
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: Text(
                    prompt.question,
                    style: TextStyle(
                      fontSize: 14.5,
                      fontWeight: FontWeight.w600,
                      color: palette.textPrimary,
                    ),
                  ),
                ),
                IconButton(
                  onPressed: onDelete,
                  visualDensity: VisualDensity.compact,
                  style: IconButton.styleFrom(
                    minimumSize: const Size(26, 26),
                    padding: EdgeInsets.zero,
                    foregroundColor: palette.textSecondary,
                  ),
                  icon: const Icon(Icons.close_rounded, size: 16),
                ),
              ],
            ),
            const SizedBox(height: 6),
            if (!revealed)
              Text(
                'Tap to reveal answer',
                style: TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.w600,
                  color: palette.runwayTeal,
                ),
              )
            else ...[
              Container(
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: palette.nowCard,
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: palette.border),
                ),
                child: Text(
                  prompt.answer,
                  style: TextStyle(fontSize: 13.5, color: palette.textPrimary),
                ),
              ),
              const SizedBox(height: 6),
              Align(
                alignment: Alignment.centerRight,
                child: TextButton.icon(
                  onPressed: onSendToGap,
                  style: TextButton.styleFrom(
                    visualDensity: VisualDensity.compact,
                    foregroundColor: palette.runwayAmber,
                  ),
                  icon: const Icon(Icons.help_outline_rounded, size: 14),
                  label: const Text(
                    'Still fuzzy → Gaps',
                    style: TextStyle(fontSize: 12),
                  ),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _RecallPromptSheet extends StatefulWidget {
  const _RecallPromptSheet();

  @override
  State<_RecallPromptSheet> createState() => _RecallPromptSheetState();
}

class _RecallPromptSheetState extends State<_RecallPromptSheet> {
  final TextEditingController _questionController = TextEditingController();
  final TextEditingController _answerController = TextEditingController();

  @override
  void dispose() {
    _questionController.dispose();
    _answerController.dispose();
    super.dispose();
  }

  void _submit() {
    Navigator.of(context).pop((
      question: _questionController.text,
      answer: _answerController.text,
    ));
  }

  @override
  Widget build(BuildContext context) {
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
          const Text(
            'New Micro Active-Recall Prompt',
            style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700),
          ),
          const SizedBox(height: 12),
          TextField(
            key: const Key('recall_question_input'),
            controller: _questionController,
            autofocus: true,
            textInputAction: TextInputAction.next,
            decoration: const InputDecoration(
              labelText: 'Question prompt',
              hintText: 'e.g. Why use atomic tmp + rename?',
            ),
          ),
          const SizedBox(height: 10),
          TextField(
            key: const Key('recall_answer_input'),
            controller: _answerController,
            textInputAction: TextInputAction.done,
            onSubmitted: (_) => _submit(),
            decoration: const InputDecoration(
              labelText: 'Short answer',
              hintText: 'e.g. Prevents partial reads on crash',
            ),
          ),
          const SizedBox(height: 14),
          Align(
            alignment: Alignment.centerRight,
            child: FilledButton(
              key: const Key('recall_save_btn'),
              onPressed: _submit,
              child: const Text('Add prompt'),
            ),
          ),
        ],
      ),
    );
  }
}

class _ScaffoldEditorSheet extends StatefulWidget {
  const _ScaffoldEditorSheet();

  @override
  State<_ScaffoldEditorSheet> createState() => _ScaffoldEditorSheetState();
}

class _ScaffoldEditorSheetState extends State<_ScaffoldEditorSheet> {
  final TextEditingController _titleController = TextEditingController();
  final TextEditingController _bodyController = TextEditingController();

  @override
  void dispose() {
    _titleController.dispose();
    _bodyController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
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
          const Text(
            'Pin Temporary Scaffold',
            style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700),
          ),
          const SizedBox(height: 4),
          Text(
            'Formula or syntax snippet; auto-fades after 5 days unless kept.',
            style: TextStyle(
              fontSize: 12,
              color: context.palette.textSecondary,
            ),
          ),
          const SizedBox(height: 12),
          TextField(
            key: const Key('scaffold_title_input'),
            controller: _titleController,
            autofocus: true,
            textInputAction: TextInputAction.next,
            decoration: const InputDecoration(
              labelText: 'Label (optional)',
              hintText: 'e.g. Bayes theorem / SQL window',
            ),
          ),
          const SizedBox(height: 10),
          TextField(
            key: const Key('scaffold_body_input'),
            controller: _bodyController,
            maxLines: 3,
            decoration: const InputDecoration(
              labelText: 'Formula or syntax',
              hintText: 'P(A|B) = P(B|A)P(A) / P(B)',
            ),
          ),
          const SizedBox(height: 14),
          Align(
            alignment: Alignment.centerRight,
            child: FilledButton(
              key: const Key('scaffold_save_btn'),
              onPressed: () {
                Navigator.of(context).pop((
                  title: _titleController.text,
                  body: _bodyController.text,
                ));
              },
              child: const Text('Pin scaffold'),
            ),
          ),
        ],
      ),
    );
  }
}

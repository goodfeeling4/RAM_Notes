import 'package:material_ui/material_ui.dart';
import 'package:ram_notes/domain/models/now_card.dart';
import 'package:ram_notes/ui/core/theme.dart';

/// Thin silent visual landing runway timer bar with gentle 5-minute exit color shift.
class RunwayTimerBar extends StatelessWidget {
  const RunwayTimerBar({
    super.key,
    required this.timer,
    required this.now,
    required this.onSelectPreset,
    required this.onTogglePlayPause,
    required this.onReset,
  });

  final RunwayTimerState timer;
  final DateTime now;
  final ValueChanged<int> onSelectPreset;
  final VoidCallback onTogglePlayPause;
  final VoidCallback onReset;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    final progress = timer.progress(now).clamp(0.0, 1.0);
    final isExitWindow = timer.isFinalFiveMinutes(now);
    final isDone = timer.isCompleted(now);
    final barColor = (isExitWindow || isDone)
        ? palette.runwayAmber
        : palette.runwayTeal;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Row(
          children: [
            Icon(
              Icons.flight_land_rounded,
              size: 15,
              color: barColor,
            ),
            const SizedBox(width: 6),
            Text(
              timer.formattedRemaining(now),
              style: TextStyle(
                fontSize: 14,
                fontWeight: FontWeight.w600,
                color: (isExitWindow || isDone)
                    ? palette.runwayAmber
                    : palette.textPrimary,
                fontFeatures: const <FontFeature>[FontFeature.tabularFigures()],
              ),
            ),
            if (isExitWindow) ...[
              const SizedBox(width: 8),
              _CuePill(
                label: 'Find a clean exit',
                color: palette.runwayAmber,
              ),
            ] else if (isDone) ...[
              const SizedBox(width: 8),
              _CuePill(
                label: 'Runway ended · wrap up',
                color: palette.runwayAmber,
              ),
            ],
            const Spacer(),
            // Preset chips: 15-25m sprints & 45-60m deep-work caps
            for (final minutes in RunwayTimerState.presetsMinutes)
              Padding(
                padding: const EdgeInsets.only(left: 4),
                child: _PresetChip(
                  minutes: minutes,
                  selected: timer.durationMinutes == minutes,
                  onTap: () => onSelectPreset(minutes),
                ),
              ),
            const SizedBox(width: 4),
            IconButton(
              key: const Key('runway_play_pause_btn'),
              onPressed: onTogglePlayPause,
              tooltip: timer.isRunning ? 'Pause runway' : 'Start runway',
              visualDensity: VisualDensity.compact,
              style: IconButton.styleFrom(
                backgroundColor: barColor.withValues(alpha: 0.14),
                foregroundColor: barColor,
                minimumSize: const Size(34, 34),
                padding: EdgeInsets.zero,
              ),
              icon: Icon(
                timer.isRunning ? Icons.pause_rounded : Icons.play_arrow_rounded,
                size: 18,
              ),
            ),
            if (timer.hasStarted)
              IconButton(
                key: const Key('runway_reset_btn'),
                onPressed: onReset,
                tooltip: 'Reset runway',
                visualDensity: VisualDensity.compact,
                style: IconButton.styleFrom(
                  foregroundColor: palette.textSecondary,
                  minimumSize: const Size(30, 30),
                  padding: EdgeInsets.zero,
                ),
                icon: const Icon(Icons.replay_rounded, size: 16),
              ),
          ],
        ),
        const SizedBox(height: 8),
        ClipRRect(
          borderRadius: BorderRadius.circular(999),
          child: Container(
            height: 6,
            color: palette.cardMuted,
            alignment: Alignment.centerLeft,
            child: AnimatedFractionallySizedBox(
              duration: const Duration(milliseconds: 350),
              curve: Curves.easeOut,
              widthFactor: progress,
              heightFactor: 1,
              child: AnimatedContainer(
                duration: const Duration(milliseconds: 400),
                decoration: BoxDecoration(
                  color: barColor,
                  borderRadius: BorderRadius.circular(999),
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }
}

class _PresetChip extends StatelessWidget {
  const _PresetChip({
    required this.minutes,
    required this.selected,
    required this.onTap,
  });

  final int minutes;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return InkWell(
      onTap: onTap,
      borderRadius: BorderRadius.circular(8),
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 4),
        decoration: BoxDecoration(
          color: selected ? palette.accentSoft : Colors.transparent,
          borderRadius: BorderRadius.circular(8),
          border: Border.all(
            color: selected
                ? palette.accent.withValues(alpha: 0.45)
                : palette.border,
          ),
        ),
        child: Text(
          '${minutes}m',
          style: TextStyle(
            fontSize: 11,
            fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
            color: selected ? palette.accent : palette.textSecondary,
          ),
        ),
      ),
    );
  }
}

class _CuePill extends StatelessWidget {
  const _CuePill({required this.label, required this.color});

  final String label;
  final Color color;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.14),
        borderRadius: BorderRadius.circular(999),
      ),
      child: Text(
        label,
        style: TextStyle(
          fontSize: 11,
          fontWeight: FontWeight.w600,
          color: color,
        ),
      ),
    );
  }
}

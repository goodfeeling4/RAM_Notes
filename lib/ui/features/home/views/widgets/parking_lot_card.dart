import 'package:material_ui/material_ui.dart';
import 'package:ram_notes/domain/models/capture_item.dart';
import 'package:ram_notes/ui/core/theme.dart';
import 'package:ram_notes/ui/core/widgets/surface_card.dart';

/// Shared card for Parking Lot, Study Gap Dump, and Temporary Scaffold items.
/// Handles Day 3-5 visible dimming with 1-tap Keep / Dismiss actions uniformly.
class ParkingLotCard extends StatelessWidget {
  const ParkingLotCard({
    super.key,
    required this.item,
    required this.now,
    required this.onKeep,
    required this.onDismiss,
    this.onPromoteToNow,
    this.cardColor,
  });

  final CaptureItem item;
  final DateTime now;
  final VoidCallback onKeep;
  final VoidCallback onDismiss;
  final VoidCallback? onPromoteToNow;
  final Color? cardColor;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    final dimmed = item.isDimmed(now);
    final ageLabel = item.ageLabel(now);

    return SurfaceCard(
      opacity: dimmed ? 0.58 : 1.0,
      backgroundColor: cardColor ?? palette.card,
      borderColor: dimmed
          ? palette.border.withValues(alpha: 0.7)
          : palette.border,
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 11),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (item.title.isNotEmpty) ...[
            Text(
              item.title,
              style: TextStyle(
                fontSize: 13,
                fontWeight: FontWeight.w700,
                color: palette.textPrimary,
              ),
            ),
            const SizedBox(height: 3),
          ],
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(
                child: Text(
                  item.text,
                  style: TextStyle(
                    fontSize: 14.5,
                    height: 1.35,
                    color: palette.textPrimary,
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
                decoration: BoxDecoration(
                  color: dimmed
                      ? palette.runwayAmber.withValues(alpha: 0.14)
                      : palette.cardMuted,
                  borderRadius: BorderRadius.circular(999),
                ),
                child: Text(
                  ageLabel,
                  style: TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.w600,
                    color: dimmed ? palette.runwayAmber : palette.textSecondary,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Row(
            children: [
              if (onPromoteToNow != null)
                TextButton.icon(
                  onPressed: onPromoteToNow,
                  style: TextButton.styleFrom(
                    visualDensity: VisualDensity.compact,
                    foregroundColor: palette.accent,
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                  ),
                  icon: const Icon(Icons.north_west_rounded, size: 14),
                  label: const Text('Focus NOW', style: TextStyle(fontSize: 12)),
                ),
              const Spacer(),
              OutlinedButton.icon(
                key: Key('keep_${item.id}'),
                onPressed: onKeep,
                style: OutlinedButton.styleFrom(
                  visualDensity: VisualDensity.compact,
                  foregroundColor: palette.keeperTint,
                  side: BorderSide(
                    color: palette.keeperTint.withValues(alpha: 0.45),
                  ),
                  padding: const EdgeInsets.symmetric(horizontal: 10),
                ),
                icon: const Icon(Icons.bookmark_add_outlined, size: 14),
                label: const Text('Keep', style: TextStyle(fontSize: 12)),
              ),
              const SizedBox(width: 6),
              TextButton.icon(
                key: Key('dismiss_${item.id}'),
                onPressed: onDismiss,
                style: TextButton.styleFrom(
                  visualDensity: VisualDensity.compact,
                  foregroundColor: palette.textSecondary,
                  padding: const EdgeInsets.symmetric(horizontal: 10),
                ),
                icon: const Icon(Icons.check_rounded, size: 15),
                label: const Text('Dismiss', style: TextStyle(fontSize: 12)),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

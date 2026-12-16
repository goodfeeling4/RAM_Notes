import 'package:material_ui/material_ui.dart';

import '../../../../domain/models/app_state.dart';
import '../../../core/theme.dart';
import '../../../core/widgets/surface_card.dart';
import '../../home/view_models/ram_notes_view_model.dart';

/// Settings & Android Widget / HyperOS / MIUI reliability checklist.
class OemSetupSheet extends StatelessWidget {
  const OemSetupSheet({
    super.key,
    required this.viewModel,
  });

  final RamNotesViewModel viewModel;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return ListenableBuilder(
      listenable: viewModel,
      builder: (context, _) {
        final diag = viewModel.diagnostics;
        final themePref = viewModel.state.themePreference;

        return SafeArea(
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(20, 14, 20, 24),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Center(
                  child: Container(
                    width: 38,
                    height: 4,
                    decoration: BoxDecoration(
                      color: palette.border,
                      borderRadius: BorderRadius.circular(999),
                    ),
                  ),
                ),
                const SizedBox(height: 14),
                Text(
                  'RAM-Notes Setup',
                  style: TextStyle(
                    fontSize: 18,
                    fontWeight: FontWeight.w700,
                    color: palette.textPrimary,
                  ),
                ),
                const SizedBox(height: 14),
                Text(
                  'APPEARANCE',
                  style: TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.w800,
                    letterSpacing: 0.8,
                    color: palette.textSecondary,
                  ),
                ),
                const SizedBox(height: 8),
                SegmentedButton<AppThemePreference>(
                  segments: const <ButtonSegment<AppThemePreference>>[
                    ButtonSegment(
                      value: AppThemePreference.system,
                      label: Text('System'),
                    ),
                    ButtonSegment(
                      value: AppThemePreference.light,
                      label: Text('Paper'),
                    ),
                    ButtonSegment(
                      value: AppThemePreference.dark,
                      label: Text('Ink'),
                    ),
                  ],
                  selected: <AppThemePreference>{themePref},
                  onSelectionChanged: (selected) {
                    if (selected.isNotEmpty) {
                      viewModel.setThemePreference(selected.first);
                    }
                  },
                ),
                const SizedBox(height: 18),
                Text(
                  'ZERO-MAINTENANCE LIFECYCLE',
                  style: TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.w800,
                    letterSpacing: 0.8,
                    color: palette.textSecondary,
                  ),
                ),
                const SizedBox(height: 8),
                SurfaceCard(
                  backgroundColor: palette.nowCard,
                  padding: const EdgeInsets.all(14),
                  child: Text(
                    '• Days 1–5: Active in Focus/Study & Widget (dims Day 3+)\n'
                    '• Days 6–30: Moves quietly to Cold Buffer (recoverable)\n'
                    '• Day 31+: Auto-purged unless marked Keep / ! / keep:',
                    style: TextStyle(
                      fontSize: 13,
                      height: 1.5,
                      color: palette.textPrimary,
                    ),
                  ),
                ),
                if (diag.isAndroid) ...[
                  const SizedBox(height: 18),
                  Text(
                    'ANDROID WIDGET & HYPEROS / MIUI RELIABILITY',
                    style: TextStyle(
                      fontSize: 11,
                      fontWeight: FontWeight.w800,
                      letterSpacing: 0.8,
                      color: palette.textSecondary,
                    ),
                  ),
                  const SizedBox(height: 8),
                  SurfaceCard(
                    backgroundColor: palette.nowCard,
                    padding: const EdgeInsets.all(14),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Row(
                          children: [
                            Icon(
                              diag.isIgnoringBatteryOptimizations
                                  ? Icons.check_circle_rounded
                                  : Icons.info_outline_rounded,
                              size: 18,
                              color: diag.isIgnoringBatteryOptimizations
                                  ? palette.runwayTeal
                                  : palette.runwayAmber,
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: Text(
                                diag.isIgnoringBatteryOptimizations
                                    ? 'Battery optimization: Unrestricted'
                                    : 'Set Battery to "No restrictions" so widget broadcasts stay <50ms',
                                style: TextStyle(
                                  fontSize: 13,
                                  fontWeight: FontWeight.w600,
                                  color: palette.textPrimary,
                                ),
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 8),
                        Text(
                          '1. Add the RAM-Notes widget to your Home Screen.\n'
                          '2. Optional: Add "Quick Note" to your Android Quick Settings shade.\n'
                          '3. On Xiaomi / HyperOS / MIUI, enable Autostart and set Battery Saver to No restrictions.',
                          style: TextStyle(
                            fontSize: 12.5,
                            height: 1.45,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 12),
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            FilledButton.tonalIcon(
                              onPressed: viewModel.openBatterySettings,
                              icon: const Icon(
                                Icons.battery_saver_rounded,
                                size: 17,
                              ),
                              label: const Text('Battery Settings'),
                            ),
                            if (diag.isXiaomiOrHyperOs)
                              OutlinedButton.icon(
                                onPressed: viewModel.openAutostartSettings,
                                icon: const Icon(
                                  Icons.bolt_rounded,
                                  size: 17,
                                ),
                                label: const Text('Autostart (HyperOS/MIUI)'),
                              ),
                          ],
                        ),
                      ],
                    ),
                  ),
                ],
              ],
            ),
          ),
        );
      },
    );
  }
}

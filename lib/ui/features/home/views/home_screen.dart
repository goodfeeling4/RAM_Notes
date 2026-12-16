import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../../../domain/models/app_state.dart';
import '../../../core/theme.dart';
import '../view_models/ram_notes_view_model.dart';
import 'focus_view.dart';
import 'study_view.dart';
import '../../search/views/search_keepers_sheet.dart';
import '../../settings/views/oem_setup_sheet.dart';

class HomeScreen extends StatefulWidget {
  const HomeScreen({
    super.key,
    required this.viewModel,
  });

  final RamNotesViewModel viewModel;

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> with WidgetsBindingObserver {
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      unawaited(widget.viewModel.refreshFromStorage());
    }
  }

  void _showToast(String message) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(
        SnackBar(
          content: Text(message),
          duration: const Duration(seconds: 2),
        ),
      );
  }

  void _openSearchSheet() {
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (_) => SearchKeepersSheet(
        viewModel: widget.viewModel,
        onShowToast: _showToast,
      ),
    );
  }

  void _openSetupSheet() {
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (_) => OemSetupSheet(viewModel: widget.viewModel),
    );
  }

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;

    return ListenableBuilder(
      listenable: widget.viewModel,
      builder: (context, _) {
        final vm = widget.viewModel;
        final state = vm.state;
        final diag = vm.diagnostics;
        final showOemHint = diag.isAndroid &&
            !diag.isIgnoringBatteryOptimizations &&
            !state.hasDismissedOemHint;

        return Scaffold(
          body: SafeArea(
            child: Center(
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 680),
                child: Column(
                  children: [
                    Padding(
                      padding: const EdgeInsets.fromLTRB(16, 12, 12, 8),
                      child: Row(
                        children: [
                          Text(
                            'RAM-Notes',
                            style: TextStyle(
                              fontSize: 20,
                              fontWeight: FontWeight.w800,
                              letterSpacing: -0.4,
                              color: palette.textPrimary,
                            ),
                          ),
                          const SizedBox(width: 8),
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 8,
                              vertical: 3,
                            ),
                            decoration: BoxDecoration(
                              color: palette.cardMuted,
                              borderRadius: BorderRadius.circular(999),
                            ),
                            child: Text(
                              '${state.visibleFocusCardCount}/5',
                              style: TextStyle(
                                fontSize: 11.5,
                                fontWeight: FontWeight.w700,
                                color: palette.textSecondary,
                              ),
                            ),
                          ),
                          const Spacer(),
                          _ModeSwitch(
                            mode: state.mode,
                            onChanged: vm.setMode,
                          ),
                          const SizedBox(width: 4),
                          IconButton(
                            key: const Key('open_search_btn'),
                            tooltip: 'Search Keepers',
                            onPressed: _openSearchSheet,
                            icon: const Icon(Icons.search_rounded),
                          ),
                          IconButton(
                            key: const Key('open_settings_btn'),
                            tooltip: 'Setup & Battery Hints',
                            onPressed: _openSetupSheet,
                            icon: const Icon(Icons.tune_rounded),
                          ),
                        ],
                      ),
                    ),
                    if (showOemHint)
                      Padding(
                        padding: const EdgeInsets.fromLTRB(16, 0, 16, 8),
                        child: Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 12,
                            vertical: 8,
                          ),
                          decoration: BoxDecoration(
                            color: palette.accentSoft,
                            borderRadius: BorderRadius.circular(12),
                            border: Border.all(
                              color: palette.accent.withValues(alpha: 0.35),
                            ),
                          ),
                          child: Row(
                            children: [
                              Icon(
                                Icons.battery_alert_rounded,
                                size: 17,
                                color: palette.accent,
                              ),
                              const SizedBox(width: 8),
                              Expanded(
                                child: Text(
                                  diag.isXiaomiOrHyperOs
                                      ? 'HyperOS/MIUI: enable Autostart & No battery restrictions for instant widget taps.'
                                      : 'Set Battery to Unrestricted so home widget taps never throttle.',
                                  style: TextStyle(
                                    fontSize: 12,
                                    color: palette.textPrimary,
                                  ),
                                ),
                              ),
                              TextButton(
                                onPressed: _openSetupSheet,
                                style: TextButton.styleFrom(
                                  visualDensity: VisualDensity.compact,
                                ),
                                child: const Text(
                                  'Fix',
                                  style: TextStyle(fontSize: 12),
                                ),
                              ),
                              IconButton(
                                onPressed: vm.dismissOemHint,
                                visualDensity: VisualDensity.compact,
                                icon: const Icon(Icons.close_rounded, size: 16),
                              ),
                            ],
                          ),
                        ),
                      ),
                    Expanded(
                      child: vm.isLoading
                          ? const Center(child: CircularProgressIndicator())
                          : SingleChildScrollView(
                              padding: const EdgeInsets.fromLTRB(16, 4, 16, 28),
                              child: state.mode == AppMode.focus
                                  ? FocusView(
                                      viewModel: vm,
                                      onShowToast: _showToast,
                                    )
                                  : StudyView(
                                      viewModel: vm,
                                      onShowToast: _showToast,
                                    ),
                            ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}

class _ModeSwitch extends StatelessWidget {
  const _ModeSwitch({
    required this.mode,
    required this.onChanged,
  });

  final AppMode mode;
  final ValueChanged<AppMode> onChanged;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return Container(
      padding: const EdgeInsets.all(3),
      decoration: BoxDecoration(
        color: palette.cardMuted,
        borderRadius: BorderRadius.circular(999),
        border: Border.all(color: palette.border),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          _ModeChip(
            key: const Key('mode_focus_btn'),
            label: 'Focus',
            selected: mode == AppMode.focus,
            onTap: () => onChanged(AppMode.focus),
          ),
          _ModeChip(
            key: const Key('mode_study_btn'),
            label: 'Study',
            selected: mode == AppMode.study,
            onTap: () => onChanged(AppMode.study),
          ),
        ],
      ),
    );
  }
}

class _ModeChip extends StatelessWidget {
  const _ModeChip({
    super.key,
    required this.label,
    required this.selected,
    required this.onTap,
  });

  final String label;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return InkWell(
      onTap: onTap,
      borderRadius: BorderRadius.circular(999),
      child: AnimatedContainer(
        duration: const Duration(milliseconds: 160),
        padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 5),
        decoration: BoxDecoration(
          color: selected ? palette.nowCard : Colors.transparent,
          borderRadius: BorderRadius.circular(999),
        ),
        child: Text(
          label,
          style: TextStyle(
            fontSize: 12,
            fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
            color: selected ? palette.textPrimary : palette.textSecondary,
          ),
        ),
      ),
    );
  }
}

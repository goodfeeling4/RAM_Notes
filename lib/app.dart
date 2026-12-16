import 'package:material_ui/material_ui.dart';

import 'domain/models/app_state.dart';
import 'ui/core/theme.dart';
import 'ui/features/home/view_models/ram_notes_view_model.dart';
import 'ui/features/home/views/home_screen.dart';

class RamNotesApp extends StatelessWidget {
  const RamNotesApp({
    super.key,
    required this.viewModel,
  });

  final RamNotesViewModel viewModel;

  ThemeMode _resolveThemeMode(AppThemePreference preference) {
    return switch (preference) {
      AppThemePreference.system => ThemeMode.system,
      AppThemePreference.light => ThemeMode.light,
      AppThemePreference.dark => ThemeMode.dark,
    };
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: viewModel,
      builder: (context, _) {
        return MaterialApp(
          title: 'RAM-Notes',
          debugShowCheckedModeBanner: false,
          theme: buildRamNotesTheme(Brightness.light),
          darkTheme: buildRamNotesTheme(Brightness.dark),
          themeMode: _resolveThemeMode(viewModel.state.themePreference),
          home: HomeScreen(viewModel: viewModel),
        );
      },
    );
  }
}

import 'dart:async';

import 'package:flutter/widgets.dart';

import 'app.dart';
import 'data/repositories/ram_notes_repository.dart';
import 'data/services/android_widget_bridge.dart';
import 'data/services/json_storage_service.dart';
import 'ui/features/home/view_models/ram_notes_view_model.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();

  final storage = JsonStorageService();
  final bridge = MethodChannelWidgetBridge(storage: storage);
  final repository = RamNotesRepository(
    storage: storage,
    widgetBridge: bridge,
  );
  final viewModel = RamNotesViewModel(
    repository: repository,
    widgetBridge: bridge,
  );
  unawaited(viewModel.initialize());

  runApp(RamNotesApp(viewModel: viewModel));
}

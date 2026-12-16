import 'dart:convert';
import 'dart:io';

import 'package:path_provider/path_provider.dart';

import '../../domain/models/app_state.dart';
import '../../domain/models/widget_snapshot.dart';

typedef DirectoryResolver = Future<Directory> Function();

abstract interface class NotesStorage {
  Future<bool> hasDatabaseFile();
  Future<RamNotesState?> readState(DateTime now);
  Future<void> writeState(RamNotesState state);
  Future<void> writeSnapshot(WidgetSnapshot snapshot);
  Future<List<WidgetPendingOp>> readPendingOps();
  Future<void> removePendingOpsByIds(Set<String> committedIds);
}

/// Atomic JSON & JSONL file storage inside the app support / Android filesDir directory.
class JsonStorageService implements NotesStorage {
  JsonStorageService({DirectoryResolver? directoryResolver})
      : _directoryResolver =
            directoryResolver ?? getApplicationSupportDirectory;

  static const String dbFileName = 'ram_notes_db.json';
  static const String snapshotFileName = 'widget_snapshot.json';
  static const String pendingOpsFileName = 'widget_pending_ops.jsonl';

  final DirectoryResolver _directoryResolver;
  Directory? _cachedDir;

  Future<Directory> resolveDirectory() async {
    if (_cachedDir != null) return _cachedDir!;
    final dir = await _directoryResolver();
    if (!await dir.exists()) {
      await dir.create(recursive: true);
    }
    _cachedDir = dir;
    return dir;
  }

  Future<File> _file(String name) async {
    final dir = await resolveDirectory();
    return File('${dir.path}${Platform.pathSeparator}$name');
  }

  @override
  Future<bool> hasDatabaseFile() async {
    final file = await _file(dbFileName);
    return file.exists();
  }

  @override
  Future<RamNotesState?> readState(DateTime now) async {
    final file = await _file(dbFileName);
    if (!await file.exists()) return null;
    try {
      final raw = await file.readAsString();
      if (raw.trim().isEmpty) return null;
      final decoded = jsonDecode(raw);
      if (decoded is Map<String, dynamic>) {
        return RamNotesState.fromJson(decoded, now);
      }
      return null;
    } on FormatException {
      return null;
    } on FileSystemException {
      return null;
    }
  }

  @override
  Future<void> writeState(RamNotesState state) async {
    final file = await _file(dbFileName);
    final payload = jsonEncode(state.toJson());
    await writeAtomicString(file, payload);
  }

  @override
  Future<void> writeSnapshot(WidgetSnapshot snapshot) async {
    final file = await _file(snapshotFileName);
    final payload = jsonEncode(snapshot.toJson());
    await writeAtomicString(file, payload);
  }

  @override
  Future<List<WidgetPendingOp>> readPendingOps() async {
    final file = await _file(pendingOpsFileName);
    if (!await file.exists()) return const <WidgetPendingOp>[];
    try {
      final raw = await file.readAsString();
      return parsePendingOpsJsonl(raw);
    } on FileSystemException {
      return const <WidgetPendingOp>[];
    }
  }

  @override
  Future<void> removePendingOpsByIds(Set<String> committedIds) async {
    if (committedIds.isEmpty) return;
    final file = await _file(pendingOpsFileName);
    if (!await file.exists()) return;
    final raw = await file.readAsString();
    final remainingLines = <String>[];
    for (final line in const LineSplitter().convert(raw)) {
      final trimmed = line.trim();
      if (trimmed.isEmpty) continue;
      try {
        final decoded = jsonDecode(trimmed);
        if (decoded is Map<String, dynamic>) {
          final id = decoded['id'] as String? ?? '';
          if (id.isNotEmpty && committedIds.contains(id)) {
            continue;
          }
        }
        remainingLines.add(trimmed);
      } on FormatException {
        // Drop unparseable lines during cleanup so the queue does not stall forever.
      }
    }
    final nextContent =
        remainingLines.isEmpty ? '' : '${remainingLines.join('\n')}\n';
    await writeAtomicString(file, nextContent);
  }

  static List<WidgetPendingOp> parsePendingOpsJsonl(String raw) {
    final ops = <WidgetPendingOp>[];
    for (final line in const LineSplitter().convert(raw)) {
      final trimmed = line.trim();
      if (trimmed.isEmpty) continue;
      try {
        final decoded = jsonDecode(trimmed);
        if (decoded is Map<String, dynamic>) {
          ops.add(WidgetPendingOp.fromJson(decoded));
        }
      } on FormatException {
        // Skip malformed partial lines gracefully.
      }
    }
    return ops;
  }

  /// Atomic write: write to temp file, flush to disk, then atomic rename.
  Future<void> writeAtomicString(File target, String content) async {
    final parent = target.parent;
    if (!await parent.exists()) {
      await parent.create(recursive: true);
    }
    final tempFile = File('${target.path}.tmp');
    final raf = await tempFile.open(mode: FileMode.write);
    try {
      await raf.writeString(content);
      await raf.flush();
    } finally {
      await raf.close();
    }
    await tempFile.rename(target.path);
  }
}

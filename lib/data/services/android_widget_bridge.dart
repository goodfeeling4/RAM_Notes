import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';

import '../../domain/models/widget_snapshot.dart';
import 'json_storage_service.dart';

class AndroidDiagnostics {
  const AndroidDiagnostics({
    required this.isAndroid,
    required this.manufacturer,
    required this.isIgnoringBatteryOptimizations,
    required this.hasWidgetPlaced,
  });

  const AndroidDiagnostics.nonAndroid()
      : isAndroid = false,
        manufacturer = '',
        isIgnoringBatteryOptimizations = true,
        hasWidgetPlaced = false;

  final bool isAndroid;
  final String manufacturer;
  final bool isIgnoringBatteryOptimizations;
  final bool hasWidgetPlaced;

  bool get isXiaomiOrHyperOs {
    final m = manufacturer.toLowerCase();
    return m.contains('xiaomi') || m.contains('redmi') || m.contains('poco');
  }
}

/// Abstracts native Android widget/overlay coordination; safe no-op on Linux/desktop.
abstract interface class WidgetPlatformBridge {
  bool get isAndroidPlatform;

  Future<List<WidgetPendingOp>> readPendingOps();

  Future<void> commitPendingOps(Set<String> committedIds);

  Future<void> writeSnapshotAndRefresh(WidgetSnapshot snapshot);

  Future<AndroidDiagnostics> getDiagnostics();

  Future<void> openBatterySettings();

  Future<void> openAutostartSettings();
}

class MethodChannelWidgetBridge implements WidgetPlatformBridge {
  MethodChannelWidgetBridge({
    required this._storage,
    MethodChannel? channel,
    this._isAndroidOverride,
  })  : _channel = channel ?? const MethodChannel(_channelName);

  static const String _channelName = 'com.ramnotes.ram_notes/widget';

  final NotesStorage _storage;
  final MethodChannel _channel;
  final bool? _isAndroidOverride;

  @override
  bool get isAndroidPlatform => _isAndroidOverride ?? Platform.isAndroid;

  @override
  Future<List<WidgetPendingOp>> readPendingOps() async {
    if (!isAndroidPlatform) {
      return _storage.readPendingOps();
    }
    try {
      final rawLines = await _channel.invokeListMethod<String>('readPendingOps');
      if (rawLines == null || rawLines.isEmpty) {
        return const <WidgetPendingOp>[];
      }
      return JsonStorageService.parsePendingOpsJsonl(rawLines.join('\n'));
    } on MissingPluginException {
      return _storage.readPendingOps();
    } on PlatformException {
      return _storage.readPendingOps();
    }
  }

  @override
  Future<void> commitPendingOps(Set<String> committedIds) async {
    if (committedIds.isEmpty) return;
    if (!isAndroidPlatform) {
      await _storage.removePendingOpsByIds(committedIds);
      return;
    }
    try {
      await _channel.invokeMethod<void>(
        'commitPendingOps',
        <String, dynamic>{'ids': committedIds.toList()},
      );
    } on MissingPluginException {
      await _storage.removePendingOpsByIds(committedIds);
    } on PlatformException {
      await _storage.removePendingOpsByIds(committedIds);
    }
  }

  @override
  Future<void> writeSnapshotAndRefresh(WidgetSnapshot snapshot) async {
    if (!isAndroidPlatform) {
      await _storage.writeSnapshot(snapshot);
      return;
    }
    final payload = jsonEncode(snapshot.toJson());
    try {
      await _channel.invokeMethod<void>(
        'writeSnapshotAndRefresh',
        <String, dynamic>{'snapshotJson': payload},
      );
    } on MissingPluginException {
      await _storage.writeSnapshot(snapshot);
    } on PlatformException {
      await _storage.writeSnapshot(snapshot);
    }
  }

  @override
  Future<AndroidDiagnostics> getDiagnostics() async {
    if (!isAndroidPlatform) {
      return const AndroidDiagnostics.nonAndroid();
    }
    try {
      final map = await _channel.invokeMapMethod<String, dynamic>(
        'getDiagnostics',
      );
      if (map == null) return const AndroidDiagnostics.nonAndroid();
      return AndroidDiagnostics(
        isAndroid: true,
        manufacturer: map['manufacturer'] as String? ?? '',
        isIgnoringBatteryOptimizations:
            map['isIgnoringBatteryOptimizations'] as bool? ?? false,
        hasWidgetPlaced: map['hasWidgetPlaced'] as bool? ?? false,
      );
    } on MissingPluginException {
      return const AndroidDiagnostics.nonAndroid();
    } on PlatformException {
      return const AndroidDiagnostics.nonAndroid();
    }
  }

  @override
  Future<void> openBatterySettings() async {
    if (!isAndroidPlatform) return;
    try {
      await _channel.invokeMethod<void>('openBatterySettings');
    } on MissingPluginException {
      // No-op in headless/test runs.
    }
  }

  @override
  Future<void> openAutostartSettings() async {
    if (!isAndroidPlatform) return;
    try {
      await _channel.invokeMethod<void>('openAutostartSettings');
    } on MissingPluginException {
      // No-op in headless/test runs.
    }
  }
}

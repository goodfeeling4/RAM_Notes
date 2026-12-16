package com.ramnotes.ram_notes

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {

    companion object {
        private const val WIDGET_CHANNEL = "com.ramnotes.ram_notes/widget"
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, WIDGET_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "readPendingOps" -> {
                        val lines = WidgetStateStore.readPendingOps(applicationContext)
                        result.success(lines)
                    }
                    "commitPendingOps" -> {
                        val rawIds = call.argument<List<String>>("ids").orEmpty()
                        WidgetStateStore.commitPendingOps(applicationContext, rawIds.toSet())
                        result.success(null)
                    }
                    "writeSnapshotAndRefresh" -> {
                        val snapshotJson = call.argument<String>("snapshotJson")
                        if (snapshotJson != null) {
                            WidgetStateStore.writeSnapshotFromFlutter(
                                applicationContext,
                                snapshotJson
                            )
                            RamNotesWidgetProvider.updateAllWidgets(applicationContext)
                        }
                        result.success(null)
                    }
                    "getDiagnostics" -> {
                        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                        val ignoringBattery =
                            pm?.isIgnoringBatteryOptimizations(packageName) ?: false
                        val appWidgetIds = AppWidgetManager.getInstance(applicationContext)
                            .getAppWidgetIds(
                                ComponentName(applicationContext, RamNotesWidgetProvider::class.java)
                            )
                        result.success(
                            mapOf(
                                "manufacturer" to Build.MANUFACTURER,
                                "isIgnoringBatteryOptimizations" to ignoringBattery,
                                "hasWidgetPlaced" to appWidgetIds.isNotEmpty()
                            )
                        )
                    }
                    "openBatterySettings" -> {
                        openBatteryOptimizationSettings()
                        result.success(null)
                    }
                    "openAutostartSettings" -> {
                        openAutostartOrAppInfo()
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            }
    }

    private fun openBatteryOptimizationSettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            appDetailsIntent()
        )
        startFirstResolvable(candidates)
    }

    private fun openAutostartOrAppInfo() {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            ),
            Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
            appDetailsIntent()
        )
        startFirstResolvable(candidates)
    }

    private fun appDetailsIntent(): Intent {
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        )
    }

    private fun startFirstResolvable(intents: List<Intent>) {
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                return
            }
        }
    }
}

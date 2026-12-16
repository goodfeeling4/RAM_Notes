package com.ramnotes.ram_notes

import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.widget.Button
import android.widget.TextView
import com.ramnotes.ram_notes.data.AppThemePreference

object OemSetupDialog {

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }

    fun show(
        context: Context,
        currentTheme: AppThemePreference,
        onThemeSelected: (AppThemePreference) -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_oem_setup, null)

        val themeSystem = view.findViewById<TextView>(R.id.theme_system)
        val themePaper = view.findViewById<TextView>(R.id.theme_paper)
        val themeInk = view.findViewById<TextView>(R.id.theme_ink)
        val diagnosticsText = view.findViewById<TextView>(R.id.oem_diagnostics_text)
        val batteryBtn = view.findViewById<Button>(R.id.btn_open_battery_settings)
        val autostartBtn = view.findViewById<Button>(R.id.btn_open_autostart_settings)

        fun styleChip(chip: TextView, selected: Boolean) {
            chip.setBackgroundResource(if (selected) R.drawable.bg_pill_accent else R.drawable.bg_pill_muted)
            chip.setTextColor(
                context.getColor(if (selected) R.color.accent else R.color.text_secondary)
            )
        }

        styleChip(themeSystem, currentTheme == AppThemePreference.system)
        styleChip(themePaper, currentTheme == AppThemePreference.light)
        styleChip(themeInk, currentTheme == AppThemePreference.dark)

        val ignoringBattery = isIgnoringBatteryOptimizations(context)
        val appWidgetIds = AppWidgetManager.getInstance(context.applicationContext)
            .getAppWidgetIds(ComponentName(context.applicationContext, RamNotesWidgetProvider::class.java))

        diagnosticsText.text = buildString {
            appendLine("Manufacturer: ${Build.MANUFACTURER}")
            appendLine("Battery Optimization: ${if (ignoringBattery) "Ignoring restrictions" else "Restricted"}")
            appendLine("Home Widget: ${if (appWidgetIds.isNotEmpty()) "Placed (${appWidgetIds.size})" else "Not placed yet"}")
            append("Tip: Add the Quick Note tile in Quick Settings for instant 1-line capture.")
        }

        batteryBtn.setOnClickListener { openBatteryOptimizationSettings(context) }
        autostartBtn.setOnClickListener { openAutostartOrAppInfo(context) }

        val dialog = AlertDialog.Builder(context)
            .setView(view)
            .setPositiveButton("Done", null)
            .create()

        themeSystem.setOnClickListener {
            dialog.dismiss()
            onThemeSelected(AppThemePreference.system)
        }
        themePaper.setOnClickListener {
            dialog.dismiss()
            onThemeSelected(AppThemePreference.light)
        }
        themeInk.setOnClickListener {
            dialog.dismiss()
            onThemeSelected(AppThemePreference.dark)
        }

        dialog.show()
    }

    private fun openBatteryOptimizationSettings(context: Context) {
        val candidates = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            appDetailsIntent(context)
        )
        startFirstResolvable(context, candidates)
    }

    private fun openAutostartOrAppInfo(context: Context) {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            ),
            Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
            appDetailsIntent(context)
        )
        startFirstResolvable(context, candidates)
    }

    private fun appDetailsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)
        )
    }

    private fun startFirstResolvable(context: Context, intents: List<Intent>) {
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                return
            }
        }
    }
}

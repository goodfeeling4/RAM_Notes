package com.ramnotes.ram_notes

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.view.View
import android.widget.RemoteViews
import com.ramnotes.ram_notes.data.RamNotesRepository

/**
 * Native Kotlin AppWidgetProvider for <50ms checkbox toggles and 1-tap Keep/Done actions.
 * Reads and writes directly via RamNotesRepository (hot_state.json + archive.db).
 */
class RamNotesWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val repo = RamNotesRepository.getInstance(context)
        when (intent.action) {
            ACTION_TOGGLE_NOW_STEP -> {
                val index = intent.getIntExtra(EXTRA_STEP_INDEX, -1)
                if (index >= 0) {
                    repo.toggleNowStepByIndex(index)
                }
            }
            ACTION_KEEP_PARKING -> {
                val itemId = intent.getStringExtra(EXTRA_ITEM_ID) ?: ""
                if (itemId.isNotEmpty()) {
                    repo.keepActiveItem(itemId)
                }
            }
            ACTION_DISMISS_PARKING -> {
                val itemId = intent.getStringExtra(EXTRA_ITEM_ID) ?: ""
                if (itemId.isNotEmpty()) {
                    repo.dismissActiveItem(itemId)
                }
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE_NOW_STEP = "com.ramnotes.ram_notes.ACTION_TOGGLE_NOW_STEP"
        const val ACTION_KEEP_PARKING = "com.ramnotes.ram_notes.ACTION_KEEP_PARKING"
        const val ACTION_DISMISS_PARKING = "com.ramnotes.ram_notes.ACTION_DISMISS_PARKING"

        const val EXTRA_STEP_INDEX = "extra_step_index"
        const val EXTRA_ITEM_ID = "extra_item_id"

        private val STEP_ROW_IDS = intArrayOf(R.id.step_row_0, R.id.step_row_1, R.id.step_row_2)
        private val STEP_ICON_IDS = intArrayOf(R.id.step_icon_0, R.id.step_icon_1, R.id.step_icon_2)
        private val STEP_TEXT_IDS = intArrayOf(R.id.step_text_0, R.id.step_text_1, R.id.step_text_2)

        private val PARKING_ROW_IDS = intArrayOf(
            R.id.parking_row_0, R.id.parking_row_1, R.id.parking_row_2, R.id.parking_row_3
        )
        private val PARKING_TEXT_IDS = intArrayOf(
            R.id.parking_text_0, R.id.parking_text_1, R.id.parking_text_2, R.id.parking_text_3
        )
        private val PARKING_KEEP_IDS = intArrayOf(
            R.id.parking_keep_0, R.id.parking_keep_1, R.id.parking_keep_2, R.id.parking_keep_3
        )
        private val PARKING_DONE_IDS = intArrayOf(
            R.id.parking_done_0, R.id.parking_done_1, R.id.parking_done_2, R.id.parking_done_3
        )

        fun updateAllWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, RamNotesWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) {
                for (id in ids) {
                    updateSingleWidget(context, manager, id)
                }
            }
        }

        private fun updateSingleWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_ram_notes)
            val state = RamNotesRepository.getInstance(context).loadAndSync()
            val nowMs = System.currentTimeMillis()

            views.setTextViewText(R.id.widget_count_badge, "${state.visibleFocusCardCount}/5")

            // Header & NOW title open MainActivity
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPending = PendingIntent.getActivity(
                context,
                100,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_header_tap, openAppPending)
            views.setOnClickPendingIntent(R.id.now_title_tap, openAppPending)

            // "+" button opens floating translucent QuickCaptureActivity directly
            val quickAddIntent = Intent(context, QuickCaptureActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val quickAddPending = PendingIntent.getActivity(
                context,
                101,
                quickAddIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btn_quick_add, quickAddPending)

            // Render NOW slot
            val nowCard = state.nowCard
            if (nowCard.isEmpty) {
                views.setTextViewText(R.id.now_title, "Tap to set 1 micro-goal")
                views.setTextColor(R.id.now_title, context.getColor(R.color.widget_text_secondary))
                views.setViewVisibility(R.id.now_runway_progress, View.GONE)
                views.setViewVisibility(R.id.now_resume_line, View.GONE)
                for (i in STEP_ROW_IDS.indices) {
                    views.setViewVisibility(STEP_ROW_IDS[i], View.GONE)
                }
            } else {
                val title = nowCard.title.ifBlank { "Tap to set 1 micro-goal" }
                views.setTextViewText(R.id.now_title, title)
                views.setTextColor(
                    R.id.now_title,
                    context.getColor(
                        if (nowCard.title.isBlank()) {
                            R.color.widget_text_secondary
                        } else {
                            R.color.widget_text_primary
                        }
                    )
                )

                val timer = nowCard.timer
                if (timer.hasStarted || timer.isRunning) {
                    val percent = (timer.progress(nowMs) * 100f).toInt().coerceIn(0, 100)
                    views.setProgressBar(R.id.now_runway_progress, 100, percent, false)
                    views.setViewVisibility(R.id.now_runway_progress, View.VISIBLE)
                } else {
                    views.setViewVisibility(R.id.now_runway_progress, View.GONE)
                }

                for (i in STEP_ROW_IDS.indices) {
                    if (i < nowCard.steps.size) {
                        val step = nowCard.steps[i]
                        views.setViewVisibility(STEP_ROW_IDS[i], View.VISIBLE)
                        views.setTextViewText(STEP_TEXT_IDS[i], step.text)
                        views.setImageViewResource(
                            STEP_ICON_IDS[i],
                            if (step.done) R.drawable.ic_check_on else R.drawable.ic_check_off
                        )
                        views.setTextColor(
                            STEP_TEXT_IDS[i],
                            context.getColor(
                                if (step.done) R.color.widget_text_secondary else R.color.widget_text_primary
                            )
                        )
                        views.setInt(
                            STEP_TEXT_IDS[i],
                            "setPaintFlags",
                            if (step.done) {
                                Paint.ANTI_ALIAS_FLAG or Paint.STRIKE_THRU_TEXT_FLAG
                            } else {
                                Paint.ANTI_ALIAS_FLAG
                            }
                        )

                        val toggleIntent = Intent(context, RamNotesWidgetProvider::class.java).apply {
                            action = ACTION_TOGGLE_NOW_STEP
                            component = ComponentName(context, RamNotesWidgetProvider::class.java)
                            putExtra(EXTRA_STEP_INDEX, i)
                        }
                        val togglePending = PendingIntent.getBroadcast(
                            context,
                            200 + i,
                            toggleIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        views.setOnClickPendingIntent(STEP_ROW_IDS[i], togglePending)
                    } else {
                        views.setViewVisibility(STEP_ROW_IDS[i], View.GONE)
                    }
                }

                val resumeLine = nowCard.formattedResumeLine
                if (resumeLine.isNotBlank()) {
                    views.setTextViewText(R.id.now_resume_line, resumeLine)
                    views.setViewVisibility(R.id.now_resume_line, View.VISIBLE)
                } else {
                    views.setViewVisibility(R.id.now_resume_line, View.GONE)
                }
            }

            // Render Parking Lot (max 4 items)
            val parking = state.visibleParkingLot
            views.setViewVisibility(R.id.parking_empty, if (parking.isEmpty()) View.VISIBLE else View.GONE)

            for (i in PARKING_ROW_IDS.indices) {
                if (i < parking.size) {
                    val item = parking[i]
                    val dimmed = item.isDimmed(nowMs)
                    views.setViewVisibility(PARKING_ROW_IDS[i], View.VISIBLE)
                    views.setTextViewText(PARKING_TEXT_IDS[i], item.text)
                    views.setTextColor(
                        PARKING_TEXT_IDS[i],
                        context.getColor(
                            if (dimmed) R.color.widget_text_dimmed else R.color.widget_text_primary
                        )
                    )

                    val keepIntent = Intent(context, RamNotesWidgetProvider::class.java).apply {
                        action = ACTION_KEEP_PARKING
                        component = ComponentName(context, RamNotesWidgetProvider::class.java)
                        putExtra(EXTRA_ITEM_ID, item.id)
                    }
                    val keepPending = PendingIntent.getBroadcast(
                        context,
                        300 + i,
                        keepIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    views.setOnClickPendingIntent(PARKING_KEEP_IDS[i], keepPending)

                    val doneIntent = Intent(context, RamNotesWidgetProvider::class.java).apply {
                        action = ACTION_DISMISS_PARKING
                        component = ComponentName(context, RamNotesWidgetProvider::class.java)
                        putExtra(EXTRA_ITEM_ID, item.id)
                    }
                    val donePending = PendingIntent.getBroadcast(
                        context,
                        400 + i,
                        doneIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    views.setOnClickPendingIntent(PARKING_DONE_IDS[i], donePending)
                } else {
                    views.setViewVisibility(PARKING_ROW_IDS[i], View.GONE)
                }
            }

            manager.updateAppWidget(appWidgetId, views)
        }
    }
}

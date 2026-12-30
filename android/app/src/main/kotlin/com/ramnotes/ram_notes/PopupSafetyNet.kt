package com.ramnotes.ram_notes

import android.animation.ObjectAnimator
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import java.lang.ref.WeakReference

/**
 * Shared safety-net guard for floating overlays and AlertDialogs:
 * - Unchanged popups dismiss smoothly when tapping outside or pressing Back.
 * - Popups with unsaved edits stay open on outside taps / Back, shake subtly,
 *   and remind the user to Save or Cancel explicitly.
 */
internal object PopupSafetyNet {

    private var lastToastMs: Long = 0L
    private var activeToastRef: WeakReference<Toast>? = null

    fun nudgeUnsavedView(
        context: Context,
        target: View,
        message: String = "Unsaved changes — tap Save or Cancel"
    ) {
        (target.getTag(R.id.tag_nudge_animator) as? ObjectAnimator)?.cancel()
        target.translationX = 0f
        val animator = ObjectAnimator.ofFloat(
            target,
            View.TRANSLATION_X,
            0f,
            -14f,
            14f,
            -10f,
            10f,
            -4f,
            4f,
            0f
        ).apply {
            duration = 260L
            start()
        }
        target.setTag(R.id.tag_nudge_animator, animator)

        val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }
        target.performHapticFeedback(haptic)

        val now = SystemClock.elapsedRealtime()
        if (now - lastToastMs >= 1400L) {
            lastToastMs = now
            activeToastRef?.get()?.cancel()
            val toast = Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT)
            activeToastRef = WeakReference(toast)
            toast.show()
        }
    }

    fun attachDirtyGuard(
        dialog: AlertDialog,
        isDirty: () -> Boolean,
        message: String = "Unsaved changes — tap Save or Cancel"
    ) {
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(false)

        val window = dialog.window ?: return
        window.addFlags(WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)

        val originalCallback = window.callback
        if (originalCallback != null) {
            window.callback = object : Window.Callback by originalCallback {
                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                    val decor = window.decorView
                    val isOutsideEvent = when (event.actionMasked) {
                        MotionEvent.ACTION_OUTSIDE -> true
                        MotionEvent.ACTION_DOWN -> {
                            val content = window.findViewById<View>(android.R.id.content)
                            if (content != null && content.width > 0 && content.height > 0) {
                                val loc = IntArray(2)
                                content.getLocationInWindow(loc)
                                event.x < loc[0] ||
                                    event.y < loc[1] ||
                                    event.x > loc[0] + content.width ||
                                    event.y > loc[1] + content.height
                            } else {
                                false
                            }
                        }
                        else -> false
                    }
                    if (isOutsideEvent) {
                        if (!decor.hasWindowFocus()) {
                            return originalCallback.dispatchTouchEvent(event)
                        }
                        if (isDirty()) {
                            nudgeUnsavedView(dialog.context, decor, message)
                        } else {
                            dialog.dismiss()
                        }
                        return true
                    }
                    return originalCallback.dispatchTouchEvent(event)
                }
            }
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP &&
                !event.isCanceled
            ) {
                if (isDirty()) {
                    nudgeUnsavedView(dialog.context, window.decorView, message)
                } else {
                    dialog.dismiss()
                }
                true
            } else {
                false
            }
        }
    }
}

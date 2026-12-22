package com.ramnotes.ram_notes

import android.app.Application
import com.ramnotes.ram_notes.data.LanSyncManager

/**
 * Registers process-wide unlock and Wi-Fi/hotspot callbacks once for [LanSyncManager].
 */
class RamNotesApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LanSyncManager.initConnectionGate(this)
    }
}

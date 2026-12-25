package com.aagna.os.os

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.aagna.os.ui.MainActivity
import com.aagna.os.ui.OverlayMascotService

/**
 * Pillar 2a (Aagna v4.0 Beast Mode) — 1-Tap Quick Settings Tile:
 * - Launches or wakes Aagna's floating Liquid Glass voice capsule from any screen / notification shade.
 * - Strictly Android 14/15 (API 34+) compliant: uses startActivityAndCollapse(PendingIntent) with
 *   FLAG_IMMUTABLE instead of the deprecated Intent overload that throws UnsupportedOperationException.
 */
class AagnaQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (!Settings.canDrawOverlays(this)) {
            openMainActivityCollapsed()
            return
        }
        val intent = Intent(this, OverlayMascotService::class.java).apply {
            action = OverlayMascotService.ACTION_WAKE_LISTEN
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
            openMainActivityCollapsed()
            return
        }
        qsTile?.let { tile ->
            tile.state = Tile.STATE_ACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "Listening"
            }
            tile.updateTile()
        }
    }

    private fun openMainActivityCollapsed() {
        val launch = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                401,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(launch)
        }
    }

    private fun refreshTile() {
        qsTile?.let { tile ->
            tile.state = if (Settings.canDrawOverlays(this)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            tile.label = "Aagna OS"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = if (Settings.canDrawOverlays(this)) "Tap to Speak" else "Setup"
            }
            tile.updateTile()
        }
    }
}

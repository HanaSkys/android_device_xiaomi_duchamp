/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: shows whether Game Space is on and opens the lobby. */
class GameSpaceTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = if (GameSpaceSettings.isEnabled(this)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = GameSpaceSettings.summary(this)
        tile.updateTile()
    }

    override fun onClick() {
        val intent = Intent(this, GameLobbyActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }
}

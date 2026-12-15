package com.joy.music

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

class MusicWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildViews(context, null, false))
        }
    }

    companion object {
        fun updateAll(context: Context, song: Song?, isPlaying: Boolean) {
            try {
                val mgr = AppWidgetManager.getInstance(context)
                val ids = mgr.getAppWidgetIds(ComponentName(context, MusicWidgetProvider::class.java))
                if (ids == null || ids.isEmpty()) return
                val views = buildViews(context, song, isPlaying)
                for (id in ids) {
                    mgr.updateAppWidget(id, views)
                }
            } catch (_: Exception) {
            }
        }

        private fun buildViews(context: Context, song: Song?, isPlaying: Boolean): RemoteViews {
            val rv = RemoteViews(context.packageName, R.layout.widget_music)
            if (song != null) {
                rv.setTextViewText(R.id.tvWidgetTitle, song.title)
                rv.setTextViewText(R.id.tvWidgetArtist, song.artist)
            } else {
                rv.setTextViewText(R.id.tvWidgetTitle, "♪ Music")
                rv.setTextViewText(R.id.tvWidgetArtist, "ট্যাপ করে গান চালান")
            }
            rv.setTextViewText(R.id.btnWidgetPlay, if (isPlaying) "⏸" else "▶")

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context, 10, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            rv.setOnClickPendingIntent(R.id.widgetTextWrap, openPi)

            rv.setOnClickPendingIntent(R.id.btnWidgetPrev, servicePi(context, MusicService.ACTION_PREV, 11))
            rv.setOnClickPendingIntent(R.id.btnWidgetPlay, servicePi(context, MusicService.ACTION_PLAY_PAUSE, 12))
            rv.setOnClickPendingIntent(R.id.btnWidgetNext, servicePi(context, MusicService.ACTION_NEXT, 13))
            return rv
        }

        private fun servicePi(context: Context, action: String, reqCode: Int): PendingIntent {
            val i = Intent(context, MusicService::class.java).apply { this.action = action }
            return PendingIntent.getForegroundService(
                context, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}

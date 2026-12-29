package com.spotifyre

// Home-screen app-control widget: shows the now-playing track (cover, title,
// artist) and prev / play-pause / next buttons wired straight to the native
// engine. Updates are pushed by NativeAudio whenever the track or play state
// changes (see NativeAudio.pushWidget), so it stays live even in the background.

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.widget.RemoteViews
import androidx.media3.common.util.UnstableApi

@UnstableApi
class ControlWidget : AppWidgetProvider() {

    // The system asks us to (re)draw — e.g. when the widget is first placed.
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        NativeAudio.refreshWidget(context.applicationContext)
    }

    // Button taps arrive here as our own broadcasts (same app / process).
    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_PREV -> NativeAudio.prev()
            ACTION_NEXT -> NativeAudio.next()
            ACTION_PLAYPAUSE -> NativeAudio.playPause()
        }
        // State changes are pushed by the engine; force a redraw for snappiness.
        NativeAudio.refreshWidget(context.applicationContext)
    }

    companion object {
        const val ACTION_PREV = "com.spotifyre.widget.PREV"
        const val ACTION_PLAYPAUSE = "com.spotifyre.widget.PLAYPAUSE"
        const val ACTION_NEXT = "com.spotifyre.widget.NEXT"

        private fun cmd(ctx: Context, action: String): PendingIntent {
            val i = Intent(ctx, ControlWidget::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                ctx, action.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun openApp(ctx: Context): PendingIntent {
            val i = Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(
                ctx, 0, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        // Render current state into every placed widget. Safe to call from any
        // thread. art may be null (shows the placeholder).
        fun render(ctx: Context, title: String, artist: String, playing: Boolean, art: Bitmap?) {
            val mgr = AppWidgetManager.getInstance(ctx) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, ControlWidget::class.java))
            if (ids == null || ids.isEmpty()) return
            val rv = RemoteViews(ctx.packageName, R.layout.widget_control)
            rv.setTextViewText(R.id.w_title, title.ifEmpty { "Potify" })
            rv.setTextViewText(R.id.w_artist, artist.ifEmpty { if (title.isEmpty()) "Not playing" else "" })
            rv.setImageViewResource(R.id.w_playpause,
                if (playing) R.drawable.ic_pause_24 else R.drawable.ic_play_24)
            if (art != null) rv.setImageViewBitmap(R.id.w_art, art)
            else rv.setImageViewResource(R.id.w_art, R.drawable.ic_playlist_24)
            // Tint the black source vectors white for the dark widget.
            for (id in intArrayOf(R.id.w_prev, R.id.w_playpause, R.id.w_next))
                rv.setInt(id, "setColorFilter", Color.WHITE)
            rv.setOnClickPendingIntent(R.id.w_prev, cmd(ctx, ACTION_PREV))
            rv.setOnClickPendingIntent(R.id.w_playpause, cmd(ctx, ACTION_PLAYPAUSE))
            rv.setOnClickPendingIntent(R.id.w_next, cmd(ctx, ACTION_NEXT))
            rv.setOnClickPendingIntent(R.id.w_art, openApp(ctx))
            rv.setOnClickPendingIntent(R.id.w_title, openApp(ctx))
            mgr.updateAppWidget(ids, rv)
        }
    }
}

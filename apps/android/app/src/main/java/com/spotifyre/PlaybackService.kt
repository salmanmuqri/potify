package com.spotifyre

// Foreground media-playback service. Without one, Android freezes the app's
// process a few seconds after it's backgrounded — ExoPlayer's buffer underruns
// ("the music cracks") and then playback dies. A MediaSessionService keeps the
// process foreground while audio plays and, for free, renders the system media
// notification + lockscreen transport controls, wired to our custom engine.

import android.content.Intent
import android.os.Bundle
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

private const val CMD_BACK15 = "com.spotifyre.SEEK_BACK_15"
private const val CMD_FWD15 = "com.spotifyre.SEEK_FWD_15"

@UnstableApi
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        // init() on the main thread (service callbacks are on main) builds the
        // ExoPlayer synchronously, so the player is available immediately.
        NativeAudio.init(this)
        NativeAudio.player?.let { buildSession(it) }
            ?: run { NativeAudio.onPlayerReady = { p -> buildSession(p) } }
    }

    private fun buildSession(player: Player) {
        if (session != null) return
        // The notification/lockscreen next/prev buttons call the Player's
        // seekToNext/Previous. Our engine navigates a custom context list, not an
        // ExoPlayer timeline, so forward those to NativeAudio and advertise the
        // commands (and always-available next/prev) so the buttons appear.
        val engineDriven = object : ForwardingPlayer(player) {
            override fun getAvailableCommands(): Player.Commands =
                super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()

            override fun isCommandAvailable(command: Int): Boolean = when (command) {
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
                else -> super.isCommandAvailable(command)
            }

            override fun hasNextMediaItem(): Boolean = true
            override fun hasPreviousMediaItem(): Boolean = true
            override fun seekToNext() { NativeAudio.next() }
            override fun seekToNextMediaItem() { NativeAudio.next() }
            override fun seekToPrevious() { NativeAudio.prev() }
            override fun seekToPreviousMediaItem() { NativeAudio.prev() }
        }

        // "Skip 15s" buttons for the notification + lockscreen / control center.
        // media3 renders these custom-layout buttons wherever custom media actions
        // are supported (standard system media controls, Android Auto, and most
        // notification shades). They run our own relative seek on the engine.
        val back15 = CommandButton.Builder()
            .setDisplayName("Back 15s")
            .setIconResId(R.drawable.ic_replay_15)
            .setSessionCommand(SessionCommand(CMD_BACK15, Bundle.EMPTY))
            .build()
        val fwd15 = CommandButton.Builder()
            .setDisplayName("Forward 15s")
            .setIconResId(R.drawable.ic_forward_15)
            .setSessionCommand(SessionCommand(CMD_FWD15, Bundle.EMPTY))
            .build()

        val callback = object : MediaSession.Callback {
            override fun onConnect(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val sessionCommands =
                    MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(CMD_BACK15, Bundle.EMPTY))
                        .add(SessionCommand(CMD_FWD15, Bundle.EMPTY))
                        .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(mediaSession)
                    .setAvailableSessionCommands(sessionCommands)
                    .build()
            }

            override fun onCustomCommand(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    CMD_BACK15 -> NativeAudio.seekBy(-15_000)
                    CMD_FWD15 -> NativeAudio.seekBy(15_000)
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }

        session = MediaSession.Builder(this, engineDriven)
            .setCallback(callback)
            .setCustomLayout(listOf(back15, fwd15))
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    // If the user swipes the app away while paused, stop the service; while
    // playing, media3 keeps it alive so audio continues.
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        session?.release()   // releases the session only; NativeAudio owns the player
        session = null
        super.onDestroy()
    }
}

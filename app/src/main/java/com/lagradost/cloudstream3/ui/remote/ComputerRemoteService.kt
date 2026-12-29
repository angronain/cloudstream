package com.lagradost.cloudstream3.ui.remote

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.desktopsync.ComputerRemote
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.AppContextUtils.getNameFull
import com.lagradost.cloudstream4.sync.RemoteAction
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The media controls in the notification, for what the computer plays. They steer [ComputerRemote], nothing plays on the
 * phone itself. Without a connection there is nothing to show, then it ends itself.
 */
@OptIn(UnstableApi::class)
class ComputerRemoteService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).setChannelId("computer_remote").setChannelName(R.string.computer_remote)
                .setNotificationId(NOTIFICATION).build().apply { setSmallIcon(R.drawable.ic_baseline_computer_24) }
        )
        val player = ComputerPlayer(this)
        val session = MediaSession.Builder(this, player)
            // The player for the phone itself has sessions of its own
            .setId("computer_remote")
            .setSessionActivity(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setMediaButtonPreferences(
                listOf(
                    button(CommandButton.ICON_SKIP_BACK_10, Player.COMMAND_SEEK_BACK, R.string.computer_remote_back),
                    button(CommandButton.ICON_SKIP_FORWARD_10, Player.COMMAND_SEEK_FORWARD, R.string.computer_remote_forward),
                    button(CommandButton.ICON_NEXT, Player.COMMAND_SEEK_TO_NEXT, R.string.next_episode),
                )
            )
            .build()
        this.session = session
        addSession(session)
        lifecycleScope.launch {
            ComputerRemote.shown.collect { shown ->
                if (shown?.state == null) stopSelf() else player.refresh()
            }
        }
    }

    private fun button(icon: Int, command: Int, name: Int) =
        CommandButton.Builder(icon).setPlayerCommand(command).setDisplayName(getString(name)).build()

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // The connection does not outlive the app, so there is nothing to start again for
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        ComputerRemote.close()
        stopSelf()
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    /** What the system sees as a player */
    private class ComputerPlayer(private val context: Context) : SimpleBasePlayer(context.mainLooper) {
        fun refresh() = invalidateState()

        override fun getState(): State {
            val shown = ComputerRemote.shown.value
            val state = shown?.state?.takeIf { it.isOpen }
            // Without a playlist nothing plays, and there is no notification
            if (shown == null || state == null) return State.Builder().setAvailableCommands(Player.Commands.EMPTY).setPlaybackState(STATE_IDLE).build()
            val title = state.title?.name.orEmpty()
            val seekable = state.lengthMs > 0
            val commands = Player.Commands.Builder().addAll(
                COMMAND_PLAY_PAUSE, COMMAND_GET_TIMELINE, COMMAND_GET_CURRENT_MEDIA_ITEM, COMMAND_GET_METADATA, COMMAND_GET_DEVICE_VOLUME,
                COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS, COMMAND_RELEASE,
            ).addIf(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, seekable).addIf(COMMAND_SEEK_BACK, seekable).addIf(COMMAND_SEEK_FORWARD, seekable)
                .addIf(COMMAND_SEEK_TO_NEXT, state.hasNext).build()
            val metadata = MediaMetadata.Builder().setTitle(title)
                .setArtist(state.episode?.let { context.getNameFull(it.name, it.episode, it.season) }?.ifBlank { null } ?: shown.name)
                .setArtworkUri((state.picture ?: state.title?.poster)?.toUri())
                .build()
            val item = MediaItemData.Builder(listOf(title, state.episode))
                .setMediaItem(MediaItem.Builder().setMediaId(title).setMediaMetadata(metadata).build()).setMediaMetadata(metadata)
                .setDurationUs(if (seekable) state.lengthMs * 1_000 else C.TIME_UNSET).setIsSeekable(seekable).build()
            val position = shown.positionMs()
            return State.Builder().setAvailableCommands(commands).setPlaylist(listOf(item))
                .setPlaybackState(if (state.buffering || !shown.isConnected) STATE_BUFFERING else STATE_READY)
                .setPlayWhenReady(state.playing, PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
                .setContentPositionMs(
                    if (state.playing && !state.buffering && shown.isConnected) PositionSupplier.getExtrapolating(position, 1f) else PositionSupplier.getConstant(position)
                )
                .setSeekBackIncrementMs(JUMP_MS).setSeekForwardIncrementMs(JUMP_MS)
                .setDeviceInfo(DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).setMaxVolume(state.maxVolume / VOLUME_STEP).build())
                .setDeviceVolume((state.volume / VOLUME_STEP.toFloat()).roundToInt().coerceAtMost(state.maxVolume / VOLUME_STEP))
                .build()
        }

        private fun act(action: RemoteAction, value: Long? = null): ListenableFuture<*> {
            ComputerRemote.act(action, value)
            return Futures.immediateVoidFuture()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean) = act(if (playWhenReady) RemoteAction.Play else RemoteAction.Pause)

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> = when (seekCommand) {
            COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> act(RemoteAction.Next)
            COMMAND_SEEK_BACK -> act(RemoteAction.SeekBy, -JUMP_MS)
            COMMAND_SEEK_FORWARD -> act(RemoteAction.SeekBy, JUMP_MS)
            else -> if (positionMs == C.TIME_UNSET) Futures.immediateVoidFuture() else act(RemoteAction.SeekTo, positionMs)
        }

        override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int) = act(RemoteAction.Volume, deviceVolume.toLong() * VOLUME_STEP)
        override fun handleIncreaseDeviceVolume(flags: Int) = volumeBy(VOLUME_STEP)
        override fun handleDecreaseDeviceVolume(flags: Int) = volumeBy(-VOLUME_STEP)

        private fun volumeBy(step: Int): ListenableFuture<*> {
            val now = ComputerRemote.shown.value?.state ?: return Futures.immediateVoidFuture()
            return act(RemoteAction.Volume, (now.volume + step).coerceIn(0, now.maxVolume).toLong())
        }

        override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()
    }

    companion object {
        private const val NOTIFICATION = 4_140
        private const val JUMP_MS = 10_000L

        /** One press of a volume button, in percent */
        private const val VOLUME_STEP = 5

        fun start(context: Context) {
            try {
                context.startService(Intent(context, ComputerRemoteService::class.java))
            } catch (e: IllegalStateException) {
                // The app was left just now. The page works without the notification.
                logError(e)
            }
        }
    }
}

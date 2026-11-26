package com.local.ttsreader.playback

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Bridges Media3 Player/MediaSession commands and metadata to [PlaybackController]. */
@OptIn(UnstableApi::class)
class TtsMediaPlayer(
    looper: Looper,
    private val controller: PlaybackController
) : SimpleBasePlayer(looper) {

    private val scope = CoroutineScope(SupervisorJob() + Handler(looper).asCoroutineDispatcher())

    init {
        scope.launch {
            controller.state.collect {
                invalidateState()
            }
        }
    }

    override fun getState(): State {
        val s = controller.state.value
        val commandsBuilder = Player.Commands.Builder()
            .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
            .add(Player.COMMAND_GET_TIMELINE)
            .add(Player.COMMAND_GET_METADATA)
            .add(Player.COMMAND_GET_AUDIO_ATTRIBUTES)

        if (s.documentId == null) {
            return State.Builder()
                .setAvailableCommands(commandsBuilder.build())
                .setPlaybackState(Player.STATE_IDLE)
                .setPlayWhenReady(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setAudioAttributes(SPEECH_AUDIO_ATTRIBUTES)
                .build()
        }

        val hasPrev = s.chapterIndex > 0 || s.sentenceIndex > 0
        val hasNext = (s.chapterIndex + 1 < s.totalChapters) ||
            (s.sentenceIndex + 1 < s.totalSentencesInChapter)

        commandsBuilder
            .add(Player.COMMAND_PLAY_PAUSE)
            .add(Player.COMMAND_PREPARE)
            .add(Player.COMMAND_STOP)
            .add(Player.COMMAND_SET_SPEED_AND_PITCH)
        if (hasPrev) {
            commandsBuilder
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        }
        if (hasNext) {
            commandsBuilder
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        }

        val title = s.documentTitle.ifBlank { "Nghe Đọc" }
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setArtist(s.currentSentenceText.ifBlank { s.chapterTitle })
            .setAlbumTitle(s.chapterTitle)
            .setSubtitle(s.chapterTitle)
            .build()

        val playlist = buildList {
            if (hasPrev) {
                add(buildItemData(uid = "prev_${s.documentId}", mediaId = "prev", metadata = MediaMetadata.EMPTY))
            }
            add(
                buildItemData(
                    uid = "curr_${s.documentId}_${s.chapterIndex}_${s.sentenceIndex}",
                    mediaId = "doc_${s.documentId}_${s.chapterIndex}_${s.sentenceIndex}",
                    metadata = metadata
                )
            )
            if (hasNext) {
                add(buildItemData(uid = "next_${s.documentId}", mediaId = "next", metadata = MediaMetadata.EMPTY))
            }
        }
        val currentIndex = if (hasPrev) 1 else 0

        return State.Builder()
            .setAvailableCommands(commandsBuilder.build())
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(s.isPlaying, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaylist(playlist)
            .setPlaylistMetadata(metadata)
            .setCurrentMediaItemIndex(currentIndex)
            .setContentPositionMs(0L)
            .setMaxSeekToPreviousPositionMs(3_000L)
            .setPlaybackParameters(PlaybackParameters(s.speed.coerceIn(0.5f, 3.0f)))
            .setAudioAttributes(SPEECH_AUDIO_ATTRIBUTES)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) controller.resume() else controller.pause()
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleStop(): ListenableFuture<*> {
        controller.pause()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        controller.setSpeed(playbackParameters.speed)
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> controller.nextSentence()
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> controller.previousSentence()
            Player.COMMAND_SEEK_TO_MEDIA_ITEM -> {
                val s = controller.state.value
                val currentIndex = if (s.chapterIndex > 0 || s.sentenceIndex > 0) 1 else 0
                if (mediaItemIndex > currentIndex) {
                    controller.nextSentence()
                } else if (mediaItemIndex < currentIndex) {
                    controller.previousSentence()
                }
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        scope.cancel()
        return Futures.immediateVoidFuture()
    }

    private fun buildItemData(uid: String, mediaId: String, metadata: MediaMetadata): MediaItemData {
        val mediaItem = MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(metadata)
            .build()
        return MediaItemData.Builder(uid)
            .setMediaItem(mediaItem)
            .setMediaMetadata(metadata)
            .setIsSeekable(false)
            .build()
    }

    private companion object {
        val SPEECH_AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()
    }
}

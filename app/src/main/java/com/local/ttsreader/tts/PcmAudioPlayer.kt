package com.local.ttsreader.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicBoolean

interface PcmAudioPlayer {
    fun play(
        samples: FloatArray,
        sampleRate: Int = 24_000,
        onStart: () -> Unit = {},
        isCancelled: () -> Boolean = { false }
    )
    fun stop()
    fun release()
}

class AndroidAudioTrackPlayer : PcmAudioPlayer {

    private val trackLock = Any()
    private val stopRequested = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var currentSampleRate: Int = 0

    override fun play(
        samples: FloatArray,
        sampleRate: Int,
        onStart: () -> Unit,
        isCancelled: () -> Boolean
    ) {
        if (samples.isEmpty() || released.get() || isCancelled()) return

        val track = synchronized(trackLock) {
            if (released.get() || isCancelled()) return
            stopRequested.set(false)
            val ensured = ensureTrackLocked(sampleRate)
            if (stopRequested.get() || released.get() || isCancelled()) return
            if (ensured.playState != AudioTrack.PLAYSTATE_PLAYING) {
                ensured.play()
            }
            ensured
        }
        if (stopRequested.get() || released.get() || isCancelled()) return
        onStart()

        val writeChunk = maxOf(1024, sampleRate / 10)
        var offset = 0
        while (offset < samples.size && !stopRequested.get() && !released.get() && !isCancelled()) {
            val count = minOf(writeChunk, samples.size - offset)
            val written = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            offset += written
        }
    }

    override fun stop() {
        stopRequested.set(true)
        synchronized(trackLock) {
            val track = audioTrack ?: return
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
            }
        }
    }

    override fun release() {
        released.set(true)
        stop()
        synchronized(trackLock) {
            runCatching { audioTrack?.release() }
            audioTrack = null
            currentSampleRate = 0
        }
    }

    private fun ensureTrackLocked(sampleRate: Int): AudioTrack {
        val existing = audioTrack
        if (existing != null && currentSampleRate == sampleRate &&
            existing.state == AudioTrack.STATE_INITIALIZED
        ) {
            return existing
        }
        runCatching { existing?.release() }

        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        ).coerceAtLeast((sampleRate / 10) * 4)
        val bufferBytes = maxOf(minBuf, (sampleRate * 2 / 5) * 4)

        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack = created
        currentSampleRate = sampleRate
        return created
    }
}

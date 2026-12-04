package com.local.ttsreader.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean

interface PcmAudioPlayer {
    fun play(
        samples: FloatArray,
        sampleRate: Int = 24_000,
        onStart: () -> Unit = {},
        isCancelled: () -> Boolean = { false }
    )
    fun setKeepAlive(active: Boolean, sampleRate: Int = 24_000) {}
    fun stop()
    fun release()
}

class AndroidAudioTrackPlayer : PcmAudioPlayer {

    private val trackLock = Any()
    private val keepAliveLock = Any()
    private val stopRequested = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val keepAliveActive = AtomicBoolean(false)
    private val inPlay = AtomicBoolean(false)

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var currentSampleRate: Int = 0

    @Volatile
    private var keepAliveSampleRate: Int = 24_000

    private var keepAliveThread: Thread? = null

    override fun setKeepAlive(active: Boolean, sampleRate: Int) {
        if (!active || released.get()) {
            stopKeepAlive()
            return
        }
        keepAliveSampleRate = sampleRate
        stopRequested.set(false)
        if (!keepAliveActive.compareAndSet(false, true)) return
        synchronized(keepAliveLock) {
            if (!keepAliveActive.get() || released.get()) return
            keepAliveThread?.interrupt()
            val t = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                var silenceRate = keepAliveSampleRate
                var silence = FloatArray((silenceRate / 5).coerceAtLeast(1024))
                while (keepAliveActive.get() && !released.get() && !stopRequested.get()) {
                    if (!inPlay.get()) {
                        val rate = keepAliveSampleRate
                        if (rate != silenceRate) {
                            silenceRate = rate
                            silence = FloatArray((rate / 5).coerceAtLeast(1024))
                        }
                        runCatching {
                            synchronized(trackLock) {
                                if (!inPlay.get() && keepAliveActive.get() && !released.get() && !stopRequested.get()) {
                                    val track = ensureTrackLocked(rate)
                                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                        track.play()
                                    }
                                    track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                                }
                            }
                        }
                    }
                    try {
                        Thread.sleep(150L)
                    } catch (_: InterruptedException) {
                        if (!keepAliveActive.get() || released.get() || stopRequested.get()) break
                    }
                }
            }, "tts-audio-keepalive").apply { isDaemon = true }
            keepAliveThread = t
            t.start()
        }
    }

    private fun stopKeepAlive() {
        keepAliveActive.set(false)
        synchronized(keepAliveLock) {
            keepAliveThread?.interrupt()
            keepAliveThread = null
        }
    }

    override fun play(
        samples: FloatArray,
        sampleRate: Int,
        onStart: () -> Unit,
        isCancelled: () -> Boolean
    ) {
        if (samples.isEmpty() || released.get() || isCancelled()) return

        inPlay.set(true)
        try {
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
        } finally {
            inPlay.set(false)
        }
    }

    override fun stop() {
        stopRequested.set(true)
        stopKeepAlive()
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

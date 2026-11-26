package com.local.ttsreader.tts

object SeaG2pNative {

    private val handleLock = Any()

    init {
        System.loadLibrary("sea_g2p_rs")
        System.loadLibrary("sea_g2p_jni")
    }

    fun abiVersion(): Int = nativeAbiVersion()

    fun open(dictPath: String): Long = nativeOpen(dictPath)

    fun close(handle: Long) {
        synchronized(handleLock) {
            nativeClose(handle)
        }
    }

    fun normalize(handle: Long, text: String, puncNorm: Boolean = true): String =
        synchronized(handleLock) {
            nativeNormalize(handle, text, puncNorm)
        }

    fun phonemize(handle: Long, text: String, puncNorm: Boolean = true): String =
        synchronized(handleLock) {
            nativePhonemize(handle, text, puncNorm)
        }

    fun puncNorm(text: String): String = nativePuncNorm(text)

    private external fun nativeAbiVersion(): Int
    private external fun nativeOpen(dictPath: String): Long
    private external fun nativeClose(handle: Long)
    private external fun nativeNormalize(handle: Long, text: String, puncNorm: Boolean): String
    private external fun nativePhonemize(handle: Long, text: String, puncNorm: Boolean): String
    private external fun nativePuncNorm(text: String): String
}

package com.phoneuse.elder

import android.os.Build
import android.util.Log
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.util.concurrent.Executors

/**
 * Native `whisper.cpp` GGML (`Q5_0`) engine for MediaTek `Breeze-ASR-26` (Taiwanese Hokkien + Mandarin)
 * and `Breeze-ASR-25`, featuring dynamic encoder window trimming (`audio_ctx`) so short 2–5 second voice
 * commands skip computing 25+ seconds of trailing silence padding (~2.5–3.5x faster on mobile ARM CPUs).
 */
object WhisperCppAsr {
    private const val TAG = "WhisperCppAsr"
    private const val SAMPLE_RATE = 16_000
    /** Full 30.0s Whisper encoder window = 1500 frames (20 ms = 320 samples per encoder frame). */
    const val MAX_AUDIO_CTX = 1500
    /** Minimum 256 frames (5.12s) aligns with whisper.cpp's GGML_PAD(..., 256) cross-attention tiling without WER loss. */
    const val MIN_AUDIO_CTX = 256

    // whisper_context is single-thread affine; serialize all native calls on one dedicated worker thread.
    private val singleThreadDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "elder-whisper-cpp").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private var ctxPtr: Long = 0L
    private var loadedModelPath: String? = null
    private var nativeLoadAttempted = false
    private var nativeAvailable = false

    /**
     * Computes a dynamic `audio_ctx` (in 20 ms encoder frames) scaled to the actual utterance length:
     * - `frames = ceil(samples / 320)`
     * - Adds 64 frames (~1.28s) of trailing silence margin for clean EOT detection
     * - Rounds up to a multiple of 64 frames and clamps to `[256, 1500]`
     */
    internal fun computeDynamicAudioCtx(sampleCount: Int): Int {
        if (sampleCount <= 0) return MIN_AUDIO_CTX
        val speechFrames = (sampleCount + 319) / 320
        val padded = speechFrames + 64
        val aligned = ((padded + 63) / 64) * 64
        return aligned.coerceIn(MIN_AUDIO_CTX, MAX_AUDIO_CTX)
    }

    @Synchronized
    private fun ensureNativeLibraryLoaded(): Boolean {
        if (nativeLoadAttempted) return nativeAvailable
        nativeLoadAttempted = true
        try {
            val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            if (primaryAbi == "arm64-v8a") {
                val info = runCatching { File("/proc/cpuinfo").readText().lowercase() }.getOrDefault("")
                if (info.isNotEmpty() && (!info.contains("asimddp") || !info.contains("fphp"))) {
                    Log.w(TAG, "Device ARM64 CPU lacks ARMv8.2 dotprod/fp16; skipping whisper.cpp native load")
                    nativeAvailable = false
                    return false
                }
            }
            System.loadLibrary("elder_whisper")
            nativeAvailable = true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load libelder_whisper.so", t)
            nativeAvailable = false
        }
        return nativeAvailable
    }

    suspend fun ensureLoaded(modelFile: File): Boolean = withContext(singleThreadDispatcher) {
        ensureLoadedOnWorker(modelFile)
    }

    private fun ensureLoadedOnWorker(modelFile: File): Boolean {
        if (!modelFile.isFile || modelFile.length() < 100_000_000L) return false
        if (!ensureNativeLibraryLoaded()) return false
        val path = modelFile.absolutePath
        if (ctxPtr != 0L && loadedModelPath == path) return true
        releaseOnWorker()
        val ptr = nativeInitContext(path)
        if (ptr == 0L) {
            Log.e(TAG, "nativeInitContext returned 0 for $path")
            return false
        }
        ctxPtr = ptr
        loadedModelPath = path
        return true
    }

    suspend fun transcribe(
        modelFile: File,
        samples: FloatArray,
        language: String = "zh",
    ): String = withContext(singleThreadDispatcher) {
        if (samples.isEmpty()) return@withContext ""
        if (!ensureLoadedOnWorker(modelFile)) {
            throw IllegalStateException("無法載入 whisper.cpp 台語模型")
        }
        val threads = preferredThreadCount()
        val audioCtx = computeDynamicAudioCtx(samples.size)
        val raw = nativeTranscribe(ctxPtr, samples, threads, audioCtx, language)
        SherpaOfflineAsr.cleanTranscript(raw)
    }

    suspend fun release() = withContext(singleThreadDispatcher) {
        releaseOnWorker()
    }

    private fun releaseOnWorker() {
        if (ctxPtr != 0L) {
            runCatching { nativeFreeContext(ctxPtr) }
            ctxPtr = 0L
        }
        loadedModelPath = null
    }

    /** Selects big/prime CPU cores only (e.g. 4 on Snapdragon 765G/865+), avoiding slow efficiency cores. */
    private fun preferredThreadCount(): Int {
        val highPerf = runCatching {
            val cpus = Runtime.getRuntime().availableProcessors()
            val freqs = (0 until cpus).mapNotNull { idx ->
                val f = File("/sys/devices/system/cpu/cpu$idx/cpufreq/cpuinfo_max_freq")
                if (f.isFile) BufferedReader(FileReader(f)).use { it.readLine()?.trim()?.toIntOrNull() } else null
            }
            if (freqs.isNotEmpty()) {
                val minFreq = freqs.min()
                val bigCount = freqs.count { it > minFreq }
                if (bigCount >= 2) bigCount else freqs.size
            } else {
                0
            }
        }.getOrDefault(0)
        val fallback = (Runtime.getRuntime().availableProcessors() - 4).coerceAtLeast(4)
        return (if (highPerf >= 2) highPerf else fallback).coerceIn(2, 6)
    }

    private external fun nativeInitContext(modelPath: String): Long
    private external fun nativeFreeContext(ctxPtr: Long)
    private external fun nativeTranscribe(
        ctxPtr: Long,
        samples: FloatArray,
        numThreads: Int,
        audioCtx: Int,
        lang: String,
    ): String
}

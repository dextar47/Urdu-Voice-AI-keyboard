package com.urduvoice.keyboard

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

sealed class AsrEvent {
    data class Commit(val text: String) : AsrEvent()
    data class Replace(val text: String) : AsrEvent()
    data class Partial(val text: String) : AsrEvent()
    data class Eou(val atSec: Float, val probability: Float) : AsrEvent()
}

sealed class ModelState {
    data object Idle : ModelState()
    data class Loading(val message: String) : ModelState()
    data class Ready(val languages: List<String>, val version: Int) : ModelState()
    data class Error(val message: String) : ModelState()
}

object TinyAsrEngine {
    private const val TAG = "TinyAsrEngine"
    private const val ASSET_ASR = "models/hi-mr-ur.tzf"
    private const val ASSET_VAD = "models/silero_vad.onnx"
    private const val FILE_ASR = "hi-mr-ur.tzf"
    private const val FILE_VAD = "silero_vad.onnx"

    // Dedicated single thread pinned to Android big CPU cores so all TinyASR calls
    // are strictly serialized and run at maximum speed.
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tinyasr-worker").apply {
            priority = Thread.MAX_PRIORITY - 1
        }
    }

    private val _state = MutableStateFlow<ModelState>(ModelState.Idle)
    val state: StateFlow<ModelState> = _state.asStateFlow()

    @Volatile
    private var modelsPtr: Long = 0L

    @Volatile
    private var activeSessionPtr: Long = 0L

    @Volatile
    private var loadingRequested: Boolean = false

    fun ensureLoaded(context: Context) {
        if (modelsPtr != 0L || loadingRequested) return
        loadingRequested = true
        val appContext = context.applicationContext
        _state.value = ModelState.Loading("Preparing Urdu model…")

        executor.execute {
            try {
                if (modelsPtr != 0L) return@execute

                val modelsDir = File(appContext.filesDir, "tinyasr_models")
                if (!modelsDir.exists()) modelsDir.mkdirs()

                val asrFile = File(modelsDir, FILE_ASR)
                val vadFile = File(modelsDir, FILE_VAD)

                if (!asrFile.exists() || asrFile.length() == 0L) {
                    _state.value = ModelState.Loading("Unpacking Urdu model (first time)…")
                    copyAsset(appContext, ASSET_ASR, asrFile)
                }
                if (!vadFile.exists() || vadFile.length() == 0L) {
                    copyAsset(appContext, ASSET_VAD, vadFile)
                }

                _state.value = ModelState.Loading("Loading Urdu model into memory…")
                val bigCores = TinyAsrNative.pinToBigCores()
                val threads = if (bigCores > 0) bigCores.coerceAtMost(4) else 2
                val ptr = TinyAsrNative.loadModels(asrFile.absolutePath, vadFile.absolutePath, threads)
                if (ptr == 0L) {
                    throw IllegalStateException("loadModels returned null pointer")
                }

                modelsPtr = ptr
                val langs = TinyAsrNative.getLanguages(ptr)
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val ver = TinyAsrNative.version()
                Log.i(TAG, "TinyASR v$ver loaded (threads=$threads, bigCores=$bigCores, langs=$langs)")
                _state.value = ModelState.Ready(langs, ver)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to load TinyASR", t)
                loadingRequested = false
                _state.value = ModelState.Error(t.message ?: "Failed to load TinyASR model")
            }
        }
    }

    fun startSession(
        lang: String = "ur",
        beam: Int = 4,
        lowCpu: Boolean = false,
        onStarted: (Boolean, String?) -> Unit,
    ) {
        executor.execute {
            val ptr = modelsPtr
            if (ptr == 0L) {
                onStarted(false, "Model not loaded yet")
                return@execute
            }
            if (activeSessionPtr != 0L) {
                TinyAsrNative.sessionFree(activeSessionPtr)
                activeSessionPtr = 0L
            }
            try {
                val sPtr = TinyAsrNative.sessionNew(ptr, lang, beam, lowCpu)
                activeSessionPtr = sPtr
                onStarted(sPtr != 0L, if (sPtr == 0L) "Failed to start session" else null)
            } catch (t: Throwable) {
                Log.e(TAG, "sessionNew failed", t)
                onStarted(false, t.message)
            }
        }
    }

    fun pushAudio(samples: FloatArray, length: Int, onEvents: (List<AsrEvent>) -> Unit) {
        if (length <= 0) return
        val copy = samples.copyOf(length)
        executor.execute {
            val sPtr = activeSessionPtr
            if (sPtr == 0L) return@execute
            try {
                val json = TinyAsrNative.sessionPush(sPtr, copy, copy.size)
                val events = parseEvents(json)
                if (events.isNotEmpty()) {
                    onEvents(events)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "sessionPush failed", t)
            }
        }
    }

    fun finishSession(onFinished: (List<AsrEvent>) -> Unit) {
        executor.execute {
            val sPtr = activeSessionPtr
            activeSessionPtr = 0L
            if (sPtr == 0L) {
                onFinished(emptyList())
                return@execute
            }
            try {
                val json = TinyAsrNative.sessionFinish(sPtr)
                val events = parseEvents(json)
                TinyAsrNative.sessionFree(sPtr)
                onFinished(events)
            } catch (t: Throwable) {
                Log.e(TAG, "sessionFinish failed", t)
                try {
                    TinyAsrNative.sessionFree(sPtr)
                } catch (_: Throwable) {
                }
                onFinished(emptyList())
            }
        }
    }

    fun cancelSession() {
        executor.execute {
            val sPtr = activeSessionPtr
            activeSessionPtr = 0L
            if (sPtr != 0L) {
                try {
                    TinyAsrNative.sessionFree(sPtr)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun copyAsset(context: Context, assetPath: String, outFile: File) {
        val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
        context.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
                out.flush()
            }
        }
        if (outFile.exists()) outFile.delete()
        if (!tmp.renameTo(outFile)) {
            throw IllegalStateException("Failed to rename ${tmp.name} to ${outFile.name}")
        }
    }

    private fun parseEvents(json: String): List<AsrEvent> {
        if (json.isBlank() || json == "[]") return emptyList()
        val arr = JSONArray(json)
        val result = ArrayList<AsrEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            when (obj.optString("type")) {
                "commit" -> {
                    val text = joinWords(obj.optJSONArray("words"))
                    if (text.isNotEmpty()) result.add(AsrEvent.Commit(text))
                }
                "replace" -> {
                    val text = joinWords(obj.optJSONArray("words"))
                    if (text.isNotEmpty()) result.add(AsrEvent.Replace(text))
                }
                "partial" -> {
                    val open = joinWords(obj.optJSONArray("open"))
                    val tail = joinWords(obj.optJSONArray("tail"))
                    val combined = buildString {
                        if (open.isNotEmpty()) append(open)
                        if (tail.isNotEmpty()) {
                            if (isNotEmpty()) append(' ')
                            append(tail)
                        }
                    }.trim()
                    result.add(AsrEvent.Partial(combined))
                }
                "eou" -> {
                    val at = obj.optDouble("at", 0.0).toFloat()
                    val p = obj.optDouble("p", 0.0).toFloat()
                    result.add(AsrEvent.Eou(at, p))
                }
            }
        }
        return result
    }

    private fun joinWords(words: JSONArray?): String {
        if (words == null || words.length() == 0) return ""
        val sb = StringBuilder()
        for (i in 0 until words.length()) {
            val w = words.getJSONObject(i)
            val text = w.optString("text", "")
            if (text.isEmpty()) continue
            val join = w.optBoolean("join", false)
            if (sb.isNotEmpty() && !join && !text.startsWith("\n")) {
                sb.append(' ')
            }
            sb.append(text)
        }
        return sb.toString().trim()
    }
}

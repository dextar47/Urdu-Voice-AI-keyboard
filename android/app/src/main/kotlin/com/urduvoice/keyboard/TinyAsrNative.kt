package com.urduvoice.keyboard

object TinyAsrNative {
    init {
        System.loadLibrary("tinyasr_jni")
    }

    external fun version(): Int
    external fun pinToBigCores(): Int
    external fun loadModels(asrPath: String, vadPath: String, threads: Int): Long
    external fun freeModels(modelsPtr: Long)
    external fun getLanguages(modelsPtr: Long): String
    external fun sessionNew(modelsPtr: Long, lang: String, beam: Int, lowCpu: Boolean): Long
    external fun sessionPush(sessionPtr: Long, pcm: FloatArray, len: Int): String
    external fun sessionFinish(sessionPtr: Long): String
    external fun sessionFree(sessionPtr: Long)
}

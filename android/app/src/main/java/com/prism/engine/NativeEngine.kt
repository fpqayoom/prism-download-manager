package com.prism.engine

import android.content.Context

/**
 * JNI bridge to `libprism_android.so`. Every function throws [RuntimeException] on failure.
 * Call from a background thread: [pause] and [checkpoint] block on disk I/O.
 */
object NativeEngine {
    init {
        System.loadLibrary("prism_android")
    }

    /** Must be called before [start]. Pass the application context. */
    @JvmStatic
    external fun init(context: Context)

    /** Takes `DownloadRequest` and optional `ResumeState` JSON; returns the job id. */
    @JvmStatic
    external fun start(requestJson: String, resumeJson: String?): String

    /** `{"snapshot": ..., "completed": ...|null, "error": ...|null}` */
    @JvmStatic
    external fun snapshot(id: String): String

    /** Stops the job and returns its `ResumeState` JSON, if it has one. */
    @JvmStatic
    external fun pause(id: String): String?

    /** Forgets the job. A running or paused job also loses its part file. */
    @JvmStatic
    external fun cancel(id: String)

    /** Fsyncs and returns a durable `ResumeState` JSON, if there is one. */
    @JvmStatic
    external fun checkpoint(id: String): String?
}

package com.prism.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.AtomicFile
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs downloads as a `dataSync` foreground service.
 *
 * Each download has a stable key and a record file holding its request and last `ResumeState`,
 * so it can be continued after a pause, a timeout or process death. Native job ids only live as
 * long as the process. All fields below the executor are confined to its thread.
 */
class DownloadService : Service() {
    /** What the UI shows for an unfinished download in this process. */
    data class Status(
        val state: String,
        val fileName: String?,
        val downloaded: Long,
        val total: Long?,
        val speed: Long,
        val error: String?,
    )

    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var wakeLock: PowerManager.WakeLock

    private val active = mutableMapOf<String, String>() // key -> native id
    private var latestStartId = 0
    private var ticks = 0
    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW),
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "prism:download")
            .apply { setReferenceCounted(false) }
        worker.scheduleWithFixedDelay({ guarded { poll() } }, 1, 1, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Required promptly after every startForegroundService call, whatever the action.
        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        worker.execute {
            latestStartId = startId
            guarded {
                when (intent?.action) {
                    ACTION_START -> startDownload(intent)
                    ACTION_PAUSE -> intent.getStringExtra(EXTRA_KEY)?.let { pause(it) }
                    ACTION_CANCEL -> intent.getStringExtra(EXTRA_KEY)?.let { cancel(it) }
                }
            }
            stopIfIdle()
        }
        return START_NOT_STICKY
    }

    /** Android 15+: the daily `dataSync` budget is used up; the service must stop within seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        // Stop anyway if disk I/O is slow: overrunning the deadline crashes the app.
        main.postDelayed({ finishService() }, TIMEOUT_GRACE_MS)
        worker.execute {
            stopping = true
            // Make every job durable first, then stop the transfers.
            active.forEach { (key, id) -> guarded { saveResume(key, NativeEngine.checkpoint(id)) } }
            active.forEach { (key, id) -> guarded { saveResume(key, NativeEngine.pause(id)) } }
            active.keys.forEach { markPaused(it) }
            active.clear()
            main.post { finishService() }
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        worker.execute {
            active.forEach { (key, id) -> guarded { saveResume(key, NativeEngine.pause(id)) } }
            active.keys.forEach { markPaused(it) }
            active.clear()
            if (wakeLock.isHeld) wakeLock.release()
        }
        worker.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startDownload(intent: Intent) {
        if (stopping) return
        val key = intent.getStringExtra(EXTRA_KEY) ?: UUID.randomUUID().toString()
        if (key in active) return

        val record = readRecord(key) ?: run {
            val url = intent.getStringExtra(EXTRA_URL) ?: return
            val dir = getExternalFilesDir(null) ?: error("external files directory unavailable")
            val destination = JSONObject().put("dir", dir.absolutePath)
            intent.getStringExtra(EXTRA_FILE_NAME)?.let { destination.put("file_name", it) }
            val request = JSONObject().put("url", url).put("destination", destination)
            JSONObject().put("request", request).also { writeRecord(key, it) }
        }

        statuses[key] = Status(
            state = "probing",
            fileName = record.optString("file_name").ifEmpty { null },
            downloaded = record.optLong("downloaded"),
            total = record.optLong("total").takeIf { it > 0 },
            speed = 0,
            error = null,
        )
        try {
            NativeEngine.init(applicationContext)
            val resume = record.optString("resume").ifEmpty { null }
            active[key] = NativeEngine.start(record.getJSONObject("request").toString(), resume)
        } catch (e: Exception) {
            statuses[key]?.let { statuses[key] = it.copy(state = "failed", error = e.message) }
            throw e
        }
        // Released when idle; the timeout only guards against a leak.
        wakeLock.acquire(WAKE_LOCK_LIMIT_MS)
    }

    private fun pause(key: String) {
        val id = active.remove(key) ?: return
        // Not followed by NativeEngine.cancel: that would delete the part file.
        saveResume(key, NativeEngine.pause(id))
        markPaused(key)
    }

    private fun markPaused(key: String) {
        statuses[key]?.let { statuses[key] = it.copy(state = "paused", speed = 0) }
    }

    private fun cancel(key: String) {
        val id = active.remove(key)
        if (id != null) {
            NativeEngine.cancel(id)
        } else {
            // Paused or failed earlier: remove the part file named by the resume state.
            val resume = readRecord(key)?.optString("resume").orEmpty()
            if (resume.isNotEmpty()) File(JSONObject(resume).getString("part_path")).delete()
        }
        recordFile(key).delete()
        statuses.remove(key)
    }

    private fun poll() {
        if (stopping || active.isEmpty()) return
        ticks++
        var downloaded = 0L
        var total = 0L
        var totalKnown = true

        for ((key, id) in active.toMap()) {
            val status = JSONObject(NativeEngine.snapshot(id))
            val snapshot = status.getJSONObject("snapshot")
            downloaded += snapshot.getLong("downloaded")
            if (snapshot.isNull("total")) totalKnown = false else total += snapshot.getLong("total")

            statuses[key] = Status(
                state = snapshot.getString("state"),
                fileName = if (snapshot.isNull("file_name")) null else snapshot.getString("file_name"),
                downloaded = snapshot.getLong("downloaded"),
                total = if (snapshot.isNull("total")) null else snapshot.getLong("total"),
                speed = snapshot.getLong("speed"),
                error = if (status.isNull("error")) null else status.get("error").toString(),
            )

            when {
                !status.isNull("completed") -> {
                    recordFile(key).delete()
                    statuses.remove(key)
                    release(key, id)
                }
                !status.isNull("error") -> {
                    Log.w(TAG, "download $key failed: ${status.get("error")}")
                    // The record stays, so the download can be retried.
                    saveResume(key, NativeEngine.checkpoint(id))
                    statuses[key]?.let { statuses[key] = it.copy(state = "failed", speed = 0) }
                    release(key, id)
                }
                ticks % CHECKPOINT_TICKS == 0 -> saveResume(key, NativeEngine.checkpoint(id))
            }
        }

        if (active.isEmpty()) {
            stopIfIdle()
        } else {
            val percent = if (totalKnown && total > 0) (downloaded * 100 / total).toInt() else -1
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification(percent))
        }
    }

    /** Only for finished jobs: frees the native entry. */
    private fun release(key: String, id: String) {
        NativeEngine.cancel(id)
        active.remove(key)
    }

    private fun stopIfIdle() {
        if (active.isNotEmpty() || stopping) return
        if (wakeLock.isHeld) wakeLock.release()
        // Does nothing if a newer command is still waiting in the queue.
        stopSelfResult(latestStartId)
    }

    private fun finishService() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun enterForeground(): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification(-1),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification(-1))
        }
        true
    } catch (e: IllegalStateException) {
        // Android 12+ refuses background starts, and 15+ an exhausted dataSync budget.
        Log.w(TAG, "cannot enter the foreground", e)
        false
    }

    private fun notification(percent: Int): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .build()

    private fun recordFile(key: String): File {
        require(key.matches(Regex("[A-Za-z0-9-]+"))) { "invalid download key" }
        return File(File(filesDir, "downloads").apply { mkdirs() }, "$key.json")
    }

    private fun readRecord(key: String): JSONObject? {
        val file = recordFile(key)
        if (!file.exists()) return null
        return JSONObject(AtomicFile(file).readFully().decodeToString())
    }

    private fun writeRecord(key: String, record: JSONObject) {
        val file = AtomicFile(recordFile(key))
        val out = file.startWrite()
        try {
            out.write(record.toString().encodeToByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private fun saveResume(key: String, resume: String?) {
        if (resume == null) return
        val record = readRecord(key) ?: return
        // Kept so the UI can describe the download after the process has gone.
        statuses[key]?.let {
            record.putOpt("file_name", it.fileName)
            record.put("downloaded", it.downloaded)
            record.putOpt("total", it.total)
        }
        writeRecord(key, record.put("resume", resume))
    }

    /** An uncaught exception would silently end the periodic task. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "download task failed", e)
        }
    }

    companion object {
        const val ACTION_START = "com.prism.engine.START"
        const val ACTION_PAUSE = "com.prism.engine.PAUSE"
        const val ACTION_CANCEL = "com.prism.engine.CANCEL"
        const val EXTRA_KEY = "key"
        const val EXTRA_URL = "url"
        const val EXTRA_FILE_NAME = "file_name"

        /** Keyed by download key; read by the UI on any thread. */
        val statuses = ConcurrentHashMap<String, Status>()

        private const val TAG = "PrismDownload"
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 1
        private const val CHECKPOINT_TICKS = 5
        private const val TIMEOUT_GRACE_MS = 3_000L
        private const val WAKE_LOCK_LIMIT_MS = 6 * 60 * 60 * 1000L

        /** For the UI: `send(context, ACTION_START) { putExtra(EXTRA_URL, url) }` */
        fun send(context: Context, action: String, extras: Intent.() -> Unit) {
            val intent = Intent(context, DownloadService::class.java).setAction(action).apply(extras)
            context.startForegroundService(intent)
        }
    }
}

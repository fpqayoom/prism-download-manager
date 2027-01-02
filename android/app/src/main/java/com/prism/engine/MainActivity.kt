
package com.prism.engine

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

/** Minimal launcher screen: takes a URL, hands it to [DownloadService] and lists the files. */
class MainActivity : Activity() {
    private val background = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var urlField: EditText
    private lateinit var downloadButton: Button
    private lateinit var resumeButton: Button
    private lateinit var statusView: TextView

    private var engineStatus = "Engine: starting…"

    private val refresh = object : Runnable {
        override fun run() {
            showStatus()
            main.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildLayout())
        initEngine()
        if (savedInstanceState == null && !notificationsAllowed()) requestNotifications()
    }

    override fun onStart() {
        super.onStart()
        main.post(refresh)
    }

    override fun onStop() {
        main.removeCallbacks(refresh)
        super.onStop()
    }

    override fun onDestroy() {
        background.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        showStatus()
    }

    private fun buildLayout(): ScrollView {
        urlField = EditText(this).apply {
            hint = "https://…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        downloadButton = Button(this).apply {
            text = "Download"
            isEnabled = false
            setOnClickListener { download() }
        }
        resumeButton = Button(this).apply {
            text = "Resume unfinished"
            isEnabled = false
            setOnClickListener { resumeUnfinished() }
        }
        statusView = TextView(this).apply { setTextIsSelectable(true) }

        val padding = (16 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            addView(urlField)
            addView(downloadButton)
            addView(resumeButton)
            addView(statusView)
        }
        return ScrollView(this).apply {
            addView(column)
            // Android 15 draws apps targeting SDK 35 behind the system bars.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setOnApplyWindowInsetsListener { view, insets ->
                    val bars = insets.getInsets(
                        WindowInsets.Type.systemBars() or
                            WindowInsets.Type.displayCutout() or
                            WindowInsets.Type.ime(),
                    )
                    view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                    WindowInsets.CONSUMED
                }
            }
        }
    }

    private fun initEngine() {
        val context = applicationContext
        background.execute {
            // Throwable: a missing or incompatible .so raises an Error, not an Exception.
            val failure = try {
                NativeEngine.init(context)
                null
            } catch (e: Throwable) {
                Log.e(TAG, "engine init failed", e)
                e
            }
            main.post {
                engineStatus = if (failure == null) "Engine: ready" else "Engine failed: $failure"
                downloadButton.isEnabled = failure == null
                resumeButton.isEnabled = failure == null
                showStatus()
            }
        }
    }

    private fun download() {
        val url = urlField.text.toString().trim()
        if (!url.matches(Regex("(?i)(https?|ftps?)://.+"))) {
            urlField.error = "Enter an http(s) or ftp(s) URL"
            return
        }
        DownloadService.send(this, DownloadService.ACTION_START) {
            putExtra(DownloadService.EXTRA_URL, url)
        }
        urlField.text.clear()
    }

    private fun resumeUnfinished() {
        // The service ignores keys that are already running.
        unfinishedKeys().forEach { key ->
            DownloadService.send(this, DownloadService.ACTION_START) {
                putExtra(DownloadService.EXTRA_KEY, key)
            }
        }
    }

    /** One record per download that has not completed; written by [DownloadService]. */
    private fun unfinishedKeys(): List<String> =
        File(filesDir, "downloads").listFiles().orEmpty()
            .filter { it.extension == "json" }
            .map { it.nameWithoutExtension }

    private fun showStatus() {
        val dir = getExternalFilesDir(null)
        val files = dir?.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
        statusView.text = buildString {
            appendLine(engineStatus)
            appendLine("Notifications: ${if (notificationsAllowed()) "allowed" else "off"}")
            appendLine("Unfinished downloads: ${unfinishedKeys().size}")
            appendLine("Folder: ${dir?.absolutePath ?: "unavailable"}")
            appendLine()
            files.forEach { file ->
                // Part files are preallocated, so their size says nothing about progress.
                if (file.name.endsWith(".prismpart")) {
                    appendLine("${file.name} (incomplete)")
                } else {
                    appendLine("${file.name} (${file.length()} bytes)")
                }
            }
        }
    }

    private fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    private companion object {
        const val TAG = "PrismMain"
        const val REQUEST_NOTIFICATIONS = 1
        const val REFRESH_MS = 1_000L
    }
}

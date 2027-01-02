package com.prism.engine

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.text.format.Formatter
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Executors

private object Palette {
    val background = Color.parseColor("#0B0F1A")
    val backgroundTop = Color.parseColor("#1B1F45")
    val sheet = Color.parseColor("#F2151B2B")
    val glass = Color.parseColor("#17FFFFFF")
    val glassEdge = Color.parseColor("#2EFFFFFF")
    val accent = Color.parseColor("#7C8CFF")
    val accentEnd = Color.parseColor("#A66BFF")
    val text = Color.parseColor("#F2F4FF")
    val muted = Color.parseColor("#9AA3BD")
    val good = Color.parseColor("#5FE3B0")
    val bad = Color.parseColor("#FF7A8A")
}

private data class Download(
    val key: String,
    val name: String,
    val url: String,
    val status: DownloadService.Status,
) {
    /** Refused as not being a file: retrying the same way cannot help. */
    val blocked = status.errorCode == DownloadService.ERROR_NEEDS_EXTRACTOR ||
        status.errorCode == DownloadService.ERROR_WEB_PAGE
}

private data class Finished(val name: String, val size: Long, val modified: Long)

private data class Model(val downloads: List<Download>, val finished: List<Finished>)

private enum class Tab(val title: String) { ACTIVE("Active"), COMPLETED("Completed"), ENGINE("Engine") }

/** The download manager screen. All transfers are run by [DownloadService]. */
class MainActivity : Activity() {
    private val background = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var badge: TextView
    private lateinit var urlField: EditText
    private lateinit var downloadButton: TextView
    private lateinit var resumeButton: TextView
    private val tabButtons = mutableMapOf<Tab, TextView>()
    private val pages = mutableMapOf<Tab, LinearLayout>()

    private lateinit var activeEmpty: TextView
    private lateinit var activeList: LinearLayout
    private lateinit var completedEmpty: TextView
    private lateinit var completedList: LinearLayout
    private lateinit var engineValue: TextView
    private lateinit var notificationValue: TextView
    private lateinit var notificationButton: TextView
    private lateinit var unfinishedValue: TextView
    private lateinit var folderValue: TextView

    private val activeCards = mutableMapOf<String, ActiveCard>()
    private val completedCards = mutableMapOf<String, CompletedCard>()
    private val records = mutableMapOf<String, JSONObject>() // background thread only

    private var tab = Tab.ACTIVE
    private var engineReady = false
    private var engineStatus = "Starting…"
    private var model = Model(emptyList(), emptyList())
    private var visible = false

    private val refresh = object : Runnable {
        override fun run() {
            loadModel()
            main.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(buildScreen())
        savedInstanceState?.let {
            urlField.setText(it.getString(STATE_URL))
            tab = Tab.entries[it.getInt(STATE_TAB)]
        }
        selectTab(tab)
        initEngine()
        if (savedInstanceState == null && !notificationsAllowed()) requestNotifications()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_URL, urlField.text.toString())
        outState.putInt(STATE_TAB, tab.ordinal)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        main.post(refresh)
    }

    override fun onStop() {
        visible = false
        main.removeCallbacks(refresh)
        super.onStop()
    }

    override fun onDestroy() {
        background.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        renderEngine()
    }

    // Layout

    /** Local stand-in for the androidx function of the same name; the app has no androidx. */
    @Suppress("DEPRECATION")
    private fun enableEdgeToEdge() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    @Suppress("DEPRECATION")
    private fun applyInsets(view: View) {
        view.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or
                        WindowInsets.Type.ime(),
                )
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                v.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom,
                )
            }
            insets
        }
    }

    private fun buildScreen(): View {
        badge = label("", 12f, Palette.text, bold = true).apply {
            background = rounded(Palette.accent, 12)
            setPadding(dp(9), dp(2), dp(9), dp(2))
            visibility = View.GONE
        }
        val appBar = row().apply {
            addView(label("Prism", 28f, Palette.text, bold = true))
            addView(badge, wrap().apply { marginStart = dp(10) })
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(button("⋮") { showSheet() }.apply {
                textSize = 22f
                contentDescription = "Settings"
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }

        urlField = EditText(this).apply {
            hint = "Paste a link to download"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            textSize = 15f
            setTextColor(Palette.text)
            setHintTextColor(Palette.muted)
            background = rounded(Palette.glass, 16, Palette.glassEdge)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        downloadButton = button("Download", primary = true) { download() }
        resumeButton = button("Resume unfinished") { resumeUnfinished() }
        val quickAdd = card().apply {
            val input = row().apply {
                addView(urlField, LinearLayout.LayoutParams(0, dp(48), 1f))
                addView(button("Paste") { paste() }, wrap(dp(48)).apply { marginStart = dp(8) })
            }
            addView(input)
            addView(downloadButton, fill(dp(48), top = 12))
            addView(resumeButton, fill(dp(44), top = 8))
        }

        val segments = row().apply {
            background = rounded(Palette.glass, 22, Palette.glassEdge)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            Tab.entries.forEach { item ->
                val view = button(item.title) { selectTab(item) }
                tabButtons[item] = view
                addView(view, LinearLayout.LayoutParams(0, dp(40), 1f))
            }
        }

        activeEmpty = emptyState("Nothing downloading")
        activeList = column()
        completedEmpty = emptyState("Finished files appear here")
        completedList = column()
        pages[Tab.ACTIVE] = column().apply {
            addView(activeEmpty)
            addView(activeList)
        }
        pages[Tab.COMPLETED] = column().apply {
            addView(completedEmpty)
            addView(completedList)
        }
        pages[Tab.ENGINE] = buildEnginePage()

        val content = column().apply {
            setPadding(dp(16), dp(8), dp(16), dp(24))
            addView(appBar)
            addView(quickAdd, fill(top = 12))
            addView(segments, fill(top = 16))
            pages.values.forEach { addView(it, fill()) }
        }
        return ScrollView(this).apply {
            isFillViewport = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Palette.backgroundTop, Palette.background, Palette.background),
            )
            // Keeps wide tablet screens readable.
            val width = if (resources.displayMetrics.widthPixels > dp(640)) dp(640) else MATCH
            addView(content, android.widget.FrameLayout.LayoutParams(width, MATCH, Gravity.CENTER_HORIZONTAL))
            applyInsets(this)
        }
    }

    private fun buildEnginePage(): LinearLayout {
        engineValue = label("", 15f, Palette.text)
        notificationValue = label("", 15f, Palette.text)
        notificationButton = button("Allow notifications") { requestOrOpenNotifications() }
        unfinishedValue = label("", 15f, Palette.text)
        folderValue = label("", 13f, Palette.text).apply { setTextIsSelectable(true) }

        fun section(title: String, vararg views: View) = card().apply {
            addView(label(title, 12f, Palette.muted, bold = true))
            views.forEach { addView(it, fill(top = 8)) }
        }
        return column().apply {
            addView(section("ENGINE", engineValue), fill(top = 12))
            addView(section("NOTIFICATIONS", notificationValue, notificationButton), fill(top = 12))
            addView(section("UNFINISHED DOWNLOADS", unfinishedValue), fill(top = 12))
            addView(section("STORAGE FOLDER", folderValue), fill(top = 12))
        }
    }

    private fun showSheet() {
        val dialog = Dialog(this)
        val sheet = column().apply {
            background = rounded(Palette.sheet, 28, Palette.glassEdge)
            setPadding(dp(16), dp(20), dp(16), dp(28))
            addView(label("Settings", 20f, Palette.text, bold = true))
            fun action(title: String, onClick: () -> Unit) {
                addView(button(title) {
                    dialog.dismiss()
                    onClick()
                }, fill(dp(48), top = 8))
            }
            action("Notification settings") { openNotificationSettings() }
            action("Engine diagnostics") { selectTab(Tab.ENGINE) }
            action("App info") {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null),
                    ),
                )
            }
        }
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(sheet)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(minOf(resources.displayMetrics.widthPixels, dp(640)), WindowManager.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun selectTab(selected: Tab) {
        tab = selected
        tabButtons.forEach { (item, view) ->
            view.background = ripple(if (item == selected) Palette.accent else Color.TRANSPARENT, 18)
        }
        pages.forEach { (item, view) -> view.visibility = if (item == selected) View.VISIBLE else View.GONE }
    }

    // Actions

    private fun initEngine() {
        val context = applicationContext
        setEngineReady(false)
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
                engineStatus = if (failure == null) "Ready" else "Failed: $failure"
                setEngineReady(failure == null)
                renderEngine()
            }
        }
    }

    private fun setEngineReady(ready: Boolean) {
        engineReady = ready
        listOf(downloadButton, resumeButton).forEach {
            it.isEnabled = ready
            it.alpha = if (ready) 1f else 0.4f
        }
    }

    private fun paste() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (text.isNullOrEmpty()) toast("Clipboard is empty") else urlField.setText(text)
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
        selectTab(Tab.ACTIVE)
    }

    private fun resumeUnfinished() {
        model.downloads
            .filter { (it.status.state == "paused" || it.status.state == "failed") && !it.blocked }
            .forEach { command(DownloadService.ACTION_START, it.key) }
    }

    private fun command(action: String, key: String) {
        DownloadService.send(this, action) { putExtra(DownloadService.EXTRA_KEY, key) }
    }

    private fun savePage(key: String) {
        DownloadService.send(this, DownloadService.ACTION_START) {
            putExtra(DownloadService.EXTRA_KEY, key)
            putExtra(DownloadService.EXTRA_ALLOW_HTML, true)
        }
    }

    /** Hands a page link to a browser, or to an extractor such as Seal through the share sheet. */
    private fun handOff(url: String, share: Boolean) {
        val intent = if (share) {
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
        } else {
            Intent(Intent.ACTION_VIEW, Uri.parse(url))
        }
        try {
            startActivity(Intent.createChooser(intent, if (share) "Share link" else "Open link"))
        } catch (e: ActivityNotFoundException) {
            toast("No app can take this link")
        }
    }

    private fun openFile(name: String, share: Boolean) {
        val uri = FilesProvider.uriFor(name)
        val type = FilesProvider.typeOf(name)
        val intent = if (share) {
            Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
        } else {
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
        }
        intent.clipData = ClipData.newRawUri(name, uri)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(if (share) Intent.createChooser(intent, name) else intent)
        } catch (e: ActivityNotFoundException) {
            toast("No app can open this file")
        }
    }

    private fun requestOrOpenNotifications() {
        // After repeated refusals Android shows no dialog, so fall back to settings.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            requestNotifications()
        } else {
            openNotificationSettings()
        }
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    private fun openNotificationSettings() {
        startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
        )
    }

    private fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    // State

    private fun loadModel() {
        if (background.isShutdown) return
        background.execute {
            val next = readModel()
            main.post {
                if (visible) {
                    model = next
                    render()
                }
            }
        }
    }

    private fun readModel(): Model {
        val files = File(filesDir, "downloads").listFiles().orEmpty().filter { it.extension == "json" }
        records.keys.retainAll(files.map { it.nameWithoutExtension }.toSet())
        val downloads = files.sortedBy { it.lastModified() }.mapNotNull { file ->
            val key = file.nameWithoutExtension
            // Read directly: AtomicFile's reader could disturb a write the service has under way.
            // A half-written record keeps its previous value until the next pass.
            runCatching { JSONObject(file.readText()) }.getOrNull()?.let { records[key] = it }
            val record = records[key] ?: return@mapNotNull null
            // No live status: either it failed, or the process ended while it was unfinished.
            val failure = record.textOrNull("error_code")
            val status = DownloadService.statuses[key] ?: DownloadService.Status(
                state = if (failure == null) "paused" else "failed",
                fileName = record.textOrNull("file_name"),
                downloaded = record.optLong("downloaded"),
                total = record.optLong("total").takeIf { it > 0 },
                speed = 0,
                error = record.textOrNull("error_message"),
                errorCode = failure,
                contentType = record.textOrNull("content_type"),
            )
            val url = record.optJSONObject("request")?.optString("url").orEmpty()
            val blocked = failure == DownloadService.ERROR_NEEDS_EXTRACTOR ||
                failure == DownloadService.ERROR_WEB_PAGE
            val name = if (blocked) url else status.fileName ?: Uri.parse(url).lastPathSegment ?: url
            Download(key, name, url, status)
        }
        val finished = getExternalFilesDir(null)?.listFiles().orEmpty()
            .filter { it.isFile && !it.name.endsWith(".prismpart") }
            .map { Finished(it.name, it.length(), it.lastModified()) }
            .sortedByDescending { it.modified }
        return Model(downloads, finished)
    }

    private fun render() {
        val running = model.downloads.count { it.status.state !in setOf("paused", "failed") }
        badge.text = running.toString()
        badge.visibility = if (running > 0) View.VISIBLE else View.GONE
        badge.contentDescription = "$running active downloads"

        sync(activeList, activeCards, model.downloads, { it.key }, { ActiveCard(it.key) }) { card, item ->
            card.bind(item)
        }
        sync(completedList, completedCards, model.finished, { it.name }, { CompletedCard(it.name) }) { card, item ->
            card.bind(item)
        }
        activeEmpty.visibility = if (model.downloads.isEmpty()) View.VISIBLE else View.GONE
        completedEmpty.visibility = if (model.finished.isEmpty()) View.VISIBLE else View.GONE
        renderEngine()
    }

    private fun renderEngine() {
        val allowed = notificationsAllowed()
        engineValue.text = engineStatus
        notificationValue.text = if (allowed) "Permission granted" else "Permission not granted"
        notificationValue.setTextColor(if (allowed) Palette.good else Palette.bad)
        notificationButton.visibility = if (allowed) View.GONE else View.VISIBLE
        unfinishedValue.text = model.downloads.size.toString()
        folderValue.text = getExternalFilesDir(null)?.absolutePath ?: "Unavailable"
    }

    /** Updates cards in place, so a refresh never swallows a tap. */
    private fun <T, C : Card> sync(
        list: LinearLayout,
        cards: MutableMap<String, C>,
        items: List<T>,
        id: (T) -> String,
        create: (T) -> C,
        bind: (C, T) -> Unit,
    ) {
        val wanted = items.map(id).toSet()
        cards.keys.filter { it !in wanted }.forEach { list.removeView(cards.remove(it)?.view) }
        items.forEachIndexed { index, item ->
            val card = cards.getOrPut(id(item)) { create(item) }
            if (list.getChildAt(index) !== card.view) {
                list.removeView(card.view)
                list.addView(card.view, index, fill(top = 12))
            }
            bind(card, item)
        }
    }

    private abstract inner class Card {
        val view = card()
        protected val title = label("", 16f, Palette.text, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        protected val detail = label("", 13f, Palette.muted).apply {
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    private inner class ActiveCard(private val key: String) : Card() {
        private val chip = label("", 12f, Palette.text, bold = true).apply {
            setPadding(dp(10), dp(3), dp(10), dp(3))
        }
        private val progress = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal)
            .apply {
                max = 1000
                progressTintList = ColorStateList.valueOf(Palette.accent)
                indeterminateTintList = ColorStateList.valueOf(Palette.accent)
                progressBackgroundTintList = ColorStateList.valueOf(Palette.glassEdge)
            }
        private var running = false
        private var url = ""
        private val toggle = button("Pause") {
            command(if (running) DownloadService.ACTION_PAUSE else DownloadService.ACTION_START, key)
        }
        private val remove = button("Cancel") { command(DownloadService.ACTION_CANCEL, key) }
        private val savePageButton = button("Save page anyway") { savePage(key) }
        private val linkRow = row().apply {
            addView(button("Open link") { handOff(url, false) }, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(
                button("Share to extractor") { handOff(url, true) },
                LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(8) },
            )
        }

        init {
            view.addView(title)
            view.addView(chip, wrap().apply { topMargin = dp(8) })
            view.addView(progress, fill(top = 8))
            view.addView(detail, fill(top = 4))
            view.addView(linkRow, fill(top = 12))
            view.addView(savePageButton, fill(dp(44), top = 8))
            view.addView(row().apply {
                addView(toggle, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
                addView(remove, LinearLayout.LayoutParams(0, dp(44), 1f))
            }, fill(top = 8))
        }

        fun bind(item: Download) {
            val status = item.status
            val failed = status.state == "failed"
            running = status.state != "paused" && !failed
            url = item.url
            title.text = item.name
            toggle.text = when (status.state) {
                "paused" -> "Resume"
                "failed" -> "Retry"
                else -> "Pause"
            }
            toggle.visibility = if (item.blocked) View.GONE else View.VISIBLE
            remove.text = if (failed) "Remove" else "Cancel"
            linkRow.visibility = if (item.blocked) View.VISIBLE else View.GONE
            savePageButton.visibility =
                if (status.errorCode == DownloadService.ERROR_WEB_PAGE) View.VISIBLE else View.GONE

            val state = when (status.errorCode) {
                DownloadService.ERROR_NEEDS_EXTRACTOR -> "Needs media extractor"
                DownloadService.ERROR_WEB_PAGE -> "Web page, not a file"
                else -> status.state.replaceFirstChar { it.uppercase() }
            }
            val speed = if (status.speed > 0) " · ${bytes(status.speed)}/s" else ""
            chip.text = state + speed
            chip.background = rounded(
                when (status.state) {
                    "failed" -> withAlpha(Palette.bad)
                    "paused" -> Palette.glass
                    else -> withAlpha(Palette.accent)
                },
                12,
            )
            val total = status.total?.takeIf { it > 0 }
            progress.visibility = if (failed) View.GONE else View.VISIBLE
            progress.isIndeterminate = total == null && running
            progress.progress = total?.let { (status.downloaded * 1000 / it).toInt() } ?: 0
            val size = total?.let { "${bytes(status.downloaded)} of ${bytes(it)}" } ?: bytes(status.downloaded)
            detail.text = listOfNotNull(
                size.takeIf { !failed },
                status.contentType?.let { "Content type: $it" },
                status.error,
            ).joinToString("\n")
            detail.setTextColor(if (failed) Palette.bad else Palette.muted)
        }
    }

    private inner class CompletedCard(private val name: String) : Card() {
        init {
            view.addView(title)
            view.addView(detail, fill(top = 4))
            view.addView(row().apply {
                addView(button("Open") { openFile(name, false) }, LinearLayout.LayoutParams(0, dp(44), 1f))
                addView(
                    button("Share") { openFile(name, true) },
                    LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(8) },
                )
            }, fill(top = 12))
            view.isClickable = true
            view.setOnClickListener { openFile(name, false) }
        }

        fun bind(item: Finished) {
            title.text = item.name
            detail.text = bytes(item.size)
        }
    }

    // Widgets

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun bytes(value: Long) = Formatter.formatShortFileSize(this, value)

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun withAlpha(color: Int) = (color and 0x00FFFFFF) or 0x55000000

    private fun rounded(color: Int, radius: Int, edge: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (edge != null) setStroke(dp(1), edge)
    }

    private fun ripple(color: Int, radius: Int) = RippleDrawable(
        ColorStateList.valueOf(Palette.glassEdge),
        rounded(color, radius),
        rounded(Color.WHITE, radius),
    )

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    private fun button(title: String, primary: Boolean = false, onClick: () -> Unit) =
        label(title, 14f, Palette.text, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(44)
            setPadding(dp(14), 0, dp(14), 0)
            background = if (primary) {
                val gradient = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Palette.accent, Palette.accentEnd),
                ).apply { cornerRadius = dp(16).toFloat() }
                RippleDrawable(ColorStateList.valueOf(Palette.glassEdge), gradient, null)
            } else {
                ripple(Palette.glass, 16)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun card() = column().apply {
        background = rounded(Palette.glass, 24, Palette.glassEdge)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun emptyState(message: String) = label(message, 14f, Palette.muted).apply {
        gravity = Gravity.CENTER
        setPadding(0, dp(48), 0, dp(48))
    }

    private fun fill(height: Int = ViewGroup.LayoutParams.WRAP_CONTENT, top: Int = 0) =
        LinearLayout.LayoutParams(MATCH, height).apply { topMargin = dp(top) }

    private fun wrap(height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, height)

    private companion object {
        const val TAG = "PrismMain"
        const val REQUEST_NOTIFICATIONS = 1
        const val REFRESH_MS = 1_000L
        const val STATE_URL = "url"
        const val STATE_TAB = "tab"
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    }
}

/** Read-only access to finished files in the app's external files directory. */
class FilesProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String = typeOf(uri.lastPathSegment.orEmpty())

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only")
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val file = resolve(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val values = columns.map { column ->
            when (column) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        return MatrixCursor(columns).apply { addRow(values) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    /** Only a file directly inside the downloads folder; anything else does not exist. */
    private fun resolve(uri: Uri): File {
        val root = context?.getExternalFilesDir(null)?.canonicalFile
        val name = uri.lastPathSegment
        if (root == null || name == null) throw FileNotFoundException(uri.toString())
        val file = File(root, name).canonicalFile
        if (file.parentFile != root || !file.isFile) throw FileNotFoundException(uri.toString())
        return file
    }

    companion object {
        private const val AUTHORITY = "com.prism.engine.files"

        fun uriFor(name: String): Uri =
            Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(name).build()

        fun typeOf(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
    }
}

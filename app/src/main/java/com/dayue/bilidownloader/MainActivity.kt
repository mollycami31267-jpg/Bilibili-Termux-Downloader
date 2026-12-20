package com.dayue.bilidownloader

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * B站下载器 — a lean GUI around yt-dlp (via youtubedl-android).
 *
 * Only download content you own or are authorized to save. This app has no
 * cookie extraction and no member/paywall/DRM bypass features; quality is
 * whatever yt-dlp can fetch without login.
 */
class MainActivity : Activity() {

    private val pink = Color.parseColor("#FB7299")
    private val executor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var engineReady = false
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var urlInput: EditText
    private lateinit var infoText: TextView
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private val qualityButtons = mutableListOf<RadioButton>()
    private lateinit var downloadButton: Button
    private lateinit var parseButton: Button
    private lateinit var cancelButton: Button
    private lateinit var updateButton: Button

    private val processId = "bili-download"

    companion object {
        // Bilibili's anti-bot returns HTTP 412 to yt-dlp's default
        // user-agent / missing Referer; a desktop-browser identity avoids it.
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        handleIntent(intent)
        initEngine()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleIntent(intent)
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        executor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(dp(16), dp(16), dp(16), dp(16))
        val bg = GradientDrawable()
        bg.setColor(Color.WHITE)
        bg.cornerRadius = dp(16).toFloat()
        layout.background = bg
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        params.bottomMargin = dp(14)
        layout.layoutParams = params
        return layout
    }

    private fun label(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 13f
        tv.setTextColor(Color.parseColor("#61666D"))
        tv.setPadding(0, 0, 0, dp(8))
        return tv
    }

    private fun pillButton(text: String, primary: Boolean): Button {
        val button = Button(this)
        button.text = text
        button.textSize = 15f
        button.isAllCaps = false
        val bg = GradientDrawable()
        bg.cornerRadius = dp(999).toFloat()
        bg.setColor(if (primary) pink else Color.parseColor("#F1F2F3"))
        button.background = bg
        button.setTextColor(if (primary) Color.WHITE else Color.parseColor("#18191C"))
        button.setPadding(dp(10), dp(12), dp(10), dp(12))
        return button
    }

    private fun row(vararg buttons: Button): LinearLayout {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.HORIZONTAL
        buttons.forEachIndexed { index, button ->
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (index > 0) params.leftMargin = dp(10)
            button.layoutParams = params
            layout.addView(button)
        }
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        params.topMargin = dp(12)
        layout.layoutParams = params
        return layout
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.parseColor("#F6F7F8"))

        // Header
        val header = LinearLayout(this)
        header.orientation = LinearLayout.VERTICAL
        header.setBackgroundColor(pink)
        header.setPadding(dp(16), dp(20), dp(16), dp(16))
        val title = TextView(this)
        title.text = "B站下载器"
        title.textSize = 22f
        title.typeface = Typeface.DEFAULT_BOLD
        title.setTextColor(Color.WHITE)
        val subtitle = TextView(this)
        subtitle.text = "粘贴链接，选画质，下载到 Movies/Bilibili"
        subtitle.textSize = 13f
        subtitle.setTextColor(Color.WHITE)
        subtitle.setPadding(0, dp(6), 0, 0)
        header.addView(title)
        header.addView(subtitle)
        root.addView(header)

        val scroll = ScrollView(this)
        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(16), dp(16), dp(16), dp(16))

        // Link card
        val linkCard = card()
        linkCard.addView(label("视频链接（支持 bilibili.com 和 b23.tv）"))
        urlInput = EditText(this)
        urlInput.hint = "https://www.bilibili.com/video/BV..."
        urlInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        urlInput.minLines = 2
        urlInput.gravity = Gravity.TOP
        urlInput.textSize = 15f
        val inputBg = GradientDrawable()
        inputBg.setColor(Color.WHITE)
        inputBg.cornerRadius = dp(12).toFloat()
        inputBg.setStroke(dp(1), Color.parseColor("#E3E5E7"))
        urlInput.background = inputBg
        urlInput.setPadding(dp(12), dp(12), dp(12), dp(12))
        linkCard.addView(urlInput)

        val pasteButton = pillButton("粘贴链接", primary = false)
        pasteButton.setOnClickListener { pasteFromClipboard() }
        parseButton = pillButton("解析视频", primary = false)
        parseButton.setOnClickListener { parseVideo() }
        linkCard.addView(row(pasteButton, parseButton))
        content.addView(linkCard)

        // Info card
        val infoCard = card()
        infoText = TextView(this)
        infoText.text = "解析后这里会显示标题、UP主和可用画质。"
        infoText.textSize = 14f
        infoText.setTextColor(Color.parseColor("#18191C"))
        infoText.setLineSpacing(0f, 1.4f)
        infoCard.addView(infoText)
        content.addView(infoCard)

        // Quality + download card
        val actionCard = card()
        actionCard.addView(label("画质上限"))
        // Two rows of two: four options in one horizontal row overflow on
        // ~360dp-wide phones and cut off the "只要音频" label.
        val options = listOf("1080p" to 1080, "720p" to 720, "480p" to 480, "只要音频" to 0)
        val qualityGrid = LinearLayout(this)
        qualityGrid.orientation = LinearLayout.VERTICAL
        options.chunked(2).forEach { rowOptions ->
            val qualityRow = LinearLayout(this)
            qualityRow.orientation = LinearLayout.HORIZONTAL
            rowOptions.forEach { (text, value) ->
                val radio = RadioButton(this)
                radio.text = text
                radio.id = View.generateViewId()
                radio.tag = value
                radio.textSize = 15f
                radio.setPadding(dp(2), dp(6), dp(6), dp(6))
                radio.setOnClickListener {
                    qualityButtons.forEach { it.isChecked = it === radio }
                }
                qualityButtons += radio
                qualityRow.addView(
                    radio,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
            qualityGrid.addView(qualityRow)
        }
        qualityButtons.firstOrNull()?.isChecked = true
        actionCard.addView(qualityGrid)

        downloadButton = pillButton("开始下载", primary = true)
        downloadButton.setOnClickListener { startDownload() }
        cancelButton = pillButton("取消", primary = false)
        cancelButton.isEnabled = false
        cancelButton.setOnClickListener { cancelDownload() }
        actionCard.addView(row(downloadButton, cancelButton))

        updateButton = pillButton("更新 yt-dlp 引擎", primary = false)
        updateButton.setOnClickListener { updateEngine() }
        actionCard.addView(row(updateButton))
        content.addView(actionCard)

        // Progress card
        val progressCard = card()
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progressBar.max = 100
        progressBar.progress = 0
        progressCard.addView(progressBar)
        statusText = TextView(this)
        statusText.text = "正在初始化下载引擎…"
        statusText.textSize = 13f
        statusText.setTextColor(Color.parseColor("#61666D"))
        statusText.setPadding(0, dp(10), 0, 0)
        statusText.setLineSpacing(0f, 1.4f)
        progressCard.addView(statusText)
        content.addView(progressCard)

        val hint = TextView(this)
        hint.text = "仅下载你自己投稿或已获授权保存的内容。未登录状态下可获得的画质可能受平台限制；" +
            "会员/付费内容请使用 B 站官方缓存。下载时请保持本 App 在前台，华为系统可能会杀后台。"
        hint.textSize = 12f
        hint.setTextColor(Color.parseColor("#9499A0"))
        hint.setLineSpacing(0f, 1.6f)
        content.addView(hint)

        scroll.addView(content)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        return root
    }

    // ------------------------------------------------------------- intents

    private fun handleIntent(intent: Intent) {
        val shared = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }
        val url = shared?.let { extractUrl(it) }
        if (!url.isNullOrEmpty()) {
            urlInput.setText(url)
            setStatus("已收到分享链接，选好画质点「开始下载」，或先解析看看。")
        }
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip: ClipData? = clipboard.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString()
        } else null
        val url = text?.let { extractUrl(it) }
        if (url.isNullOrEmpty()) {
            toast("剪贴板里没有 B 站链接")
        } else {
            urlInput.setText(url)
        }
    }

    // -------------------------------------------------------------- engine

    private fun initEngine() {
        executor.execute {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                engineReady = true
                val version = try {
                    YoutubeDL.getInstance().versionName(applicationContext)
                } catch (e: Exception) {
                    null
                }
                runOnUiThread {
                    setStatus(
                        if (version.isNullOrEmpty()) "引擎就绪，可以下载了。"
                        else "引擎就绪（yt-dlp $version），可以下载了。"
                    )
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("引擎初始化失败：${e.message}") }
            }
        }
    }

    private fun updateEngine() {
        if (!beginTask()) return
        setStatus("正在更新 yt-dlp…")
        executor.execute {
            try {
                val result = YoutubeDL.getInstance()
                    .updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
                val version = YoutubeDL.getInstance().versionName(applicationContext)
                runOnUiThread {
                    setStatus(
                        when (result) {
                            YoutubeDL.UpdateStatus.DONE -> "yt-dlp 已更新到 $version"
                            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp 已是最新版（$version）"
                            else -> "yt-dlp 更新完成（$version）"
                        }
                    )
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("更新失败：${e.message}") }
            } finally {
                endTask()
            }
        }
    }

    // --------------------------------------------------------- url resolve

    /**
     * Resolve b23.tv short links to the final bilibili.com URL before handing
     * anything to yt-dlp. A raw b23.tv link falls through to yt-dlp's generic
     * extractor, which Bilibili answers with HTTP 412. Tracking query params
     * (spm_id_from, vd_source, share_*, ...) are stripped; ?p= (multi-part
     * index) is kept. Runs on the executor thread; falls back to the
     * original URL on any failure.
     */
    private fun resolveUrl(url: String): String {
        val host = Uri.parse(url).host?.lowercase() ?: return url
        if (host != "b23.tv" && !host.endsWith(".b23.tv")) {
            return stripTrackingParams(url)
        }
        return try {
            var current = url
            repeat(5) {
                val connection = URL(current).openConnection() as HttpURLConnection
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.requestMethod = "GET"
                connection.setRequestProperty("User-Agent", BROWSER_UA)
                connection.setRequestProperty("Referer", "https://www.bilibili.com/")
                val code = connection.responseCode
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (code in 300..399 && !location.isNullOrEmpty()) {
                    current = URL(URL(current), location).toString()
                } else {
                    return stripTrackingParams(current)
                }
            }
            stripTrackingParams(current)
        } catch (e: Exception) {
            url
        }
    }

    private fun stripTrackingParams(url: String): String {
        val uri = Uri.parse(url)
        val page = uri.getQueryParameter("p")
        val clean = uri.buildUpon().clearQuery().fragment(null)
        if (!page.isNullOrEmpty()) clean.appendQueryParameter("p", page)
        return clean.build().toString()
    }

    /** Browser-like headers on every yt-dlp request to avoid HTTP 412. */
    private fun addBrowserHeaders(request: YoutubeDLRequest) {
        request.addOption("--user-agent", BROWSER_UA)
        request.addOption("--add-header", "Referer: https://www.bilibili.com/")
    }

    // --------------------------------------------------------------- parse

    private fun parseVideo() {
        val url = validUrlOrToast() ?: return
        if (!beginTask()) return
        setStatus("正在解析…")
        executor.execute {
            try {
                val resolved = resolveUrl(url)
                if (resolved != url) runOnUiThread { urlInput.setText(resolved) }
                val request = YoutubeDLRequest(resolved)
                request.addOption("--no-playlist")
                addBrowserHeaders(request)
                val info = YoutubeDL.getInstance().getInfo(request)
                val heights = info.formats
                    ?.filter { it.height > 0 && !it.vcodec.isNullOrEmpty() && it.vcodec != "none" }
                    ?.map { it.height }
                    ?.distinct()
                    ?.sortedDescending()
                    .orEmpty()
                val lines = mutableListOf<String>()
                lines += info.title ?: "未知标题"
                if (!info.uploader.isNullOrEmpty()) lines += "UP主：${info.uploader}"
                if (info.duration > 0) {
                    lines += "时长：${info.duration / 60}:${(info.duration % 60).toString().padStart(2, '0')}"
                }
                if (heights.isNotEmpty()) {
                    lines += "可用画质：" + heights.joinToString(" / ") { "${it}p" }
                }
                runOnUiThread {
                    infoText.text = lines.joinToString("\n")
                    setStatus("解析完成，选好画质点「开始下载」。")
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("解析失败：${shortError(e)}") }
            } finally {
                endTask()
            }
        }
    }

    // ------------------------------------------------------------ download

    private fun selectedQuality(): Int {
        val checked = qualityButtons.firstOrNull { it.isChecked }
        return (checked?.tag as? Int) ?: 1080
    }

    private fun startDownload() {
        val url = validUrlOrToast() ?: return
        if (!beginTask()) return
        val quality = selectedQuality()
        val outDir = downloadDir()
        val startedAt = System.currentTimeMillis()

        runOnUiThread {
            progressBar.progress = 0
            cancelButton.isEnabled = true
            setStatus("正在启动下载…")
        }
        acquireWakeLock()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        executor.execute {
            try {
                val resolved = resolveUrl(url)
                if (resolved != url) runOnUiThread { urlInput.setText(resolved) }
                val request = YoutubeDLRequest(resolved)
                request.addOption("--no-playlist")
                addBrowserHeaders(request)
                request.addOption("--continue")
                request.addOption("--no-mtime")
                if (quality == 0) {
                    request.addOption("-x")
                    request.addOption("--audio-format", "mp3")
                    request.addOption("--audio-quality", "0")
                } else {
                    val format = "bv*[height<=$quality][vcodec^=avc1]+ba/" +
                        "bv*[height<=$quality]+ba/b[height<=$quality]/b"
                    request.addOption("-f", format)
                    request.addOption("--merge-output-format", "mp4")
                    request.addOption("--embed-metadata")
                }
                request.addOption("-o", File(outDir, "%(title).100B [%(id)s].%(ext)s").absolutePath)

                YoutubeDL.getInstance().execute(request, processId) { progress, eta, line ->
                    val speed = Regex("""at\s+(\S+/s)""").find(line)?.groupValues?.get(1)
                    val bits = mutableListOf("${"%.1f".format(progress)}%")
                    if (speed != null) bits += "速度 $speed"
                    if (eta > 0) bits += "剩余 ${eta}秒"
                    runOnUiThread {
                        progressBar.progress = progress.toInt().coerceIn(0, 100)
                        setStatus(bits.joinToString(" · "))
                    }
                }

                val finished = newestDownload(outDir, startedAt)
                if (finished == null) {
                    runOnUiThread {
                        setStatus("下载结束，但没找到生成的文件，请到 App 文件目录检查：${outDir.absolutePath}")
                    }
                } else {
                    val published = publishToGallery(finished)
                    runOnUiThread {
                        progressBar.progress = 100
                        setStatus(
                            if (published != null) {
                                "下载完成，已保存到 $published\n文件：${finished.name}"
                            } else {
                                "下载完成，保存在 App 目录：${finished.absolutePath}"
                            }
                        )
                    }
                }
            } catch (e: YoutubeDL.CanceledException) {
                runOnUiThread { setStatus("已取消下载。") }
            } catch (e: Exception) {
                runOnUiThread { setStatus("下载失败：${shortError(e)}") }
            } finally {
                releaseWakeLock()
                runOnUiThread {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    cancelButton.isEnabled = false
                }
                endTask()
            }
        }
    }

    private fun cancelDownload() {
        executor.execute {
            try {
                YoutubeDL.getInstance().destroyProcessById(processId)
            } catch (e: Exception) {
                // Nothing to cancel; the download callback will settle state.
            }
        }
        setStatus("正在取消…")
    }

    // ------------------------------------------------------------- storage

    /** App-specific external Movies dir; yt-dlp writes here without permissions. */
    private fun downloadDir(): File {
        val base = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        val dir = File(base, "Bilibili")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun newestDownload(dir: File, startedAt: Long): File? {
        val mediaExt = setOf("mp4", "mkv", "webm", "mov", "mp3", "m4a", "aac", "opus")
        return dir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in mediaExt }
            ?.filter { it.lastModified() >= startedAt - 5_000 }
            ?.maxByOrNull { it.lastModified() }
    }

    /**
     * Publish the finished file to public Movies/Bilibili (or Music/Bilibili
     * for audio) so gallery/file-manager apps can see it.
     * Returns a human-readable location, or null if publishing failed
     * (the file then stays in the app directory).
     */
    private fun publishToGallery(file: File): String? {
        val isAudio = file.extension.lowercase() in setOf("mp3", "m4a", "aac", "opus")
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                publishViaMediaStore(file, isAudio)
            } else {
                publishLegacy(file, isAudio)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun publishViaMediaStore(file: File, isAudio: Boolean): String? {
        val collection = if (isAudio) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativePath = if (isAudio) {
            Environment.DIRECTORY_MUSIC + "/Bilibili"
        } else {
            Environment.DIRECTORY_MOVIES + "/Bilibili"
        }
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase())
            ?: if (isAudio) "audio/mpeg" else "video/mp4"

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri = contentResolver.insert(collection, values) ?: return null
        try {
            val out = contentResolver.openOutputStream(uri) ?: return null
            out.use { output ->
                FileInputStream(file).use { input -> input.copyTo(output) }
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            return null
        }
        file.delete()
        return "$relativePath/${file.name}"
    }

    private fun publishLegacy(file: File, isAudio: Boolean): String? {
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
            return null
        }
        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(
                if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            ),
            "Bilibili"
        )
        if (!publicDir.exists()) publicDir.mkdirs()
        val target = File(publicDir, file.name)
        file.copyTo(target, overwrite = true)
        file.delete()
        MediaScannerConnection.scanFile(this, arrayOf(target.absolutePath), null, null)
        return target.absolutePath
    }

    // -------------------------------------------------------------- helpers

    private fun beginTask(): Boolean {
        if (!engineReady) {
            toast("引擎还在初始化，稍等一下")
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            toast("已有任务在进行中")
            return false
        }
        runOnUiThread {
            downloadButton.isEnabled = false
            parseButton.isEnabled = false
            updateButton.isEnabled = false
        }
        return true
    }

    private fun endTask() {
        busy.set(false)
        runOnUiThread {
            downloadButton.isEnabled = true
            parseButton.isEnabled = true
            updateButton.isEnabled = true
        }
    }

    private fun validUrlOrToast(): String? {
        val raw = urlInput.text.toString()
        val url = extractUrl(raw)
        if (url.isNullOrEmpty()) {
            toast("链接无效，只支持 bilibili.com / b23.tv")
            return null
        }
        urlInput.setText(url)
        return url
    }

    private fun extractUrl(text: String): String? {
        val match = Regex("""https?://[^\s"'<>]+""").find(text) ?: return null
        val url = match.value.trimEnd(')', ']', '}', '。', '，')
        val host = Uri.parse(url).host?.lowercase() ?: return null
        val allowed = listOf("bilibili.com", "b23.tv")
        return if (allowed.any { host == it || host.endsWith(".$it") }) url else null
    }

    private fun shortError(e: Exception): String {
        val message = e.message?.trim().orEmpty()
        if (message.isEmpty()) return e.javaClass.simpleName
        // yt-dlp errors can be long; keep the most useful tail.
        val lines = message.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val errorLine = lines.lastOrNull { it.startsWith("ERROR") } ?: lines.last()
        return errorLine.take(300)
    }

    private fun setStatus(text: String) {
        statusText.text = text
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun acquireWakeLock() {
        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "BiliDownloader:download"
            ).apply { acquire(2 * 60 * 60 * 1000L) }
        } catch (e: Exception) {
            wakeLock = null
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            // Already released.
        }
        wakeLock = null
    }
}

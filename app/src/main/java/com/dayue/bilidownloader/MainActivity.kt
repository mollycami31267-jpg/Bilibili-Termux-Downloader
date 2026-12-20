package com.dayue.bilidownloader

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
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
import android.widget.ImageView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * B站下载器 — native Bilibili public-API downloader with yt-dlp fallback.
 *
 * Primary path (v1.2): api.bilibili.com view/playurl endpoints without any
 * login. yt-dlp fetching the video webpage is anti-bot blocked (HTTP 412)
 * on the user's network, so it is only a last-resort fallback now.
 *
 * Only download content you own or are authorized to save. No
 * member/paywall/DRM bypass: quality is whatever the API returns for the
 * current login state. Optional QR-code login uses the user's own Bilibili
 * account; the resulting cookies are stored only in this app's private
 * SharedPreferences on the device and are never logged or displayed.
 * Unauthenticated requests carry at most an anonymous buvid3 device id.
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
    private lateinit var loginStatusText: TextView
    private lateinit var loginButton: Button
    private lateinit var logoutButton: Button
    private val loginPolling = AtomicBoolean(false)
    @Volatile private var currentReferer: String = "https://www.bilibili.com/"

    private val processId = "bili-download"
    private val cancelRequested = AtomicBoolean(false)
    @Volatile private var activeConnection: HttpURLConnection? = null
    @Volatile private var activeProcess: Process? = null
    @Volatile private var anonCookie: String? = null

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

        // Login card: optional QR login for higher quality. Cookies stay in
        // app-private storage on this phone only.
        val loginCard = card()
        loginStatusText = TextView(this)
        loginStatusText.textSize = 14f
        loginStatusText.setTextColor(Color.parseColor("#18191C"))
        loginCard.addView(loginStatusText)
        val loginHint = TextView(this)
        loginHint.text = "扫码登录自己的 B 站账号后，未登录被限制的画质（如 720p/1080p）" +
            "通常就能拿到。登录信息只保存在这台手机的 App 私有空间里，不会上传到任何地方。"
        loginHint.textSize = 12f
        loginHint.setTextColor(Color.parseColor("#9499A0"))
        loginHint.setLineSpacing(0f, 1.5f)
        loginHint.setPadding(0, dp(6), 0, 0)
        loginCard.addView(loginHint)
        loginButton = pillButton("扫码登录 B 站", primary = false)
        loginButton.setOnClickListener { startQrLogin() }
        logoutButton = pillButton("退出登录", primary = false)
        logoutButton.setOnClickListener { logout() }
        loginCard.addView(row(loginButton, logoutButton))
        content.addView(loginCard)
        refreshLoginUi()

        // Quality + download card
        val actionCard = card()
        actionCard.addView(label("画质上限"))
        // Rows of 3 + 2: five options in one horizontal row would overflow
        // on ~360dp-wide phones and cut labels off.
        val options = listOf(
            "最高画质" to Int.MAX_VALUE, "1080p" to 1080, "720p" to 720,
            "480p" to 480, "只要音频" to 0
        )
        val qualityGrid = LinearLayout(this)
        qualityGrid.orientation = LinearLayout.VERTICAL
        options.chunked(3).forEach { rowOptions ->
            val qualityRow = LinearLayout(this)
            qualityRow.orientation = LinearLayout.HORIZONTAL
            rowOptions.forEach { (text, value) ->
                val radio = RadioButton(this)
                radio.text = text
                radio.id = View.generateViewId()
                radio.tag = value
                radio.textSize = 14f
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
        statusText.text = "就绪，粘贴链接后解析或直接下载。"
        statusText.textSize = 13f
        statusText.setTextColor(Color.parseColor("#61666D"))
        statusText.setPadding(0, dp(10), 0, 0)
        statusText.setLineSpacing(0f, 1.4f)
        progressCard.addView(statusText)
        content.addView(progressCard)

        val hint = TextView(this)
        hint.text = "仅下载你自己投稿或已获授权保存的内容。未登录状态下可获得的画质可能受平台限制" +
            "（常见上限 480p），扫码登录后通常可达 1080p；会员/付费内容请使用 B 站官方缓存。" +
            "下载时请保持本 App 在前台，华为系统可能会杀后台。"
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
        // Own thread: the API path does not need yt-dlp, so engine init
        // (slow first-run Python/FFmpeg extraction) must not block it.
        Thread {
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
                // API path still works without the yt-dlp/ffmpeg engine,
                // except DASH merging needs ffmpeg; report but don't block.
                runOnUiThread { setStatus("备用引擎初始化失败（API 下载仍可尝试）：${e.message}") }
            }
        }.start()
    }

    private fun updateEngine() {
        if (!engineReady) {
            toast("备用引擎还在初始化，稍等一下")
            return
        }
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


    // ------------------------------------------------------ QR-code login
    //
    // Optional login with the user's own Bilibili account via the web QR
    // flow. Cookies are kept only in app-private SharedPreferences, are
    // never logged/displayed, and logout wipes them. Unauthenticated use
    // keeps working exactly as before.

    private fun accountPrefs() = getSharedPreferences("bili_account", Context.MODE_PRIVATE)

    private fun storedLoginCookies(): String? =
        accountPrefs().getString("cookies", null)?.takeIf { it.isNotEmpty() }

    private fun isLoggedIn(): Boolean = storedLoginCookies() != null

    private fun refreshLoginUi() {
        val uname = accountPrefs().getString("uname", null)
        loginStatusText.text = when {
            !isLoggedIn() -> "未登录（画质可能被限制在 480p）"
            !uname.isNullOrEmpty() -> "已登录：$uname"
            else -> "已登录"
        }
        logoutButton.isEnabled = isLoggedIn()
        loginButton.text = if (isLoggedIn()) "重新扫码登录" else "扫码登录 B 站"
    }

    private fun logout() {
        accountPrefs().edit().clear().apply()
        refreshLoginUi()
        toast("已退出登录，本地登录信息已清除")
        setStatus("已退出登录。")
    }

    /** Login cookies (+ anonymous buvid3 when asked) as one Cookie header. */
    private fun combinedCookie(includeAnon: Boolean): String? {
        val parts = mutableListOf<String>()
        storedLoginCookies()?.let { parts += it }
        if (includeAnon && parts.none { it.contains("buvid3=") }) {
            parts += anonymousCookie()
        }
        return parts.joinToString("; ").takeIf { it.isNotEmpty() }
    }

    private fun startQrLogin() {
        if (!loginPolling.compareAndSet(false, true)) return
        setStatus("正在生成登录二维码…")
        Thread {
            try {
                val (code, body, _) = httpGetRaw(
                    "https://passport.bilibili.com/x/passport-login/web/qrcode/generate",
                    combinedCookie(includeAnon = true),
                    referer = "https://www.bilibili.com/"
                )
                val json = JSONObject(body)
                val data = json.optJSONObject("data")
                val qrUrl = data?.optString("url").orEmpty()
                val qrKey = data?.optString("qrcode_key").orEmpty()
                if (code != 200 || qrUrl.isEmpty() || qrKey.isEmpty()) {
                    throw ApiException("二维码生成失败（HTTP $code）")
                }
                val bitmap = makeQrBitmap(qrUrl, 640)
                runOnUiThread { showQrDialog(bitmap, qrKey) }
            } catch (e: Exception) {
                loginPolling.set(false)
                runOnUiThread { setStatus("生成登录二维码失败：${e.message}") }
            }
        }.start()
    }

    private fun makeQrBitmap(content: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bitmap
    }

    private fun showQrDialog(bitmap: Bitmap, qrKey: String) {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.gravity = Gravity.CENTER_HORIZONTAL
        layout.setPadding(dp(20), dp(16), dp(20), dp(8))
        val image = ImageView(this)
        image.setImageBitmap(bitmap)
        image.layoutParams = LinearLayout.LayoutParams(dp(240), dp(240))
        layout.addView(image)
        val tip = TextView(this)
        tip.text = "用 B 站 App 扫码并确认登录"
        tip.textSize = 14f
        tip.gravity = Gravity.CENTER
        tip.setPadding(0, dp(12), 0, 0)
        layout.addView(tip)
        val dialog = AlertDialog.Builder(this)
            .setTitle("扫码登录 B 站")
            .setView(layout)
            .setNegativeButton("取消") { _, _ -> loginPolling.set(false) }
            .setOnCancelListener { loginPolling.set(false) }
            .create()
        dialog.setOnDismissListener { loginPolling.set(false) }
        dialog.show()
        setStatus("等待扫码…")
        Thread { pollQrLogin(qrKey, dialog, tip) }.start()
    }

    private fun pollQrLogin(qrKey: String, dialog: AlertDialog, tip: TextView) {
        val deadline = System.currentTimeMillis() + 180_000
        try {
            while (loginPolling.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(2_000)
                if (!loginPolling.get()) return
                val (httpCode, body, setCookies) = try {
                    httpGetRaw(
                        "https://passport.bilibili.com/x/passport-login/web/qrcode/poll" +
                            "?qrcode_key=$qrKey",
                        combinedCookie(includeAnon = true),
                        referer = "https://www.bilibili.com/"
                    )
                } catch (e: Exception) {
                    continue
                }
                if (httpCode != 200) continue
                val data = try {
                    JSONObject(body).optJSONObject("data")
                } catch (e: Exception) {
                    null
                } ?: continue
                when (data.optInt("code", -1)) {
                    0 -> {
                        // Success: cookies arrive via Set-Cookie headers;
                        // some responses also embed them in data.url query.
                        val cookies = collectLoginCookies(setCookies, data.optString("url"))
                        if (cookies.isEmpty()) {
                            runOnUiThread {
                                dialog.dismiss()
                                setStatus("登录成功但没拿到登录信息，请重试扫码。")
                            }
                            return
                        }
                        accountPrefs().edit().putString("cookies", cookies).apply()
                        val uname = fetchUname()
                        if (!uname.isNullOrEmpty()) {
                            accountPrefs().edit().putString("uname", uname).apply()
                        }
                        runOnUiThread {
                            dialog.dismiss()
                            refreshLoginUi()
                            setStatus(
                                if (!uname.isNullOrEmpty()) "登录成功：$uname，现在可以下载更高画质了。"
                                else "登录成功，现在可以下载更高画质了。"
                            )
                        }
                        return
                    }
                    86090 -> runOnUiThread { tip.text = "已扫码，请在 B 站 App 里确认登录" }
                    86038 -> {
                        runOnUiThread {
                            dialog.dismiss()
                            setStatus("二维码已过期，请重新点「扫码登录 B 站」。")
                        }
                        return
                    }
                    // 86101 = not scanned yet; keep polling.
                }
            }
            if (loginPolling.get()) {
                runOnUiThread {
                    dialog.dismiss()
                    setStatus("扫码登录超时，请重试。")
                }
            }
        } finally {
            loginPolling.set(false)
        }
    }

    /**
     * Extract the session cookies we need from Set-Cookie headers, falling
     * back to query params in the poll success URL. Values are stored
     * privately and never shown.
     */
    private fun collectLoginCookies(setCookies: List<String>, successUrl: String): String {
        val wanted = listOf("SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5", "sid")
        val found = LinkedHashMap<String, String>()
        for (header in setCookies) {
            val pair = header.substringBefore(';').trim()
            val name = pair.substringBefore('=').trim()
            val value = pair.substringAfter('=', "").trim()
            if (name in wanted && value.isNotEmpty()) found[name] = value
        }
        if (found.isEmpty() && successUrl.isNotEmpty()) {
            val uri = Uri.parse(successUrl)
            for (name in wanted) {
                uri.getQueryParameter(name)?.takeIf { it.isNotEmpty() }
                    ?.let { found[name] = it }
            }
        }
        return found.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun fetchUname(): String? {
        return try {
            val (code, body) = httpGetText(
                "https://api.bilibili.com/x/web-interface/nav",
                combinedCookie(includeAnon = true)
            )
            if (code != 200) return null
            val data = JSONObject(body).optJSONObject("data") ?: return null
            if (!data.optBoolean("isLogin")) null
            else data.optString("uname").takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    // --------------------------------------------------- bilibili public API
    //
    // v1.2 primary path. The video webpage is anti-bot blocked (HTTP 412)
    // for yt-dlp on the user's network, so parse/download go through the
    // public JSON APIs instead — no login, no account cookies.

    private class ApiException(message: String) : Exception(message)
    private class CanceledException : Exception("已取消")

    private data class VideoMeta(
        val bvid: String,
        val aid: Long,
        val title: String,
        val owner: String,
        val duration: Int,
        val cid: Long,
        val pageTitle: String,
        val pageIndex: Int,
        val pageCount: Int
    )

    private data class StreamInfo(
        val urls: List<String>,
        val height: Int,
        val codecs: String,
        val bandwidth: Long,
        val qualityId: Int
    )

    private data class PlayInfo(
        val videos: List<StreamInfo>,
        val audios: List<StreamInfo>,
        val durlSegments: List<List<String>>,
        val html5Segments: List<List<String>> = emptyList(),
        val html5Height: Int = 0,
        val qualityId: Int = 0
    )

    /** BV id + page index from a resolved URL; av ids supported too. */
    private fun parseVideoId(url: String): Pair<String, Int>? {
        val page = Uri.parse(url).getQueryParameter("p")?.toIntOrNull() ?: 1
        Regex("""BV[0-9A-Za-z]{10}""").find(url)?.let { return it.value to page }
        Regex("""(?:/video/av|/av)(\d+)""").find(url)?.let { return "av${it.groupValues[1]}" to page }
        return null
    }

    /** GET returning (HTTP code, body, Set-Cookie header values). */
    private fun httpGetRaw(
        url: String,
        cookie: String?,
        referer: String = "https://www.bilibili.com/"
    ): Triple<Int, String, List<String>> {
        val connection = URL(url).openConnection() as HttpURLConnection
        activeConnection = connection
        try {
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", BROWSER_UA)
            connection.setRequestProperty("Referer", referer)
            connection.setRequestProperty("Origin", "https://www.bilibili.com")
            connection.setRequestProperty("Accept", "application/json, text/plain, */*")
            connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            if (!cookie.isNullOrEmpty()) connection.setRequestProperty("Cookie", cookie)
            val code = connection.responseCode
            val setCookies = connection.headerFields.entries
                .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                .flatMap { it.value }
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Triple(code, body, setCookies)
        } finally {
            if (activeConnection === connection) activeConnection = null
            connection.disconnect()
        }
    }

    private fun httpGetText(url: String, cookie: String?): Pair<Int, String> {
        val (code, body, _) = httpGetRaw(url, cookie)
        return code to body
    }

    /**
     * Anonymous buvid3 device cookie (not account credentials). Prefer the
     * real anonymous id from the finger/spi endpoint; fall back to a locally
     * generated UUID-based one.
     */
    private fun anonymousCookie(): String {
        anonCookie?.let { return it }
        var cookie: String? = null
        try {
            val (code, body) = httpGetText(
                "https://api.bilibili.com/x/frontend/finger/spi", null
            )
            if (code == 200) {
                val data = JSONObject(body).optJSONObject("data")
                val b3 = data?.optString("b_3").orEmpty()
                val b4 = data?.optString("b_4").orEmpty()
                if (b3.isNotEmpty()) {
                    cookie = "buvid3=$b3" + if (b4.isNotEmpty()) "; buvid4=$b4" else ""
                }
            }
        } catch (e: Exception) {
            // fall through to generated cookie
        }
        if (cookie == null) {
            val uuid = UUID.randomUUID().toString().uppercase()
            val suffix = (10000..99999).random()
            val nut = System.currentTimeMillis() / 1000
            cookie = "buvid3=$uuid${suffix}infoc; b_nut=$nut"
        }
        anonCookie = cookie
        return cookie
    }

    /**
     * GET a JSON API endpoint. Sends stored login cookies when present;
     * on HTTP error or code != 0 (e.g. -404 / 风控), retries once with the
     * anonymous buvid3 cookie added. Throws ApiException with code/message.
     */
    private fun apiGet(url: String): JSONObject {
        var lastError = "未知错误"
        for (attempt in 0..1) {
            if (cancelRequested.get()) throw CanceledException()
            val cookie = combinedCookie(includeAnon = attempt > 0)
            try {
                val (httpCode, body) = httpGetText(url, cookie)
                if (httpCode != 200) {
                    lastError = "HTTP $httpCode"
                    continue
                }
                val json = try {
                    JSONObject(body)
                } catch (e: Exception) {
                    lastError = "接口返回的不是 JSON（可能被风控拦截）"
                    continue
                }
                val code = json.optInt("code", -1)
                if (code == 0) return json
                val message = json.optString("message").ifEmpty { json.optString("msg") }
                lastError = "接口错误 code=$code $message".trim()
            } catch (e: CanceledException) {
                throw e
            } catch (e: Exception) {
                if (cancelRequested.get()) throw CanceledException()
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
        throw ApiException(lastError)
    }

    private fun fetchVideoMeta(id: String, pageIndex: Int): VideoMeta {
        val param = if (id.startsWith("av")) "aid=${id.drop(2)}" else "bvid=$id"
        val json = apiGet("https://api.bilibili.com/x/web-interface/view?$param")
        val data = json.optJSONObject("data")
            ?: throw ApiException("view 接口没有返回 data")
        val pages = data.optJSONArray("pages")
        val pageCount = pages?.length() ?: 1
        val index = (pageIndex - 1).coerceIn(0, maxOf(0, pageCount - 1))
        val page = pages?.optJSONObject(index)
        val cid = page?.optLong("cid") ?: data.optLong("cid")
        if (cid == 0L) throw ApiException("没有拿到 cid，无法获取播放地址")
        return VideoMeta(
            bvid = data.optString("bvid").ifEmpty { id },
            aid = data.optLong("aid"),
            title = data.optString("title").ifEmpty { "未知标题" },
            owner = data.optJSONObject("owner")?.optString("name").orEmpty(),
            duration = page?.optInt("duration") ?: data.optInt("duration"),
            cid = cid,
            pageTitle = page?.optString("part").orEmpty(),
            pageIndex = index + 1,
            pageCount = pageCount
        )
    }

    private fun streamUrls(obj: JSONObject): List<String> {
        val urls = mutableListOf<String>()
        listOf("baseUrl", "base_url").forEach { key ->
            obj.optString(key).takeIf { it.isNotEmpty() }?.let { urls += it }
        }
        listOf("backupUrl", "backup_url").forEach { key ->
            val arr = obj.optJSONArray(key)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotEmpty() }?.let { urls += it }
                }
            }
        }
        return urls.distinct()
    }

    private fun parsePlayInfo(data: JSONObject): PlayInfo {
        val videos = mutableListOf<StreamInfo>()
        val audios = mutableListOf<StreamInfo>()
        val dash = data.optJSONObject("dash")
        if (dash != null) {
            val videoArr = dash.optJSONArray("video")
            if (videoArr != null) {
                for (i in 0 until videoArr.length()) {
                    val v = videoArr.optJSONObject(i) ?: continue
                    val urls = streamUrls(v)
                    if (urls.isEmpty()) continue
                    videos += StreamInfo(
                        urls = urls,
                        height = v.optInt("height"),
                        codecs = v.optString("codecs"),
                        bandwidth = v.optLong("bandwidth"),
                        qualityId = v.optInt("id")
                    )
                }
            }
            val audioArr = dash.optJSONArray("audio")
            if (audioArr != null) {
                for (i in 0 until audioArr.length()) {
                    val a = audioArr.optJSONObject(i) ?: continue
                    val urls = streamUrls(a)
                    if (urls.isEmpty()) continue
                    audios += StreamInfo(
                        urls = urls,
                        height = 0,
                        codecs = a.optString("codecs"),
                        bandwidth = a.optLong("bandwidth"),
                        qualityId = a.optInt("id")
                    )
                }
            }
            // Dolby / FLAC audio live outside dash.audio; ignore them, the
            // regular AAC streams are the compatible choice.
        }
        val segments = mutableListOf<List<String>>()
        val durl = data.optJSONArray("durl")
        if (durl != null) {
            for (i in 0 until durl.length()) {
                val seg = durl.optJSONObject(i) ?: continue
                val urls = mutableListOf<String>()
                seg.optString("url").takeIf { it.isNotEmpty() }?.let { urls += it }
                val backup = seg.optJSONArray("backup_url")
                if (backup != null) {
                    for (j in 0 until backup.length()) {
                        backup.optString(j).takeIf { it.isNotEmpty() }?.let { urls += it }
                    }
                }
                if (urls.isNotEmpty()) segments += urls.distinct()
            }
        }
        return PlayInfo(videos, audios, segments, qualityId = data.optInt("quality"))
    }

    private fun qnToHeight(qn: Int): Int = when (qn) {
        127, 125, 120 -> 2160
        116 -> 1080
        112 -> 1080
        80 -> 1080
        74, 64 -> 720
        32 -> 480
        16 -> 360
        else -> 0
    }

    /**
     * Play-url lookup. Fetches both:
     * 1. DASH (fnval=4048) — separate video/audio streams, best quality;
     *    qn=127 asks for the highest the account/video allows.
     * 2. html5 progressive MP4 (platform=html5&high_quality=1&fnval=1) —
     *    often 720p even unauthenticated, and a fallback when DASH CDN
     *    nodes answer HTTP 567.
     * Falls back to legacy fnval=0 durl segments if both come back empty.
     */
    private fun fetchPlayInfo(meta: VideoMeta, qualityHeight: Int): PlayInfo {
        val qn = when {
            qualityHeight == Int.MAX_VALUE -> 127
            qualityHeight >= 1080 -> 80
            qualityHeight >= 720 -> 64
            qualityHeight >= 480 -> 32
            else -> 127
        }
        val base = "https://api.bilibili.com/x/player/playurl" +
            "?bvid=${meta.bvid}&cid=${meta.cid}&qn=$qn&otype=json"
        var dash: PlayInfo? = null
        var html5: PlayInfo? = null
        var lastError: Exception? = null
        try {
            val data = apiGet("$base&fnval=4048&fourk=1&fnver=0")
                .optJSONObject("data") ?: throw ApiException("playurl 接口没有返回 data")
            dash = parsePlayInfo(data)
        } catch (e: CanceledException) {
            throw e
        } catch (e: Exception) {
            lastError = e
        }
        try {
            val data = apiGet("$base&fnval=1&platform=html5&high_quality=1")
                .optJSONObject("data") ?: throw ApiException("playurl 接口没有返回 data")
            html5 = parsePlayInfo(data)
        } catch (e: CanceledException) {
            throw e
        } catch (e: Exception) {
            if (lastError == null) lastError = e
        }
        val dashVideos = dash?.videos.orEmpty()
        val html5Segments = html5?.durlSegments.orEmpty()
        if (dashVideos.isNotEmpty() || html5Segments.isNotEmpty() ||
            dash?.durlSegments?.isNotEmpty() == true
        ) {
            return PlayInfo(
                videos = dashVideos,
                audios = dash?.audios.orEmpty(),
                durlSegments = dash?.durlSegments.orEmpty(),
                html5Segments = html5Segments,
                html5Height = qnToHeight(html5?.qualityId ?: 0),
                qualityId = dash?.qualityId ?: 0
            )
        }
        // Legacy durl as a last resort.
        try {
            val data = apiGet("$base&fnval=0&fnver=0")
                .optJSONObject("data") ?: throw ApiException("playurl 接口没有返回 data")
            val info = parsePlayInfo(data)
            if (info.videos.isNotEmpty() || info.durlSegments.isNotEmpty()) return info
            lastError = ApiException("playurl 没有返回可用流（可能需要登录或该视频受限）")
        } catch (e: CanceledException) {
            throw e
        } catch (e: Exception) {
            lastError = e
        }
        throw ApiException("获取播放地址失败：${lastError?.message ?: "未知错误"}")
    }

    private fun chooseVideo(videos: List<StreamInfo>, maxHeight: Int): StreamInfo? {
        if (videos.isEmpty()) return null
        val withinCap = videos.filter { it.height in 1..maxHeight }
        val pool = if (withinCap.isNotEmpty()) withinCap else videos
        val targetHeight = if (withinCap.isNotEmpty()) {
            pool.maxOf { it.height }
        } else {
            pool.minOf { it.height }
        }
        return pool.filter { it.height == targetHeight }
            .sortedWith(
                compareByDescending<StreamInfo> { it.codecs.startsWith("avc1") }
                    .thenByDescending { it.bandwidth }
            )
            .first()
    }

    private fun chooseAudio(audios: List<StreamInfo>): StreamInfo? =
        audios.sortedWith(
            compareByDescending<StreamInfo> { it.codecs.startsWith("mp4a") }
                .thenByDescending { it.bandwidth }
        ).firstOrNull()

    // --------------------------------------------------------------- parse

    private fun parseVideo() {
        val url = validUrlOrToast() ?: return
        if (!beginTask()) return
        cancelRequested.set(false)
        setStatus("正在解析…")
        executor.execute {
            try {
                val resolved = resolveUrl(url)
                if (resolved != url) runOnUiThread { urlInput.setText(resolved) }
                val (id, page) = parseVideoId(resolved)
                    ?: throw ApiException("链接里没有 BV 号")
                val meta = fetchVideoMeta(id, page)
                val play = fetchPlayInfo(meta, Int.MAX_VALUE)
                val heights = (play.videos.map { it.height } + play.html5Height)
                    .filter { it > 0 }.distinct().sortedDescending()
                val lines = mutableListOf<String>()
                lines += meta.title
                if (meta.pageCount > 1) {
                    lines += "分P：${meta.pageIndex}/${meta.pageCount}" +
                        if (meta.pageTitle.isNotEmpty()) " ${meta.pageTitle}" else ""
                }
                if (meta.owner.isNotEmpty()) lines += "UP主：${meta.owner}"
                if (meta.duration > 0) {
                    lines += "时长：${meta.duration / 60}:" +
                        (meta.duration % 60).toString().padStart(2, '0')
                }
                if (heights.isNotEmpty()) {
                    lines += "可用画质：" + heights.joinToString(" / ") { "${it}p" }
                } else if (play.durlSegments.isNotEmpty() || play.html5Segments.isNotEmpty()) {
                    lines += "可用画质：整段文件（画质由接口决定）"
                }
                if (!isLoggedIn()) {
                    lines += "提示：未登录画质受限，扫码登录后通常可达 1080p。"
                }
                runOnUiThread {
                    infoText.text = lines.joinToString("\n")
                    setStatus("解析完成，选好画质点「开始下载」。")
                }
            } catch (e: CanceledException) {
                runOnUiThread { setStatus("已取消。") }
            } catch (e: Exception) {
                // API failed; one last try through yt-dlp.
                try {
                    parseWithYtDlp(resolveUrl(url))
                } catch (fallbackError: Exception) {
                    runOnUiThread {
                        setStatus("解析失败：${e.message}\n备用引擎也失败：${shortError(fallbackError)}")
                    }
                }
            } finally {
                endTask()
            }
        }
    }

    private fun parseWithYtDlp(resolved: String) {
        if (!engineReady) throw ApiException("备用引擎未就绪")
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
            setStatus("解析完成（备用引擎），选好画质点「开始下载」。")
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
        cancelRequested.set(false)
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
            var apiError: Exception? = null
            try {
                val resolved = resolveUrl(url)
                if (resolved != url) runOnUiThread { urlInput.setText(resolved) }
                val finished = try {
                    downloadViaApi(resolved, quality, outDir)
                } catch (e: CanceledException) {
                    throw e
                } catch (e: Exception) {
                    apiError = e
                    runOnUiThread {
                        setStatus("API 下载失败（${e.message}），改用备用引擎重试…")
                    }
                    downloadWithYtDlp(resolved, quality, outDir, startedAt)
                }
                if (finished == null) {
                    runOnUiThread {
                        setStatus(
                            "下载失败：${apiError?.message ?: "没有生成文件"}" +
                                "\n请到 App 文件目录检查：${outDir.absolutePath}"
                        )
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
            } catch (e: CanceledException) {
                runOnUiThread { setStatus("已取消下载。") }
            } catch (e: YoutubeDL.CanceledException) {
                runOnUiThread { setStatus("已取消下载。") }
            } catch (e: Exception) {
                val prefix = apiError?.let { "API 失败：${it.message}\n" } ?: ""
                runOnUiThread { setStatus("${prefix}下载失败：${shortError(e)}") }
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

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("""[/\\:*?"<>|\p{Cntrl}]"""), "_").trim().take(80)
            .ifEmpty { "bilibili" }

    /**
     * API download: fetch DASH video+audio (or durl), merge with the bundled
     * ffmpeg, return the finished file in [outDir].
     */
    private fun downloadViaApi(resolved: String, quality: Int, outDir: File): File {
        val (id, page) = parseVideoId(resolved)
            ?: throw ApiException("链接里没有 BV 号")
        runOnUiThread { setStatus("正在获取视频信息…") }
        val meta = fetchVideoMeta(id, page)
        currentReferer = "https://www.bilibili.com/video/${meta.bvid}/"
        val play = fetchPlayInfo(meta, quality)
        val baseName = sanitizeFileName(meta.title) + " [${meta.bvid}]"
        val tmpDir = File(outDir, "tmp-${System.currentTimeMillis()}")
        tmpDir.mkdirs()
        try {
            if (quality == 0) {
                // Audio only.
                val audio = chooseAudio(play.audios)
                val source: File
                if (audio != null) {
                    source = File(tmpDir, "audio.m4s")
                    downloadStream(audio.urls, source, "音频", 0, 90)
                } else if (play.durlSegments.isNotEmpty()) {
                    source = File(tmpDir, "audio-src.mp4")
                    downloadSegments(play.durlSegments, source)
                } else {
                    throw ApiException("没有可用的音频流")
                }
                runOnUiThread { setStatus("正在转换 MP3…") }
                val mp3 = File(outDir, "$baseName.mp3")
                if (runFfmpeg(listOf("-y", "-i", source.absolutePath, "-vn",
                        "-codec:a", "libmp3lame", "-q:a", "2", mp3.absolutePath))
                    && mp3.length() > 0
                ) {
                    return mp3
                }
                // No mp3 encoder: keep the original audio container.
                val ext = if (audio != null) "m4a" else "mp4"
                val kept = File(outDir, "$baseName.$ext")
                source.copyTo(kept, overwrite = true)
                runOnUiThread { setStatus("MP3 转换失败，已保留原始音频格式。") }
                return kept
            }

            val video = chooseVideo(play.videos, quality)
            val dashHeight = video?.height ?: 0
            val html5Usable = play.html5Segments.isNotEmpty()
            // Whichever path yields the highest actual height within the
            // cap goes first; the other is the fallback (e.g. DASH CDN
            // answering HTTP 567 while the html5 MP4 node works).
            val preferHtml5 = html5Usable && play.html5Height > dashHeight &&
                play.html5Height <= quality

            fun viaDash(): File {
                val v = video ?: throw ApiException("没有 DASH 视频流")
                val videoFile = File(tmpDir, "video.m4s")
                downloadStream(v.urls, videoFile, "视频 ${v.height}p", 0, 78)
                val audio = chooseAudio(play.audios)
                if (audio == null) {
                    val out = File(outDir, "$baseName.mp4")
                    videoFile.copyTo(out, overwrite = true)
                    runOnUiThread { setStatus("没有音频流，文件可能没有声音。") }
                    return out
                }
                val audioFile = File(tmpDir, "audio.m4s")
                downloadStream(audio.urls, audioFile, "音频", 78, 92)
                runOnUiThread {
                    progressBar.progress = 94
                    setStatus("正在合并音视频…")
                }
                val out = File(outDir, "$baseName.mp4")
                val merged = runFfmpeg(
                    listOf(
                        "-y", "-i", videoFile.absolutePath, "-i", audioFile.absolutePath,
                        "-c", "copy", "-movflags", "+faststart", out.absolutePath
                    )
                )
                if (merged && out.length() > 0) return out
                // Merge failed: keep the video stream so the user still
                // gets the picture, and say so.
                videoFile.copyTo(out, overwrite = true)
                runOnUiThread { setStatus("合并失败，已保存无声视频，请反馈这个情况。") }
                return out
            }

            fun viaHtml5(): File {
                val label = if (play.html5Height > 0) "视频 ${play.html5Height}p（整段）" else "视频（整段）"
                runOnUiThread { setStatus("正在下载$label…") }
                val out = File(outDir, "$baseName.mp4")
                downloadSegments(play.html5Segments, out)
                return out
            }

            val attempts: List<Pair<String, () -> File>> = when {
                preferHtml5 -> listOf("整段MP4" to ::viaHtml5, "DASH" to ::viaDash)
                video != null && html5Usable ->
                    listOf("DASH" to ::viaDash, "整段MP4" to ::viaHtml5)
                video != null -> listOf("DASH" to ::viaDash)
                html5Usable -> listOf("整段MP4" to ::viaHtml5)
                else -> emptyList()
            }
            var lastError: Exception? = null
            for ((name, attempt) in attempts) {
                try {
                    return attempt()
                } catch (e: CanceledException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    if (attempts.size > 1) {
                        runOnUiThread {
                            setStatus("$name 下载失败（${e.message}），换另一条路重试…")
                        }
                    }
                }
            }
            if (lastError != null) throw lastError

            if (play.durlSegments.isNotEmpty()) {
                val out = File(outDir, "$baseName.mp4")
                downloadSegments(play.durlSegments, out)
                return out
            }
            throw ApiException("没有可用的视频流")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun downloadSegments(segments: List<List<String>>, out: File) {
        if (segments.size == 1) {
            downloadStream(segments[0], out, "视频", 0, 95)
            return
        }
        val tmpDir = File(out.parentFile, "seg-${System.currentTimeMillis()}")
        tmpDir.mkdirs()
        try {
            val parts = segments.mapIndexed { index, urls ->
                val part = File(tmpDir, "part$index.mp4")
                val from = index * 90 / segments.size
                val to = (index + 1) * 90 / segments.size
                downloadStream(urls, part, "分段 ${index + 1}/${segments.size}", from, to)
                part
            }
            val listFile = File(tmpDir, "list.txt")
            listFile.writeText(
                parts.joinToString("\n") { "file '${it.absolutePath}'" }
            )
            runOnUiThread { setStatus("正在合并分段…") }
            val ok = runFfmpeg(
                listOf("-y", "-f", "concat", "-safe", "0", "-i", listFile.absolutePath,
                    "-c", "copy", out.absolutePath)
            )
            if (!ok || out.length() == 0L) {
                // Last resort: keep the first (largest) segment.
                parts.maxByOrNull { it.length() }?.copyTo(out, overwrite = true)
                runOnUiThread { setStatus("分段合并失败，只保存了其中一段。") }
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    /**
     * Candidate URLs for a stream: baseUrl + backupUrls, plus mirror-host
     * swaps for bilivideo/akamaized CDN hosts (some upos nodes answer
     * HTTP 567 anti-leech while mirrorcos/mirrorhw serve the same path).
     */
    private fun expandCandidates(urls: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        val mirrors = listOf(
            "upos-sz-mirrorcos.bilivideo.com",
            "upos-sz-mirrorhw.bilivideo.com"
        )
        for (url in urls) {
            out += url
            val uri = Uri.parse(url)
            val host = uri.host?.lowercase().orEmpty()
            if (host.contains("bilivideo") || host.contains("akamaized")) {
                for (mirror in mirrors) {
                    if (host != mirror) {
                        out += uri.buildUpon().authority(mirror).build().toString()
                    }
                }
            }
        }
        return out.toList()
    }

    /**
     * Stream-download the first working candidate URL to [dest], reporting
     * progress mapped into [progressFrom]..[progressTo]. Each candidate is
     * retried once; the error message lists the final result per host.
     */
    private fun downloadStream(
        urls: List<String>,
        dest: File,
        label: String,
        progressFrom: Int,
        progressTo: Int
    ) {
        val failures = mutableListOf<String>()
        for (url in expandCandidates(urls)) {
            val host = Uri.parse(url).host ?: "?"
            var lastError: Exception? = null
            for (attempt in 0..1) {
                try {
                    downloadOnce(url, dest, label, progressFrom, progressTo)
                    return
                } catch (e: CanceledException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    dest.delete()
                }
            }
            failures += "$host：${lastError?.message ?: "未知错误"}"
        }
        throw ApiException(
            "$label 下载失败（" + failures.distinct().take(4).joinToString("；") + "）"
        )
    }

    private fun downloadOnce(
        url: String,
        dest: File,
        label: String,
        progressFrom: Int,
        progressTo: Int
    ) {
        var current = url
        var connection: HttpURLConnection? = null
        // Manual redirect handling so headers survive CDN hops.
        for (hop in 0..5) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.requestMethod = "GET"
            // Full browser header set: bilivideo/upos CDN anti-leech
            // answers HTTP 567 to bare requests. Referer is the specific
            // video page; Range is required by some upos nodes.
            conn.setRequestProperty("User-Agent", BROWSER_UA)
            conn.setRequestProperty("Referer", currentReferer)
            conn.setRequestProperty("Origin", "https://www.bilibili.com")
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            conn.setRequestProperty("Range", "bytes=0-")
            combinedCookie(includeAnon = true)?.let {
                conn.setRequestProperty("Cookie", it)
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrEmpty()) throw ApiException("HTTP $code 无跳转地址")
                current = URL(URL(current), location).toString()
                continue
            }
            if (code != 200 && code != 206) {
                conn.disconnect()
                throw ApiException("HTTP $code")
            }
            connection = conn
            break
        }
        val conn = connection ?: throw ApiException("跳转次数过多")
        activeConnection = conn
        try {
            val total = conn.contentLengthLong
            var downloaded = 0L
            val startedAt = System.currentTimeMillis()
            var lastReport = 0L
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelRequested.get()) throw CanceledException()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 400) {
                            lastReport = now
                            reportDownloadProgress(
                                label, downloaded, total, startedAt,
                                progressFrom, progressTo
                            )
                        }
                    }
                }
            }
            if (downloaded == 0L) throw ApiException("下载到 0 字节")
            if (total > 0 && downloaded < total) {
                throw ApiException("下载不完整（$downloaded/$total 字节）")
            }
        } finally {
            if (activeConnection === conn) activeConnection = null
            conn.disconnect()
        }
    }

    private fun reportDownloadProgress(
        label: String,
        downloaded: Long,
        total: Long,
        startedAt: Long,
        progressFrom: Int,
        progressTo: Int
    ) {
        val elapsedSec = (System.currentTimeMillis() - startedAt) / 1000.0
        val speed = if (elapsedSec > 0.5) downloaded / elapsedSec else 0.0
        val bits = mutableListOf(label)
        if (total > 0) {
            val percent = downloaded * 100.0 / total
            bits += "${"%.1f".format(percent)}%"
            if (speed > 0) {
                val eta = ((total - downloaded) / speed).toInt()
                bits += "剩余 ${eta}秒"
            }
            val mapped = progressFrom +
                ((progressTo - progressFrom) * percent / 100.0).toInt()
            runOnUiThread { progressBar.progress = mapped.coerceIn(0, 100) }
        } else {
            bits += "${"%.1f".format(downloaded / 1048576.0)}MB"
        }
        if (speed > 0) bits += "速度 ${"%.1f".format(speed / 1048576.0)}MB/s"
        val text = bits.joinToString(" · ")
        runOnUiThread { setStatus(text) }
    }

    /**
     * Run the ffmpeg binary bundled by youtubedl-android. The executable is
     * libffmpeg.so in the native library dir; its shared libraries are
     * extracted by FFmpeg.init() under
     * noBackupFilesDir/youtubedl-android/packages/ffmpeg/usr/lib, which must
     * be on LD_LIBRARY_PATH.
     */
    private fun runFfmpeg(args: List<String>): Boolean {
        val nativeDir = applicationInfo.nativeLibraryDir
        val exe = File(nativeDir, "libffmpeg.so")
        if (!exe.exists()) return false
        val libDirs = mutableListOf<String>()
        val packagesRoot = File(noBackupFilesDir, "youtubedl-android/packages")
        packagesRoot.walkTopDown().maxDepth(4)
            .filter { it.isDirectory && it.name == "lib" && it.parentFile?.name == "usr" }
            .forEach { libDirs += it.absolutePath }
        libDirs += nativeDir

        val builder = ProcessBuilder(listOf(exe.absolutePath) + args)
        builder.redirectErrorStream(true)
        builder.environment()["LD_LIBRARY_PATH"] = libDirs.joinToString(":")
        builder.environment()["HOME"] = filesDir.absolutePath
        builder.environment()["TMPDIR"] = cacheDir.absolutePath
        val process = try {
            builder.start()
        } catch (e: Exception) {
            return false
        }
        activeProcess = process
        // Drain output so ffmpeg never blocks on a full pipe.
        val drain = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { /* discard */ }
                }
            } catch (e: Exception) {
                // Process ended.
            }
        }
        drain.isDaemon = true
        drain.start()
        val exitCode = try {
            process.waitFor()
        } catch (e: InterruptedException) {
            process.destroy()
            throw CanceledException()
        } finally {
            if (activeProcess === process) activeProcess = null
        }
        if (cancelRequested.get()) throw CanceledException()
        return exitCode == 0
    }

    /** yt-dlp fallback, only used when the API path fails entirely. */
    private fun downloadWithYtDlp(
        resolved: String,
        quality: Int,
        outDir: File,
        startedAt: Long
    ): File? {
        if (!engineReady) throw ApiException("备用引擎未就绪")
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
            val cap = if (quality == Int.MAX_VALUE) 4320 else quality
            val format = "bv*[height<=$cap][vcodec^=avc1]+ba/" +
                "bv*[height<=$cap]+ba/b[height<=$cap]/b"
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
        return newestDownload(outDir, startedAt)
    }

    private fun cancelDownload() {
        // Must not go through the single-thread executor: it is busy running
        // the download itself.
        cancelRequested.set(true)
        try {
            activeConnection?.disconnect()
        } catch (e: Exception) {
            // Already closed.
        }
        try {
            activeProcess?.destroy()
        } catch (e: Exception) {
            // Already exited.
        }
        Thread {
            try {
                YoutubeDL.getInstance().destroyProcessById(processId)
            } catch (e: Exception) {
                // Nothing to cancel.
            }
        }.start()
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

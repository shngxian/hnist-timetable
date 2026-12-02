package cn.hnist.timetable

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import cn.hnist.timetable.data.TimetableRepo
import cn.hnist.timetable.importer.ExpImporter
import cn.hnist.timetable.ui.CrashGuard
import cn.hnist.timetable.ui.EdgeToEdge
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import kotlin.concurrent.thread

/**
 * 实验课一键导入：登录教学信息化管理系统，把已选实验合并进现有课表。
 *
 * 两种连接方式（用户自己选，选择会记住）：
 *  - 校内直连：手机在校园网 / 校园卡网络下，直接访问内网 211.69.224.126:7100；
 *  - 校外（VPN）：家里或流量访问不了内网，必须经学校 WebVPN（vpn.hnist.cn）。这里先用
 *    内置 WebView 登录 WebVPN（统一身份认证，登录一次记在 WebView 的 Cookie 里），再在
 *    WebVPN 页面内用 fetch 走同源代理调用实验系统接口，Cookie 全部由浏览器自动处理。
 */
class ExpImportActivity : AppCompatActivity() {

    private enum class VpnPhase { IDLE, PROBING, WAIT_LOGIN, LOAD_APP, FETCHING }

    private lateinit var etStudentId: TextInputEditText
    private lateinit var etPassword: TextInputEditText
    private lateinit var cbRemember: MaterialCheckBox
    private lateinit var rgMode: RadioGroup
    private lateinit var btnImport: MaterialButton
    private lateinit var progress: View
    private lateinit var tvStatus: TextView
    private lateinit var formScroll: View
    private lateinit var vpnPanel: View
    private lateinit var tvVpnStatus: TextView
    private lateinit var webView: WebView

    private val ui = Handler(Looper.getMainLooper())
    private var running = false
    private var vpnQrMode = false
    private var sid = ""
    private var pwd = ""
    private var remember = false
    private var vpnPhase = VpnPhase.IDLE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashGuard.install(this)
        // 校内直连的登录会先后下发两个 Cookie，交给系统 CookieHandler 统一携带
        if (java.net.CookieHandler.getDefault() == null) {
            java.net.CookieHandler.setDefault(java.net.CookieManager())
        }
        setContentView(R.layout.activity_exp_import)
        EdgeToEdge.setup(this, findViewById(R.id.root))

        etStudentId = findViewById(R.id.etStudentId)
        etPassword = findViewById(R.id.etPassword)
        cbRemember = findViewById(R.id.cbRemember)
        rgMode = findViewById(R.id.rgMode)
        btnImport = findViewById(R.id.btnImport)
        progress = findViewById(R.id.progress)
        tvStatus = findViewById(R.id.tvStatus)
        formScroll = findViewById(R.id.formScroll)
        vpnPanel = findViewById(R.id.vpnPanel)
        tvVpnStatus = findViewById(R.id.tvVpnStatus)
        webView = findViewById(R.id.webView)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { onLeave() }
        findViewById<MaterialButton>(R.id.btnVpnCancel).setOnClickListener { cancelImport() }
        findViewById<MaterialButton>(R.id.btnVpnMode).setOnClickListener { toggleVpnLoginMode() }

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        etStudentId.setText(prefs.getString(KEY_ID, ""))
        etPassword.setText(prefs.getString(KEY_PWD, ""))
        cbRemember.isChecked = prefs.getBoolean(KEY_REMEMBER, false)
        rgMode.check(
            if (prefs.getInt(KEY_MODE, R.id.rbDirect) == R.id.rbVpn) R.id.rbVpn else R.id.rbDirect
        )
        rgMode.setOnCheckedChangeListener { _, checkedId ->
            prefs.edit().putInt(KEY_MODE, checkedId).apply()
            if (checkedId == R.id.rbVpn) {
                tvStatus.text = "校外模式：需要先在下方登录学校 WebVPN（统一身份认证）"
            } else {
                tvStatus.text = ""
            }
        }

        setupWebView()
        btnImport.setOnClickListener { startImport() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (running && vpnPhase != VpnPhase.IDLE) cancelImport() else onLeave()
            }
        })
    }


    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        try {
            webView.stopLoading()
            webView.destroy()
        } catch (_: Throwable) {
            // WebView 已销毁/未初始化时忽略
        }
        super.onDestroy()
    }

    // ---------- WebView（校外 VPN 模式） ----------

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            // 学校 WebVPN 页面可能混用 http 资源，与内置浏览器保持一致放行
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            setSupportMultipleWindows(false)
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.addJavascriptInterface(VpnBridge(), "ExpBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) = onVpnPageFinished(url)
        }
    }

    private fun vpnLoggedIn(): Boolean {
        val url = webView.url ?: return false
        val low = url.lowercase()
        // 还停在登录页 / 二次认证 / 绑定手机页 → 没登录完
        if (low.contains("/login") || low.contains("secondauth") || low.contains("tel_html")) return false
        if (!low.startsWith("https://${ExpImporter.VPN_HOST}")) return false
        // 已经离开登录页、停在 vpn.hnist.cn 的门户或代理页面上，即视为登录成功。
        // 注意：WebVPN 的票据 Cookie 是 HttpOnly，部分 WebView 版本读不到，不能只靠 Cookie 判断。
        return true
    }

    private val vpnPoll = object : Runnable {
        override fun run() {
            if (!running) return
            if (vpnPhase != VpnPhase.WAIT_LOGIN && vpnPhase != VpnPhase.PROBING) return
            if (vpnLoggedIn()) {
                openLabSystemThroughVpn()
                return
            }
            if (vpnPhase == VpnPhase.PROBING) {
                val url = webView.url.orEmpty()
                if (url.contains("/login", true) || url.contains("secondauth", true) || url.contains("tel_html", true)) {
                    enterVpnLogin()
                    return
                }
            }
            ui.postDelayed(this, 1200)
        }
    }

    private val vpnWatchdog = Runnable {
        if (running && vpnPhase == VpnPhase.FETCHING) {
            failVpn("校外读取超时，请检查网络后重试；也可以点“重新登录”换网络后再试。")
        }
    }

    private val vpnLoadWatchdog = Runnable {
        if (running && vpnPhase == VpnPhase.LOAD_APP) {
            failVpn("打开实验课系统超时，请确认 WebVPN 已登录后重试。")
        }
    }

    private fun scheduleVpnPoll() {
        ui.removeCallbacks(vpnPoll)
        ui.postDelayed(vpnPoll, 1200)
    }

    private fun openLabSystemThroughVpn() {
        vpnPhase = VpnPhase.LOAD_APP
        progress.isVisible = false
        showVpnPanel()
        tvVpnStatus.text = "登录成功，正在打开实验课系统…"
        // 把 WebVPN 票据写盘，下次打开 App 还能复用这次登录
        runCatching { CookieManager.getInstance().flush() }
        ui.removeCallbacks(vpnLoadWatchdog)
        ui.postDelayed(vpnLoadWatchdog, VPN_LOAD_TIMEOUT_MS)
        webView.loadUrl(ExpImporter.vpnUrl("/BaseInfo/Index/"))
    }

    private fun onVpnPageFinished(url: String?) {
        if (!running) return
        val u = url ?: return
        when (vpnPhase) {
            VpnPhase.PROBING -> {
                if (vpnLoggedIn()) {
                    openLabSystemThroughVpn()
                } else if (u.contains("/login", true) || u.contains("secondauth", true)) {
                    enterVpnLogin()
                }
            }
            VpnPhase.WAIT_LOGIN -> {
                if (vpnLoggedIn()) {
                    openLabSystemThroughVpn()
                } else if (u.contains("login", ignoreCase = true)) {
                    // 默认显示账号密码登录；用户点了下方“扫码登录”才切到企业微信二维码。
                    applyVpnLoginMode()
                }
            }
            VpnPhase.LOAD_APP -> {
                if (u.startsWith(ExpImporter.vpnBaseUrl(), ignoreCase = true)) {
                    ui.removeCallbacks(vpnLoadWatchdog)
                    vpnPhase = VpnPhase.FETCHING
                    tvVpnStatus.text = "正在读取本学期已选实验…"
                    ui.removeCallbacks(vpnWatchdog)
                    ui.postDelayed(vpnWatchdog, VPN_FETCH_TIMEOUT_MS)
                    webView.evaluateJavascript(ExpImporter.buildVpnFetchJs(sid, pwd), null)
                } else if (u.contains("/login")) {
                    // 票据过期：WebVPN 把请求踢回了登录页
                    vpnPhase = VpnPhase.WAIT_LOGIN
                    tvVpnStatus.text = "校外会话已过期，请重新登录学校 WebVPN"
                    webView.loadUrl(ExpImporter.vpnLoginUrl())
                    scheduleVpnPoll()
                }
            }
            else -> Unit
        }
    }

    /**
     * 切换校外 WebVPN 登录页的登录方式：
     *  - 默认是账号密码登录（学校登录页手机版原生状态）；
     *  - 点下方“扫码登录” → 给登录页的 .login-container 加上 show-qr 类，显示官方企业微信二维码；
     *  - 再点“用账号密码登录” → 去掉 show-qr 类切回账号密码。
     * 注意：二维码入口原本是页面右上角的扫码角标，但它在手机宽度下被定位到屏幕外（点不到），
     * 所以这里用 App 自己的按钮直接切 class，不依赖点页面上的角标。
     */
    private fun applyVpnLoginMode() {
        val js = """
            (function () {
              try {
                var c = document.querySelector('.login-container');
                if (!c) return;
                if (${if (vpnQrMode) "true" else "false"}) {
                  c.classList.add('show-qr');
                } else {
                  c.classList.remove('show-qr');
                }
                window.scrollTo(0, 0);
              } catch (e) {}
            })()
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun toggleVpnLoginMode() {
        vpnQrMode = !vpnQrMode
        val button = findViewById<MaterialButton>(R.id.btnVpnMode)
        button.text = if (vpnQrMode) "用账号密码登录" else "扫码登录"
        if (!running) return
        if (vpnPhase != VpnPhase.WAIT_LOGIN) {
            // 还没到登录页（或正在加载别的页面）：重新打开登录页，加载完会自动应用当前模式
            vpnPhase = VpnPhase.WAIT_LOGIN
            webView.loadUrl(ExpImporter.vpnLoginUrl())
            scheduleVpnPoll()
            return
        }
        tvVpnStatus.text = if (vpnQrMode) "已切换为企业微信扫码登录" else "已切换为账号密码登录"
        applyVpnLoginMode()
    }

    /** WebView 里的抓取脚本通过它回传结果（见 [ExpImporter.buildVpnFetchJs]）。 */
    inner class VpnBridge {
        @JavascriptInterface
        fun ok(data: String) {
            ui.post { onVpnData(data) }
        }

        @JavascriptInterface
        fun fail(reason: String) {
            ui.post { onVpnError(reason) }
        }
    }

    // ---------- 导入流程 ----------

    private fun startImport() {
        if (running) return
        val inputId = etStudentId.text?.toString()?.trim().orEmpty()
        val inputPwd = etPassword.text?.toString() ?: ""
        if (inputId.isEmpty()) {
            tvStatus.text = "请输入学号"
            return
        }
        if (inputPwd.isEmpty()) {
            tvStatus.text = "请输入密码"
            return
        }
        sid = inputId
        pwd = inputPwd
        remember = cbRemember.isChecked
        running = true
        btnImport.isEnabled = false
        if (vpnMode()) {
            startVpnImport()
        } else {
            progress.isVisible = true
            tvStatus.text = "正在登录实验课系统…"
            startDirectImport()
        }
    }

    private fun vpnMode(): Boolean = rgMode.checkedRadioButtonId == R.id.rbVpn

    // ---- 校内直连（原逻辑） ----

    private fun startDirectImport() {
        thread {
            try {
                val sessions = ExpImporter.fetchSessions(sid, pwd)
                if (!running) return@thread
                ui.post {
                    if (!running) return@post
                    tvStatus.text = "登录成功，查到 ${sessions.size} 条实验，正在合并到课表…"
                }
                val result = applySessions(sessions)
                ui.post {
                    if (!running) return@post
                    finishRunning()
                    showDoneDialog(sessions.size, result)
                }
            } catch (e: Exception) {
                ui.post {
                    if (!running) return@post
                    finishRunning()
                    tvStatus.text = directErrorMessage(e)
                }
            }
        }
    }

    // ---- 校外（WebVPN） ----

    private fun startVpnImport() {
        // 先静默探测本机保存的 VPN 会话是否还有效：有效就跳过登录页，直接打开实验课系统。
        // 探测只是加载 WebVPN 门户首页（未登录会被重定向到登录页），期间不切界面，不打扰用户。
        vpnPhase = VpnPhase.PROBING
        vpnQrMode = false
        findViewById<MaterialButton>(R.id.btnVpnMode).text = "扫码登录"
        tvStatus.text = "正在检查校园 VPN 登录状态…"
        progress.isVisible = true
        webView.loadUrl(ExpImporter.vpnHomeUrl())
        scheduleVpnPoll()
    }

    /** 探测发现没有有效会话：切到登录面板（页面已经是登录页，或需要重新打开登录页）。 */
    private fun enterVpnLogin() {
        vpnPhase = VpnPhase.WAIT_LOGIN
        progress.isVisible = false
        showVpnPanel()
        tvVpnStatus.text = "请先登录学校 WebVPN（账号密码），也可以点下方“扫码登录”"
        if (!webView.url.orEmpty().contains("login", ignoreCase = true)) {
            webView.loadUrl(ExpImporter.vpnLoginUrl())
        }
        applyVpnLoginMode()
        scheduleVpnPoll()
    }



    private fun cancelImport() {
        finishRunning()
        hideVpnPanel()
        webView.stopLoading()
        tvStatus.text = "已取消导入"
    }

    private fun onVpnData(raw: String) {
        if (!running || vpnPhase != VpnPhase.FETCHING) return
        ui.removeCallbacks(vpnWatchdog)
        vpnPhase = VpnPhase.IDLE
        try {
            val sessions = ExpImporter.parseSessions(raw)
            if (sessions.isEmpty()) {
                throw ExpImporter.ExpImportException("实验课系统里没有查到本学期已选的实验（如本学期实验已完成或已退课，属正常）")
            }
            val result = applySessions(sessions)
            finishRunning()
            hideVpnPanel()
            showDoneDialog(sessions.size, result)
        } catch (e: Exception) {
            failVpn(e.message ?: "导入失败，请稍后重试")
        }
    }

    private fun onVpnError(raw: String) {
        if (!running) return
        ui.removeCallbacks(vpnWatchdog)
        ui.removeCallbacks(vpnLoadWatchdog)
        vpnPhase = VpnPhase.IDLE
        val obj = runCatching { org.json.JSONObject(raw) }.getOrNull()
        val kind = obj?.optString("kind").orEmpty()
        val msg = obj?.optString("message").orEmpty()
        if (kind == "vpn") {
            // 会话过期：留在校外面板里让用户重新登录，登录成功后自动继续
            vpnPhase = VpnPhase.WAIT_LOGIN
            showVpnPanel()
            tvVpnStatus.text = "校外会话已过期，请重新登录学校 WebVPN"
            webView.loadUrl(ExpImporter.vpnLoginUrl())
            scheduleVpnPoll()
            return
        }
        val text = when {
            kind == "login" && msg.contains("验证码") ->
                "学校要求输验证码，请用“湖理网站”里的“实验课系统（校外）”入口登录网页版"
            kind == "login" && msg.isNotBlank() -> msg
            kind == "login" -> "实验课系统登录失败，请检查账号密码"
            kind == "bad" -> "校外读到的不是实验课数据，可能 WebVPN 会话失效，请重新登录后再试。"
            kind == "js" -> "校外导入脚本执行失败：$msg"
            else -> "校外导入失败，请重试"
        }
        failVpn(text)
    }

    private fun failVpn(message: String) {
        finishRunning()
        hideVpnPanel()
        tvStatus.text = message
    }

    // ---- 合并保存（两条通路共用） ----

    private data class ApplyResult(val corrected: Boolean, val startDate: String)

    private fun applySessions(sessions: List<ExpImporter.ExpSession>): ApplyResult {
        val repo = TimetableRepo(this)
        val timetable = repo.load()
            ?: throw ExpImporter.ExpImportException("请先在主页导入课表，再导入实验课")
        val merged = ExpImporter.merge(timetable, sessions)
        repo.save(merged)
        // 实验系统自带的官方周次是权威值：把按它校准出的开学日期存为本机权威值，
        // 之后重新导入主课表时，页面周次计数即使漂移也不会再冲掉它
        repo.expCalibratedStart = merged.startDate
        if (remember) saveCredentials() else clearCredentials()
        return ApplyResult(merged.startDate != timetable.startDate, merged.startDate)
    }

    private fun showDoneDialog(count: Int, result: ApplyResult) {
        val note = if (result.corrected) "\n检测到开学日期有偏差，已自动校正为 ${result.startDate}。" else ""
        MaterialAlertDialogBuilder(this)
            .setTitle("导入完成")
            .setMessage("已把 $count 条实验课合并到课表，返回主页即可看到。$note")
            .setCancelable(false)
            .setPositiveButton("好的") { _, _ -> finish() }
            .show()
    }

    // ---------- 界面状态 ----------

    private fun showVpnPanel() {
        formScroll.isVisible = false
        vpnPanel.isVisible = true
    }

    private fun hideVpnPanel() {
        vpnPanel.isVisible = false
        formScroll.isVisible = true
    }

    private fun finishRunning() {
        running = false
        btnImport.isEnabled = true
        progress.isVisible = false
        vpnPhase = VpnPhase.IDLE
        ui.removeCallbacks(vpnPoll)
        ui.removeCallbacks(vpnWatchdog)
        ui.removeCallbacks(vpnLoadWatchdog)
    }

    private fun onLeave() {
        if (running) {
            running = false
            ui.removeCallbacksAndMessages(null)
            webView.stopLoading()
        }
        finish()
    }

    // ---------- 账号密码 ----------

    private fun directErrorMessage(e: Exception): String {
        if (e is ExpImporter.ExpImportException) return e.message ?: "导入失败，请稍后重试"
        val raw = e.message.orEmpty()
        return when {
            e is org.json.JSONException ->
                "实验课系统返回的不是有效数据（可能要求验证码或会话失效），请稍后重试"
            raw.contains("took too long", true) || raw.contains("timed out", true) ||
                raw.contains("Failed to connect", true) || raw.contains("ECONNREFUSED", true) ||
                raw.contains("Network is unreachable", true) || raw.contains("UnknownHost", true) ||
                raw.contains("Unable to resolve host", true) ->
                "连不上实验课系统（校内直连失败）。如果在校外，请切换到“校外（VPN）”模式后重试。"
            raw.isBlank() -> "导入失败，请稍后重试"
            else -> raw
        }
    }

    private fun saveCredentials() {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ID, sid)
            .putString(KEY_PWD, pwd)
            .putBoolean(KEY_REMEMBER, true)
            .apply()
    }

    private fun clearCredentials() {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ID, sid)
            .remove(KEY_PWD)
            .putBoolean(KEY_REMEMBER, false)
            .apply()
    }

    companion object {
        private const val PREFS = "exp_import"
        private const val KEY_ID = "student_id"
        private const val KEY_PWD = "password"
        private const val KEY_REMEMBER = "remember_password"
        private const val KEY_MODE = "connect_mode"
        private const val VPN_LOAD_TIMEOUT_MS = 25_000L
        private const val VPN_FETCH_TIMEOUT_MS = 40_000L
    }
}

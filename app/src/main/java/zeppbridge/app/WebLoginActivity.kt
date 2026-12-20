package zeppbridge.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import zeppbridge.core.ZeppClient

/**
 * Sign-in pages shown inside the app. The app never sees the password.
 *
 * - MODE_XIAOMI: Xiaomi's own OAuth page for Zepp Life. Xiaomi sends the page to
 *   [ZeppClient.XIAOMI_REDIRECT] with ?code=..., which is caught here and handed back.
 * - MODE_ZEPP: removed. Zepp's web page led to its account-management page.
 *
 * Google refuses sign-in inside an app's web view, so Google accounts use the Chrome route instead.
 */
class WebLoginActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var hintView: TextView
    private var mode = MODE_ZEPP
    private var client = zeppbridge.core.XiaomiClient.ZEPP_LIFE
    private var finished = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_XIAOMI
        client = runCatching { zeppbridge.core.XiaomiClient.valueOf(intent.getStringExtra(EXTRA_CLIENT) ?: "") }
            .getOrDefault(zeppbridge.core.XiaomiClient.ZEPP_LIFE)
        if (mode != MODE_XIAOMI) {
            // The Zepp web route opened Zepp's account-management page (erase data, delete account).
            // It is removed; only Xiaomi's own sign-in page is ever shown here.
            setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_ERROR, "この入り方は使えなくなりました。"))
            finish()
            return
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hintView = TextView(this).apply {
            text = if (mode == MODE_XIAOMI) {
                "Zepp Lifeとつないだ Xiaomi アカウントでサインインしてください。終わると自動でアプリに戻ります。"
            } else {
                "Zepp Lifeと同じアカウントでサインインしてください。Xiaomiで入っている場合は、ページの中のXiaomiのボタンを選んでください。終わると自動で戻ります。戻らないときは下のボタンを押してください。"
            }
            setPadding(24, 16, 24, 8)
        }
        root.addView(hintView)
        if (mode == MODE_ZEPP) {
            root.addView(Button(this).apply {
                text = "サインインが終わった"
                setOnClickListener { if (!tryCookies()) searchPageStorage(report = true) }
            })
        }
        root.addView(Button(this).apply {
            text = "やめる"
            setOnClickListener { fail("サインインをやめました。") }
        })
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (handleUrl(url)) return true
                if (!isAllowed(request.url)) {
                    hintView.text = "Xiaomiのサインイン以外のページは開きません(${request.url.host})。"
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (handleUrl(url)) {
                    view.stopLoading()
                } else if (!isAllowed(Uri.parse(url))) {
                    view.stopLoading()
                    fail("Xiaomiのサインイン以外のページに進みそうになったので止めました(${Uri.parse(url).host})。")
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (mode == MODE_ZEPP && !tryCookies()) searchPageStorage(report = false)
                if (url.contains("accounts.google.com")) {
                    hintView.text = "Googleはこの画面でのサインインを受け付けません。前の画面の「Googleで入る(Chromeを使う)」を使ってください。"
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && !finished && !request.url.toString().startsWith(client.redirect)) {
                    hintView.text = "ページを開けませんでした(${error.description})。通信を確かめて、やり直してください。"
                }
            }
        }
        root.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.padForSystemBars()
        setContentView(root)
        web.loadUrl(client.authorizeUrl)
    }

    /** Only Xiaomi's sign-in pages may load here; never Zepp's account pages. */
    private fun isAllowed(uri: Uri): Boolean {
        if (uri.scheme != "https") return false
        val host = uri.host ?: return false
        return host == "account.xiaomi.com" || host.endsWith(".account.xiaomi.com") ||
            host.endsWith(".xiaomi.com") || host.endsWith(".mi.com")
    }

    /** Returns true when the URL was ours to handle (the page should not load it). */
    private fun handleUrl(url: String): Boolean {
        if (finished) return true
        if (mode == MODE_XIAOMI && url.startsWith(client.redirect)) {
            val q = ZeppClient.queryParams(url)
            val code = q["code"]
            if (code.isNullOrBlank()) {
                fail("Xiaomiからコードが返ってきませんでした(${q["error"] ?: q.keys.joinToString().ifBlank { "理由不明" }})。")
            } else {
                finished = true
                setResult(RESULT_OK, Intent().putExtra(EXTRA_XIAOMI_CODE, code).putExtra(EXTRA_CLIENT, client.name))
                finish()
            }
            return true
        }
        return false
    }

    /**
     * Zepp's newer web pages may keep the sign-in in the page's storage instead of a cookie.
     * Reads cookies, localStorage and sessionStorage of the page and looks for an app token.
     * With [report], shows which names were found (never their values) so a miss can be diagnosed.
     */
    private fun searchPageStorage(report: Boolean) {
        if (finished) return
        val js = "(function(){var o={c:document.cookie,l:{},s:{}};try{for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);o.l[k]=localStorage.getItem(k)}}catch(e){}" +
            "try{for(var j=0;j<sessionStorage.length;j++){var q=sessionStorage.key(j);o.s[q]=sessionStorage.getItem(q)}}catch(e){}return JSON.stringify(o)})()"
        web.evaluateJavascript(js) { raw ->
            if (finished) return@evaluateJavascript
            val text = TokenParsing.unquoteJs(raw ?: "")
            val found = TokenParsing.fromAnyText(text)
            if (found != null) {
                finished = true
                setResult(RESULT_OK, Intent().putExtra(EXTRA_TOKEN, found.first).putExtra(EXTRA_USER_ID, found.second))
                finish()
            } else if (report) {
                val names = TokenParsing.storageNames(text)
                hintView.text = "まだサインインの情報が見つかりません。ページでサインインを終えてから、もう一度押してください。\n" +
                    "ページ: ${web.url?.substringBefore('?') ?: "?"}\n見つかった項目名: ${names.ifBlank { "なし" }}"
            }
        }
    }

    private fun tryCookies(): Boolean {
        if (finished) return true
        val cookies = COOKIE_HOSTS.mapNotNull { CookieManager.getInstance().getCookie(it) }.joinToString(";")
        val session = TokenParsing.fromCookies(cookies) ?: return false
        finished = true
        setResult(RESULT_OK, Intent().putExtra(EXTRA_TOKEN, session.first).putExtra(EXTRA_USER_ID, session.second))
        finish()
        return true
    }

    private fun fail(message: String) {
        finished = true
        setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_ERROR, message))
        finish()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    companion object {
        val COOKIE_HOSTS = listOf("https://user.huami.com", "https://huami.com", "https://user.zepp.com", "https://zepp.com")
        const val EXTRA_MODE = "mode"
        const val MODE_XIAOMI = "xiaomi"
        const val MODE_ZEPP = "zepp"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_USER_ID = "user_id"
        const val EXTRA_XIAOMI_CODE = "xiaomi_code"
        const val EXTRA_CLIENT = "client"
        const val EXTRA_ERROR = "error"

        fun intent(context: Context, mode: String, client: zeppbridge.core.XiaomiClient = zeppbridge.core.XiaomiClient.ZEPP_LIFE) =
            Intent(context, WebLoginActivity::class.java).putExtra(EXTRA_MODE, mode).putExtra(EXTRA_CLIENT, client.name)
    }
}

/** Reads a Zepp app token and user id from cookies or page storage. */
object TokenParsing {
    /** evaluateJavascript returns a JSON string literal; undo that quoting. */
    fun unquoteJs(raw: String): String {
        if (raw.length < 2 || !raw.startsWith("\"")) return raw
        return raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
    }

    private val cookieField = Regex("\"c\":\"([^\"]*)\"")
    private val tokenRe = Regex(""""?(?:app_token|apptoken|appToken)"?\s*[:=]\s*"?([A-Za-z0-9_\-.~+/=]{20,})""")
    private val uidRe = Regex(""""?(?:user_id|userid|userId|uid)"?\s*[:=]\s*"?(\d{5,})""")
    private val keyRe = Regex(""""([A-Za-z0-9_\-.:]{2,60})":""")

    /** Finds an app token (and user id) anywhere in a text such as cookies or stored JSON. */
    fun fromAnyText(text: String): Pair<String, String?>? {
        fromCookies(cookieField.find(text)?.groupValues?.get(1) ?: "")?.let { return it }
        val flat = text.replace("\\\"", "\"").replace("\\", "")
        val token = tokenRe.find(flat)?.groupValues?.get(1) ?: return null
        val uid = uidRe.find(flat)?.groupValues?.get(1)
        return token to uid
    }

    /** Cookie and storage names only, for a diagnosis line. */
    fun storageNames(text: String): String {
        val cookies = cookieField.find(text)?.groupValues?.get(1).orEmpty()
            .split(';').map { it.trim().substringBefore('=') }.filter { it.isNotBlank() }
        val keys = keyRe.findAll(text).map { it.groupValues[1] }
            .filter { it != "c" && it != "l" && it != "s" }.toList()
        return (cookies + keys).distinct().take(25).joinToString()
    }

    /** Returns (appToken, userId?) from a cookie header. */
    fun fromCookies(cookies: String): Pair<String, String?>? {
        val map = cookies.split(';').mapNotNull {
            val kv = it.trim()
            if (!kv.contains('=')) null else kv.substringBefore('=') to kv.substringAfter('=')
        }.toMap()
        map["hm-user-login-info"]?.let { raw ->
            val text = Uri.decode(raw.replace("%2C", ","))
            val token = Regex("\"app_token\"\\s*:\\s*\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            val uid = Regex("\"user_id\"\\s*:\\s*\"?(\\d+)").find(text)?.groupValues?.get(1)
            if (token != null) return token to uid
        }
        val token = map["apptoken"]?.takeIf { it.isNotBlank() } ?: return null
        val uid = listOf("userid", "user_id", "uid").firstNotNullOfOrNull { map[it]?.takeIf { v -> v.isNotEmpty() && v.all(Char::isDigit) } }
        return token to uid
    }
}

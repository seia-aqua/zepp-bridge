package zeppbridge.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Lets the person sign in on Zepp's own web page (this also works for Xiaomi-account sign-ins),
 * then reads the "apptoken" cookie that the page sets. The app never sees the password.
 */
class WebLoginActivity : Activity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val hint = TextView(this).apply {
            text = "Zepp Lifeと同じアカウントでサインインしてください。終わると自動で戻ります。戻らないときは下のボタンを押してください。\nGoogleでのサインインはこの画面では使えません(Googleがアプリ内の画面を断るため)。Googleで使っている場合は、Zeppのアカウントにメールとパスワードを設定して、前の画面の「メールか電話番号でサインイン」を使ってください。"
            setPadding(24, 16, 24, 8)
        }
        val done = Button(this).apply {
            text = "サインインが終わった"
            setOnClickListener { if (!tryFinish()) hint.text = "まだトークンが見つかりません。ページでサインインを終えてからもう一度押してください。" }
        }
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                tryFinish()
            }
        }
        root.addView(hint)
        root.addView(done)
        root.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.padForSystemBars()
        setContentView(root)
        web.loadUrl(START_URL)
    }

    private fun tryFinish(): Boolean {
        val cookies = COOKIE_HOSTS.mapNotNull { CookieManager.getInstance().getCookie(it) }.joinToString(";")
        val map = cookies.split(';').mapNotNull {
            val kv = it.trim()
            if (!kv.contains('=')) null else kv.substringBefore('=') to kv.substringAfter('=')
        }.toMap()
        val token = map["apptoken"]?.takeIf { it.isNotBlank() } ?: return false
        val userId = listOf("userid", "user_id", "uid").firstNotNullOfOrNull { map[it]?.takeIf { v -> v.all(Char::isDigit) } }
        setResult(RESULT_OK, Intent().putExtra(EXTRA_TOKEN, token).putExtra(EXTRA_USER_ID, userId))
        finish()
        return true
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    companion object {
        const val START_URL = "https://user.huami.com/privacy2/index.html"
        val COOKIE_HOSTS = listOf("https://user.huami.com", "https://huami.com", "https://user.zepp.com", "https://zepp.com")
        const val EXTRA_TOKEN = "token"
        const val EXTRA_USER_ID = "user_id"
    }
}

package zeppbridge.app

import android.webkit.CookieManager
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import zeppbridge.core.XiaomiClient
import zeppbridge.core.ZeppClient
import zeppbridge.core.ZeppSession
import java.time.LocalDate
import java.time.ZoneId

class MainActivity : ComponentActivity() {
    private lateinit var store: Store
    private lateinit var health: HealthReader
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var autoButton: Button
    private var lastAnalysis: String = ""
    private var sendAfterLogin = false

    private val permissionLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { granted ->
        log("Health Connectで許可された項目: ${granted.size} 個")
        refreshStatus()
    }

    private val webLoginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val xiaomiCode = data?.getStringExtra(WebLoginActivity.EXTRA_XIAOMI_CODE)
        val token = data?.getStringExtra(WebLoginActivity.EXTRA_TOKEN)
        when {
            xiaomiCode != null -> {
                val thenSend = sendAfterLogin
                val client = runCatching { XiaomiClient.valueOf(data.getStringExtra(WebLoginActivity.EXTRA_CLIENT) ?: "") }
                    .getOrDefault(XiaomiClient.ZEPP_LIFE)
                sendAfterLogin = false
                runIo(if (thenSend) "サインインして送っています…" else "XiaomiのサインインをZeppに渡しています…", errorTitle = "Xiaomiでのサインインに失敗") {
                    val session = ZeppClient(log = ::logFromIo).loginWithXiaomiCode(xiaomiCode, client = client, deviceId = store.loginDeviceId)
                    store.session = session
                    store.loginRoute = "Xiaomi・${client.label}・専用の端末ID"
                    store.loginClient = client.name
                    withContext(Dispatchers.Main) { CookieManager.getInstance().flush() }
                    if (!thenSend) {
                        return@runIo if (client == XiaomiClient.ZEPP_LIFE) "サインインしました(ID ${session.userId})。"
                        else "サインインしました(${client.label}、ID ${session.userId})。\n${relogReadiness()}\nZepp Lifeを開いて少し使ってから、「昨日の分だけ送る(テスト)」を試してください。"
                    }
                    val lines = ArrayList<String>()
                    val engine = SyncEngine(this) { lines += it; logFromIo(it) }
                    val ok = engine.sync(engine.lastDays())
                    val sent = lines.any { it.contains(": 送りました") }
                    if (ok && sent) store.testPassed = true
                    (if (ok) "送り終わりました。" else "一部うまくいきませんでした。") +
                        "\nZepp Lifeで送った日を開いて、表示されるか確かめてください。\n\n" +
                        lines.joinToString("\n")
                }
            }
            token != null -> finishWebLogin(token, data.getStringExtra(WebLoginActivity.EXTRA_USER_ID))
            else -> {
                sendAfterLogin = false
                val why = data?.getStringExtra(WebLoginActivity.EXTRA_ERROR) ?: "サインインの画面が途中で閉じられました。"
                showError("サインインできませんでした", why)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        health = HealthReader(this)
        buildUi()
        refreshStatus()
        if (store.lastStatus.isNotBlank()) log("前回: ${store.lastStatus}")
        handleHandOff(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleHandOff(intent)
    }

    /** zeppbridge://login?t=APP_TOKEN&u=USER_ID, sent from Chrome after a Google sign-in. */
    private fun handleHandOff(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "zeppbridge" || uri.host != "login") return
        intent.data = null
        val token = uri.getQueryParameter("t")?.trim().orEmpty()
        val uid = uri.getQueryParameter("u")?.trim().orEmpty()
        if (token.isEmpty() || token == "undefined") {
            showError("受け取れませんでした", "Chromeからトークンが届きませんでした。Zeppのページでサインインを終えてから、もう一度試してください。")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Chromeからのサインインを使いますか?")
            .setMessage("Zeppのサインイン情報が届きました" + (if (uid.isNotEmpty()) "(ID $uid)" else "") + "。自分で操作して届いたものなら「使う」を押してください。")
            .setPositiveButton("使う") { _, _ -> finishWebLogin(token, uid.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }) }
            .setNegativeButton("使わない", null)
            .show()
    }

    private fun buildUi() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun section(title: String) = col.addView(TextView(this).apply {
            text = title
            textSize = 17f
            setPadding(0, pad, 0, pad / 3)
        })
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { onClick() }
            col.addView(this)
        }

        col.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 22f
            setPadding(0, 0, 0, pad / 2)
        })
        status = TextView(this).apply { textSize = 14f }
        col.addView(status)

        section("1. Zepp Lifeにサインイン")
        col.addView(TextView(this).apply {
            text = "Zeppは同じアプリとしては1か所しかサインインできません。Zepp BridgeはZeppアプリとしてサインインするので、Zepp Lifeはサインインしたまま使えます。"
        })
        button("Xiaomiアカウントでサインイン") {
            webLoginLauncher.launch(WebLoginActivity.intent(this, WebLoginActivity.MODE_XIAOMI, XiaomiClient.ZEPP_LIFE_CODE_AS_ZEPP))
        }
        button("予備: Xiaomiでサインイン(Zeppアプリの入口)") {
            webLoginLauncher.launch(WebLoginActivity.intent(this, WebLoginActivity.MODE_XIAOMI, XiaomiClient.ZEPP_APP))
        }
        button("Googleで入る(Chromeを使う)") { showGoogleSteps() }
        button("Zeppのメールか電話番号でサインイン(Zepp Lifeが切れる)") { showPasswordLogin() }
        button("サインアウト") {
            store.session = null
            store.loginClient = ""
            store.autoSync = false
            SyncWorker.cancel(this)
            log("サインアウトしました。")
            refreshStatus()
        }

        section("2. Health Connectの読み取りを許可")
        button("読み取りを許可する") { requestHealthPermissions() }
        button("データの提供元を調べる") { runIo("提供元を調べています…") { originsText() } }

        section("3. 送る前に確かめる")
        button("昨日のデータを見る(送らない)") { runIo("読み込み中…") { SyncEngine(this, ::logFromIo).preview(LocalDate.now().minusDays(1)) } }
        button("昨日の分だけ送る(テスト)") { confirmTestSend() }
        button("Zeppに入っているデータを解析(直近30日と昔のバンドの記録)") {
            runIo("Zeppから読み込み中…") {
                SyncEngine(this, ::logFromIo).analyse().also { lastAnalysis = it }
            }
        }
        button("解析結果を共有") { shareAnalysis() }

        section("4. 自動同期")
        autoButton = button("") { toggleAuto() }
        button("今すぐ同期(直近の日数ぶん)") {
            runIo("同期中…") {
                val lines = ArrayList<String>()
                val engine = SyncEngine(this) { lines += it; logFromIo(it) }
                val head = if (engine.sync(engine.lastDays())) "同期が終わりました。" else "同期の一部が失敗しました。"
                head + "\n\n" + lines.joinToString("\n")
            }
        }

        button("体重だけ送る(直近の日数ぶん)") {
            runIo("体重を送っています…") {
                val lines = ArrayList<String>()
                val engine = SyncEngine(this) { lines += it; logFromIo(it) }
                val head = if (engine.syncWeightsNow()) "体重の送信が終わりました。" else "体重の送信がうまくいきませんでした。"
                head + "\nZepp Lifeの体重の画面で確かめてください。\n\n" + lines.joinToString("\n")
            }
        }

        section("設定")
        val origin = labeled(col, "読み取る提供元(パッケージ名、空欄なら全部)", store.originPackage)
        val days = labeled(col, "さかのぼる日数(1〜7)", store.daysBack.toString(), InputType.TYPE_CLASS_NUMBER)
        val goal = labeled(col, "1日の歩数目標", store.stepGoal.toString(), InputType.TYPE_CLASS_NUMBER)
        val stride = labeled(col, "歩幅(cm)。空欄ならHealth Connectの距離を使う", if (store.strideCm > 0) store.strideCm.toString() else "", InputType.TYPE_CLASS_NUMBER)
        val host = labeled(col, "Zeppのサーバー(空欄なら自動)", store.hostOverride)
        val sleepMinutes = CheckBox(this).apply {
            text = "睡眠を分ごとのデータにも書く(推定の形式)"
            isChecked = store.sleepInMinuteData
            col.addView(this)
        }
        val weightsBox = CheckBox(this).apply {
            text = "体重も送る(Health ConnectのopenScaleの記録)"
            isChecked = store.sendWeights
            col.addView(this)
        }
        button("設定を保存") {
            store.originPackage = origin.text.toString()
            store.daysBack = days.text.toString().toIntOrNull() ?: 3
            store.stepGoal = goal.text.toString().toIntOrNull() ?: 8000
            store.strideCm = stride.text.toString().toIntOrNull() ?: 0
            store.hostOverride = host.text.toString()
            store.sleepInMinuteData = sleepMinutes.isChecked
            store.sendWeights = weightsBox.isChecked
            log("設定を保存しました。")
            refreshStatus()
        }

        section("記録")
        logView = TextView(this).apply {
            setTextIsSelectable(true)
            textSize = 13f
        }
        col.addView(logView)

        val scroll = ScrollView(this).apply { addView(col) }
        scroll.padForSystemBars()
        setContentView(scroll)
    }

    private fun labeled(parent: LinearLayout, label: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText {
        parent.addView(TextView(this).apply { text = label })
        return EditText(this).apply {
            setText(value)
            inputType = type
            isSingleLine = true
            parent.addView(this)
        }
    }

    /** Whether the app can sign in again by itself; names only, never cookie values. */
    private fun relogReadiness(): String {
        if (store.loginClient.isBlank()) return "切れたときの自動サインイン: できません(Xiaomiで入ったときだけ)"
        val names = runCatching { CookieManager.getInstance().getCookie("https://account.xiaomi.com") }.getOrNull()
            ?.split(";")?.map { it.substringBefore('=').trim() } ?: emptyList()
        return if ("passToken" in names) "切れたときの自動サインイン: できます(Xiaomiの記録あり)"
        else "切れたときの自動サインイン: たぶんできません(Xiaomiの記録が見つかりません)"
    }

    private fun refreshStatus() {
        val session = store.session
        val zepp = if (session == null) "Zepp: 未サインイン" else if (session.appName == ZeppSession.ZEPP_LIFE_APP && !session.web)
            "Zepp: サインイン済み (ID ${session.userId} / Zepp Lifeとして。このままだとZepp Lifeと取り合いになるので、Xiaomiでサインインし直してください)" else "Zepp: サインイン済み (ID ${session.userId} / ${session.host} / ${if (session.web) "Webとして" else if (session.appName == ZeppSession.ZEPP_APP) "Zeppアプリとして" else "Zepp Lifeとして"})"
        val hc = if (!health.isAvailable()) "Health Connect: 使えません(インストールか更新が必要)" else "Health Connect: 使えます"
        status.text = "$zepp" + (if (session != null && store.loginRoute.isNotBlank()) "\n入り方: ${store.loginRoute}" else "") +
            (if (session != null) "\n${relogReadiness()}" else "") + "\n$hc\n提供元: ${store.originPackage.ifBlank { "すべて" }}"
        autoButton.text = if (store.autoSync) "自動同期をオフにする(今はオン・6時間ごと)" else "自動同期をオンにする(今はオフ)"
        if (health.isAvailable()) {
            lifecycleScope.launch {
                val granted = runCatching { health.grantedPermissions() }.getOrDefault(emptySet())
                val ok = granted.containsAll(HealthReader.READ_PERMISSIONS)
                val bg = HealthReader.BACKGROUND_READ in granted
                status.append("\n読み取り許可: ${if (ok) "OK" else "まだ"} / バックグラウンド読み取り: ${if (bg) "OK" else "なし(自動同期に必要)"}")
            }
        }
    }

    private fun requestHealthPermissions() {
        if (!health.isAvailable()) {
            log("Health Connectが使えません。Playストアで「ヘルスコネクト」を入れるか更新してください。")
            return
        }
        permissionLauncher.launch(HealthReader.READ_PERMISSIONS + HealthReader.BACKGROUND_READ)
    }

    private fun showPasswordLogin() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0) }
        val account = EditText(this).apply { hint = "メールアドレス、または +81 から始まる電話番号"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
        val password = EditText(this).apply { hint = "パスワード"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        box.addView(account)
        box.addView(password)
        box.addView(TextView(this).apply { text = "Zepp独自のアカウント用です。XiaomiやGoogleのパスワードでは入れません。パスワードはZeppのサインイン用サーバーにだけ送り、アプリには保存しません。" })
        AlertDialog.Builder(this)
            .setTitle("Zepp Lifeにサインイン")
            .setView(box)
            .setPositiveButton("サインイン") { _, _ ->
                val a = account.text.toString()
                val p = password.text.toString()
                runIo("サインイン中…", errorTitle = "メールか電話番号でのサインインに失敗") {
                    val session = ZeppClient(log = ::logFromIo).login(a, p, deviceId = store.loginDeviceId)
                    store.session = session
                    store.loginClient = ""
                    store.loginRoute = "Zeppのメールか電話番号"
                    "サインインしました(ID ${session.userId})。"
                }
            }
            .setNegativeButton("やめる", null)
            .show()
    }

    private fun finishWebLogin(token: String, uidFromCookie: String?) {
        runIo("ユーザーIDを確認中…", errorTitle = "サインインの仕上げに失敗") {
            val host = store.hostOverride.ifBlank { ZeppSession.DEFAULT_HOST }
            val uid = uidFromCookie ?: ZeppClient(log = ::logFromIo).discoverUserId(token, host)
            if (uid == null) {
                withContext(Dispatchers.Main) { askUserId(token, host) }
                "ユーザーIDが自動で分かりませんでした。Zepp Lifeのプロフィールに出ている数字のIDを入れてください。"
            } else {
                store.session = ZeppSession(token, uid, host, web = true)
                "サインインしました(ID $uid)。"
            }
        }
    }

    private fun askUserId(token: String, host: String) {
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; hint = "例: 1234567890" }
        AlertDialog.Builder(this)
            .setTitle("Zepp LifeのユーザーID")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val uid = input.text.toString().trim()
                if (uid.isNotEmpty()) {
                    store.session = ZeppSession(token, uid, host, web = true)
                    log("サインインしました(ID $uid)。")
                    refreshStatus()
                }
            }
            .setNegativeButton("やめる", null)
            .show()
    }

    private fun confirmTestSend() {
        val day = LocalDate.now().minusDays(1)
        AlertDialog.Builder(this)
            .setTitle("昨日の分を送りますか?")
            .setMessage(
                "$day の歩数・心拍・睡眠をZepp Lifeに送ります。非公式の方法なので、Zeppのアカウントが制限されるおそれがあります。" +
                    "送ったあとZepp Lifeを開いて、正しく出ているか見てください。歩数はあとから減らせません。",
            )
            .setPositiveButton("送る") { _, _ ->
                runIo("送信中…") {
                    val lines = ArrayList<String>()
                    val ok = SyncEngine(this) { lines += it; logFromIo(it) }.sync(listOf(day), force = true)
                    val sent = lines.any { it.startsWith("$day: 送りました") }
                    val detail = "\n\n" + lines.joinToString("\n") + "\n\n(Zepp Bridge ${BuildInfo.version(this)} / サインイン: ${store.loginRoute.ifBlank { "不明" }})"
                    if (ok && sent) {
                        store.testPassed = true
                        "テスト送信が終わりました。Zepp Lifeで $day を開いて確かめてください。$detail"
                    } else if (ok) {
                        "送りませんでした。理由は下のとおりです。$detail"
                    } else {
                        "テスト送信は失敗しました。理由は下のとおりです。「共有」で送ってもらえれば原因を調べます。$detail"
                    }
                }
            }
            .setNegativeButton("やめる", null)
            .show()
    }

    private fun toggleAuto() {
        if (store.autoSync) {
            store.autoSync = false
            SyncWorker.cancel(this)
            log("自動同期をオフにしました。")
        } else {
            if (!store.testPassed) {
                log("先に「昨日の分だけ送る(テスト)」を試して、Zepp Lifeで正しく出るのを確かめてください。")
                return
            }
            store.autoSync = true
            SyncWorker.schedule(this)
            log("自動同期をオンにしました(6時間ごと、直近 ${store.daysBack} 日ぶん)。")
        }
        refreshStatus()
    }

    private suspend fun originsText(): String {
        val origins = health.recentOrigins(ZoneId.systemDefault())
        if (origins.isEmpty()) return "直近7日、Health Connectに歩数・睡眠・心拍のデータがありません。"
        return "直近7日にデータを書いたアプリ:\n" + origins.entries.joinToString("\n") { "・${it.key} (${it.value}件)" } +
            "\nHealth Syncは ${Store.HEALTH_SYNC} です。"
    }

    private fun shareAnalysis() {
        if (lastAnalysis.isBlank()) {
            log("先に「Zeppに入っているデータを解析」を押してください。")
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, lastAnalysis.take(50_000))
        }
        startActivity(Intent.createChooser(send, "解析結果を共有"))
    }

    /**
     * Runs [work] off the main thread with a "working" dialog, then shows the result in a dialog,
     * so the answer appears where the person is looking (the log at the bottom keeps a copy).
     */
    private fun runIo(start: String, errorTitle: String? = null, work: suspend () -> String) {
        log(start)
        val progress = AlertDialog.Builder(this)
            .setMessage(start)
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            var failed = false
            val result = try {
                withContext(Dispatchers.IO) { work() }
            } catch (e: Exception) {
                failed = true
                "失敗しました: ${e.message ?: e.javaClass.simpleName}"
            }
            progress.dismiss()
            log(result)
            refreshStatus()
            if (failed && errorTitle != null) {
                showError(errorTitle, result.removePrefix("失敗しました: "))
            } else {
                showResult(if (failed) "うまくいきませんでした" else "結果", result)
            }
        }
    }

    private fun showResult(title: String, text: String) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val view = TextView(this).apply {
            this.text = text
            setTextIsSelectable(true)
            textSize = 14f
            setPadding(pad, pad / 2, pad, 0)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("OK", null)
            .setNeutralButton("共有") { _, _ ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text.take(50_000))
                }, "結果を共有"))
            }
            .show()
    }

    private fun showError(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK", null).show()
    }

    private fun showGoogleSteps() {
        val steps = """
            Googleはアプリ内の画面でのサインインを受け付けないので、Chromeでサインインしてからアプリに渡します。
            
            1. 下の「コードをコピー」を押す。
            2. Chromeで何かのページをブックマークに追加し、そのブックマークを編集する。名前を zb に、URLをコピーしたコードに置きかえて保存する。
            3. 下の「Chromeで開く」を押し、ZeppのページでGoogleを選んでサインインする。
            4. サインインできたら、Chromeのアドレス欄に zb と入力し、出てきたブックマークの zb を押す。
            5. 「Zepp Bridgeに渡す」と出たら押す。アプリに戻って「使う」を押す。
            
            このページはZeppのアカウントの仕組みで、Zepp Lifeでも同じアカウントで入れるはずですが、まだ確かめていません。
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("Googleで入る")
            .setMessage(steps)
            .setPositiveButton("Chromeで開く") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(GOOGLE_START_URL)))
            }
            .setNeutralButton("コードをコピー") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Zepp Bridge", BOOKMARKLET))
                log("ブックマーク用のコードをコピーしました。手順の2から続けてください。")
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    companion object {
        const val GOOGLE_START_URL = "https://watchface.zepp.com/"

        /** Runs on the Zepp page in Chrome: reads the sign-in cookie and offers a link back to this app. */
        const val BOOKMARKLET = "javascript:(function(){var c=document.cookie,t,u,m=c.match(/hm-user-login-info=([^;]*)/);" +
            "if(m){try{var j=JSON.parse(decodeURIComponent(m[1].replace(/%2C/g,',')));j=j.token_info||j;t=j.app_token;u=j.user_id}catch(e){}}" +
            "if(!t){t=(c.match(/(?:^|; )apptoken=([^;]*)/)||[])[1];u=(c.match(/(?:^|; )userid=([^;]*)/)||[])[1]}" +
            "if(!t){alert('Zeppのサインイン情報が見つかりません。先にこのページでサインインしてください。');return}" +
            "var h='intent://login?t='+encodeURIComponent(t)+'&u='+encodeURIComponent(u||'')+'#Intent;scheme=zeppbridge;package=zeppbridge.app;end';" +
            "document.body.innerHTML='<p style=\"font-size:28px;padding:32px\"><a href=\"'+h+'\">Zepp Bridgeに渡す</a></p>'})()"
    }

    private fun logFromIo(line: String) {
        runOnUiThread { log(line) }
    }

    private fun log(line: String) {
        logView.append(line + "\n")
    }
}

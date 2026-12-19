package zeppbridge.app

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

    private val permissionLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { granted ->
        log("Health Connectで許可された項目: ${granted.size} 個")
        refreshStatus()
    }

    private val webLoginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val token = result.data?.getStringExtra(WebLoginActivity.EXTRA_TOKEN)
        if (token == null) {
            log("Webサインインは途中で閉じられました。")
            return@registerForActivityResult
        }
        val uid = result.data?.getStringExtra(WebLoginActivity.EXTRA_USER_ID)
        finishWebLogin(token, uid)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        health = HealthReader(this)
        buildUi()
        refreshStatus()
        if (store.lastStatus.isNotBlank()) log("前回: ${store.lastStatus}")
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
        button("メールか電話番号でサインイン") { showPasswordLogin() }
        button("Zeppのページでサインイン(Xiaomiアカウント用、Googleは不可)") { webLoginLauncher.launch(Intent(this, WebLoginActivity::class.java)) }
        button("サインアウト") {
            store.session = null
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
        button("Zeppに入っているデータを解析(30日)") {
            runIo("Zeppから読み込み中…") {
                SyncEngine(this, ::logFromIo).analyse().also { lastAnalysis = it }
            }
        }
        button("解析結果を共有") { shareAnalysis() }

        section("4. 自動同期")
        autoButton = button("") { toggleAuto() }
        button("今すぐ同期(直近の日数ぶん)") {
            runIo("同期中…") {
                val engine = SyncEngine(this, ::logFromIo)
                if (engine.sync(engine.lastDays())) "同期が終わりました。" else "同期の一部が失敗しました。上の記録を見てください。"
            }
        }

        section("設定")
        val origin = labeled(col, "読み取る提供元(パッケージ名、空欄なら全部)", store.originPackage)
        val days = labeled(col, "さかのぼる日数(1〜7)", store.daysBack.toString(), InputType.TYPE_CLASS_NUMBER)
        val goal = labeled(col, "1日の歩数目標", store.stepGoal.toString(), InputType.TYPE_CLASS_NUMBER)
        val host = labeled(col, "Zeppのサーバー(空欄なら自動)", store.hostOverride)
        val sleepMinutes = CheckBox(this).apply {
            text = "睡眠を分ごとのデータにも書く(推定の形式)"
            isChecked = store.sleepInMinuteData
            col.addView(this)
        }
        button("設定を保存") {
            store.originPackage = origin.text.toString()
            store.daysBack = days.text.toString().toIntOrNull() ?: 3
            store.stepGoal = goal.text.toString().toIntOrNull() ?: 8000
            store.hostOverride = host.text.toString()
            store.sleepInMinuteData = sleepMinutes.isChecked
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

    private fun refreshStatus() {
        val session = store.session
        val zepp = if (session == null) "Zepp: 未サインイン" else "Zepp: サインイン済み (ID ${session.userId} / ${session.host})"
        val hc = if (!health.isAvailable()) "Health Connect: 使えません(インストールか更新が必要)" else "Health Connect: 使えます"
        status.text = "$zepp\n$hc\n提供元: ${store.originPackage.ifBlank { "すべて" }}"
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
        box.addView(TextView(this).apply { text = "パスワードはZeppのサインイン用サーバーにだけ送り、アプリには保存しません。" })
        AlertDialog.Builder(this)
            .setTitle("Zepp Lifeにサインイン")
            .setView(box)
            .setPositiveButton("サインイン") { _, _ ->
                val a = account.text.toString()
                val p = password.text.toString()
                runIo("サインイン中…") {
                    val session = ZeppClient(log = ::logFromIo).login(a, p)
                    store.session = session
                    "サインインしました(ID ${session.userId})。"
                }
            }
            .setNegativeButton("やめる", null)
            .show()
    }

    private fun finishWebLogin(token: String, uidFromCookie: String?) {
        runIo("ユーザーIDを確認中…") {
            val host = store.hostOverride.ifBlank { ZeppSession.DEFAULT_HOST }
            val uid = uidFromCookie ?: ZeppClient(log = ::logFromIo).discoverUserId(token, host)
            if (uid == null) {
                withContext(Dispatchers.Main) { askUserId(token, host) }
                "ユーザーIDが自動で分かりませんでした。Zepp Lifeのプロフィールに出ている数字のIDを入れてください。"
            } else {
                store.session = ZeppSession(token, uid, host)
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
                    store.session = ZeppSession(token, uid, host)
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
                    val ok = SyncEngine(this, ::logFromIo).sync(listOf(day), force = true)
                    if (ok) {
                        store.testPassed = true
                        "テスト送信が終わりました。Zepp Lifeで $day を開いて確かめてください。"
                    } else {
                        "テスト送信は失敗しました。上の記録を見てください。"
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

    private fun runIo(start: String, work: suspend () -> String) {
        log(start)
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { work() }
            } catch (e: Exception) {
                "失敗しました: ${e.message ?: e.javaClass.simpleName}"
            }
            log(result)
            refreshStatus()
        }
    }

    private fun logFromIo(line: String) {
        runOnUiThread { log(line) }
    }

    private fun log(line: String) {
        logView.append(line + "\n")
    }
}

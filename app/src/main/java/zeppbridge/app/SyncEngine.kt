package zeppbridge.app

import android.content.Context
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import zeppbridge.core.Analysis
import zeppbridge.core.BandDataCodec
import zeppbridge.core.DayInput
import zeppbridge.core.XiaomiClient
import zeppbridge.core.ZeppClient
import zeppbridge.core.ZeppException
import zeppbridge.core.ZeppSession
import zeppbridge.core.Weights
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Reads days from Health Connect and sends them to Zepp Life. */
class SyncEngine(context: Context, private val log: (String) -> Unit) {
    private val store = Store(context)
    private val health = HealthReader(context)
    private val zepp = ZeppClient(log = log)
    private val zone: ZoneId = ZoneId.systemDefault()

    fun lastDays(): List<LocalDate> {
        val today = LocalDate.now(zone)
        return (store.daysBack - 1 downTo 0).map { today.minusDays(it.toLong()) }
    }

    /** Shows what would be sent for a day, without sending anything. */
    /** Reads a day and applies the distance setting. */
    private suspend fun readDay(date: LocalDate): DayInput {
        val day = health.readDay(date, zone, store.originPackage)
        val stride = store.strideCm
        return if (stride > 0) day.copy(distanceMeters = Math.round(day.totalSteps * stride / 100.0).toInt()) else day
    }

    suspend fun preview(date: LocalDate): String {
        val day = readDay(date)
        val raw = health.distanceRecords(date, zone, store.originPackage)
        val hcMeters = raw.sumOf { it.third }
        val hm = DateTimeFormatter.ofPattern("HH:mm").withZone(zone)
        val distNote = buildString {
            append("\n\n距離の内訳: Health Connectの記録 ${raw.size} 件、合計 ${Math.round(hcMeters)}m")
            if (raw.isNotEmpty()) {
                append(" (")
                append(raw.take(8).joinToString { "${hm.format(it.first)}〜${hm.format(it.second)} ${Math.round(it.third)}m" })
                if (raw.size > 8) append(" ほか")
                append(")")
            }
            append(if (store.strideCm > 0) "。設定の歩幅 ${store.strideCm}cm で計算して ${day.distanceMeters}m を送ります。" else "。今はこの値を送ります。設定で歩幅を入れると、歩数から計算した距離を送ります。")
        }
        val empty = day.totalSteps == 0 && day.sleepSessions.isEmpty() && day.heartRatePerMinute.none { it > 0 }
        val note = if (empty) {
            "\nHealth Connectにこの日のデータがありません。Health Syncで、Huawei HealthからHealth Connectへの同期がオンか確かめてください" +
                (if (store.originPackage.isNotBlank()) "(提供元を ${store.originPackage} に絞っています)" else "") + "。"
        } else ""
        return describe(day) + note + distNote + "\n(まだ何も送っていません)"
    }

    /**
     * Sends the given days. A day is skipped when nothing changed since the last send, when it has
     * no data, or when Zepp already holds more steps for it (Zepp only accepts higher step counts,
     * and a higher count there may come from a real Xiaomi band).
     */
    suspend fun sync(dates: List<LocalDate>, force: Boolean = false): Boolean {
        var session = store.session ?: run {
            log("Zeppにサインインしていません。")
            return false
        }
        var refreshed = false
        var allOk = true
        var i = 0
        while (i < dates.size) {
            val date = dates[i]
            if (i > 0) delay(2_000) // stay gentle with Zepp's servers
            try {
                val day = readDay(date)
                if (day.totalSteps == 0 && day.sleepSessions.isEmpty() && day.heartRatePerMinute.none { it > 0 }) {
                    log("$date: Health Connectにデータがないのでとばしました。")
                    i++; continue
                }
                val options = store.encodeOptions()
                val payload = BandDataCodec.dataJson(day, options)
                val fp = payload.hashCode()
                if (!force && store.sentFingerprint(date.toString()) == fp) {
                    log("$date: 前回送った内容と同じなのでとばしました。")
                    i++; continue
                }
                val existing = zeppSteps(session, date)
                if (existing != null && existing > day.totalSteps) {
                    log("$date: Zeppにはすでに $existing 歩あり、送る ${day.totalSteps} 歩より多いのでとばしました。")
                    i++; continue
                }
                log("$date: ${session.host} に送信します(歩数 ${day.totalSteps}、データ ${payload.length} 文字)。")
                val answer = zepp.uploadDay(session, payload, options.deviceId)
                store.setSentFingerprint(date.toString(), fp)
                val after = zeppSteps(session, date)
                log("$date: 送りました(Zeppの返事: $answer)。${describe(day)} / Zeppで読み直した歩数: ${after ?: "読めず"}")
                i++
            } catch (e: ZeppException) {
                log("$date: ${e.message}")
                if (e.tokenExpired) {
                    val renewed = if (refreshed) null else (zepp.refresh(session) ?: silentRelogin())
                    refreshed = true
                    if (renewed != null) {
                        session = renewed
                        store.session = renewed
                        log("$date: 新しいトークンでやり直します。")
                        continue // same date again
                    }
                    store.lastStatus = "Zeppのサインインが切れました。アプリでもう一度サインインしてください。"
                    log(if (session.loginToken == null) "このサインインには更新用のトークンがないので、もう一度サインインが必要です。" else "トークンを更新できませんでした。もう一度サインインしてください。")
                    return false
                }
                allOk = false
                i++
            } catch (e: SecurityException) {
                log("$date: Health Connectの読み取りが許可されていません(${e.message})。")
                return false
            } catch (e: Exception) {
                allOk = false
                log("$date: 失敗しました(${e.javaClass.simpleName}: ${e.message})。${e.stackTrace.take(3).joinToString(" < ") { "${it.fileName}:${it.lineNumber}" }}")
                i++
            }
        }
        if (store.sendWeights) allOk = syncWeights() && allOk
        return allOk
    }

    /** Sends weighings even when the setting is off (the button). */
    suspend fun syncWeightsNow(): Boolean = syncWeights()

    /**
     * Sends the weighings of the last days that Zepp Life does not have yet. Zepp's own records are
     * read first, so a weighing already there (from the Zepp scale itself) is not added twice.
     */
    private suspend fun syncWeights(): Boolean {
        var session = store.session ?: run { log("体重: Zeppにサインインしていません。"); return false }
        var retried = false
        while (true) {
            try {
                val now = java.time.Instant.now()
                val zeppRecords = zepp.readWeightRecords(session, 0, now.epochSecond + 60)
                val zeppTimes = zeppRecords.mapNotNull { (it["generatedTime"] as? JsonPrimitive)?.content?.toLongOrNull() }
                // Reach back to the newest weighing Zepp has (up to 90 days), so a gap is filled.
                val recent = LocalDate.now(zone).minusDays(store.daysBack.toLong()).atStartOfDay(zone).toInstant()
                val oldest = now.minusSeconds(90L * 86_400)
                val newestZepp = zeppTimes.maxOrNull()?.let { java.time.Instant.ofEpochSecond(it).minusSeconds(3600) }
                val from = listOfNotNull(recent, newestZepp?.coerceAtLeast(oldest) ?: oldest.takeIf { zeppTimes.isEmpty() }).minOrNull() ?: recent
                val fmtDay = DateTimeFormatter.ofPattern("M/d").withZone(zone)
                val health = this.health.readWeights(from, now, "")
                if (health.isEmpty()) {
                    log("体重: Health Connectに ${fmtDay.format(from)} 以降の体重の記録はありません(Zeppの最新は ${newestZepp?.let { fmtDay.format(it.plusSeconds(3600)) } ?: "なし"})。")
                    return true
                }
                val todo = Weights.missing(health, zeppTimes)
                if (todo.isEmpty()) {
                    log("体重: 新しい記録はありません(Health Connectの ${health.size} 件はZeppにあります)。")
                    return true
                }
                val source = Weights.sourceFrom(zeppRecords, store.deviceId)
                val fmt = DateTimeFormatter.ofPattern("M/d HH:mm").withZone(zone)
                log("体重: ${todo.size} 件を送ります(" + todo.joinToString {
                    "${fmt.format(java.time.Instant.ofEpochSecond(it.timeSec))} ${"%.1f".format(it.kg)}kg" +
                        (it.fatPercent?.let { f -> " 体脂肪${"%.1f".format(f)}%" } ?: "")
                } + "、提供元 ${todo.map { it.origin }.distinct().joinToString()})。")
                val answer = zepp.addWeights(session, todo, source)
                val after = zepp.readWeightRecords(session, 0, now.epochSecond + 60)
                    .mapNotNull { (it["generatedTime"] as? JsonPrimitive)?.content?.toLongOrNull() }
                val landed = todo.count { w -> after.any { kotlin.math.abs(it - w.timeSec) <= 60 } }
                log("体重: 送りました(Zeppの返事: ${answer.ifBlank { "空" }})。読み直すと $landed / ${todo.size} 件ありました。")
                return landed == todo.size
            } catch (e: ZeppException) {
                log("体重: ${e.message}")
                if (!e.tokenExpired || retried) return false
                retried = true
                session = zepp.refresh(session)?.also { store.session = it } ?: silentRelogin() ?: return false
            } catch (e: SecurityException) {
                log("体重: Health Connectの体重の読み取りが許可されていません。「読み取りを許可する」を押してください。")
                return false
            }
        }
    }

    /** Reads what Zepp holds for recent days and explains it, to check the guessed parts. */
    suspend fun analyse(days: Long = 30): String {
        val session = store.session ?: return "Zeppにサインインしていません。"
        return try {
            analyseWith(session, days)
        } catch (e: ZeppException) {
            if (!e.tokenExpired) throw e
            log(e.message ?: "Zeppのサインインが切れました。")
            val renewed = zepp.refresh(session)?.also { store.session = it } ?: silentRelogin() ?: throw e
            analyseWith(renewed, days)
        }
    }

    private suspend fun analyseWith(session: ZeppSession, days: Long): String {
        val to = LocalDate.now(zone)
        val recent = zepp.readBandData(session, to.minusDays(days), to, "detail")
        val out = StringBuilder()
        out.append("【直近${days}日の歩数・睡眠・心拍】\n").append(Analysis.format(Analysis.report(recent)))
        val nowSec = System.currentTimeMillis() / 1000
        val weights = try {
            zepp.readWeights(session, nowSec - days * 86_400, nowSec)
        } catch (e: ZeppException) {
            if (e.tokenExpired) throw e
            null
        }
        out.append("\n【直近${days}日の体重】\n")
        when {
            weights == null -> out.append("読めませんでした(体重は別の場所に保存されています)。\n")
            weights.isEmpty() -> out.append("ありません。\n")
            else -> {
                val fmt = java.time.format.DateTimeFormatter.ofPattern("M/d HH:mm").withZone(zone)
                out.append("${weights.size} 件。新しい順: ")
                out.append(weights.take(5).joinToString { "${fmt.format(java.time.Instant.ofEpochSecond(it.first))} ${"%.1f".format(it.second)}kg" })
                out.append("\n")
            }
        }

        // Days recorded by a real band, to compare with what this app writes. Looks back up to
        // six years in half-year steps, using the light summary query, and stops at the newest hit.
        val bandDays = ArrayList<LocalDate>()
        var end = to.minusDays(days + 1)
        var steps = 0
        while (bandDays.isEmpty() && steps < 12) {
            val start = end.minusDays(181)
            val rows = try {
                zepp.readBandData(session, start, end, "summary")
            } catch (e: ZeppException) {
                if (e.tokenExpired) throw e
                log("過去データの検索で失敗 ($start〜$end): ${e.message}"); break
            }
            for (r in Analysis.report(rows)) {
                if (r.sleepStages.isNotEmpty()) runCatching { LocalDate.parse(r.date) }.getOrNull()?.let { bandDays += it }
            }
            end = start.minusDays(1)
            steps++
            delay(1_000)
        }
        if (bandDays.isEmpty()) {
            out.append("\n【昔のバンドの記録】\n睡眠の段階が入った日は見つかりませんでした(6年前まで)。\n")
        } else {
            val picks = bandDays.sortedDescending().take(3)
            out.append("\n【昔のバンドの記録(睡眠のある日 ${bandDays.size} 日のうち新しい3日)】\n")
            for (d in picks) {
                val rows = zepp.readBandData(session, d, d, "detail")
                out.append(Analysis.format(Analysis.report(rows)))
                delay(1_000)
            }
        }
        return out.toString()
    }

    /**
     * Signs in to Zepp again without a page, using the Xiaomi sign-in that this app's web view keeps.
     * Zepp Life signs this app out when it is used; this brings the app back in without Zepp Life noticing.
     */
    suspend fun silentRelogin(): ZeppSession? {
        val client = runCatching { XiaomiClient.valueOf(store.loginClient) }.getOrNull()
        if (client == null) {
            log("自動でサインインし直せません(Xiaomiで入ったときだけできます)。")
            return null
        }
        val cookies = try {
            withContext(Dispatchers.Main) { CookieManager.getInstance() }
        } catch (e: Exception) {
            log("自動でサインインし直せません(Webの記録を開けませんでした: ${e.javaClass.simpleName})。")
            return null
        }
        log("Xiaomiの記録を使って、自動でサインインし直します…")
        val code = zepp.xiaomiCodeSilently(client) { url -> cookies.getCookie(url) } ?: return null
        return try {
            val s = zepp.loginWithXiaomiCode(code, client = client, deviceId = store.loginDeviceId)
            store.session = s
            log("自動でサインインし直しました。")
            s
        } catch (e: ZeppException) {
            log("自動のサインインし直しに失敗: ${e.message}")
            null
        }
    }

    private fun zeppSteps(session: zeppbridge.core.ZeppSession, date: LocalDate): Int? {
        return try {
            val data = zepp.readBandData(session, date, date, "summary")
            val day = data.firstOrNull() as? JsonObject ?: return null
            val summary = Analysis.decodeSummary(day["summary"]) ?: return null
            ((summary["stp"] as? JsonObject)?.get("ttl") as? JsonPrimitive)?.intOrNull
        } catch (e: ZeppException) {
            if (e.tokenExpired) throw e
            log("$date: Zeppの今の歩数を読めませんでした(${e.message})。")
            null
        } catch (e: Exception) {
            log("$date: Zeppの今の歩数を読めませんでした(${e.javaClass.simpleName}: ${e.message})。")
            null
        }
    }

    private fun describe(day: DayInput): String {
        val hm = DateTimeFormatter.ofPattern("HH:mm").withZone(zone)
        val sleep = day.mainSleep
        val sleepText = if (sleep == null) "睡眠なし" else {
            val min = (sleep.endSec - sleep.startSec) / 60
            "睡眠 ${hm.format(java.time.Instant.ofEpochSecond(sleep.startSec))}〜${hm.format(java.time.Instant.ofEpochSecond(sleep.endSec))} (${min / 60}時間${min % 60}分、段階${sleep.stages.size}個)"
        }
        val hrMinutes = day.heartRatePerMinute.count { it > 0 }
        return "${day.date}: 歩数 ${day.totalSteps}、距離 ${day.distanceMeters}m、活動カロリー ${day.activeCaloriesKcal}kcal、" +
            "心拍 ${hrMinutes}分ぶん、安静時心拍 ${if (day.restingHeartRate > 0) day.restingHeartRate else "なし"}、$sleepText"
    }
}

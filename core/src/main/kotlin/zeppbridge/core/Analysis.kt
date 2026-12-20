package zeppbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Base64

/** A readable look at what the cloud holds for each day, to check the guessed parts of the format. */
data class DayReport(
    val date: String,
    val steps: Int?,
    val sleepStartSec: Long?,
    val sleepEndSec: Long?,
    val sleepStages: List<Triple<Int, Int, Int>>, // start, stop, mode
    val heartRateMinutes: Int,
    /** Count of each per-minute kind byte. */
    val kindCounts: Map<Int, Int>,
    /** Count of each kind byte on minutes that fall inside a sleep stage, keyed by stage mode. */
    val kindsBySleepMode: Map<Int, Map<Int, Int>>,
    val summaryKeys: List<String>,
    /** Intensity bytes on minutes inside a sleep stage, keyed by stage mode. */
    val intensityBySleepMode: Map<Int, List<Int>> = emptyMap(),
    /** Minutes with a heart rate inside a sleep stage, keyed by stage mode. */
    val hrMinutesBySleepMode: Map<Int, Int> = emptyMap(),
    /** Intensity bytes of minutes outside sleep without steps, keyed by kind. */
    val intensityByKindAwake: Map<Int, List<Int>> = emptyMap(),
    /** summary.slp and summary.stp without the stage lists. */
    val slpText: String = "",
    val stpText: String = "",
    /** summary.v and data[0]'s did/src/tz, to compare where the day says it came from. */
    val metaText: String = "",
)

object Analysis {
    private val json = Json { ignoreUnknownKeys = true }

    fun decodeSummary(value: Any?): JsonObject? = when (value) {
        is JsonObject -> value
        is JsonPrimitive -> value.contentOrNull?.let { text ->
            runCatching { json.parseToJsonElement(String(Base64.getDecoder().decode(text))) as? JsonObject }.getOrNull()
                ?: runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        }
        else -> null
    }

    fun decodeBytes(value: Any?): ByteArray? {
        val text = (value as? JsonPrimitive)?.contentOrNull ?: return null
        return runCatching { Base64.getDecoder().decode(text) }.getOrNull()
    }

    fun report(days: JsonArray): List<DayReport> = days.mapNotNull { element ->
        val day = element as? JsonObject ?: return@mapNotNull null
        val date = day.str("date_time") ?: day.str("date") ?: "?"
        val summary = decodeSummary(day["summary"])
        val stp = summary?.get("stp") as? JsonObject
        val slp = summary?.get("slp") as? JsonObject
        val stages = (slp?.get("stage") as? JsonArray)?.mapNotNull { s ->
            val o = s as? JsonObject ?: return@mapNotNull null
            val start = (o["start"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val stop = ((o["stop"] ?: o["end"]) as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val mode = (o["mode"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            Triple(start, stop, mode)
        } ?: emptyList()

        val hr = decodeBytes(day["data_hr"])
        val hrMinutes = hr?.count { (it.toInt() and 0xFF) in 25..250 } ?: 0

        val minuteBytes = decodeBytes(day["data"])
            ?: ((day["data"] as? JsonArray)?.firstOrNull() as? JsonObject)?.let { decodeBytes(it["value"]) }
        val kindCounts = sortedMapOf<Int, Int>()
        val bySleep = sortedMapOf<Int, MutableMap<Int, Int>>()
        val intBySleep = sortedMapOf<Int, MutableList<Int>>()
        val hrBySleep = sortedMapOf<Int, Int>()
        val intAwake = sortedMapOf<Int, MutableList<Int>>()
        if (minuteBytes != null && minuteBytes.size % 3 == 0) {
            val minutes = minuteBytes.size / 3
            for (m in 0 until minutes) {
                val kind = minuteBytes[m * 3].toInt() and 0xFF
                val intensity = minuteBytes[m * 3 + 1].toInt() and 0xFF
                val stepsHere = minuteBytes[m * 3 + 2].toInt() and 0xFF
                kindCounts[kind] = (kindCounts[kind] ?: 0) + 1
                var inSleep = false
                for ((start, stop, mode) in stages) {
                    // Stage minutes count from the previous day's midnight.
                    if (m + 1440 in start..stop) {
                        inSleep = true
                        val map = bySleep.getOrPut(mode) { sortedMapOf() }
                        map[kind] = (map[kind] ?: 0) + 1
                        intBySleep.getOrPut(mode) { mutableListOf() } += intensity
                        if (hr != null && m < hr.size && (hr[m].toInt() and 0xFF) in 25..250) hrBySleep[mode] = (hrBySleep[mode] ?: 0) + 1
                    }
                }
                if (!inSleep && stepsHere == 0) intAwake.getOrPut(kind) { mutableListOf() } += intensity
            }
        }
        DayReport(
            date = date,
            steps = (stp?.get("ttl") as? JsonPrimitive)?.intOrNull,
            sleepStartSec = (slp?.get("st") as? JsonPrimitive)?.longOrNull,
            sleepEndSec = (slp?.get("ed") as? JsonPrimitive)?.longOrNull,
            sleepStages = stages,
            heartRateMinutes = hrMinutes,
            kindCounts = kindCounts,
            kindsBySleepMode = bySleep,
            summaryKeys = summary?.keys?.toList() ?: emptyList(),
            intensityBySleepMode = intBySleep,
            hrMinutesBySleepMode = hrBySleep,
            intensityByKindAwake = intAwake,
            slpText = slp?.filterKeys { it != "stage" }?.let { JsonObject(it).toString() } ?: "",
            stpText = stp?.filterKeys { it != "stage" }?.let { JsonObject(it).toString() } ?: "",
            metaText = buildString {
                append("v=").append(summary?.get("v")?.toString() ?: "-")
                val d0 = (day["data"] as? JsonArray)?.firstOrNull() as? JsonObject
                if (d0 != null) {
                    append(" did=").append(d0["did"]?.toString()?.let { if (it.length > 8) it.take(5) + "…" else it } ?: "-")
                    append(" src=").append(d0["src"]?.toString() ?: "-")
                    append(" tz=").append(d0["tz"]?.toString() ?: "-")
                }
                append(" source=").append(day["source"]?.toString() ?: "-")
                append(" type=").append(day["type"]?.toString() ?: "-")
                append(" 項目=").append(day.keys.joinToString("/"))
            },
        )
    }

    fun format(reports: List<DayReport>): String = buildString {
        if (reports.isEmpty()) {
            appendLine("この期間の歩数・睡眠・心拍はZeppにありません(体重は別に数えます)。")
            return@buildString
        }
        for (r in reports) {
            appendLine("■ ${r.date}")
            appendLine("  歩数: ${r.steps ?: "なし"} / 心拍のある分: ${r.heartRateMinutes}")
            if (r.sleepStartSec != null && r.sleepStartSec > 0) {
                appendLine("  睡眠: ${r.sleepStartSec} → ${r.sleepEndSec} (段階 ${r.sleepStages.size} 個)")
                appendLine("  段階(開始,終了,種類): ${r.sleepStages.take(12).joinToString { "(${it.first},${it.second},${it.third})" }}")
            }
            if (r.kindCounts.isNotEmpty()) {
                appendLine("  分ごとの種類: ${r.kindCounts.entries.joinToString { "0x%02X×%d".format(it.key, it.value) }}")
                for ((mode, counts) in r.kindsBySleepMode) {
                    appendLine("  睡眠mode $mode の分: ${counts.entries.joinToString { "0x%02X×%d".format(it.key, it.value) }}")
                    r.intensityBySleepMode[mode]?.let { appendLine("    強さ: ${spread(it)} / 心拍あり ${r.hrMinutesBySleepMode[mode] ?: 0}分") }
                }
                if (r.intensityByKindAwake.isNotEmpty()) {
                    appendLine("  睡眠の外(歩数なし)の強さ: " + r.intensityByKindAwake.entries.joinToString { "0x%02X %s".format(it.key, spread(it.value)) })
                }
            }
            appendLine("  summaryの項目: ${r.summaryKeys.joinToString()}")
            if (r.metaText.isNotEmpty()) appendLine("  出どころ: ${r.metaText}")
            if (r.slpText.isNotEmpty()) appendLine("  slp: ${r.slpText.take(400)}")
            if (r.stpText.isNotEmpty()) appendLine("  stp: ${r.stpText.take(300)}")
        }
    }

    /** "min/median/max (0:n 1-9:n 10-29:n 30+:n)" for a list of intensity bytes. */
    fun spread(values: List<Int>): String {
        if (values.isEmpty()) return "なし"
        val v = values.sorted()
        val b0 = v.count { it == 0 }
        val b1 = v.count { it in 1..9 }
        val b2 = v.count { it in 10..29 }
        val b3 = v.count { it >= 30 }
        return "${v.first()}/${v[v.size / 2]}/${v.last()} (0:$b0 1-9:$b1 10-29:$b2 30+:$b3)"
    }
}

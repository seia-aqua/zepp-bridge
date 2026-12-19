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
        if (minuteBytes != null && minuteBytes.size % 3 == 0) {
            val minutes = minuteBytes.size / 3
            for (m in 0 until minutes) {
                val kind = minuteBytes[m * 3].toInt() and 0xFF
                kindCounts[kind] = (kindCounts[kind] ?: 0) + 1
                for ((start, stop, mode) in stages) {
                    // Stage minutes count from the previous day's midnight.
                    if (m + 1440 in start..stop) {
                        val map = bySleep.getOrPut(mode) { sortedMapOf() }
                        map[kind] = (map[kind] ?: 0) + 1
                    }
                }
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
                }
            }
            appendLine("  summaryの項目: ${r.summaryKeys.joinToString()}")
        }
    }
}

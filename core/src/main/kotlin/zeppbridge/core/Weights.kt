package zeppbridge.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.abs
import kotlin.math.round

/** One weighing, from Health Connect (for example written by openScale). */
data class WeightEntry(
    val timeSec: Long,
    val kg: Double,
    /** Body fat in percent, when measured at the same time. */
    val fatPercent: Double? = null,
    /** The app that wrote it to Health Connect. */
    val origin: String = "",
)

/** Where a weight record says it came from; copied from the user's own scale records when there are some. */
data class WeightSource(
    val deviceId: String,
    val deviceSource: Int = 102,
    val deviceType: Int = 1,
    val source: Int = 1,
)

/**
 * Zepp Life's weight records: GET/POST /users/{uid}/members/-1/weightRecords.
 * The write format follows AlexxIT/SmartScaleConnect (pkg/zepp), which adds scale weights to Zepp:
 * a JSON array of {dataSource 1, deviceId, deviceSource, generatedTime, memberId "-1", userId,
 * weightType 0, summary {weight, fatRate, deviceType, source}}.
 */
object Weights {
    /** Weighings closer than this to one Zepp already has count as the same weighing. */
    const val SAME_WEIGHING_SEC = 10 * 60L

    /** The weighings Zepp does not have yet, oldest first. */
    fun missing(health: List<WeightEntry>, zeppTimesSec: Collection<Long>): List<WeightEntry> {
        val out = ArrayList<WeightEntry>()
        for (w in health.sortedBy { it.timeSec }) {
            if (w.kg !in 2.0..400.0) continue
            if (zeppTimesSec.any { abs(it - w.timeSec) <= SAME_WEIGHING_SEC }) continue
            if (out.any { abs(it.timeSec - w.timeSec) <= SAME_WEIGHING_SEC }) continue
            out += w
        }
        return out
    }

    /** The source fields of the newest record that has them, so new records look like the user's scale. */
    fun sourceFrom(records: List<JsonObject>, fallbackDeviceId: String): WeightSource {
        val rec = records
            .filter { (it["weightType"] as? JsonPrimitive)?.intOrNull ?: 0 == 0 }
            .maxByOrNull { (it["generatedTime"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L }
            ?: return WeightSource(fallbackDeviceId)
        val summary = rec["summary"] as? JsonObject
        return WeightSource(
            deviceId = (rec["deviceId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: fallbackDeviceId,
            deviceSource = (rec["deviceSource"] as? JsonPrimitive)?.intOrNull ?: 102,
            deviceType = (summary?.get("deviceType") as? JsonPrimitive)?.intOrNull ?: 1,
            source = (summary?.get("source") as? JsonPrimitive)?.intOrNull ?: 1,
        )
    }

    fun body(userId: String, entries: List<WeightEntry>, src: WeightSource): String = buildJsonArray {
        for (w in entries) {
            addJsonObject {
                put("dataSource", 1)
                put("deviceId", src.deviceId)
                put("deviceSource", src.deviceSource)
                put("generatedTime", w.timeSec)
                put("memberId", "-1")
                put("userId", userId)
                put("weightType", 0)
                putJsonObject("summary") {
                    put("weight", round1(w.kg))
                    w.fatPercent?.takeIf { it in 1.0..80.0 }?.let { put("fatRate", round1(it)) }
                    put("deviceType", src.deviceType)
                    put("source", src.source)
                }
            }
        }
    }.toString()

    private fun round1(v: Double): Double = round(v * 10) / 10.0

    fun items(answer: JsonObject?): List<JsonObject> =
        (answer?.get("items") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
}

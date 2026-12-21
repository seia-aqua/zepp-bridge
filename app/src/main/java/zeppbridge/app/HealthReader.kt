package zeppbridge.app

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import zeppbridge.core.DayBuilder
import zeppbridge.core.DayInput
import zeppbridge.core.Interval
import zeppbridge.core.Sample
import zeppbridge.core.SleepSession
import zeppbridge.core.SleepStage
import zeppbridge.core.SleepStageType
import zeppbridge.core.WeightEntry
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.reflect.KClass

/** Reads one day from Health Connect (read-only). */
class HealthReader(private val context: Context) {

    val client: HealthConnectClient by lazy { HealthConnectClient.getOrCreate(context) }

    fun isAvailable(): Boolean =
        HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

    suspend fun grantedPermissions(): Set<String> = client.permissionController.getGrantedPermissions()

    suspend fun readDay(date: LocalDate, zone: ZoneId, originPackage: String): DayInput {
        val start = date.atStartOfDay(zone).toInstant()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant()
        // A night that ends this morning starts the evening before.
        val sleepFrom = start.minusSeconds(18 * 3600)
        val origins = if (originPackage.isBlank()) emptySet() else setOf(DataOrigin(originPackage))

        val steps = readAll(StepsRecord::class, start, end, origins).map {
            Interval(it.startTime.epochSecond, it.endTime.epochSecond, it.count.toDouble())
        }
        val distance = readAll(DistanceRecord::class, start, end, origins).map {
            Interval(it.startTime.epochSecond, it.endTime.epochSecond, it.distance.inMeters)
        }
        val calories = readAll(ActiveCaloriesBurnedRecord::class, start, end, origins).map {
            Interval(it.startTime.epochSecond, it.endTime.epochSecond, it.energy.inKilocalories)
        }
        val hr = readAll(HeartRateRecord::class, start, end, origins).flatMap { rec ->
            rec.samples.map { Sample(it.time.epochSecond, it.beatsPerMinute.toInt()) }
        }
        val resting = readAll(RestingHeartRateRecord::class, start, end, origins).map {
            Sample(it.time.epochSecond, it.beatsPerMinute.toInt())
        }
        val sleep = readAll(SleepSessionRecord::class, sleepFrom, end, origins).map { rec ->
            SleepSession(
                startSec = rec.startTime.epochSecond,
                endSec = rec.endTime.epochSecond,
                stages = rec.stages.map { SleepStage(it.startTime.epochSecond, it.endTime.epochSecond, mapStage(it.stage)) },
            )
        }
        return DayBuilder.build(date, zone, steps, distance, calories, hr, resting, sleep, Instant.now())
    }

    /** The distance records of a day, as written in Health Connect, for checking. */
    suspend fun distanceRecords(date: LocalDate, zone: ZoneId, originPackage: String): List<Triple<Instant, Instant, Double>> {
        val start = date.atStartOfDay(zone).toInstant()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant()
        val origins = if (originPackage.isBlank()) emptySet() else setOf(DataOrigin(originPackage))
        return readAll(DistanceRecord::class, start, end, origins).map { Triple(it.startTime, it.endTime, it.distance.inMeters) }
    }

    /**
     * Weighings between [start] and [end]. With [originPackage] blank, takes openScale's when there
     * are any, otherwise every app's except Health Sync (which may copy weights back in).
     */
    suspend fun readWeights(start: Instant, end: Instant, originPackage: String): List<WeightEntry> {
        val all = readAll(WeightRecord::class, start, end, emptySet())
        val chosen = when {
            originPackage.isNotBlank() -> all.filter { it.metadata.dataOrigin.packageName == originPackage }
            all.any { "openscale" in it.metadata.dataOrigin.packageName } ->
                all.filter { "openscale" in it.metadata.dataOrigin.packageName }
            else -> all.filter { it.metadata.dataOrigin.packageName != Store.HEALTH_SYNC }
        }
        val fat = runCatching { readAll(BodyFatRecord::class, start.minusSeconds(600), end.plusSeconds(600), emptySet()) }
            .getOrDefault(emptyList())
        return chosen.map { w ->
            val t = w.time.epochSecond
            val f = fat.filter { it.metadata.dataOrigin.packageName == w.metadata.dataOrigin.packageName }
                .minByOrNull { kotlin.math.abs(it.time.epochSecond - t) }
                ?.takeIf { kotlin.math.abs(it.time.epochSecond - t) <= 120 }
            WeightEntry(t, w.weight.inKilograms, f?.percentage?.value, w.metadata.dataOrigin.packageName)
        }
    }

    /** Which apps wrote data in the last week, with a record count, so the person can pick the source. */
    suspend fun recentOrigins(zone: ZoneId): Map<String, Int> {
        val end = Instant.now()
        val start = LocalDate.now(zone).minusDays(7).atStartOfDay(zone).toInstant()
        val counts = sortedMapOf<String, Int>()
        val records: List<Record> = readAll(StepsRecord::class, start, end, emptySet()) +
            readAll(SleepSessionRecord::class, start, end, emptySet()) +
            readAll(HeartRateRecord::class, start, end, emptySet()) +
            runCatching { readAll(WeightRecord::class, start, end, emptySet()) }.getOrDefault(emptyList())
        for (r in records) {
            val pkg = r.metadata.dataOrigin.packageName
            counts[pkg] = (counts[pkg] ?: 0) + 1
        }
        return counts
    }

    private suspend fun <T : Record> readAll(type: KClass<T>, start: Instant, end: Instant, origins: Set<DataOrigin>): List<T> {
        val out = ArrayList<T>()
        var token: String? = null
        do {
            val response = client.readRecords(
                ReadRecordsRequest(
                    recordType = type,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                    dataOriginFilter = origins,
                    pageToken = token,
                ),
            )
            out += response.records
            token = response.pageToken
        } while (token != null)
        return out
    }

    private fun mapStage(stage: Int): SleepStageType = when (stage) {
        SleepSessionRecord.STAGE_TYPE_DEEP -> SleepStageType.DEEP
        SleepSessionRecord.STAGE_TYPE_REM -> SleepStageType.REM
        SleepSessionRecord.STAGE_TYPE_AWAKE,
        SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED,
        SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> SleepStageType.AWAKE
        else -> SleepStageType.LIGHT // LIGHT, SLEEPING, UNKNOWN
    }

    companion object {
        const val BACKGROUND_READ = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"

        val READ_PERMISSIONS: Set<String> = setOf(
            HealthPermission.getReadPermission(StepsRecord::class),
            HealthPermission.getReadPermission(DistanceRecord::class),
            HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class),
            HealthPermission.getReadPermission(HeartRateRecord::class),
            HealthPermission.getReadPermission(RestingHeartRateRecord::class),
            HealthPermission.getReadPermission(SleepSessionRecord::class),
            HealthPermission.getReadPermission(WeightRecord::class),
            HealthPermission.getReadPermission(BodyFatRecord::class),
        )
    }
}

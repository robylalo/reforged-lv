package io.github.robylalo.reforgedlv

import androidx.activity.result.ActivityResult
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Quello che @capgo/capacitor-health non legge: macro, calorie totali per giorno, massa magra. Sola lettura. */
@CapacitorPlugin(name = "SalutePlus")
class SalutePlusPlugin : Plugin() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val contract = PermissionController.createRequestPermissionResultContract()

    private val pNutrition = HealthPermission.getReadPermission(NutritionRecord::class)
    private val pTotal = HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class)
    private val pFat = HealthPermission.getReadPermission(BodyFatRecord::class)
    private val pLean = HealthPermission.getReadPermission(LeanBodyMassRecord::class)
    private val permissions = setOf(
        pNutrition, pTotal, pFat, pLean,
        HealthPermission.getReadPermission(StepsRecord::class),
        HealthPermission.getReadPermission(SleepSessionRecord::class),
        HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(HydrationRecord::class),
        HealthPermission.getReadPermission(WeightRecord::class),
        HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    )

    /** Un solo foglio di permessi per tutti i dati che l'app legge. */
    @PluginMethod
    fun authorize(call: PluginCall) {
        scope.launch {
            try {
                val client = HealthConnectClient.getOrCreate(context)
                if (client.permissionController.getGrantedPermissions().containsAll(permissions)) call.resolve()
                else startActivityForResult(call, contract.createIntent(context, permissions), "authorized")
            } catch (e: Exception) {
                call.reject(e.message ?: "Permessi non disponibili")
            }
        }
    }

    @ActivityCallback
    private fun authorized(call: PluginCall?, result: ActivityResult) {
        call?.resolve()
    }

    /** da, a: date locali AAAA-MM-GG, estremi inclusi. */
    @PluginMethod
    fun leggi(call: PluginCall) {
        val from: LocalDate
        val to: LocalDate
        try {
            from = LocalDate.parse(call.getString("da"))
            to = LocalDate.parse(call.getString("a"))
        } catch (e: Exception) {
            call.reject("Date non valide")
            return
        }
        scope.launch {
            try {
                val client = HealthConnectClient.getOrCreate(context)
                val granted = client.permissionController.getGrantedPermissions()
                val range = TimeRangeFilter.between(from.atStartOfDay(), to.plusDays(1).atStartOfDay())
                val metrics = mutableSetOf<AggregateMetric<*>>()
                if (pNutrition in granted) {
                    metrics.add(NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL)
                    metrics.add(NutritionRecord.TOTAL_FAT_TOTAL)
                }
                if (pTotal in granted) metrics.add(TotalCaloriesBurnedRecord.ENERGY_TOTAL)
                val days = JSArray()
                if (metrics.isNotEmpty()) {
                    client.aggregateGroupByPeriod(AggregateGroupByPeriodRequest(metrics, range, Period.ofDays(1))).forEach { b ->
                        val o = JSObject()
                        o.put("data", b.startTime.toLocalDate().toString())
                        b.result[NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL]?.let { o.put("carb", it.inGrams) }
                        b.result[NutritionRecord.TOTAL_FAT_TOTAL]?.let { o.put("gras", it.inGrams) }
                        b.result[TotalCaloriesBurnedRecord.ENERGY_TOTAL]?.let { o.put("kcalOut", it.inKilocalories) }
                        days.put(o)
                    }
                }
                // Pasti divisi per app: se due app scrivono lo stesso pasto, la somma di Salute lo conta due volte.
                val meals = JSArray()
                if (pNutrition in granted) {
                    val sums = sortedMapOf<String, DoubleArray>()
                    val seen = HashSet<List<Any?>>()
                    var token: String? = null
                    do {
                        val page = client.readRecords(
                            ReadRecordsRequest(NutritionRecord::class, range, pageSize = 1000, pageToken = token)
                        )
                        page.records.forEach { r ->
                            // stessa app, stesso istante, stesso cibo e stessi valori: voce scritta due volte
                            val twin = !seen.add(
                                listOf(
                                    r.metadata.dataOrigin.packageName, r.startTime, r.mealType, r.name,
                                    r.energy?.inKilocalories, r.protein?.inGrams,
                                    r.totalCarbohydrate?.inGrams, r.totalFat?.inGrams
                                )
                            )
                            if (twin) return@forEach
                            val zone = r.startZoneOffset ?: ZoneId.systemDefault().rules.getOffset(r.startTime)
                            val day = r.startTime.atOffset(zone).toLocalDate().toString()
                            val sum = sums.getOrPut(day + "|" + r.metadata.dataOrigin.packageName) { DoubleArray(5) }
                            sum[0] += r.energy?.inKilocalories ?: 0.0
                            sum[1] += r.protein?.inGrams ?: 0.0
                            sum[2] += r.totalCarbohydrate?.inGrams ?: 0.0
                            sum[3] += r.totalFat?.inGrams ?: 0.0
                            sum[4] += 1.0
                        }
                        token = page.pageToken
                    } while (!token.isNullOrEmpty())
                    sums.forEach { (key, sum) ->
                        val o = JSObject()
                        o.put("data", key.substringBefore("|"))
                        o.put("app", key.substringAfter("|"))
                        o.put("kcalIn", sum[0])
                        o.put("prot", sum[1])
                        o.put("carb", sum[2])
                        o.put("gras", sum[3])
                        o.put("voci", sum[4].toInt())
                        meals.put(o)
                    }
                }
                val body = JSArray()
                fun add(k: String, time: String, v: Double) {
                    val o = JSObject()
                    o.put("k", k)
                    o.put("quando", time)
                    o.put("v", v)
                    body.put(o)
                }
                if (pFat in granted) {
                    client.readRecords(ReadRecordsRequest(BodyFatRecord::class, range)).records
                        .forEach { add("bf", it.time.toString(), it.percentage.value) }
                }
                if (pLean in granted) {
                    client.readRecords(ReadRecordsRequest(LeanBodyMassRecord::class, range)).records
                        .forEach { add("magra", it.time.toString(), it.mass.inKilograms) }
                }
                val out = JSObject()
                out.put("giorni", days)
                out.put("corpo", body)
                out.put("pasti", meals)
                call.resolve(out)
            } catch (e: Exception) {
                call.reject(e.message ?: "Lettura non riuscita")
            }
        }
    }

    override fun handleOnDestroy() {
        scope.cancel()
    }
}

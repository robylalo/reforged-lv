package io.github.robylalo.reforgedlv

import androidx.activity.result.ActivityResult
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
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

/** Quello che @capgo/capacitor-health non legge: macro, calorie totali per giorno, massa magra, osso, acqua corporea. Sola lettura. */
@CapacitorPlugin(name = "SalutePlus")
class SalutePlusPlugin : Plugin() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val contract = PermissionController.createRequestPermissionResultContract()

    private val pNutrition = HealthPermission.getReadPermission(NutritionRecord::class)
    private val pTotal = HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class)
    private val pFat = HealthPermission.getReadPermission(BodyFatRecord::class)
    private val pLean = HealthPermission.getReadPermission(LeanBodyMassRecord::class)
    private val pBone = HealthPermission.getReadPermission(BoneMassRecord::class)
    private val pWater = HealthPermission.getReadPermission(BodyWaterMassRecord::class)
    private val pExercise = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    private val pActive = HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class)
    private val pSteps = HealthPermission.getReadPermission(StepsRecord::class)
    private val permissions = setOf(
        pExercise, pActive, pSteps, pNutrition, pTotal, pFat, pLean, pBone, pWater,
        HealthPermission.getReadPermission(SleepSessionRecord::class),
        HealthPermission.getReadPermission(HydrationRecord::class),
        HealthPermission.getReadPermission(WeightRecord::class)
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
                val days = JSArray()
                if (metrics.isNotEmpty()) {
                    client.aggregateGroupByPeriod(AggregateGroupByPeriodRequest(metrics, range, Period.ofDays(1))).forEach { b ->
                        val o = JSObject()
                        o.put("data", b.startTime.toLocalDate().toString())
                        b.result[NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL]?.let { o.put("carb", it.inGrams) }
                        b.result[NutritionRecord.TOTAL_FAT_TOTAL]?.let { o.put("gras", it.inGrams) }
                        days.put(o)
                    }
                }
                // Movimento: solo il tracker, mai il contapassi del telefono. Le calorie si sommano registrazione per registrazione,
                // perché l'aggregato di Salute, anche filtrato per app, le ricalcola con le calorie attive del telefono.
                val tracker = JSArray()
                var trackerOk = false
                val burned = ArrayList<TotalCaloriesBurnedRecord>()
                if (pTotal in granted) try {
                    var token: String? = null
                    do {
                        val page = client.readRecords(
                            ReadRecordsRequest(TotalCaloriesBurnedRecord::class, range, pageSize = 5000, pageToken = token)
                        )
                        page.records.filterTo(burned) { it.metadata.dataOrigin.packageName == TRACKER }
                        token = page.pageToken
                    } while (!token.isNullOrEmpty())
                    val sums = sortedMapOf<String, Double>()
                    burned.forEach {
                        val zone = it.startZoneOffset ?: ZoneId.systemDefault().rules.getOffset(it.startTime)
                        val day = it.startTime.atOffset(zone).toLocalDate().toString()
                        sums[day] = (sums[day] ?: 0.0) + it.energy.inKilocalories
                    }
                    sums.forEach { (day, kcal) ->
                        val o = JSObject()
                        o.put("data", day)
                        o.put("kcal", kcal)
                        tracker.put(o)
                    }
                    trackerOk = true
                } catch (e: Exception) {
                    // L'app tiene i valori già letti.
                    burned.clear()
                }
                // Passi: anche qui registrazione per registrazione. L'aggregato di Salute conta solo le app nella sua lista di priorità.
                val steps = JSArray()
                val stepApps = sortedMapOf<String, Int>()
                var stepsOk = false
                if (pSteps in granted) try {
                    val walked = ArrayList<StepsRecord>()
                    var token: String? = null
                    do {
                        val page = client.readRecords(
                            ReadRecordsRequest(StepsRecord::class, range, pageSize = 5000, pageToken = token)
                        )
                        page.records.forEach {
                            val app = it.metadata.dataOrigin.packageName
                            stepApps[app] = (stepApps[app] ?: 0) + 1
                            if (app == TRACKER) walked.add(it)
                        }
                        token = page.pageToken
                    } while (!token.isNullOrEmpty())
                    walked.sortBy { it.startTime }
                    val sums = sortedMapOf<String, Double>()
                    var last = 0L
                    walked.forEach {
                        // se due registrazioni si sovrappongono si conta solo la parte nuova
                        val start = it.startTime.toEpochMilli()
                        val end = it.endTime.toEpochMilli()
                        val fresh = end - maxOf(start, last)
                        if (end > start && fresh > 0) {
                            val zone = it.startZoneOffset ?: ZoneId.systemDefault().rules.getOffset(it.startTime)
                            val day = it.startTime.atOffset(zone).toLocalDate().toString()
                            sums[day] = (sums[day] ?: 0.0) + it.count.toDouble() * fresh / (end - start)
                            last = end
                        }
                    }
                    sums.forEach { (day, count) ->
                        val o = JSObject()
                        o.put("data", day)
                        o.put("passi", count)
                        steps.put(o)
                    }
                    stepsOk = true
                } catch (e: Exception) {
                    // Come sopra.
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
                // Attività registrate dal tracker, con le sue calorie in quell'intervallo: se mancano, l'app le stima da tipo e durata.
                val sessions = JSArray()
                var sessionsOk = false
                if (pExercise in granted) try {
                    var token: String? = null
                    do {
                        val page = client.readRecords(
                            ReadRecordsRequest(ExerciseSessionRecord::class, range, pageToken = token)
                        )
                        page.records.filter { it.metadata.dataOrigin.packageName == TRACKER }.forEach { r ->
                            // le calorie del tracker in quell'intervallo, in proporzione alla parte di registrazione che ci cade
                            val own = burned.sumOf { t ->
                                val span = t.endTime.toEpochMilli() - t.startTime.toEpochMilli()
                                val common = minOf(t.endTime, r.endTime).toEpochMilli() - maxOf(t.startTime, r.startTime).toEpochMilli()
                                if (span > 0 && common > 0) t.energy.inKilocalories * common / span else 0.0
                            }
                            val zone = r.startZoneOffset ?: ZoneId.systemDefault().rules.getOffset(r.startTime)
                            val (name, met) = kind(r.exerciseType)
                            val o = JSObject()
                            o.put("data", r.startTime.atOffset(zone).toLocalDate().toString())
                            o.put("da", r.startTime.toEpochMilli())
                            o.put("a", r.endTime.toEpochMilli())
                            o.put("tipo", name)
                            o.put("met", met)
                            if (own > 0) o.put("sue", own)
                            sessions.put(o)
                        }
                        token = page.pageToken
                    } while (!token.isNullOrEmpty())
                    sessionsOk = true
                } catch (e: Exception) {
                    // Senza le attività restano comunque validi pasti, calorie e misure.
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
                // osso e acqua corporea servono alla calibrazione con la DEXA; la bilancia può anche non scriverli
                if (pBone in granted) try {
                    client.readRecords(ReadRecordsRequest(BoneMassRecord::class, range)).records
                        .forEach { add("osso", it.time.toString(), it.mass.inKilograms) }
                } catch (e: Exception) {}
                if (pWater in granted) try {
                    client.readRecords(ReadRecordsRequest(BodyWaterMassRecord::class, range)).records
                        .forEach { add("h2o", it.time.toString(), it.mass.inKilograms) }
                } catch (e: Exception) {}
                val out = JSObject()
                out.put("giorni", days)
                out.put("corpo", body)
                out.put("pasti", meals)
                if (trackerOk) out.put("tracker", tracker)
                if (stepsOk) {
                    out.put("passi", steps)
                    val apps = JSObject()
                    stepApps.forEach { (app, n) -> apps.put(app, n) }
                    out.put("appPassi", apps)
                }
                if (sessionsOk) out.put("sedute", sessions)
                call.resolve(out)
            } catch (e: Exception) {
                call.reject(e.message ?: "Lettura non riuscita")
            }
        }
    }

    /** Nome e intensità media (MET, multipli del metabolismo a riposo) per stimare le attività senza calorie. */
    private fun kind(type: Int): Pair<String, Double> = when (type) {
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "Camminata" to 3.5
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "Escursione" to 5.3
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "Corsa" to 8.5
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "Tapis roulant" to 8.0
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> "Bici" to 6.8
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "Cyclette" to 5.5
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "Ellittica" to 5.0
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE -> "Vogatore" to 5.5
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING -> "Pesi" to 3.5
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "Pesi" to 3.5
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS -> "Corpo libero" to 3.8
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "HIIT" to 7.0
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL -> "Nuoto" to 5.8
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "Nuoto" to 6.0
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "Yoga" to 2.5
        ExerciseSessionRecord.EXERCISE_TYPE_PILATES -> "Pilates" to 3.0
        ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING -> "Stretching" to 2.3
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING -> "Ballo" to 5.0
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER -> "Calcio" to 7.0
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS -> "Tennis" to 6.8
        else -> "Attività" to 3.5
    }

    private companion object {
        /** Google Health (ex Fitbit). */
        const val TRACKER = "com.fitbit.FitbitMobile"
    }

    override fun handleOnDestroy() {
        scope.cancel()
    }
}

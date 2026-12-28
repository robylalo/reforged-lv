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
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset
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
    private val pExercise = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    private val pActive = HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class)
    private val permissions = setOf(
        pExercise, pActive, pNutrition, pTotal, pFat, pLean,
        HealthPermission.getReadPermission(StepsRecord::class),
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
                // Totale del giorno scritto dal tracker, sommando le sue registrazioni: l'aggregato di Salute, anche filtrato
                // per app, ricalcola il totale dal metabolismo di base e dalle calorie attive del telefono.
                val tracker = JSArray()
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
                } catch (e: Exception) {
                    // Senza il tracker resta il totale di Salute.
                    burned.clear()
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
                // Attività registrate, con le calorie che Salute ha in quell'intervallo: se mancano, l'app le stima da tipo e durata.
                val sessions = JSArray()
                var sessionsOk = false
                if (pExercise in granted) try {
                    var token: String? = null
                    do {
                        val page = client.readRecords(
                            ReadRecordsRequest(ExerciseSessionRecord::class, range, pageToken = token)
                        )
                        page.records.forEach { r ->
                            val window = TimeRangeFilter.between(r.startTime, r.endTime)
                            val wanted = mutableSetOf<AggregateMetric<*>>()
                            if (pActive in granted) wanted.add(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)
                            if (pTotal in granted) wanted.add(TotalCaloriesBurnedRecord.ENERGY_TOTAL)
                            val sums = if (wanted.isEmpty() || !r.endTime.isAfter(r.startTime)) null
                                else client.aggregate(AggregateRequest(wanted, window))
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
                            o.put("app", r.metadata.dataOrigin.packageName)
                            sums?.get(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)?.let { o.put("attive", it.inKilocalories) }
                            sums?.get(TotalCaloriesBurnedRecord.ENERGY_TOTAL)?.let { o.put("totali", it.inKilocalories) }
                            if (own > 0) o.put("sue", own)
                            sessions.put(o)
                        }
                        token = page.pageToken
                    } while (!token.isNullOrEmpty())
                    sessionsOk = true
                } catch (e: Exception) {
                    // Senza le attività restano comunque validi pasti, calorie e misure.
                }
                // Calorie per app negli ultimi 3 giorni: il totale di Salute sceglie una sola fonte, qui si vede cosa scrive ognuna.
                val sources = JSArray()
                try {
                    val first = maxOf(from, to.minusDays(2))
                    val recent = TimeRangeFilter.between(first.atStartOfDay(), to.plusDays(1).atStartOfDay())
                    val sums = sortedMapOf<String, DoubleArray>()
                    fun addTo(app: String, start: Instant, offset: ZoneOffset?, i: Int, kcal: Double) {
                        val zone = offset ?: ZoneId.systemDefault().rules.getOffset(start)
                        val day = start.atOffset(zone).toLocalDate().toString()
                        sums.getOrPut("$day|$app") { DoubleArray(2) }[i] += kcal
                    }
                    if (pActive in granted) {
                        var token: String? = null
                        do {
                            val page = client.readRecords(
                                ReadRecordsRequest(ActiveCaloriesBurnedRecord::class, recent, pageSize = 5000, pageToken = token)
                            )
                            page.records.forEach { addTo(it.metadata.dataOrigin.packageName, it.startTime, it.startZoneOffset, 0, it.energy.inKilocalories) }
                            token = page.pageToken
                        } while (!token.isNullOrEmpty())
                    }
                    if (pTotal in granted) {
                        var token: String? = null
                        do {
                            val page = client.readRecords(
                                ReadRecordsRequest(TotalCaloriesBurnedRecord::class, recent, pageSize = 5000, pageToken = token)
                            )
                            page.records.forEach { addTo(it.metadata.dataOrigin.packageName, it.startTime, it.startZoneOffset, 1, it.energy.inKilocalories) }
                            token = page.pageToken
                        } while (!token.isNullOrEmpty())
                    }
                    sums.forEach { (k, v) ->
                        val o = JSObject()
                        o.put("data", k.substringBefore('|'))
                        o.put("app", k.substringAfter('|'))
                        o.put("attive", v[0])
                        o.put("totali", v[1])
                        sources.put(o)
                    }
                } catch (e: Exception) {
                    // Solo informativo: senza queste righe il resto della lettura vale comunque.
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
                out.put("fontiKcal", sources)
                out.put("tracker", tracker)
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

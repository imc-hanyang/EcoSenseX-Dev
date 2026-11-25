package com.example.healthdatacollector.health

import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi
import androidx.health.connect.client.records.*
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass

/** One Health Connect record type the app imports. [feature]: Health Connect feature it needs, if any. */
data class HealthType(
    val key: String,
    val label: String,
    val klass: KClass<out Record>,
    val feature: Int? = null,
    val reproductive: Boolean = false
)

/** Every record type in connect-client 1.1.0. Keys of the first four are kept from schema v1. */
@OptIn(ExperimentalMindfulnessSessionApi::class)
object HealthTypes {
    /**
     * Cycle tracking and sexual activity are excluded unless the approved protocol covers them.
     * Setting this to true also requires declaring their READ_ permissions in the manifest.
     */
    const val INCLUDE_REPRODUCTIVE_HEALTH = false

    val ALL: List<HealthType> = listOf(
        HealthType("active_calories_burned", "Active calories", ActiveCaloriesBurnedRecord::class),
        HealthType("basal_body_temperature", "Basal body temperature", BasalBodyTemperatureRecord::class),
        HealthType("basal_metabolic_rate", "Basal metabolic rate", BasalMetabolicRateRecord::class),
        HealthType("blood_glucose", "Blood glucose", BloodGlucoseRecord::class),
        HealthType("blood_pressure", "Blood pressure", BloodPressureRecord::class),
        HealthType("body_fat", "Body fat", BodyFatRecord::class),
        HealthType("body_temperature", "Body temperature", BodyTemperatureRecord::class),
        HealthType("body_water_mass", "Body water mass", BodyWaterMassRecord::class),
        HealthType("bone_mass", "Bone mass", BoneMassRecord::class),
        HealthType("cervical_mucus", "Cervical mucus", CervicalMucusRecord::class, reproductive = true),
        HealthType("cycling_pedaling_cadence", "Cycling cadence", CyclingPedalingCadenceRecord::class),
        HealthType("distance", "Distance", DistanceRecord::class),
        HealthType("elevation_gained", "Elevation gained", ElevationGainedRecord::class),
        HealthType("exercise", "Exercise sessions", ExerciseSessionRecord::class),
        HealthType("floors_climbed", "Floors climbed", FloorsClimbedRecord::class),
        HealthType("heart_rate", "Heart rate", HeartRateRecord::class),
        HealthType("heart_rate_variability", "Heart rate variability", HeartRateVariabilityRmssdRecord::class),
        HealthType("height", "Height", HeightRecord::class),
        HealthType("hydration", "Hydration", HydrationRecord::class),
        HealthType("intermenstrual_bleeding", "Intermenstrual bleeding", IntermenstrualBleedingRecord::class, reproductive = true),
        HealthType("lean_body_mass", "Lean body mass", LeanBodyMassRecord::class),
        HealthType("menstruation_flow", "Menstruation flow", MenstruationFlowRecord::class, reproductive = true),
        HealthType("menstruation_period", "Menstruation period", MenstruationPeriodRecord::class, reproductive = true),
        HealthType("mindfulness", "Mindfulness sessions", MindfulnessSessionRecord::class,
            feature = HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION),
        HealthType("nutrition", "Nutrition", NutritionRecord::class),
        HealthType("ovulation_test", "Ovulation test", OvulationTestRecord::class, reproductive = true),
        HealthType("oxygen_saturation", "Oxygen saturation", OxygenSaturationRecord::class),
        HealthType("planned_exercise", "Planned exercise", PlannedExerciseSessionRecord::class,
            feature = HealthConnectFeatures.FEATURE_PLANNED_EXERCISE),
        HealthType("power", "Power", PowerRecord::class),
        HealthType("respiratory_rate", "Respiratory rate", RespiratoryRateRecord::class),
        HealthType("resting_heart_rate", "Resting heart rate", RestingHeartRateRecord::class),
        HealthType("sexual_activity", "Sexual activity", SexualActivityRecord::class, reproductive = true),
        HealthType("skin_temperature", "Skin temperature", SkinTemperatureRecord::class,
            feature = HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE),
        HealthType("sleep", "Sleep", SleepSessionRecord::class),
        HealthType("speed", "Speed", SpeedRecord::class),
        HealthType("steps_cadence", "Steps cadence", StepsCadenceRecord::class),
        HealthType("steps", "Steps", StepsRecord::class),
        HealthType("total_calories_burned", "Total calories", TotalCaloriesBurnedRecord::class),
        HealthType("vo2_max", "VO2 max", Vo2MaxRecord::class),
        HealthType("weight", "Weight", WeightRecord::class),
        HealthType("wheelchair_pushes", "Wheelchair pushes", WheelchairPushesRecord::class)
    )

    val COLLECTED: List<HealthType> = ALL.filter { INCLUDE_REPRODUCTIVE_HEALTH || !it.reproductive }

    private val byKey = ALL.associateBy { it.key }
    fun find(key: String): HealthType? = byKey[key]
    fun label(key: String): String = byKey[key]?.label ?: key
}

/**
 * Encodes any Health Connect record from its public getters, so every record type is exported
 * without per-type code and new library types work unchanged. Units become {value, unit} in one
 * canonical unit; instants become epoch milliseconds; zone offsets become seconds.
 * Metadata is excluded here; the importer writes it once in the record envelope.
 */
object HealthRecordEncoder {
    const val SCHEMA_VERSION = 2
    /** Firestore documents are capped at 1 MiB; large series are split into parts below this. */
    const val PART_LIMIT_BYTES = 250_000
    private const val MAX_DEPTH = 8

    private val UNITS: Map<String, Pair<String, String>> = mapOf(
        "Mass" to ("getKilograms" to "kg"),
        "Length" to ("getMeters" to "m"),
        "Energy" to ("getKilocalories" to "kcal"),
        "Power" to ("getWatts" to "W"),
        "Velocity" to ("getMetersPerSecond" to "m/s"),
        "Volume" to ("getLiters" to "L"),
        "Temperature" to ("getCelsius" to "°C"),
        "TemperatureDelta" to ("getCelsius" to "°C"),
        "Pressure" to ("getMillimetersOfMercury" to "mmHg"),
        "BloodGlucose" to ("getMillimolesPerLiter" to "mmol/L"),
        "Percentage" to ("getValue" to "%")
    )
    private const val UNITS_PACKAGE = "androidx.health.connect.client.units"
    private val getterCache = ConcurrentHashMap<Class<*>, List<Pair<String, Method>>>()

    /** The record's own fields, without metadata. */
    fun data(record: Record): JSONObject = (encode(record, 0) as JSONObject).apply { remove("metadata") }

    /** Splits a record's data so each part stays under [PART_LIMIT_BYTES]; long series are cut. */
    fun parts(data: JSONObject): List<JSONObject> {
        val size = data.toString().toByteArray(Charsets.UTF_8).size
        if (size <= PART_LIMIT_BYTES) return listOf(data)
        val key = data.keys().asSequence().filter { data.opt(it) is JSONArray }
            .maxByOrNull { data.getJSONArray(it).length() } ?: return listOf(data)
        val array = data.getJSONArray(key)
        if (array.length() <= 1) return listOf(data)
        var chunk = maxOf(1, (array.length().toLong() * PART_LIMIT_BYTES / size / 2).toInt())
        while (true) {
            val out = (0 until array.length() step chunk).map { from ->
                val part = JSONObject(data.toString())
                val slice = JSONArray()
                for (i in from until minOf(from + chunk, array.length())) slice.put(array.get(i))
                part.put(key, slice)
            }
            if (chunk == 1 || out.all { it.toString().toByteArray(Charsets.UTF_8).size <= PART_LIMIT_BYTES }) return out
            chunk = maxOf(1, chunk / 2)
        }
    }

    /** Short human-readable line for the dashboard. */
    fun summary(type: String, data: JSONObject): String {
        data.optJSONArray("samples")?.let { samples ->
            if (samples.length() > 0) {
                val last = samples.optJSONObject(samples.length() - 1)
                val reading = last?.let { firstReading(it) }
                return if (reading != null) "$reading (${samples.length()} samples)" else "${samples.length()} samples"
            }
        }
        data.optJSONArray("stages")?.let { return "${it.length()} stages" }
        val sys = data.optJSONObject("systolic"); val dia = data.optJSONObject("diastolic")
        if (sys != null && dia != null) return "${format(sys.getDouble("value"))}/${format(dia.getDouble("value"))} mmHg"
        if (data.opt("count") is Number) {
            val unit = when (type) { "steps" -> " steps"; "wheelchair_pushes" -> " pushes"; else -> "" }
            return "${format(data.getDouble("count"))}$unit"
        }
        firstReading(data)?.let { return it }
        return HealthTypes.label(type)
    }

    private fun firstReading(o: JSONObject): String? {
        val readings = o.keys().asSequence().sorted().mapNotNull { k ->
            val v = o.opt(k)
            when {
                v is JSONObject && v.has("unit") && v.has("value") -> "${format(v.getDouble("value"))} ${v.getString("unit")}"
                k in COUNT_FIELDS && v is Number -> "${format(v.toDouble())} ${COUNT_FIELDS.getValue(k)}".trim()
                else -> null
            }
        }.take(2).toList()
        return if (readings.isEmpty()) null else readings.joinToString(" / ")
    }

    private val COUNT_FIELDS = mapOf(
        "beatsPerMinute" to "bpm", "rate" to "/min", "floors" to "floors",
        "heartRateVariabilityMillis" to "ms", "revolutionsPerMinute" to "rpm",
        "vo2MillilitersPerMinuteKilogram" to "mL/kg/min"
    )

    private fun format(d: Double) = if (d == Math.rint(d) && kotlin.math.abs(d) < 1e12) d.toLong().toString()
        else String.format(java.util.Locale.US, "%.1f", d)

    private fun encode(value: Any?, depth: Int): Any = when (value) {
        null -> JSONObject.NULL
        is String, is Boolean, is Int, is Long, is Double -> value
        is Float -> value.toDouble()
        is Short -> value.toInt()
        is Byte -> value.toInt()
        is Instant -> value.toEpochMilli()
        is ZoneOffset -> value.totalSeconds
        is Enum<*> -> value.name
        is Iterable<*> -> JSONArray().apply {
            // Firestore rejects arrays nested directly in arrays.
            value.forEach { item ->
                val e = encode(item, depth + 1)
                put(if (e is JSONArray) JSONObject().put("items", e) else e)
            }
        }
        is Map<*, *> -> JSONObject().apply { value.forEach { (k, v) -> put(k.toString(), encode(v, depth + 1)) } }
        else -> unit(value) ?: if (depth >= MAX_DEPTH) value.toString() else obj(value, depth)
    }

    private fun unit(value: Any): Any? {
        val c = value.javaClass
        if (c.`package`?.name != UNITS_PACKAGE) return null
        val (getter, label) = UNITS[c.simpleName] ?: return value.toString()
        return try { JSONObject().put("value", c.getMethod(getter).invoke(value)).put("unit", label) }
        catch (_: Exception) { value.toString() }
    }

    private fun obj(value: Any, depth: Int): JSONObject {
        val out = JSONObject()
        for ((name, m) in getters(value.javaClass)) {
            val v = try { m.invoke(value) } catch (_: Exception) { continue }
            out.put(name, encode(v, depth + 1))
        }
        return out
    }

    private fun getters(c: Class<*>): List<Pair<String, Method>> = getterCache.getOrPut(c) {
        c.methods.asSequence()
            .filter { m ->
                m.parameterCount == 0 && !Modifier.isStatic(m.modifiers) && !m.isSynthetic &&
                    m.declaringClass != Any::class.java && !m.name.contains('$') && m.returnType != Void.TYPE
            }
            .mapNotNull { m ->
                val name = when {
                    m.name.startsWith("get") && m.name.length > 3 -> m.name.substring(3)
                    m.name.startsWith("is") && m.name.length > 2 && m.returnType == java.lang.Boolean.TYPE -> m.name.substring(2)
                    else -> null
                } ?: return@mapNotNull null
                name.replaceFirstChar { it.lowercaseChar() } to m
            }
            .sortedBy { it.first }
            .toList()
    }
}

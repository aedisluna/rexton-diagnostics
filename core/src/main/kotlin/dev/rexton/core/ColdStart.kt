package dev.rexton.core

internal const val ENGINE_RUNNING_RPM_THRESHOLD = 416.0

enum class ColdStartPhase {
    ENGINE_STOPPED, CRANKING_STARTED, SUSTAINED_CRANKING, POSSIBLE_FIRST_FIRING, RUNNING, IDLE_STABILIZING, AFTER_START
}

enum class ColdGlowCoverage { NOT_REQUESTED, NO_VALID_B2, PARTIAL_FROM_FIRST_B2 }

enum class MeasurementConfidence {
    VERIFIED, HIGH_CONFIDENCE, CANDIDATE_VALUE, UNKNOWN,
    HYPOTHESIS, EMPIRICALLY_SUPPORTED, STATIC_SOURCE_SUPPORTED, VEHICLE_VALIDATED
}

class SampleRate {
    private val times=ArrayDeque<Long>()

    fun observe(nanos: Long): Double? {
        if(times.lastOrNull()?.let { nanos <= it } == true) return null
        times.addLast(nanos)
        if(times.size>8)times.removeFirst()
        return if(times.size>=2)(times.size-1)*1_000_000_000.0/(times.last()-times.first())else null
    }
}

/** Cadence is based on valid arrivals. Classification heuristics are not ECU start criteria. */
class ColdStartTracker {
    private val rates=mutableMapOf<String,SampleRate>()
    private var crankingSamples=0
    private var crankBaseline: Double?=null
    private var runningSince: Long?=null
    private var idleSince: Long?=null
    private var lastRunningRpm: Double?=null
    private var firing=false

    fun sampleRate(id: String, nanos: Long?, valid: Boolean): Double? {
        if(nanos==null || !valid) {
            rates.remove(id)
            return null
        }
        return rates.getOrPut(id,::SampleRate).observe(nanos)
    }

    fun phase(rpm: Double, nanos: Long): ColdStartPhase {
        if(rpm==0.0) {
            crankingSamples=0
            crankBaseline=null
            runningSince=null
            idleSince=null
            lastRunningRpm=null
            firing=false
            return ColdStartPhase.ENGINE_STOPPED
        }
        if(rpm<ENGINE_RUNNING_RPM_THRESHOLD) {
            runningSince=null
            idleSince=null
            lastRunningRpm=null
            crankingSamples++
            val baseline=crankBaseline
            if(baseline==null || rpm<baseline)crankBaseline=rpm
            if(crankingSamples>=3 && baseline!=null && rpm>=baseline+32)firing=true
            return when {
                crankingSamples==1 -> ColdStartPhase.CRANKING_STARTED
                firing -> ColdStartPhase.POSSIBLE_FIRST_FIRING
                else -> ColdStartPhase.SUSTAINED_CRANKING
            }
        }
        val started=runningSince ?: nanos.also{runningSince=it}
        val previous=lastRunningRpm
        lastRunningRpm=rpm
        if(previous==null || kotlin.math.abs(previous-rpm)>64 || rpm !in 512.0..1024.0)idleSince=nanos
        return when {
            nanos-started >= 10_000_000_000L -> ColdStartPhase.AFTER_START
            nanos-(idleSince ?: nanos) >= 1_000_000_000L -> ColdStartPhase.IDLE_STABILIZING
            else -> ColdStartPhase.RUNNING
        }
    }
}

class RpmResolution {
    private val observed=java.util.TreeSet<Double>()
    var minStep: Double?=null
        private set
    var nonMultipleOf32=false
        private set

    fun observe(value: Double) {
        if(!observed.add(value))return
        if(value%32!=0.0)nonMultipleOf32=true
        val step=listOfNotNull(observed.lower(value)?.let{value-it},observed.higher(value)?.let{it-value}).minOrNull()
        if(step!=null)minStep=minOf(minStep ?: step,step)
    }
}

/** At most one extra sequential command between two OEM cycles. */
class ColdStartPidSchedule(supported: Set<StartPid>) {
    private val requests=listOfNotNull(
        StartPid.RPM.takeIf(supported::contains),
        StartPid.RAIL_GAUGE.takeIf(supported::contains),
        StartPid.RAIL_ABSOLUTE.takeIf(supported::contains)
    )
    private var next=0
    private val omitted=mutableSetOf<StartPid>()
    fun next(): StartPid? {
        repeat(requests.size) {
            val pid=requests[next]
            next=(next+1)%requests.size
            if(pid==StartPid.RAIL_ABSOLUTE && StartPid.RAIL_GAUGE in requests && StartPid.RAIL_GAUGE !in omitted)
                return@repeat
            if(pid !in omitted)return pid
        }
        return null
    }
    fun stopPolling(pid: StartPid) { omitted+=pid }
}

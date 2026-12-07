package dev.rexton.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Missing ECU data is not evidence of a Bluetooth disconnect. Never handles or repeats CLEAR. */
class KwpPollRecovery(private val pauses: List<Long> = listOf(1000,3000,8000)) {
    companion object {
        fun eligible(report: KwpProbeReport): Boolean = !report.complete && report.blocks.lastOrNull()?.status=="NO_DATA"

        fun possibleKeyOff(report: KwpProbeReport, stoppedForNanos: Long?): Boolean =
            eligible(report) && stoppedForNanos != null && stoppedForNanos >= 8_000_000_000L
        fun recognized(report: KwpProbeReport): Boolean = report.complete && report.blocks.all { block ->
            LegacyKwpDecoder.decode(block.reply,"").none{it.status=="UNRECOGNIZED_LAYOUT"}
        }
    }
    suspend fun run(query: suspend (ElmRequest)->ElmReply,mode: KwpPollingMode,
        allowed: ()->Boolean,onAttempt: (Int)->Unit,onBlock: (KwpBlock)->Unit,
        requested: Set<KwpPollingBlock> = KwpPollingBlock.standardCycle): KwpProbeReport? {
        val probe=LegacyKwpProbe(query,onBlock)
        for((index,pause) in pauses.withIndex()) {
            if(!allowed())return null
            delay(pause);currentCoroutineContext().ensureActive()
            if(!allowed())return null
            onAttempt(index+1)
            var initialized: KwpProbeReport?=null
            // First try the warm session. Subsequent attempts perform the known initialization.
            val ready=if(index==0)KwpSessionAccess(query,{probe.run(requested){!allowed()}.also{initialized=it}.complete}).ensure(allowed)
                else probe.run(requested){!allowed()}.also{initialized=it}.complete
            if(!allowed())return null
            val result=initialized ?: if(ready)probe.readCycle(mode, requested){!allowed()}else null
            if(result!=null && recognized(result) && (!mode.singleResponse || result.singleResponseEligible))return result
            // A different layout or a negative response must not be hidden by repeated initialization.
            if(result!=null && (result.complete || (result.blocks.isNotEmpty() && !eligible(result))))return null
        }
        return null
    }
}

package dev.rexton.app

import dev.rexton.core.*
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Records only a bounded window around an observed MIL edge or a changed DTC reading. */
internal class DtcTelemetryCapture(
    private val emit: (JSONObject, Long, String) -> Unit
) {
    private data class Owner(val epoch: Long, val session: String)
    private data class Sample(val block: KwpBlock, val at: Long)
    private data class Window(val id: String, val trigger: Long, var lastValidAfter: Long? = null)

    private val history = ArrayDeque<Sample>()
    private val windows = ArrayDeque<Window>()
    private var activeOwner: Owner? = null

    @Synchronized fun sample(epoch: Long, session: String, block: KwpBlock) {
        val time = block.reply.timing?.receivedNanos ?: return
        val owner = Owner(epoch, session)
        if (activeOwner != owner) {
            finish("SESSION_REPLACED")
            activeOwner = owner
        }
        val next = Sample(block, time)
        history.addLast(next)
        while (history.size > 512 || time - history.first().at > HISTORY_NS) history.removeFirst()
        while (windows.firstOrNull()?.let { time - it.trigger > AFTER_NS } == true) {
            close(owner, windows.removeFirst(), "WINDOW_ENDED")
        }
        windows.forEach { appendSample(owner, it, next) }
    }

    @Synchronized fun trigger(epoch: Long, session: String, triggerNs: Long, trigger: String,
        source: JSONObject, read: KwpDtcRead?) {
        val owner = Owner(epoch, session)
        if (activeOwner != owner) {
            finish("SESSION_REPLACED")
            activeOwner = owner
        }
        if (windows.size >= 8) close(owner, windows.removeFirst(), "WINDOW_LIMIT")
        val window = Window(UUID.randomUUID().toString(), triggerNs)
        val before = history.filter { it.at - triggerNs in -BEFORE_NS until 0L }
        val firstValid = before.firstOrNull { it.block.status == "RAW_RECEIVED" }
        val near = history.firstOrNull { it.at == triggerNs }?.block?.reply?.timing?.receivedAt
        val start = source.put("context_id", window.id).put("trigger", trigger)
            .put("trigger_monotonic_ns", triggerNs).put("trigger_received_at", near ?: JSONObject.NULL)
            .put("requested_before_ms", BEFORE_NS / NS_PER_MS).put("requested_after_ms", AFTER_NS / NS_PER_MS)
            .put("pre_ms", firstValid?.let { (triggerNs - it.at) / NS_PER_MS } ?: 0L)
            .put("telemetry", JSONArray(before.map { it.block.contextJson() }))
            .put("dtc_response", read?.contextJson() ?: JSONObject.NULL)
        emit(start, epoch, session)
        history.forEach { appendSample(owner, window, it) }
        windows.addLast(window)
    }

    @Synchronized fun dtc(epoch: Long, session: String, read: KwpDtcRead) {
        if (activeOwner != Owner(epoch, session)) return
        windows.forEach {
            emit(JSONObject().put("type", "kwp_dtc_context_read")
                .put("context_id", it.id).put("dtc_response", read.contextJson()), epoch, session)
        }
    }

    @Synchronized fun finish(reason: String) {
        activeOwner?.let { owner -> windows.forEach { close(owner, it, reason) } }
        windows.clear()
        history.clear()
        activeOwner = null
    }

    private fun appendSample(owner: Owner, window: Window, sample: Sample) {
        if (sample.at - window.trigger !in 0L..AFTER_NS) return
        if (sample.block.status == "RAW_RECEIVED") window.lastValidAfter = sample.at
        emit(JSONObject().put("type", "kwp_dtc_context_sample")
            .put("context_id", window.id).put("telemetry", sample.block.contextJson()), owner.epoch, owner.session)
    }

    private fun close(owner: Owner, window: Window, reason: String) {
        val after = window.lastValidAfter?.let { it - window.trigger } ?: 0L
        emit(JSONObject().put("type", "kwp_dtc_context_end").put("context_id", window.id)
            .put("post_ms", after / NS_PER_MS).put("post_with_valid_frame_at_10s", after >= 10_000_000_000L)
            .put("reason_code", reason), owner.epoch, owner.session)
    }

    private fun KwpBlock.contextJson(): JSONObject {
        val readings = LegacyKwpDecoder.decode(reply, reply.timing?.receivedAt.orEmpty())
        val fields = KwpFieldInspector.inspect(this).filter { it.id in contextFields }
        return JSONObject().put("command", reply.command.wire).put("command_id", reply.commandId)
            .put("raw_hex", messages.joinToString("\n") { it.rawHex }).put("raw_text", reply.body)
            .put("status", status).put("engine_state", KwpResearchProfile.state(this).name)
            .put("connection_state", "CONNECTED").exchangeTime(reply.timing)
            .put("readings", JSONArray(readings.map { reading ->
                JSONObject().put("id", reading.metric.id).put("value", reading.value ?: JSONObject.NULL)
                    .put("unit", reading.metric.unit).put("status", reading.status).put("decoder_id", LegacyKwpDecoder.ID)
            }))
            .put("candidate_fields", JSONArray(fields.map(TimelineEvents::fieldJson)))
    }

    private fun KwpDtcRead.contextJson(): JSONObject =
        JSONObject().put("command", reply.command.wire).put("command_id", reply.commandId)
            .put("status", status).put("raw_text", reply.body).put("raw_hex", frames.joinToString("\n") { it.rawHex })
            .put("codes", JSONArray(codes.map {
                JSONObject().put("code", it.code).put("ecu", it.ecu ?: JSONObject.NULL)
                    .put("status_byte", it.statusByte ?: JSONObject.NULL)
            })).exchangeTime(reply.timing)

    private companion object {
        const val NS_PER_MS = 1_000_000L
        const val HISTORY_NS = 30_000_000_000L
        const val BEFORE_NS = 25_000_000_000L
        const val AFTER_NS = 12_000_000_000L
        val contextFields = setOf("pedal_scandoc_total", "pressure_b0_2", "pressure_b0_3", "barometer_b0_10",
            "boost_gauge_b0", "pressure_b1_7", "boost_map_b1_8", "boost_duty_b1_11", "b2_state_24",
            KwpResearchProfile.RELATED_RAIL, KwpResearchProfile.TARGET_RAIL, KwpResearchProfile.ENGINE_STATE)
    }
}

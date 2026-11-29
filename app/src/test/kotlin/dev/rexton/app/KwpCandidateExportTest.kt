package dev.rexton.app

import dev.rexton.core.*
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class KwpCandidateExportTest {
    private fun block(data:List<Int>):KwpBlock {
        val bytes=listOf(0x80 or(data.size+2),0xF1,0x10,0x61,0xB1)+data
        val raw=(bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        return KwpResponses.parse(ElmReply(LegacyKwpCommand.BLOCK_B1,raw,ReplyStatus.OK,1,1))
    }
    @Test fun candidateExportRetainsInterpretationVersionOffsetsAndUnconfirmedRole() {
        val row=KwpFieldInspector.inspect(block(MutableList(45){0}.apply{this[2]=79;this[19]=20;this[20]=75})).single{it.id=="fuel_sum_residual_b1"}
        val json=TimelineEvents.fieldJson(row)
        assertEquals(KwpFieldInspector.ID,json.getString("decoder_id"));assertFalse(json.getBoolean("role_confirmed"))
        assertEquals("SUM_RESIDUAL_NOT_INJECTOR_CORRECTION",json.getString("role_candidate"))
        assertEquals(listOf(2,19,20),(0..2).map{json.getJSONArray("byte_offsets").getInt(it)})
        assertFalse(json.has("source_refs"));assertFalse(row.sources.isEmpty());assertFalse(json.getString("interpretation_note").isBlank())
        assertEquals(0.0,json.getDouble("value"),0.0)
    }
    @Test fun residualGraphPreservesQuantizationGapsAndOriginalEventBytes() {
        val data=MutableList(45){0}.apply{this[2]=79;this[19]=20;this[20]=75}
        fun event(t:Long,d:List<Int>):JSONObject {
            val block=block(d)
            return JSONObject().put("type","kwp_block").put("timestamp",Instant.ofEpochMilli(t)).put("command","21B11").put("status","RAW_RECEIVED").put("raw_hex",block.reply.body)
        }
        val original=event(0,data);val saved=original.toString()
        val input=listOf(original,event(500,data.toMutableList().apply{this[2]=15;this[19]=12;this[20]=12}),event(1000,data.toMutableList().apply{this[19]=255}),event(1500,List(44){0}),event(2000,data))
        val series=SessionHistory.read(null){consume->input.forEach(consume)}.series.single{it.id=="fuel_sum_residual_b1"}
        assertEquals(listOf(0.0,.3,null,null,0.0),series.points.map{it.value});assertEquals(saved,original.toString())
        assertFalse(SessionHistory.connected(series.points[1],series.points[2]));assertFalse(SessionHistory.connected(series.points[3],series.points[4]))
    }
}

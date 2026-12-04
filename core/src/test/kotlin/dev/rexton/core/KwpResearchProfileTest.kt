package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test

class KwpResearchProfileTest {
    private fun reply(command: LegacyKwpCommand, raw: String) = ElmReply(command, raw, ReplyStatus.OK, 1, 1)

    @Test fun archivedB0KeepsTheTwoPressureBytesSeparate() {
        // Vehicle trace, 2026-12-02T15:26:16.406050Z. Full frame including checksum.
        val raw = "9EF11061B04D4D7C7D3536352F3065658686323232311A8C9337540105191167BCF6"
        val fields = KwpFieldInspector.inspectResponse(reply(LegacyKwpCommand.BLOCK_B0_ONE_REPLY, raw)).associateBy { it.id }
        val actual = fields.getValue(KwpResearchProfile.ACTUAL_RAIL)
        val related = fields.getValue(KwpResearchProfile.RELATED_RAIL)
        assertEquals(470.0, actual.value!!, 0.0)
        assertEquals(480.0, related.value!!, 0.0)
        assertEquals(listOf(47), actual.raw)
        assertEquals(listOf(48), related.raw)
        assertEquals(MeasurementConfidence.EMPIRICALLY_SUPPORTED, actual.confidence)
        assertTrue(KwpFieldInspector.inspectResponse(reply(LegacyKwpCommand.BLOCK_B0, raw.dropLast(2) + "00")).isEmpty())
        assertEquals(fields.values.toList(), KwpFieldInspector.inspectRecorded(LegacyKwpCommand.BLOCK_B0, raw))
        assertTrue(KwpFieldInspector.inspectRecorded(LegacyKwpCommand.BLOCK_B1, raw).isEmpty())
        assertTrue(KwpFieldInspector.inspectRecorded(LegacyKwpCommand.BLOCK_B0, raw.dropLast(2) + "00").isEmpty())
        assertTrue(KwpFieldInspector.inspectRecorded(LegacyKwpCommand.BLOCK_B0, raw + "\nINVALID").isEmpty())
    }

    @Test fun archivedShutdownFramesExposeStoppingAndIdleWithoutAnRpmThreshold() {
        // Positive B1 frames captured during shutdown on 27 and 26 November.
        val raw = listOf(
            "AFF11061B17B00000232813E6369193197B2001B0000887E00007F7F7F7F7FD8177F7F7F7F7F030100680068006800680068A1",
            "AFF11061B181000001328447626919344FB2001B0000887E00007F7F7F7F7FD8177F7F7F7F7F03010067006700670068006869"
        )
        raw.forEach {
            val reply = reply(LegacyKwpCommand.BLOCK_B1_ONE_REPLY, it)
            val fields = KwpFieldInspector.inspectResponse(reply).associateBy { entry -> entry.id }
            assertEquals(EngineStateCandidate.STOPPING, KwpResearchProfile.state(KwpResponses.parse(reply)))
            assertEquals("STOPPING", fields.getValue(KwpResearchProfile.ENGINE_STATE).label)
            assertEquals(736.0, fields.getValue(KwpResearchProfile.TARGET_IDLE).value!!, 0.0)
            assertEquals(250.0, fields.getValue(KwpResearchProfile.TARGET_RAIL).value!!, 0.0)
        }
        assertEquals(EngineStateCandidate.UNKNOWN, EngineStateCandidate.from(4))
        assertEquals(EngineStateCandidate.UNKNOWN, EngineStateCandidate.from(null))
    }
}

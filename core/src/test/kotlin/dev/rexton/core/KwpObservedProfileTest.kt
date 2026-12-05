package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test

class KwpObservedProfileTest {
    private fun sample(id: Int, hex: String): KwpObservedSample =
        KwpObservedSample(id, hex.chunked(2).map { it.toInt(16) }, 100L + id, "sample-time")

    // Designators from the observed profile. Non-ASCII tails and C2I values are synthetic.
    private val id40 = sample(0x40, "37313336313232323732373032383036313730394644535731323334353637383900806F")
    private val id00 = sample(0x00, "13024843433734413032070102000000")
    private val rawDf = sample(0xDF, "01020304050607" + List(5) { "000102030405060" + it }.joinToString(""))

    @Test fun splitsMatchingProfileAndPreservesPositionsAndZeros() {
        val raw = KwpObservedSnapshot(9).withSample(rawDf)
        assertNull(raw.layout(rawDf))
        val snapshot = raw.withSample(id40).withSample(id00)
        assertTrue(snapshot.profileMatched)
        assertEquals(listOf("713612227270", "28061709FDSW", "123456789"), snapshot.layout(id40)?.ascii)
        assertEquals("00806F", snapshot.layout(id40)?.tailHex)
        assertEquals(listOf("HCC74A02"), snapshot.layout(id00)?.ascii)
        assertEquals("070102000000", snapshot.layout(id00)?.tailHex)
        val df = snapshot.layout(rawDf)!!
        assertEquals("01020304050607", df.prefixHex)
        assertEquals(List(5) { "000102030405060" + it }, df.injectorSlots)
        val truncated = rawDf.copy(data = rawDf.data.dropLast(1))
        assertNull(snapshot.withSample(truncated).layout(truncated))
    }

    @Test fun retainsRawConfigurationAndInvalidatesOnIdentityChange() {
        val prefix = "AABBCCDDEEFF"
        val snapshot = KwpObservedSnapshot(9).withSample(id40).withSample(id00).withSample(rawDf)
            .withSample(sample(0x30, prefix + "00".repeat(13))).withSample(sample(0xA8, prefix))
        assertEquals(true, snapshot.configurationPrefixMatches)
        val updated = snapshot.withSample(id00.copy(data = id00.data.dropLast(1) + 1))
        assertFalse(updated.profileMatched)
        assertNull(updated.configurationPrefixMatches)
        assertFalse(updated.samples.containsKey(0xDF))
        assertEquals(9L, updated.connectionEpoch)
        assertFalse(KwpObservedSnapshot(10).profileMatched)
    }

    @Test fun retainsEveryB2ByteButRejectsCorruptRecordedFrames() {
        val payload = listOf(0x61, 0xB2) + (0..25)
        val wire = listOf(0x9C, 0xF1, 0x10) + payload
        val frame = (wire + (wire.sum() and 255)).joinToString("") { "%02X".format(it) }
        val fields = KwpFieldInspector.inspectRecorded(LegacyKwpCommand.BLOCK_B2, frame)
        assertEquals((0..25).toList(), fields.map { it.byteOffset })
        assertEquals((0..25).toList(), fields.map { it.raw.single() })
        assertTrue(KwpFieldInspector.inspectRecorded(LegacyKwpCommand.BLOCK_B2, frame.dropLast(2)).isEmpty())
    }
}

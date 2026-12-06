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

    @Test fun verifiesFiveC2iSlotsAndProgrammingDateOnBothFieldFrames() {
        val records = javaClass.getResourceAsStream("/kwp/c2i-field-dec06.tsv")!!.bufferedReader().use { it.readLines() }
        val request = KwpLocalRead(0xDF)
        val layouts = records.mapIndexed { index, row ->
            val raw = row.substringAfter('\t')
            val reply = ElmReply(request, raw, ReplyStatus.OK, 1, index.toLong())
            val exchange = KwpLocalDiscovery.interpret(request, reply, 1.0)
            val sample = KwpObservedProfile.capture(exchange)!!
            val snapshot = KwpObservedSnapshot(9).withSample(id40).withSample(sample)
            val corrupt = reply.copy(body = raw.dropLast(2) + "00")
            assertNull(KwpObservedProfile.capture(KwpLocalDiscovery.interpret(request, corrupt, 1.0)))
            snapshot.layout(sample)!!
        }
        val (before, after) = layouts
        assertEquals("2024-08-28", before.c2iProgrammingDate?.toString())
        assertEquals("2026-12-06", after.c2iProgrammingDate?.toString())
        assertEquals("1330081C", before.c2iUnknownHeader)
        assertEquals("13300821", after.c2iUnknownHeader)
        assertEquals("94B98B9539854A4A", before.injectorSlots.first())
        assertEquals(listOf("1CB533532D4D2AAA", "64B96396B1852B6B", "58B59357B5914B6A",
            "D0B96395B9758C8D", "24B9835731814B0B"), after.injectorSlots)
        assertEquals(before.injectorSlots.drop(1), after.injectorSlots.drop(1))
    }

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

    @Test fun decodesVerifiedIdentificationOnlyWithMatchingProfileInSameSnapshot() {
        val request = KwpIdentificationRead(KwpIdentificationOption.PROFILE_DATA_TABLE)
        val prefix = "TESTREXTN00000001HCC74A02".map(Char::code)
        val payload = listOf(0x5A, 0x80) + prefix + listOf(0x26, 0x12, 0x06)
        val frame = listOf(0x80 or payload.size, 0xF1, 0x10) + payload
        val raw = (frame + (frame.sum() and 0xFF)).joinToString("") { "%02X".format(it) }
        fun capture(body: String): KwpObservedSample? {
            val reply = ElmReply(request, body, ReplyStatus.OK, 1, 77)
            return KwpObservedProfile.capture(KwpLocalDiscovery.interpret(request, reply, 1.0))
        }

        val id80 = capture(raw)!!
        assertEquals("1A80", id80.command)
        assertNull(capture(raw.dropLast(2)))
        assertNull(capture(raw.drop(6).dropLast(2)))
        val unmatched = KwpObservedSnapshot(9).withSample(id80)
        assertNull(unmatched.layout(id80))
        assertEquals(9L, unmatched.connectionEpoch)
        val matched = unmatched.withSample(id40)
        assertEquals(KwpScanDocIdentity("HCC74", "A02", "261206"),
            matched.layout(id80)?.scanDocIdentity)
        assertEquals(true, matched.layout(id80)?.scanDocIdentity?.matchesHcc74)
        assertEquals(KwpObservedProfile.MATCHED_STATUS, matched.identificationStatus)
        assertEquals("TESTREXTN00000001", matched.layout(id80)?.vin?.value)
        assertEquals(KwpVinStatus.VALID_FORMAT, matched.layout(id80)?.vin?.status)
        val otherNumber = id80.copy(data = prefix.take(17) + "HCD38B03".map(Char::code))
        assertEquals(false, matched.withSample(otherNumber).layout(otherNumber)?.scanDocIdentity?.matchesHcc74)
        val short = id80.copy(data = prefix.dropLast(1))
        assertNull(matched.withSample(short).layout(short))
        val nonAscii = id80.copy(data = listOf(0xFF) + prefix.drop(1))
        val invalidVin = matched.withSample(nonAscii).layout(nonAscii)
        assertEquals(KwpVinStatus.INVALID_FORMAT, invalidVin?.vin?.status)
        assertNull(invalidVin?.vin?.value)
        assertEquals("HCC74", invalidVin?.scanDocIdentity?.softwareNumber)
        assertNull(KwpObservedSnapshot(10).withSample(id40).layout(id80))
        val different40 = id40.copy(data = listOf('8'.code) + id40.data.drop(1))
        assertTrue(matched.withSample(different40).identificationSamples.isEmpty())
        assertNull(matched.withSample(different40).identificationStatus)
    }

    @Test fun capturesAllPositiveIdentificationOptionsAndDecodesSoftwareWithEmptyVin() {
        fun read(option: KwpIdentificationOption, data: List<Int>): KwpLocalExchange {
            val request = KwpIdentificationRead(option)
            val payload = listOf(0x5A, option.identifier) + data
            val frame = listOf(0x80 or payload.size, 0xF1, 0x10) + payload
            val raw = (frame + (frame.sum() and 0xFF)).joinToString("") { "%02X".format(it) }
            return KwpLocalDiscovery.interpret(request, ElmReply(request, raw, ReplyStatus.OK, 1, 12), 1.0)
        }

        val emptyVin = List(17) { 0 }
        val id80 = KwpObservedProfile.capture(read(KwpIdentificationOption.PROFILE_DATA_TABLE,
            emptyVin + "HCC74A02".map(Char::code) + listOf(7, 0x11, 0x28)))!!
        val id81 = KwpObservedProfile.capture(read(KwpIdentificationOption.PROFILE_SCALING_TABLE, (0..13).toList()))!!
        val id90 = KwpObservedProfile.capture(read(KwpIdentificationOption.INHERITED_VIN, emptyVin))!!
        val snapshot = KwpObservedSnapshot(9).withSample(id80).withSample(id81).withSample(id90)
        assertEquals(listOf("1A80", "1A81", "1A90"), snapshot.records.map { it.command })
        assertNull(snapshot.layout(id81))
        assertEquals(KwpObservedVin("00".repeat(17), null, KwpVinStatus.EMPTY), snapshot.layout(id90)?.vin)
        val decoded80 = snapshot.withSample(id40).layout(id80)!!
        assertEquals(KwpVinStatus.EMPTY, decoded80.vin?.status)
        assertEquals(KwpScanDocIdentity("HCC74", "A02", "071128"), decoded80.scanDocIdentity)
    }

    @Test fun retainsEveryB2ByteButRejectsCorruptRecordedFrames() {
        val data = (0..25).toMutableList().apply { this[14] = 0xFF }
        val payload = listOf(0x61, 0xB2) + data
        val wire = listOf(0x9C, 0xF1, 0x10) + payload
        val frame = (wire + (wire.sum() and 255)).joinToString("") { "%02X".format(it) }
        val fields = KwpFieldInspector.inspectRecorded(LegacyKwpCommand.BLOCK_B2, frame)
        assertEquals((0..25).toList(), fields.map { it.byteOffset })
        assertEquals(data, fields.map { it.raw.single() })
        assertEquals(0.0, fields[2].value!!, 0.0)
        assertEquals(1.0, fields[3].value!!, 0.0)
        assertNull(fields[14].value)
        assertEquals("UNVERIFIED_RAW_FF", fields[14].status)
        assertNull(fields[7].value)
        assertTrue(KwpFieldInspector.inspectRecorded(LegacyKwpCommand.BLOCK_B2, frame.dropLast(2)).isEmpty())
    }
}

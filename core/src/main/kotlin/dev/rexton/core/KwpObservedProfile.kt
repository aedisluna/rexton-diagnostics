package dev.rexton.core

import java.time.DateTimeException
import java.time.LocalDate

data class KwpObservedSample(
    val identifier: Int,
    val data: List<Int>,
    val commandId: Long,
    val receivedAt: String?,
    val service: Int = 0x21
) {
    val command: String get() = "%02X%02X".format(service, identifier)
    val rawHex: String get() = data.toHex()
}

data class KwpObservedLayout(
    val prefixHex: String = "",
    val ascii: List<String> = emptyList(),
    val tailHex: String = "",
    val injectorSlots: List<String> = emptyList(),
    val c2iProgrammingDate: LocalDate? = null,
    val c2iProgrammingDateRaw: String? = null,
    val c2iUnknownHeader: String? = null,
    val scanDocIdentity: KwpScanDocIdentity? = null,
    val vin: KwpObservedVin? = null
)

enum class KwpVinStatus { VALID_FORMAT, EMPTY, INVALID_FORMAT }

data class KwpObservedVin(val rawHex: String, val value: String?, val status: KwpVinStatus)

data class KwpScanDocIdentity(
    val softwareNumber: String,
    val softwareVersion: String,
    val rawProgrammingDate: String
) {
    val matchesHcc74: Boolean get() = softwareNumber == "HCC74"
}

private fun List<Int>.toHex(): String = joinToString("") { "%02X".format(it) }

object KwpObservedProfile {
    const val ID = "d27dt-1081-28061709fdsw-observed"
    const val MATCHED_STATUS = "MATCHED_OBSERVED_SIGNATURE"
    const val EVIDENCE = "docs/research/delphi_kwp_audit.md"
    private val identifiers = setOf(0x00, 0x01, 0x02, 0x30, 0x40, 0x50, 0xA8, 0xDF)
    private val identification = setOf(0x00, 0x01, 0x02, 0x40)
    private val vinPattern = Regex("[A-HJ-NPR-Z0-9]{17}")
    private val softwarePattern = Regex("[A-Z0-9]+")

    fun capture(exchange: KwpLocalExchange): KwpObservedSample? {
        val request = exchange.request
        val bytes = exchange.data ?: return null
        if (request is KwpLocalRead && (request.identifier !in identifiers || bytes.isEmpty())) return null
        return KwpObservedSample(request.identifier, bytes, exchange.reply.commandId,
            exchange.reply.timing?.receivedAt, request.service)
    }

    private fun List<Int>.ascii(from: Int, until: Int): String? =
        subList(from, until).takeIf { bytes -> bytes.all { it in 0x20..0x7E } }
            ?.map(Int::toChar)?.joinToString("")

    private fun vin(bytes: List<Int>): KwpObservedVin {
        val value = bytes.ascii(0, bytes.size)?.takeIf(vinPattern::matches)
        val status = when {
            value != null -> KwpVinStatus.VALID_FORMAT
            bytes.size == 17 && bytes.all { it == 0 } -> KwpVinStatus.EMPTY
            else -> KwpVinStatus.INVALID_FORMAT
        }
        return KwpObservedVin(bytes.toHex(), value, status)
    }

    private fun identity(sample: KwpObservedSample): KwpObservedLayout? = with(sample) {
        when {
            identifier in 0x00..0x02 && data.size == 16 -> {
                val text = data.ascii(2, 10) ?: return null
                KwpObservedLayout(data.take(2).toHex(), listOf(text), data.drop(10).toHex())
            }
            identifier == 0x40 && data.size == 36 -> {
                val parts = listOf(data.ascii(0, 12), data.ascii(12, 24), data.ascii(24, 33))
                if (parts.any { it == null }) return null
                KwpObservedLayout(ascii = parts.filterNotNull(), tailHex = data.drop(33).toHex())
            }
            else -> null
        }
    }

    internal fun matches(samples: Map<Int, KwpObservedSample>): Boolean {
        val designators = samples[0x40]?.let(::identity)?.ascii ?: return false
        return designators.take(2) == listOf("713612227270", "28061709FDSW")
    }

    internal fun isIdentity(identifier: Int): Boolean = identifier in identification

    private fun c2iDate(bytes: List<Int>): LocalDate? {
        if (bytes.any { it ushr 4 > 9 || it and 0x0F > 9 }) return null
        val (year, month, day) = bytes.map { (it ushr 4) * 10 + (it and 0x0F) }
        return try {
            LocalDate.of(2000 + year, month, day)
        } catch (_: DateTimeException) {
            null
        }
    }

    internal fun decode(sample: KwpObservedSample): KwpObservedLayout? {
        val data = sample.data
        if (sample.service == 0x1A) {
            return when (sample.identifier) {
                KwpIdentificationOption.INHERITED_VIN.identifier -> KwpObservedLayout(vin = vin(data))
                KwpIdentificationOption.PROFILE_DATA_TABLE.identifier -> {
                    if (data.size < 25) return null
                    val number = data.ascii(17, 22)?.takeIf(softwarePattern::matches)
                    val version = data.ascii(22, 25)?.takeIf(softwarePattern::matches)
                    val identity = if (number != null && version != null) {
                        KwpScanDocIdentity(number, version, data.drop(25).toHex())
                    } else null
                    KwpObservedLayout(scanDocIdentity = identity, vin = vin(data.take(17)))
                }
                else -> null
            }
        }
        return if (sample.identifier == 0xDF && data.size == 47) {
            val dateBytes = data.take(3)
            KwpObservedLayout(
                prefixHex = data.take(7).toHex(),
                injectorSlots = data.drop(7).chunked(8).map { it.toHex() },
                c2iProgrammingDate = c2iDate(dateBytes),
                c2iProgrammingDateRaw = dateBytes.toHex(),
                c2iUnknownHeader = data.subList(3, 7).toHex()
            )
        } else identity(sample)
    }
}

data class KwpObservedSnapshot(
    val connectionEpoch: Long,
    val samples: Map<Int, KwpObservedSample> = emptyMap(),
    val identificationSamples: Map<Int, KwpObservedSample> = emptyMap()
) {
    val profileMatched: Boolean get() = KwpObservedProfile.matches(samples)
    val identificationStatus: String? get() = KwpObservedProfile.MATCHED_STATUS.takeIf { profileMatched }
    val records: List<KwpObservedSample>
        get() = identificationSamples.values.sortedBy { it.identifier } + samples.values.sortedBy { it.identifier }

    fun withSample(sample: KwpObservedSample): KwpObservedSnapshot {
        if (sample.service == 0x1A) return copy(identificationSamples = identificationSamples + (sample.identifier to sample))
        val previous = samples[sample.identifier]
        val changed = KwpObservedProfile.isIdentity(sample.identifier) && previous != null && previous.data != sample.data
        return if (changed) KwpObservedSnapshot(connectionEpoch, mapOf(sample.identifier to sample))
        else copy(samples = samples + (sample.identifier to sample))
    }

    fun layout(sample: KwpObservedSample): KwpObservedLayout? {
        val identificationRead = sample.service == 0x1A
        val recorded = if (identificationRead) identificationSamples[sample.identifier] else samples[sample.identifier]
        if (recorded != sample) return null
        val standardVin = identificationRead && sample.identifier == KwpIdentificationOption.INHERITED_VIN.identifier
        return if (standardVin || profileMatched) KwpObservedProfile.decode(sample) else null
    }

    val configurationPrefixMatches: Boolean?
        get() {
            if (!profileMatched) return null
            val long = samples[0x30]?.data?.takeIf { it.size == 19 } ?: return null
            val short = samples[0xA8]?.data?.takeIf { it.size == 6 } ?: return null
            return long.take(6) == short
        }
}

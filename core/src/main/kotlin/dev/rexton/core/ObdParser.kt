package dev.rexton.core

object ObdParser {
    private data class Pending(val length: Int, var next: Int, val bytes: MutableList<Int>, val raw: StringBuilder)
    fun parse(body: String, protocol: Int?): ParseResult {
        val messages = mutableListOf<ObdMessage>()
        val issues = mutableListOf<String>()
        val pending = mutableMapOf<String, Pending>()
        fun add(ecu: String?, bytes: List<Int>, raw: String, boundaryKnown: Boolean = true) {
            if (bytes.firstOrNull() in listOf(0x41, 0x43, 0x47, 0x4A, 0x50, 0x54, 0x58, 0x5A, 0x61, 0x7E, 0x7F)) messages += ObdMessage(ecu, bytes, raw, boundaryKnown)
            else issues += "Неизвестный формат диагностических данных: $raw"
        }
        for (original in body.split(Regex("[\r\n]+"))) {
            var line = original.trim().uppercase().replace(Regex("^SEARCHING\\.*"), "").trim()
            if (line.isEmpty() || line in listOf("NO DATA", "OK", "STOPPED")) continue
            if (line.matches(Regex("[0-9A-F]:.*"))) { issues += "Индексированный ответ требует заголовка ECU: $line"; continue }
            line = line.replace(" ", "").replace("\t", "")
            if (!line.matches(Regex("[0-9A-F]+"))) { issues += "Сообщение адаптера: $original"; continue }
            var ecu: String? = null
            var hex = line
            val can = protocol in listOf(6, 7, 8, 9)
            if (can) {
                val headerLength = if (protocol in listOf(6, 8)) 3 else 8
                if (line.length <= headerLength || (line.length - headerLength) % 2 != 0) { issues += "Неверный CAN-заголовок: $line"; continue }
                ecu = line.take(headerLength); hex = line.drop(headerLength)
            }
            if (hex.length % 2 != 0) { issues += "Нечётное число hex-цифр: $line"; continue }
            var bytes = hex.chunked(2).map { it.toInt(16) }
            var boundaryKnown = true
            if (can) {
                if (bytes.isEmpty()) continue
                when (bytes[0] shr 4) {
                    0 -> {
                        val length = bytes[0] and 15
                        if (length == 0 || bytes.size < length + 1) issues += "Неполный CAN single frame: $line"
                        else add(ecu, bytes.drop(1).take(length), line)
                    }
                    1 -> {
                        if (bytes.size < 3) { issues += "Неполный CAN first frame: $line"; continue }
                        val length = ((bytes[0] and 15) shl 8) or bytes[1]
                        if (length <= 7 || length > 4095) { issues += "Неверная длина ISO-TP: $line"; continue }
                        if (pending.containsKey(ecu!!)) issues += "Прерван предыдущий ISO-TP ответ $ecu"
                        pending[ecu] = Pending(length, 1, bytes.drop(2).toMutableList(), StringBuilder(line))
                    }
                    2 -> {
                        val part = pending[ecu]
                        if (part == null) { issues += "CAN continuation без first frame: $line"; continue }
                        if ((bytes[0] and 15) != part.next) { pending.remove(ecu); issues += "Нарушена последовательность ISO-TP $ecu"; continue }
                        part.next = (part.next + 1) and 15; part.bytes += bytes.drop(1); part.raw.append("\n").append(line)
                        if (part.bytes.size >= part.length) { add(ecu, part.bytes.take(part.length), part.raw.toString()); pending.remove(ecu) }
                    }
                    else -> issues += "Неизвестный CAN PCI: $line"
                }
            } else if (protocol in listOf(3, 4, 5)) {
                if (bytes.size < 4) { issues += "Короткий K-line ответ: $line"; continue }
                ecu = "%02X".format(bytes[2])
                val headerLength = if (protocol in listOf(4, 5) && bytes[0] and 0x3F == 0) 4 else 3
                if (bytes.size <= headerLength) { issues += "Нет K-line payload: $line"; continue }
                if (protocol in listOf(4, 5)) {
                    val length = if (headerLength == 4) bytes[3] else bytes[0] and 0x3F
                    val expected = headerLength + length
                    if (bytes.size == expected + 1) {
                        if ((bytes.dropLast(1).sum() and 255) != bytes.last()) { issues += "Неверная KWP checksum: $line"; continue }
                        bytes = bytes.dropLast(1)
                    } else if (bytes.size != expected) { issues += "Неверная длина KWP: $line"; continue }
                } else {
                    val payload = bytes.drop(3)
                    val pid = payload.getOrNull(1)
                    val expected = if (payload.firstOrNull() == 0x41) when {
                        pid != null && PidBitmap.isBitmap(pid) -> 6
                        pid == 0x0D -> 3
                        pid != null && StartPid.byId[pid] != null -> 2 + StartPid.byId.getValue(pid).bytes
                        else -> null
                    } else null
                    if (expected != null) {
                        if (payload.size == expected + 1) {
                            if ((bytes.dropLast(1).sum() and 255) != bytes.last()) { issues += "Неверная ISO9141 checksum: $line"; continue }
                            bytes = bytes.dropLast(1)
                        } else if (payload.size != expected) { issues += "Неверная длина ISO9141: $line"; continue }
                    } else if ((bytes.dropLast(1).sum() and 255) == bytes.last()) {
                        bytes = bytes.dropLast(1)
                    } else {
                        boundaryKnown = false
                        issues += "ISO9141: неизвестная длина payload, checksum не подтверждена: $line"
                    }
                }
                add(ecu, bytes.drop(headerLength), line, boundaryKnown)
            } else if (protocol in listOf(1, 2)) {
                if (bytes.size <= 3) { issues += "Короткий J1850 ответ: $line"; continue }
                ecu = "%02X".format(bytes[2]); add(ecu, bytes.drop(3), line)
            } else {
                // Headerless payload is accepted only when the service is unambiguous. ECU stays unknown.
                add(null, bytes, line)
            }
        }
        pending.keys.forEach { issues += "Незавершённый ISO-TP ответ ECU $it" }
        return ParseResult(messages, issues)
    }
}

object PidBitmap {
    fun isBitmap(pid: Int): Boolean = pid in 0..0xE0 && pid % 0x20 == 0
    fun decode(payload: List<Int>, base: Int): Set<Int>? {
        if (payload.size != 6 || payload[0] != 0x41 || payload[1] != base || !isBitmap(base) || payload.any { it !in 0..255 }) return null
        val bits = payload.drop(2).fold(0L) { acc, b -> (acc shl 8) or b.toLong() }
        return (1..32).filter { bits and (1L shl (32 - it)) != 0L }.map { base + it }.filter { it <= 0xFF }.toSet()
    }
}
object DtcParser {
    fun decode(message: ObdMessage, can: Boolean, category: String): DtcDecode {
        if (!message.payloadBoundaryKnown) return DtcDecode(emptyList(), false, "Границы payload не подтверждены")
        if (message.payload.firstOrNull() !in listOf(0x43, 0x47, 0x4A)) return DtcDecode(emptyList(), false, "Нет положительного ответа DTC")
        var data = message.payload.drop(1)
        if(data.isEmpty()) return DtcDecode(emptyList(), false, "Пустой ответ DTC без данных")
        if (can) {
            val count = data.firstOrNull() ?: return DtcDecode(emptyList(), false, "Нет количества DTC")
            if (data.size < 1 + count * 2) return DtcDecode(emptyList(), false, "Неполный список DTC")
            data = data.drop(1).take(count * 2)
        }
        if (data.size % 2 != 0) return DtcDecode(emptyList(), false, "Нечётная длина DTC")
        val codes = data.chunked(2).filterNot { it[0] == 0 && it[1] == 0 }.map {
            val a = it[0]; val b = it[1]
            Dtc("${"PCBU"[a shr 6]}${(a shr 4) and 3}${"%X%02X".format(a and 15, b)}", message.ecu, category)
        }
        return DtcDecode(codes, true)
    }
}

package dev.rexton.core

data class KwpMilRise(val firstHighAtNanos: Long, val confirmedByCommandId: Long)

/** A new poll or a broken sample stream must establish its own baseline. */
class KwpMilTrigger {
    private var stable: Int? = null
    private var preceding: Int? = null
    private var previousAt: Long? = null
    private var previousCommandId: Long? = null

    fun reset() {
        stable = null
        preceding = null
        previousAt = null
        previousCommandId = null
    }

    fun observe(block: KwpBlock): KwpMilRise? {
        val payload = block.messages.firstOrNull()?.payload
        val received = block.reply.timing?.receivedNanos
        val commandId = block.reply.commandId
        val raw = payload?.getOrNull(26)
        if (block.status != "RAW_RECEIVED" || block.reply.command != LegacyKwpCommand.BLOCK_B2 ||
            payload?.size != 28 || payload.take(2) != listOf(0x61, 0xB2) || raw !in 0..1 || received == null
        ) {
            reset()
            return null
        }
        if (commandId == previousCommandId) return null
        val priorAt = previousAt
        if (priorAt != null && received - priorAt !in 1L..4_000_000_000L) reset()
        val rise = if (raw == preceding && raw != stable) {
            val changed = if (stable == 0 && raw == 1) previousAt?.let { KwpMilRise(it, commandId) } else null
            stable = raw
            changed
        } else null
        preceding = raw
        previousAt = received
        previousCommandId = commandId
        return rise
    }
}

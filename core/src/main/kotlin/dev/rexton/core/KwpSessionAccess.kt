package dev.rexton.core

/** Validate the current K-line session before considering a fresh fast-init.
 * A missing prompt/transport exception propagates: an unsynchronised ELM must not receive a reset.
 */
class KwpSessionAccess(
    private val query: suspend (ElmRequest)->ElmReply,
    private val reinitialize: suspend ()->Boolean
) {
    suspend fun ensure(allowed: ()->Boolean): Boolean {
        if(!allowed())return false
        val reply=query(LegacyKwpCommand.TESTER_PRESENT)
        if(!allowed())return false
        val alive = reply.command == LegacyKwpCommand.TESTER_PRESENT &&
            KwpResponses.matchesPositive(reply, listOf(0x7E))
        return alive || (reinitialize() && allowed())
    }
}

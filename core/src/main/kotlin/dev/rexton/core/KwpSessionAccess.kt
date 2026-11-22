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
        val parsed=if(reply.command==LegacyKwpCommand.TESTER_PRESENT && reply.status==ReplyStatus.OK)ObdParser.parse(reply.body,5)else ParseResult(emptyList(),emptyList())
        val alive=parsed.issues.isEmpty() && parsed.messages.isNotEmpty() && parsed.messages.all {
            KwpResponses.fromTarget(it) && it.payload.firstOrNull()==0x7E
        }
        return if(alive)true else reinitialize() && allowed()
    }
}

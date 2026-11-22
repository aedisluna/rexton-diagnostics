package dev.rexton.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Finite retry loop. It establishes a transport; it never retains or replays an ECU command. */
class ConnectionRecovery(private val delays:List<Long> = listOf(1000,3000,8000)) {
    suspend fun run(allowed:()->Boolean,attempt:suspend (Int)->Unit,failed:suspend (Int,Exception)->Unit):Boolean {
        for((index,pause) in delays.withIndex()) {
            if(!allowed())return false
            delay(pause);currentCoroutineContext().ensureActive()
            if(!allowed())return false
            try { attempt(index+1);return true }
            catch(e:CancellationException){throw e}
            catch(e:Exception){failed(index+1,e)}
        }
        return false
    }
}

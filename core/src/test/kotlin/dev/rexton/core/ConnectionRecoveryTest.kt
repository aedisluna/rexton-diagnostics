package dev.rexton.core
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionRecoveryTest {
    @Test fun transientFailuresStopAfterSuccessAndExhaustionIsFinite()=runTest {
        val calls=mutableListOf<Int>();val failures=mutableListOf<Int>()
        assertTrue(ConnectionRecovery(listOf(1,2,3)).run({true},{n->calls+=n;if(n<3)throw java.io.IOException("offline")},{n,_->failures+=n}))
        assertEquals(listOf(1,2,3),calls);assertEquals(listOf(1,2),failures)
        var total=0;assertFalse(ConnectionRecovery(listOf(1,2,3)).run({true},{total++;throw java.io.IOException()},{_,_->}));assertEquals(3,total)
    }
    @Test fun explicitStopDuringBackoffNeverStartsAnotherAttempt()=runTest {
        var allowed=true;var calls=0
        val job=launch{ConnectionRecovery(listOf(1000,3000,8000)).run({allowed},{calls++;throw java.io.IOException()},{_,_->})}
        advanceTimeBy(1001);assertEquals(1,calls);allowed=false;advanceUntilIdle();job.join();assertEquals(1,calls)
    }
    @Test fun cancellationOfAnInFlightAttemptIsNotRetried()=runTest {
        var calls=0;var failures=0
        val job=launch{ConnectionRecovery(listOf(1,1,1)).run({true},{calls++;awaitCancellation()},{_,_->failures++})}
        advanceTimeBy(2);job.cancelAndJoin();advanceUntilIdle();assertEquals(1,calls);assertEquals(0,failures)
    }
}

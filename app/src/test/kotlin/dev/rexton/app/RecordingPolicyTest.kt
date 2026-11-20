package dev.rexton.app

import org.junit.Assert.*
import org.junit.Test

class RecordingPolicyTest {
    @Test fun backgroundReadsRequireExplicitServiceRequest() {
        assertTrue(RecordingPolicy.canRead(true,false))
        assertTrue(RecordingPolicy.canRead(false,true))
        assertFalse(RecordingPolicy.canRead(false,false))
    }
    @Test fun wakeLockOnlyCoversActualBackgroundRecordingWork() {
        val active=DiagnosticState(backgroundActive=true,backgroundRequested=true,appVisible=false,connected=true,recording="test",polling=true)
        assertTrue(RecordingPolicy.needsWakeLock(active))
        for(s in listOf(active.copy(appVisible=true),active.copy(backgroundActive=false),active.copy(backgroundRequested=false),active.copy(connected=false),active.copy(recording=null),active.copy(polling=false)))assertFalse(RecordingPolicy.needsWakeLock(s))
        assertTrue(RecordingPolicy.needsWakeLock(active.copy(polling=false,commandInFlight=true)))
    }
    @Test fun notificationDoesNotClaimPollingAfterConnectionLoss() {
        assertTrue(RecordingPolicy.notificationText(DiagnosticState(connected=false,recording="test",polling=true)).startsWith("Связь потеряна"))
        assertTrue(RecordingPolicy.notificationText(DiagnosticState(connected=true,recording="test",error="bad")).startsWith("Опрос остановлен"))
        assertTrue(RecordingPolicy.notificationText(DiagnosticState(connected=true,recording="test",polling=true)).startsWith("Идёт опрос"))
        assertTrue(RecordingPolicy.notificationText(DiagnosticState(connected=true,recording="test",polling=true,error="Export failed")).startsWith("Идёт опрос"))
    }
}

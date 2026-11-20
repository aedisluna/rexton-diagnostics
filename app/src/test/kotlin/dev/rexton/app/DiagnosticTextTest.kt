package dev.rexton.app
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
class DiagnosticTextTest {
 @Test fun missingAndNonfiniteValuesAreNeverZeros(){for(v in listOf(null,Double.NaN,Double.POSITIVE_INFINITY))assertEquals("—",displayValue(v))}
 @Test fun legitimateZeroAndNegativeValuesRemainVisible(){assertEquals("0",displayValue(0.0));assertEquals("-100",displayValue(-100.0))}
 @Test fun localizedDecimalsPreserveValue(){assertEquals("13.5",displayValue(13.5,Locale.US));assertEquals("13,5",displayValue(13.5,Locale.forLanguageTag("ru")))}
 @Test fun timestampUsesExplicitZoneAndKeepsUnknownText(){assertEquals("14:30:09",displayTime("2026-11-20T11:30:09Z",ZoneId.of("Europe/Moscow")));assertEquals("unknown",displayTime("unknown"))}
 @Test fun unknownClearOutcomeDoesNotBecomeFailureOrSuccess(){val text=diagnosticErrorText("Результат 14FF00 неизвестен: таймаут");assertTrue(text.contains("неизвестен"));assertTrue(text.contains("Повторная отправка"));assertFalse(text.contains("очищены"))}
 @Test fun noDataAndVerifiedEmptyHaveDifferentMessages(){assertTrue(dtcEmptyText(true).contains("в полученном ответе",true));assertTrue(dtcEmptyText(false).contains("не означают отсутствия"));assertNotEquals(dtcEmptyText(true),dtcEmptyText(false))}
}

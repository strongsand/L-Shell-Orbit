package io.github.strongsand.lshell

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class AntennaPresentationTest {
    @Test fun measuredZeroIsAvailable() {
        assertEquals(0f, antennaObstructionPercent(0f, true)!!, 0f)
    }
    @Test fun missingOfflineAndInvalidReadingsStayAbsent() {
        assertNull(antennaObstructionPercent(null, true))
        assertNull(antennaObstructionPercent(0f, false))
        assertNull(antennaObstructionPercent(Float.NaN, true))
        assertNull(antennaObstructionPercent(Float.POSITIVE_INFINITY, true))
    }
    @Test fun finiteValuesUseTheExistingFractionToPercentScale() {
        assertEquals(25f, antennaObstructionPercent(.25f, true)!!, 0f)
        assertEquals(100f, antennaObstructionPercent(1f, true)!!, 0f)
        assertEquals(100f, antennaObstructionPercent(2f, true)!!, 0f)
        assertEquals(0f, antennaObstructionPercent(-1f, true)!!, 0f)
    }

    @Test fun orientationUsesTheSelectedLocaleAndKeepsMeasuredZero() {
        val portuguese = Locale.forLanguageTag("pt-BR")
        assertEquals("-159,97°", antennaAngleLabel(-159.96765f, portuguese))
        assertEquals("59.29°", antennaAngleLabel(59.290028f, Locale.ENGLISH))
        assertEquals("59,29°", antennaAngleLabel(59.290028f, Locale.forLanguageTag("es-ES")))
        assertEquals("0°", antennaAngleLabel(-0.0004f, portuguese))
        assertNull(antennaAngleLabel(Float.NaN, portuguese))
        assertNull(antennaAngleLabel(Float.POSITIVE_INFINITY, portuguese))
    }
}

package ebuparser

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ClassificationChartsKtTest {
    private val reports =
        readCsvRows(
            """
            Bericht,Ereignisart,Datum,Brand,Verletzte,Tote
            001,Entgleisung,01.02.2010,1,3,
            002,Personenunfall,05.06.2010,0,,1
            003,Kollision,07.08.2012,,0,0
            """.trimIndent(),
        )

    @Test
    fun testReportsPerYear_GapYearsAndOther() {
        val (series, stacks) = reportsPerYearByEventType(reports)
        assertEquals(listOf("2010", "2011", "2012"), stacks.map { it.label })
        assertEquals(1, stacks[0].values[series.indexOf("Entgleisung")])
        assertEquals(1, stacks[0].values[series.indexOf(OTHER)])
        assertEquals(0, stacks[1].values.sum())
    }

    @Test
    fun testCircumstanceShares_UnknownLeftOut() {
        val fire = circumstanceShares(reports).single { it.label == "Brand" }
        assertEquals(Share("Brand", 1, 2), fire)
    }

    @Test
    fun testCasualties_OnlyWithInjuredCount() {
        assertEquals(listOf("001", "003"), casualties(reports).map { it.report })
    }

    @Test
    fun testNiceStep() {
        assertEquals(10.0, niceStep(36.0))
        assertEquals(50.0, niceStep(156.0))
    }
}

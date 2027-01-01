package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test

class OperationPanelAlertsTest {
    @Test fun trueWarningSurvivesProgressButStaleEventsAndExplicitDuplicatesDoNot() {
        val alerts = OperationPanelAlerts()
        val warning = DiagnosticLogPolicy.Level.WARNING
        val error = DiagnosticLogPolicy.Level.ERROR
        alerts.record("first", "warning with independent cause", warning, false)
        assertEquals(warning, alerts.level("first", "warning with independent cause"))
        assertNull(alerts.level("second", "warning with independent cause"))
        alerts.record("second", "write was not confirmed", error, true)
        assertNull(alerts.level("second", "write was not confirmed"))
        // Identical text isn't itself a duplicate if an independent event actually emitted it.
        alerts.record("second", "write was not confirmed", error, false)
        assertEquals(error, alerts.level("second", "write was not confirmed"))
        alerts.record(null, "unrelated USB notice", warning, false)
        assertNull(alerts.level("second", "unrelated USB notice"))
    }
}

package app.grapheneos.camera.alert

import app.grapheneos.camera.duress.Fix
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertPlanTest {
    private val start = 1_800_000_000_000L
    private val zone = TimeZone.getTimeZone("UTC")
    private val fix = Fix(start, 45.5, -122.65, accuracy = 12.4f)

    @Test
    fun aRestartDoesNotPutOffTheAlert() {
        assertEquals(start + 60_000, AlertPlan.deadline(0, false, start, 60))
        assertEquals(start + 30_000, AlertPlan.deadline(start + 30_000, true, start, 60))
        // Due while the app was gone
        assertEquals(start - 5_000, AlertPlan.deadline(start - 5_000, true, start, 60))
        // From another recording that has been dealt with
        assertEquals(start + 60_000, AlertPlan.deadline(start - 5_000, false, start, 60))
        // The clock was changed
        assertEquals(start + 60_000, AlertPlan.deadline(start + 900_000, true, start, 60))
    }

    @Test
    fun sendsOnceDueAndAgainIfItFails() {
        val waiting = Delivery("1")
        assertFalse(AlertPlan.shouldSend(waiting, start, start - 1))
        assertTrue(AlertPlan.shouldSend(waiting, start, start))

        val sent = waiting.copy(sentAt = start, parts = 2)
        assertFalse(AlertPlan.shouldSend(sent, start, start + 90_000))
        assertTrue("no answer", AlertPlan.shouldSend(sent, start, start + 200_000))

        val failed = AlertPlan.onPartSent(AlertPlan.onPartSent(sent, start, false), start, true)
        assertFalse(failed.done)
        assertFalse(AlertPlan.shouldSend(failed, start, start + 30_000))
        assertTrue(AlertPlan.shouldSend(failed, start, start + 61_000))
    }

    @Test
    fun isDoneWhenEveryPartIs() {
        val one = AlertPlan.onPartSent(Delivery("1", start, parts = 2), start, true)
        assertFalse(one.done)
        assertEquals("about an earlier attempt", one, AlertPlan.onPartSent(one, start - 1, true))
        val two = AlertPlan.onPartSent(one, start, true)
        assertTrue(two.done)
        assertFalse(AlertPlan.shouldSend(two, start, start + 900_000))
    }

    @Test
    fun messageSaysWhereAndUsesPlainCharacters() {
        fun message(name: String = "", text: String = "", started: Long = start, at: Fix? = fix) =
            AlertPlan.message(name, text, started, at, "https://drive.google.com/drive/folders/x", zone)
        val text = message()
        assertTrue(text, text.startsWith("Automatic alert: ${AlertPlan.DEFAULT_MESSAGE} Recording since 8:00 AM."))
        assertTrue(text, "https://maps.google.com/?q=45.500000,-122.650000" in text)
        assertTrue(text, "Location at 8:00 AM, within 12 m" in text)
        assertTrue(text, text.endsWith("folders/x"))
        assertTrue("isn't known yet" in message(at = null))
        assertTrue("Last known" in message(started = start + 300_000))

        val own = message(" Sam ", "I\u2019m in \u201ctrouble\u201d\u2026 call me\n")
        assertTrue(own, own.startsWith("Automatic alert from Sam: I'm in \"trouble\"... call me Recording since"))
        assertTrue("the location is always there", "45.500000,-122.650000" in own)
        val others = listOf(AlertPlan.testMessage("Sam"), AlertPlan.locationMessage("Sam", fix, zone))
        others.forEach { assertTrue(it, " from Sam," in it) }
        for (message in others + text + own) {
            assertTrue(message.all { it in ' '..'~' && it !in "`[]{}\\^|~" })
        }
    }
}

package app.grapheneos.camera.alert

import app.grapheneos.camera.duress.Fix
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class Contact(val name: String, val number: String)

/** One person who has yet to be told, and how that's going. */
data class Delivery(
    val number: String,
    /** When it was last handed to the phone's radio, 0 if it hasn't been. */
    val sentAt: Long = 0,
    val failed: Boolean = false,
    /** Parts of the message that haven't been confirmed yet. */
    val parts: Int = 0,
    val done: Boolean = false,
)

/** What to say and when. Free of Android types, for unit tests. */
object AlertPlan {
    val DELAYS = listOf(15, 30, 60, 120, 180, 300, 600, 900, 1800)
    const val DEFAULT_DELAY = 60
    const val RETRY_MS = 60_000L
    /** Without an answer for this long, a message is taken to be lost. */
    private const val LOST_MS = 180_000L
    private const val GIVE_UP_MS = 6 * 60 * 60 * 1000L
    private const val STALE_MS = 120_000L

    /** Reopening the app after a crash mustn't put off an alert that was already on its way. */
    fun deadline(existing: Long, unfinished: Boolean, now: Long, delaySeconds: Int): Long {
        val fresh = now + delaySeconds * 1000L
        val valid = existing > now && existing <= fresh || unfinished && existing in now - GIVE_UP_MS..now
        return if (valid) existing else fresh
    }

    fun shouldSend(delivery: Delivery, deadline: Long, now: Long) =
        !delivery.done && now in deadline..deadline + GIVE_UP_MS &&
            (delivery.sentAt == 0L || now - delivery.sentAt > (if (delivery.failed) RETRY_MS else LOST_MS))

    fun isOver(all: List<Delivery>, deadline: Long, now: Long) =
        all.all { it.done } || now > deadline + GIVE_UP_MS

    fun onPartSent(delivery: Delivery, sentAt: Long, ok: Boolean): Delivery = when {
        // About an attempt that was already given up on
        delivery.done || delivery.sentAt != sentAt -> delivery
        // Not again at once: without a signal it would only fail again
        !ok -> delivery.copy(failed = true)
        delivery.failed -> delivery
        else -> delivery.copy(parts = delivery.parts - 1, done = delivery.parts <= 1)
    }

    /** Plain characters only: one that isn't would more than double the number of texts it takes. */
    fun message(startedMs: Long, fix: Fix?, folder: String?, zone: TimeZone): String = listOfNotNull(
        "Automatic alert: I started an emergency recording at ${time(startedMs, zone)} and haven't stopped it. " +
            "I may need help.",
        fix?.let { place(it, startedMs, zone) } ?: "My location isn't known yet.",
        folder?.let { "Videos: $it" },
    ).joinToString(" ")

    fun locationMessage(fix: Fix, zone: TimeZone) =
        "Automatic alert, continued. " + place(fix, fix.timeMs, zone)

    const val TEST =
        "Test from duress-doublepress. In an emergency, a text with my location will come from this number."

    private fun place(fix: Fix, startedMs: Long, zone: TimeZone): String {
        val link = String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", fix.latitude, fix.longitude)
        val accuracy = fix.accuracy?.let { ", within ${Math.round(it)} m" }.orEmpty()
        val old = if (fix.timeMs < startedMs - STALE_MS) "Last known location" else "Location"
        return "$old at ${time(fix.timeMs, zone)}$accuracy: $link"
    }

    private fun time(ms: Long, zone: TimeZone) =
        SimpleDateFormat("h:mm a", Locale.US).apply { timeZone = zone }.format(Date(ms))
}

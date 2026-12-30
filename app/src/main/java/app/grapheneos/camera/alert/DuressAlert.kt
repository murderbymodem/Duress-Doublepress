package app.grapheneos.camera.alert

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import android.widget.Toast
import androidx.core.content.edit
import app.grapheneos.camera.R
import app.grapheneos.camera.backup.BackupSettings
import app.grapheneos.camera.backup.Provider
import app.grapheneos.camera.duress.Fix
import java.util.ArrayList
import java.util.TimeZone
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/** Who to text, and how long to wait. */
class AlertSettings(context: Context) {
    private val prefs = context.getSharedPreferences("alert", Context.MODE_PRIVATE)

    var contacts: List<Contact>
        get() = JSONArray(prefs.getString("contacts", "[]")).let { list ->
            List(list.length()) { list.getJSONObject(it) }.map { Contact(it.getString("name"), it.getString("number")) }
        }
        set(value) = prefs.edit {
            val list = value.map { JSONObject().put("name", it.name).put("number", it.number) }
            putString("contacts", JSONArray(list).toString())
        }

    var delaySeconds: Int
        get() = prefs.getInt("delay", AlertPlan.DEFAULT_DELAY)
        set(value) = prefs.edit { putInt("delay", value) }

    /** The user's own, so that people know who it's from. May be empty. */
    var name: String
        get() = prefs.getString("name", "")!!
        set(value) = prefs.edit { putString("name", value.trim()) }

    var message: String
        get() = prefs.getString("message", null) ?: AlertPlan.DEFAULT_MESSAGE
        set(value) = prefs.edit { putString("message", value.trim().ifEmpty { null }) }
}

/** What to show about it while recording. */
data class AlertStatus(val people: Int, val sent: Int, val deadline: Long)

/**
 * Texts the chosen people unless the phone's owner stops the recording in time.
 *
 * The recorder calls [tick] every second. An alarm does the same job if the app is no longer there,
 * and everything it needs to know is on disk. Nothing here may hold up or end a recording, so it has a
 * thread of its own and keeps its failures to itself.
 */
@SuppressLint("StaticFieldLeak") // holds the application context
object DuressAlert {
    private const val TAG = "DuressAlert"
    private const val SAVE_FIX_MS = 15_000L
    private val worker = Executors.newSingleThreadExecutor()

    /** Null if nobody will be texted. */
    @Volatile var status: AlertStatus? = null
        private set

    private class State(
        var started: Long, var deadline: Long, var deliveries: List<Delivery>,
        /** The second message, with a location that the first didn't have yet. */
        var located: Boolean, var follow: List<Delivery>, var fix: Fix?,
    )

    // All only on the worker
    private var state: State? = null
    private var loaded = false
    private var fixSavedAt = 0L

    fun isAllowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    private fun run(context: Context, block: (Context) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            try {
                load(app)
                block(app)
            } catch (e: Exception) {
                Log.e(TAG, "alert failed", e)
            }
        }
    }

    /** A recording has begun. */
    fun arm(context: Context) = run(context) { app ->
        val settings = AlertSettings(app)
        val contacts = settings.contacts
        if (contacts.isEmpty() || !isAllowed(app)) return@run
        val now = System.currentTimeMillis()
        val old = state
        val unfinished = old != null && old.deliveries.any { !it.done }
        val deadline = AlertPlan.deadline(old?.deadline ?: 0, unfinished, now, settings.delaySeconds)
        if (old == null || deadline != old.deadline) {
            state = State(now, deadline, contacts.map { Delivery(it.number) }, false, emptyList(), null)
        }
        changed(app)
        schedule(app, maxOf(deadline, now))
    }

    /** The owner has shown that they're in control. */
    fun disarm(context: Context) = run(context) { app ->
        state = null
        nextAlarm = 0
        changed(app)
        cancelAlarm(app)
    }

    /** Call regularly while recording. */
    fun tick(context: Context, fix: Fix?) {
        if (status != null) run(context) { app -> check(app, fix) }
    }

    /** From the alarm, possibly in a new process. */
    fun onAlarm(context: Context, done: () -> Unit) {
        // The next one at once: the app may get killed before it's done with this one
        schedule(context, System.currentTimeMillis() + AlertPlan.RETRY_MS)
        run(context) { app ->
            check(app, null)
            val state = state
            if (state == null || AlertPlan.isOver(state.deliveries + state.follow, state.deadline, System.currentTimeMillis())) {
                cancelAlarm(app)
            }
        }
        worker.execute(done)
    }

    private fun check(app: Context, fix: Fix?) {
        val state = state ?: return
        val now = System.currentTimeMillis()
        if (fix != null && fix != state.fix) {
            state.fix = fix
            if (now - fixSavedAt > SAVE_FIX_MS) {
                fixSavedAt = now
                save(app)
            }
        }
        if (now < state.deadline) return
        // First, in case the app gets killed while it's sending
        if (now >= nextAlarm && !AlertPlan.isOver(state.deliveries + state.follow, state.deadline, now)) {
            nextAlarm = now + AlertPlan.RETRY_MS
            schedule(app, nextAlarm)
        }

        val zone = TimeZone.getDefault()
        val settings = AlertSettings(app)
        val known = state.fix
        if (state.deliveries.any { AlertPlan.shouldSend(it, state.deadline, now) }) {
            Log.i(TAG, "sending the alert")
            // Only counts as told if everyone gets the message that has it
            if (state.deliveries.all { it.sentAt == 0L && !it.done }) state.located = known != null
            val text = AlertPlan.message(settings.name, settings.message, state.started, known, folder(app), zone)
            state.deliveries = send(app, state.deliveries, state.deadline, now, text, FIRST)
        }
        if (!state.located && known != null) {
            state.located = true
            state.follow = state.deliveries.map { Delivery(it.number) }
        }
        if (known != null && state.follow.any { AlertPlan.shouldSend(it, state.deadline, now) }) {
            state.follow = send(app, state.follow, state.deadline, now, AlertPlan.locationMessage(settings.name, known, zone), FOLLOW)
        }
        if (dirty) changed(app)
        dirty = false
    }

    private var dirty = false
    private var nextAlarm = 0L

    private fun send(
        app: Context, all: List<Delivery>, deadline: Long, now: Long, text: String, kind: String,
    ) = all.map { delivery ->
        if (!AlertPlan.shouldSend(delivery, deadline, now)) return@map delivery
        dirty = true
        try {
            val parts = text(app, delivery.number, text) {
                Intent(app, AlertReceiver::class.java).setAction(kind)
                    .setData(Uri.fromParts("sent", "${delivery.number}/$now/$it", null))
                    .putExtra("number", delivery.number).putExtra("at", now)
            }
            delivery.copy(sentAt = now, failed = false, parts = parts)
        } catch (e: Exception) {
            Log.e(TAG, "unable to send", e)
            delivery.copy(sentAt = now, failed = true)
        }
    }

    /** Appears in the phone's own messages app like any text. Returns how many it's split into. */
    private fun text(app: Context, number: String, text: String, onSent: (Int) -> Intent): Int {
        var manager = app.getSystemService(SmsManager::class.java)
        if (!SubscriptionManager.isValidSubscriptionId(SubscriptionManager.getDefaultSmsSubscriptionId())) {
            // With two SIMs and none chosen for texts, Android would ask, and nobody may be there to answer
            val other = SubscriptionManager.getDefaultSubscriptionId()
            if (SubscriptionManager.isValidSubscriptionId(other)) manager = manager.createForSubscriptionId(other)
        }
        val parts = manager.divideMessage(text)
        val intents = parts.indices.map {
            PendingIntent.getBroadcast(
                app, 0, onSent(it), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
            )
        }
        manager.sendMultipartTextMessage(number, null, parts, ArrayList(intents), null)
        return parts.size
    }

    /** The network has taken a part of a message, or hasn't. */
    fun onSent(context: Context, intent: Intent, code: Int, done: () -> Unit) {
        val number = intent.getStringExtra("number")
        val at = intent.getLongExtra("at", 0)
        run(context) { app ->
            val state = state ?: return@run
            if (code != Activity.RESULT_OK) Log.w(TAG, "a text wasn't sent: $code")
            fun update(all: List<Delivery>) = all.map {
                if (it.number == number) AlertPlan.onPartSent(it, at, code == Activity.RESULT_OK) else it
            }
            if (intent.action == FOLLOW) state.follow = update(state.follow)
            else state.deliveries = update(state.deliveries)
            changed(app)
        }
        worker.execute(done)
    }

    /** To try it out. */
    fun sendTest(context: Context) = run(context) { app ->
        val now = System.currentTimeMillis()
        val settings = AlertSettings(app)
        for (contact in settings.contacts) {
            text(app, contact.number, AlertPlan.testMessage(settings.name)) {
                Intent(app, AlertReceiver::class.java).setAction(TEST).putExtra("name", contact.name)
                    .setData(Uri.fromParts("sent", "${contact.number}/$now/$it", null)).putExtra("part", it)
            }
        }
    }

    /** Also for showing what the message will look like. */
    fun folder(app: Context): String? {
        val settings = BackupSettings(app)
        val id = settings.getFolder("")?.takeIf { settings.provider == Provider.DRIVE } ?: return null
        return "https://drive.google.com/drive/folders/$id"
    }

    // region State

    private fun prefs(app: Context) = app.getSharedPreferences("alert_state", Context.MODE_PRIVATE)

    private fun changed(app: Context) {
        save(app)
        status = state?.let { s -> AlertStatus(s.deliveries.size, s.deliveries.count { it.done }, s.deadline) }
    }

    private fun json(all: List<Delivery>) = JSONArray(all.map {
        JSONObject().put("number", it.number).put("at", it.sentAt).put("parts", it.parts).put("done", it.done)
            .put("failed", it.failed)
    })

    private fun deliveries(list: JSONArray) = List(list.length()) { list.getJSONObject(it) }.map {
        Delivery(it.getString("number"), it.getLong("at"), it.getBoolean("failed"), it.getInt("parts"), it.getBoolean("done"))
    }

    /** Written through at once, as the phone may not be on for much longer. */
    private fun save(app: Context) = prefs(app).edit(commit = true) {
        val state = state
        if (state == null) {
            clear()
            return@edit
        }
        val json = JSONObject().put("started", state.started).put("deadline", state.deadline)
            .put("located", state.located).put("first", json(state.deliveries)).put("follow", json(state.follow))
        state.fix?.let {
            json.put("time", it.timeMs).put("lat", it.latitude).put("lon", it.longitude)
            it.accuracy?.let { accuracy -> json.put("accuracy", accuracy.toDouble()) }
        }
        putString("state", json.toString())
    }

    private fun load(app: Context) {
        if (loaded) return
        loaded = true
        val json = JSONObject(prefs(app).getString("state", null) ?: return)
        state = State(
            json.getLong("started"), json.getLong("deadline"), deliveries(json.getJSONArray("first")),
            json.getBoolean("located"), deliveries(json.getJSONArray("follow")),
            if (!json.has("lat")) null else Fix(
                json.getLong("time"), json.getDouble("lat"), json.getDouble("lon"),
                accuracy = if (json.has("accuracy")) json.getDouble("accuracy").toFloat() else null
            )
        )
        changed(app)
    }

    /** Call when the process starts, to go on with an alert if the last one didn't get to. */
    fun restore(context: Context) = run(context) { app -> check(app, null) }

    private fun alarm(app: Context) = PendingIntent.getBroadcast(
        app, 0, Intent(app, AlertReceiver::class.java).setAction(ALARM), PendingIntent.FLAG_IMMUTABLE
    )

    private fun cancelAlarm(app: Context) = app.getSystemService(AlarmManager::class.java).cancel(alarm(app))

    private fun schedule(app: Context, at: Long) {
        // A little later than the recorder, which then has already done it
        app.getSystemService(AlarmManager::class.java)
            .setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at + 3000, alarm(app))
    }

    // endregion

    const val ALARM = "alarm"
    const val FIRST = "first"
    const val FOLLOW = "follow"
    const val TEST = "test"
}

class AlertReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = resultCode
        if (intent.action == DuressAlert.TEST) {
            val ok = code == Activity.RESULT_OK
            if (ok && intent.getIntExtra("part", 0) != 0) return
            val text = if (ok) R.string.setup_alert_test_sent else R.string.setup_alert_test_failed
            Toast.makeText(context, context.getString(text, intent.getStringExtra("name")), Toast.LENGTH_LONG).show()
            return
        }
        val pending = goAsync()
        if (intent.action == DuressAlert.ALARM) DuressAlert.onAlarm(context, pending::finish)
        else DuressAlert.onSent(context, intent, code, pending::finish)
    }
}

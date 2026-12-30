package app.grapheneos.camera.duress

import android.Manifest
import android.accounts.AccountManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import app.grapheneos.camera.R
import app.grapheneos.camera.alert.AlertPlan
import app.grapheneos.camera.alert.AlertSettings
import app.grapheneos.camera.alert.Contact
import app.grapheneos.camera.alert.DuressAlert
import app.grapheneos.camera.backup.BackupQueue
import app.grapheneos.camera.backup.BackupSettings
import app.grapheneos.camera.backup.Provider
import app.grapheneos.camera.backup.WebDavTarget
import app.grapheneos.camera.databinding.ActivitySetupBinding
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.TimeZone
import kotlin.concurrent.thread

/** Everything that can be set up ahead of time. Nothing here is needed to record. */
class SetupActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySetupBinding
    private val settings by lazy { BackupSettings(this) }
    private val alerts by lazy { AlertSettings(this) }
    private var account: String? = null

    private val refresh = object : Runnable {
        override fun run() {
            show()
            binding.root.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        account = savedInstanceState?.getString("account")
        enableEdgeToEdge()
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
        setUpAlert()
        binding.useDrive.setOnClickListener {
            @Suppress("DEPRECATION")
            chooseAccount.launch(
                AccountManager.newChooseAccountIntent(null, null, arrayOf("com.google"), null, null, null, null)
            )
        }
        binding.useWebdav.setOnClickListener { askForWebDav() }
        binding.wifiOnly.isChecked = settings.wifiOnly
        binding.wifiOnly.setOnCheckedChangeListener { _, checked ->
            settings.wifiOnly = checked
            BackupQueue.start(this)
        }
        binding.retry.setOnClickListener { BackupQueue.start(this) }
        binding.turnOff.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setMessage(R.string.setup_turn_off_warning)
                .setPositiveButton(R.string.setup_turn_off) { _, _ ->
                    settings.turnOff()
                    BackupQueue.clear(this)
                    show()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("account", account)
    }

    override fun onStart() {
        super.onStart()
        refresh.run()
    }

    override fun onStop() {
        super.onStop()
        binding.root.removeCallbacks(refresh)
    }

    private fun show() {
        showPowerButton()
        showLocation()
        showAlert()
        val provider = settings.provider
        val on = provider != Provider.NONE
        val waiting = BackupQueue.size(this)
        binding.backupStatus.text = listOfNotNull(
            when (provider) {
                Provider.NONE -> getString(R.string.setup_backup_off)
                Provider.DRIVE -> getString(R.string.setup_backup_drive, settings.account)
                Provider.WEBDAV -> getString(R.string.setup_backup_webdav, settings.webDavUrl)
            },
            when {
                !on -> null
                waiting == 0 -> getString(R.string.setup_backup_idle)
                else -> resources.getQuantityString(R.plurals.setup_backup_waiting, waiting, waiting)
            },
            settings.problem?.takeIf { on }?.let { getString(R.string.setup_backup_problem, it) },
        ).joinToString("\n")
        binding.retry.isVisible = on && waiting > 0
        binding.turnOff.isVisible = on
        binding.wifiOnly.isVisible = on
    }

    // region Power button

    private fun showPowerButton() {
        val pixelCamera = try {
            packageManager.getApplicationInfo(PIXEL_CAMERA, 0).enabled
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
        // What the system itself asks when the button is pressed twice
        val chosen = listOf(
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE
        ).all {
            packageManager.resolveActivity(Intent(it), PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName == packageName
        }
        binding.powerButton.isVisible = pixelCamera || !chosen
        if (pixelCamera) {
            binding.powerStatus.setText(R.string.setup_power_reserved)
            binding.powerButton.setText(R.string.setup_power_reserved_button)
            binding.powerButton.setOnClickListener {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", PIXEL_CAMERA, null))
                )
            }
        } else if (!chosen) {
            binding.powerStatus.setText(R.string.setup_power_choose)
            binding.powerButton.setText(R.string.setup_power_choose_button)
            binding.powerButton.setOnClickListener {
                startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            }
        } else {
            binding.powerStatus.setText(R.string.setup_power_ready)
        }
    }

    // endregion
    // region Location

    private val askForLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Android stops asking after it has been refused twice, and then only its settings can help
        if (!LocationTracker.isPrecise(this) &&
            !shouldShowRequestPermissionRationale(LocationTracker.PERMISSIONS[0])
        ) {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
        }
    }

    private fun showLocation() {
        val enabled = getSystemService(LocationManager::class.java).isLocationEnabled
        val precise = LocationTracker.isPrecise(this)
        binding.locationStatus.setText(
            when {
                !LocationTracker.isAllowed(this) -> R.string.setup_location_off
                !enabled -> R.string.setup_location_disabled
                !precise -> R.string.setup_location_approximate
                else -> R.string.setup_location_on
            }
        )
        binding.locationButton.isVisible = !precise || !enabled
        binding.locationButton.setText(
            if (precise) R.string.setup_location_settings else R.string.setup_location_button
        )
        binding.locationButton.setOnClickListener {
            if (precise) startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            else askForLocation.launch(LocationTracker.PERMISSIONS)
        }
    }

    // endregion
    // region Alert

    private fun setUpAlert() {
        binding.alertAllow.setOnClickListener { askForTexts.launch(Manifest.permission.SEND_SMS) }
        binding.alertAdd.setOnClickListener {
            // Android's own list, so that the app doesn't need access to all contacts
            pickContact.launch(Intent(Intent.ACTION_PICK, Phone.CONTENT_URI))
        }
        binding.alertDelay.setOnClickListener {
            val delays = AlertPlan.DELAYS
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.setup_alert_delay_title)
                .setSingleChoiceItems(
                    delays.map(::duration).toTypedArray(), delays.indexOf(alerts.delaySeconds)
                ) { dialog, which ->
                    alerts.delaySeconds = delays[which]
                    dialog.dismiss()
                    show()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        binding.alertMessage.setOnClickListener { editMessage() }
        binding.alertTest.setOnClickListener { DuressAlert.sendTest(this) }
    }

    private fun editMessage() {
        fun field(hint: Int, type: Int, limit: Int, value: String) = EditText(this).apply {
            setHint(hint)
            inputType = InputType.TYPE_CLASS_TEXT or type
            filters = arrayOf(InputFilter.LengthFilter(limit))
            setText(value)
        }
        val name = field(
            R.string.setup_alert_name, InputType.TYPE_TEXT_VARIATION_PERSON_NAME, AlertPlan.MAX_NAME, alerts.name
        )
        val message = field(
            R.string.setup_alert_message_hint, InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE, AlertPlan.MAX_MESSAGE, alerts.message
        )
        val preview = TextView(this)
        val now = System.currentTimeMillis()
        // Not where the phone is, which may be on someone else's screen soon after
        val example = Fix(now, 38.8977, -77.0365, accuracy = 10f)
        fun showPreview() {
            val text = AlertPlan.message(
                name.text.toString(), message.text.toString(), now, example, DuressAlert.folder(this),
                TimeZone.getDefault()
            )
            preview.text = getString(R.string.setup_alert_preview, text)
        }
        name.doAfterTextChanged { showPreview() }
        message.doAfterTextChanged { showPreview() }
        showPreview()
        val padding = (24 * resources.displayMetrics.density).toInt()
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.setup_alert_message)
            .setView(ScrollView(this).apply {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(padding, padding / 3, padding, 0)
                    addView(name)
                    addView(message)
                    preview.setPadding(0, padding / 2, 0, 0)
                    addView(preview)
                })
            })
            .setPositiveButton(R.string.setup_alert_save) { _, _ ->
                alerts.name = name.text.toString()
                alerts.message = message.text.toString()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.setup_alert_reset, null)
            .show()
        // Set here, as otherwise it would also close the dialog
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { message.setText(AlertPlan.DEFAULT_MESSAGE) }
    }

    private fun duration(seconds: Int) =
        if (seconds < 60) resources.getQuantityString(R.plurals.seconds, seconds, seconds)
        else resources.getQuantityString(R.plurals.minutes, seconds / 60, seconds / 60)

    private val askForTexts = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        show()
        if (!allowed && !shouldShowRequestPermissionRationale(Manifest.permission.SEND_SMS)) {
            MaterialAlertDialogBuilder(this)
                .setMessage(R.string.setup_alert_restricted)
                .setPositiveButton(R.string.setup_alert_restricted_button) { _, _ ->
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)
                        )
                    )
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private val pickContact = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val uri = it.data?.data ?: return@registerForActivityResult
        contentResolver.query(uri, arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER), null, null, null)?.use { row ->
            if (!row.moveToFirst()) return@use
            val number = row.getString(1) ?: return@use
            val contact = Contact(row.getString(0) ?: number, number)
            alerts.contacts = alerts.contacts.filter { old -> old.number != number } + contact
        }
        show()
        if (!DuressAlert.isAllowed(this)) askForTexts.launch(Manifest.permission.SEND_SMS)
    }

    private var shownContacts = emptyList<Contact>()

    private fun showAlert() {
        val contacts = alerts.contacts
        val on = contacts.isNotEmpty()
        val allowed = DuressAlert.isAllowed(this)
        binding.alertStatus.text = when {
            !on -> getString(R.string.setup_alert_off)
            !allowed -> getString(R.string.setup_alert_blocked)
            else -> listOfNotNull(
                getString(R.string.setup_alert_on, duration(alerts.delaySeconds)),
                if (settings.provider == Provider.DRIVE) getString(R.string.setup_alert_drive) else null
            ).joinToString("\n")
        }
        binding.alertAllow.isVisible = on && !allowed
        binding.alertDelay.isVisible = on
        binding.alertDelay.text = getString(R.string.setup_alert_delay, duration(alerts.delaySeconds))
        binding.alertMessage.isVisible = on
        binding.alertTest.isVisible = on && allowed
        if (contacts == shownContacts) return
        shownContacts = contacts
        binding.alertContacts.removeAllViews()
        for (contact in contacts) {
            val button = MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle)
            button.text = getString(R.string.setup_alert_remove, contact.name, contact.number)
            button.setOnClickListener {
                alerts.contacts = alerts.contacts - contact
                show()
            }
            binding.alertContacts.addView(button)
        }
    }

    // endregion
    // region Google Drive

    private val chooseAccount = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val name = it.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME) ?: return@registerForActivityResult
        account = name
        Identity.getAuthorizationClient(this).authorize(BackupSettings.driveRequest(name))
            .addOnSuccessListener(this) { result ->
                val consent = result.pendingIntent
                if (result.hasResolution() && consent != null) {
                    askForConsent.launch(IntentSenderRequest.Builder(consent.intentSender).build())
                } else {
                    onDriveAuthorized(result)
                }
            }
            .addOnFailureListener(this) { e -> onDriveFailed(e) }
    }

    private val askForConsent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        try {
            onDriveAuthorized(Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(it.data!!))
        } catch (e: Exception) {
            onDriveFailed(e)
        }
    }

    private fun onDriveAuthorized(result: AuthorizationResult) {
        val account = account
        if (result.accessToken == null || account == null) {
            onDriveFailed(IllegalStateException("Drive access wasn’t granted"))
            return
        }
        settings.useDrive(account)
        onConnected()
    }

    private fun onDriveFailed(e: Exception) {
        val code = (e as? ApiException)?.statusCode
        if (code == CommonStatusCodes.CANCELED) return
        // Play services reports this in two ways, one of them as an internal error with only a text
        val unregistered = code == CommonStatusCodes.DEVELOPER_ERROR ||
            e.message.orEmpty().contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true)
        MaterialAlertDialogBuilder(this)
            .setMessage(
                if (unregistered) getString(R.string.setup_drive_unregistered, packageName)
                else getString(R.string.setup_failed, e.message)
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // endregion

    private fun askForWebDav() {
        fun field(hint: Int, type: Int, value: String?) = EditText(this).apply {
            setHint(hint)
            inputType = InputType.TYPE_CLASS_TEXT or type
            setText(value)
            setSelection(text.length)
        }
        val url = field(R.string.setup_webdav_url, InputType.TYPE_TEXT_VARIATION_URI, settings.webDavUrl ?: "https://")
        val user = field(R.string.setup_webdav_user, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, settings.webDavUser)
        val password = field(R.string.setup_webdav_password, InputType.TYPE_TEXT_VARIATION_PASSWORD, null)
        val padding = (24 * resources.displayMetrics.density).toInt()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.setup_use_webdav)
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padding, padding / 3, padding, 0)
                listOf(url, user, password).forEach(::addView)
            })
            .setPositiveButton(R.string.setup_webdav_connect) { _, _ ->
                connectWebDav(url.text.toString().trim(), user.text.toString().trim(), password.text.toString())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun connectWebDav(url: String, user: String, password: String) {
        if (!WebDavTarget.isAcceptable(url)) {
            Toast.makeText(this, R.string.setup_webdav_https, Toast.LENGTH_LONG).show()
            return
        }
        thread {
            val error = runCatching { WebDavTarget(url, user, password).prepare() }.exceptionOrNull()
            runOnUiThread {
                if (error == null) {
                    settings.useWebDav(url, user, password)
                    onConnected()
                } else {
                    Toast.makeText(this, getString(R.string.setup_failed, error.message), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun onConnected() {
        BackupQueue.forgetSessions(this)
        BackupQueue.start(this)
        Toast.makeText(this, R.string.setup_connected, Toast.LENGTH_SHORT).show()
        show()
    }

    companion object {
        private const val PIXEL_CAMERA = "com.google.android.GoogleCamera"
    }
}

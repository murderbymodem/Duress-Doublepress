# duress-doublepress

An Android app for emergencies. Opening it immediately records video from the rear and front cameras
at once, with sound, at the highest resolution the phone can manage. Nothing to choose, nothing to
tap. Made for the Pixel 9a, 10a and 11 (Android 15 or later).

- **Starts from the power button.** It can take the place of the camera app that a double press
  opens, including on the lock screen. The app's Settings screen walks through it.
- **Doesn't draw attention.** Opened by the power button, the screen stays black except for the
  red recording dot, which is there only while video is being saved. Press the power button once more to
  see the picture. Opened by its icon, the app shows the picture at once. Android's own green camera
  dot can't be hidden.
- **Keeps recording** when the screen is locked or another app is opened. Hold the stop button for a
  second to end it.
- **Only you can stop it.** Stopping asks for your fingerprint, face or PIN, even if the phone is already
  unlocked. This needs a screen lock to be set up on the phone, and can't prevent the phone from being
  switched off; what was recorded until then is kept.
- **Zooms** like the GrapheneOS camera: pinch, or tap the picture for the slider. It applies to the rear
  camera, and to the video itself, not only to what's on screen.
- **Records when and where.** See [What the files contain](#what-the-files-contain).
- **Survives being cut off.** Files are playable up to the last couple of seconds even if the app is
  killed or the battery dies.
- **Backs up by itself**, if you turn it on, to Google Drive or any WebDAV server such as Nextcloud,
  in 30 second pieces while recording goes on. See [BACKUP.md](BACKUP.md).
- **Texts people you trust**, if you add them, when you don't stop a recording in time. See
  [Automatic alert](#automatic-alert).
- **Includes a normal camera**, as a separate icon.

Recordings are HEVC (H.265) MP4 files in `Movies/Duress`, one per camera however long it takes. Another
is only started if a camera or the storage fails and has to be restarted, or if sound becomes available late.
HEVC takes a little over half the space of H.264. Some older computers can't play it, and Windows may
need an add-on; [VLC](https://www.videolan.org/) plays it anywhere. If the phone can't record HEVC, the
app uses H.264.

### What the files contain

GrapheneOS Camera removes such details for privacy. Here they are kept, as they help to show that a
recording is genuine. Every file has:

- the date and time it started, to the second, with the time zone;
- the location, with its accuracy, altitude, speed and direction, and the time it was measured;
- the phone's make and model, the Android version, the app's version, and which camera it was.

All of it is there even if the recording is cut off. The location is the one at the start of the file, and
needs Android's permission. Backed up pieces each have their own time and location.
A recording that was cut off plays, but some players can't skip through it until the app has been opened
again, which completes the file. **Anyone you give a file to can read all of this.**

The normal camera also keeps these details now. That can be changed in its settings.

## Automatic alert

Add one or more people under **Settings → Automatic alert** and choose how long to wait, from 15 seconds to
30 minutes. If a recording isn't stopped by then, each of them gets a text message with the time, your
location and, with Google Drive backup, a link to the recordings. Share the Drive folder "Duress recordings"
with them beforehand, or they can't open it.

- **Your name and message** changes what it says. The time, location and link are always added.
- Stopping the recording in time cancels it, and only you can do that. The screen counts down.
- If the location isn't known yet, it follows in a second text.
- Without a signal it tries again every minute, for 6 hours. It's also sent if the app is killed, but not
  if the phone is switched off or the app is force-stopped.
- Texts are ordinary SMS, and appear in the phone's messages app. Your carrier may charge for them. Signal
  has no way for another app to send a message without someone tapping Send.
- Android blocks the permission for apps from outside an app store. If it's refused, open the app's info,
  tap ⋮ → **Allow restricted settings**, then Permissions → SMS.
- **Send everyone a test** tries it out.

## Building

`./gradlew assembleDebug`, with JDK 17 and the Android SDK. The recorder is in
`app/src/main/java/app/grapheneos/camera/duress`, the backup in `.../backup`, the alert in `.../alert`.

## Releasing

Publishing a GitHub release builds, signs and attaches the APK. [HANDOFF.md](HANDOFF.md) has the steps.

## Credits

A fork of [GrapheneOS Camera](https://github.com/GrapheneOS/Camera), used under the MIT license, but
not affiliated with or endorsed by GrapheneOS.

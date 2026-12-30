# duress-doublepress

An Android app for emergencies. Opening it immediately records video from the rear and front cameras
at once, with sound, at the highest resolution the phone can manage. Nothing to choose, nothing to
tap. Made for the Pixel 9a, 10a and 11 (Android 15 or later).

- **Starts from the power button.** It can take the place of the camera app that a double press
  opens, including on the lock screen. The app's "Power button and backup" screen walks through it.
- **Keeps recording** when the screen is locked or another app is opened. Hold the stop button for a
  second to end it.
- **Survives being cut off.** Files are playable up to the last couple of seconds even if the app is
  killed or the battery dies.
- **Backs up by itself**, if you turn it on, to Google Drive or any WebDAV server such as Nextcloud.
  See [BACKUP.md](BACKUP.md).
- **Includes a normal camera**, as a separate icon.

Recordings are H.264 MP4 files in `Movies/Duress`, split every 2 minutes, one file per camera.

## Building

`./gradlew assembleDebug`, with JDK 17 and the Android SDK. The recorder is in
`app/src/main/java/app/grapheneos/camera/duress`, the backup in `.../backup`.

## Releasing

Raise `versionCode` and `versionName` in `app/build.gradle.kts`, then publish a GitHub release whose
tag is that version, such as `v1.5`. A workflow builds the APK, signs it and attaches it. It needs two
repository secrets: `SIGNING_KEYSTORE`, the keystore in base64, and `SIGNING_PROPERTIES`, the contents
of `keystore.properties` with `storeFile=release.jks`.

## Credits

A fork of [GrapheneOS Camera](https://github.com/GrapheneOS/Camera), used under the MIT license, but
not affiliated with or endorsed by GrapheneOS.

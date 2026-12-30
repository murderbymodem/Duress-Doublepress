# Handoff: releasing a new version

GitHub builds, signs and attaches the APK when a release is published. The workflow is
[`.github/workflows/release.yml`](.github/workflows/release.yml).

## Every release

1. In `app/build.gradle.kts`, raise both:
   - `versionCode`, by at least 1. Android refuses to install an update whose number is lower.
   - `versionName`, such as `1.5`.
2. Push that to `main` and wait for "Build application" to pass under **Actions**.
3. Under **Releases → Draft a new release**, create a tag that is `v` and the version name, such as
   `v1.5`, with `main` as the target. Write the notes and publish.
4. "Attach APK to release" starts by itself under **Actions**. When it has passed, the release has
   `duress-doublepress-1.5.apk` attached.
5. Install that APK over the previous version on a phone. Check that both cameras record and that the
   double press of the power button still starts the app.

Don't put a checksum in the notes beforehand: the APK that GitHub builds differs from one built
elsewhere. The workflow run's summary shows its SHA-256.

## If the APK isn't attached

Open the failed run under **Actions**. Nothing is attached unless every check passes.

| Message | What to do |
|---|---|
| Add the secrets SIGNING_KEYSTORE and SIGNING_PROPERTIES first | See "Signing key" below. |
| The tag is …, but versionName in app/build.gradle.kts differs | Delete the release and its tag, fix the version on `main`, and release again. |
| The APK isn't signed with the usual key | `SIGNING_KEYSTORE` holds another key. Put the original one back. |
| The upload says the file already exists | The release already has that APK. To replace it, delete it from the release first. |

To run it again for a release that exists, open **Actions → Attach APK to release → Run workflow**,
leave the branch on `main` and enter the tag. It builds the code as it was at that tag, so a fix on
`main` needs a new version.

## Signing key

Android only installs an update signed with the same key as the installed app, so **losing the key
means nobody can update**: they would have to uninstall and start over with a new app.

- The key and its passwords are **not in this repository** and must never be committed or attached to
  a release. Anyone who has them can sign a fake update.
- GitHub has them as two repository secrets, under **Settings → Secrets and variables → Actions**. It
  never shows a secret again, so that is not a backup. The owner keeps a separate copy.
- `SIGNING_KEYSTORE` is the keystore file in base64: `base64 -w0 <keystore>` on Linux, or
  `base64 -i <keystore>` on a Mac.
- `SIGNING_PROPERTIES` is this, filled in:

  ```properties
  storeFile=release.jks
  storePassword=
  keyAlias=
  keyPassword=
  uploadKeyAlias=
  uploadKeyPassword=
  ```

  The build needs the last two to be there, but the workflow doesn't use them. They can repeat
  `keyAlias` and `keyPassword`.

The workflow only accepts the certificate with this SHA-256:
`f693964381f9808a074495fcdce409bf0dc97979fc8087bcd01ebe71b1a8ac33`

Google Drive backup is registered with Google under the certificate's SHA-1 and the package name
`app.duressdoublepress`. It stops working if either changes. See [BACKUP.md](BACKUP.md).

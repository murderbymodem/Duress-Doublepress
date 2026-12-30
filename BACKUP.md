# Setting up automatic backup

Backup is off until you turn it on in the app: stop a recording, then tap
**Settings**. Recordings always stay on the phone as well.

The phone keeps each recording as one file per camera. The cloud gets the same video, at full quality, in
pieces of about 30 seconds, each uploaded while recording continues. Every recording has its own folder, and
every piece is a video that plays by itself. Uploads resume after a lost connection, a restart or a crash.

On a slow connection the rear camera goes first, and the latest recording before older ones.

To join pieces again without losing quality, list them in order in a text file, one `file 'name.mp4'` per
line, and use [ffmpeg](https://ffmpeg.org/): `ffmpeg -f concat -i list.txt -c copy joined.mp4`.

## Google Drive

Google only gives Drive access to apps whose developer has registered them. This is a one-time job
for whoever builds the app, and it is free. No key or secret goes into the source code.

1. Create a project at <https://console.cloud.google.com/>.
2. Under **APIs & Services → Library**, enable the **Google Drive API**.
3. Set up the **OAuth consent screen** (Google Auth Platform) for external users and add the scope
   `https://www.googleapis.com/auth/drive.file`. It only lets the app see files it created itself.
4. Set the publishing status to **In production**. Access granted while it is "Testing" expires
   after 7 days, and backups would then silently depend on you signing in again.
5. Create an **OAuth client ID** of type **Android** with
   - package name `app.duressdoublepress` (`app.duressdoublepress.dev` for debug builds)
   - the SHA-1 fingerprint of the key the app is signed with:

     ```
     keytool -list -v -keystore <your keystore> -alias <alias>
     ```

If the app says that it has to be registered with Google first, these steps haven't been done, or the
package name or fingerprint doesn't match the installed app. Changes can take from a few minutes to a
few hours to apply.

## Nextcloud, ownCloud and other WebDAV servers

No registration needed. Create an app password on the server and enter it with the WebDAV address,
for Nextcloud `https://<server>/remote.php/dav/files/<user name>`. The password is stored encrypted
with a key held in the phone's keystore. WebDAV has no standard way to resume, so an interrupted
piece starts over.

## Adding another service

Implement `CloudTarget` and add it to `Provider` and `BackupSettings.target()`. Dropbox and OneDrive
both need an app registration, as Google does.

# How OneDrive Backup Works

Valnook backs up to OneDrive. The Android app creates a complete local backup archive and uploads it directly to the signed-in user's OneDrive, followed by any bill pictures OneDrive does not have yet. Backups are snapshots for recovery, not continuous synchronization between devices. With backup encryption on, the archive and the pictures are encrypted on the device before they are uploaded; see [Backup Encryption](ENCRYPTION.md).

## Platforms and components

| Component | Role |
| --- | --- |
| Android app | Starts authorization, creates and optionally encrypts archives, uploads and downloads files, and restores local data. |
| Microsoft Entra / Microsoft identity platform | Provides application registration, user sign-in, and delegated consent. |
| Microsoft Authentication Library for Android (MSAL) | Handles browser-based sign-in, its token cache, silent token acquisition, and local sign-out. |
| Microsoft Graph v1.0 | Provides the user-profile and OneDrive file APIs. |
| OneDrive | Stores backup archives, their verification metadata, bill pictures, and, with backup encryption on, the key file, in the application's dedicated folder. |
| Android WorkManager | Schedules automatic backups, runs manual backups in the background, and uploads encryption changes, subject to network availability and Android background-execution limits. |

The authentication configuration allows personal Microsoft accounts and work or school accounts. Access still depends on the account having OneDrive available and any applicable organization policies. The implementation uses the global Microsoft Graph endpoint; it does not select national-cloud endpoints or expose a separate SharePoint-site picker.

The LAN web interface does not perform cloud authorization or receive cloud access tokens. No Valnook-operated server relays the backup files. Signing in with an Outlook email address uses a Microsoft account; no Outlook mail API is involved.

## Permissions and application registration

The app requests these delegated Microsoft Graph scopes:

| Scope | Actual use |
| --- | --- |
| `Files.ReadWrite.AppFolder` | Read, create, update, and remove backup files within the application's OneDrive folder. |
| `User.Read` | Call `/me` to display the connected account's name and email address. |

The app-folder permission confines file access to the application's folder rather than granting access to the user's entire drive. See Microsoft's [app-folder documentation](https://learn.microsoft.com/en-us/graph/onedrive-sharepoint-appfolder).

An Android public-client registration supplies the client identifier and a redirect configuration matching the Android package and signing certificate. Debug and release builds must match their respective registered signing identities. The app does not use a client secret. This document deliberately omits deployment identifiers, certificate hashes, signing material, and actual redirect values. The general registration process is described in Microsoft's [Android integration guide](https://learn.microsoft.com/en-us/entra/identity-platform/tutorial-mobile-app-android-prepare-app).

## Connection workflow

- The user chooses to connect OneDrive in the Android backup screen.
- MSAL opens the browser-based Microsoft sign-in and consent flow. The app uses a single-account MSAL client; broker-based authentication is not enabled in this configuration.
- MSAL returns a short-lived access token and account identity. The app calls Graph `/me` to obtain the account display information.
- The app resolves `/me/drive/special/approot`, then finds or creates `Valnook_backup` underneath it. It resolves the special folder through Graph rather than assuming a localized filesystem path.
- The app saves the provider, account reference, folder reference, and backup status locally. Valnook never stores the access token itself; MSAL keeps its own token cache.
- The app then loads the backup list. Connecting or reconnecting leaves automatic backups off until the user turns them on. If backup encryption is on, or the folder already holds a key file, the app reads the key file next; see [Backup encryption](#backup-encryption).

Later operations request a token silently for the same account. If Graph rejects a token (HTTP 401), the app asks MSAL once for a fresh token of the same account and repeats the request. If interaction is required, the app asks the user to reconnect instead of opening sign-in from a background worker.

## Creating, uploading, and verifying a backup

```mermaid
flowchart LR
    A[Local data snapshot] --> B[Backup archive]
    B --> C[Encrypt if encryption is on]
    C --> D[OneDrive upload session]
    D --> E[Download and verify bytes once]
    E --> F[Mark the checked version verified]
    F --> G[Keep latest five verified backups]
```

- **Start:** A backup started from the backup screen is handed to background work that Android starts at once, so it continues after the user leaves the app; when the app's allowance for such work is used up, Android runs it as ordinary background work. Without a network it runs in place and records that it is waiting. Only one backup runs at a time.
- **Prepare:** Check that OneDrive is connected, that Android reports a validated internet connection, and that trusted time is available. Time comes from Android's network clock, with the `Date` header of an authenticated Graph response as a fallback. With backup encryption on, check the key file as described under [Backup encryption](#backup-encryption); a backup that cannot be encrypted stops instead of being uploaded unencrypted. Create a `.val_backup` archive in private temporary storage using the same portable-data format as local backups. With encryption on, encrypt it on the device, then decrypt it once and compare the SHA-256 of the result with the archive. The temporary files are deleted when the attempt ends, and anything an interrupted attempt left behind is removed before the next backup starts.
- **Record the attempt:** Assign backup and attempt identifiers and persist the archive size and its SHA-256 and MD5 checksums, which are those of the encrypted file when encryption is on. Connection and schedule generations stop an outdated operation after a relevant change, such as disconnecting or restoring; changing the schedule stops only a scheduled run. Edits made while a backup is running do not stop it; the archive is a snapshot taken when the backup started.
- **Create remote storage:** Under `Valnook_backup`, create a directory named after the backup identifier. Write `metadata.json` before uploading the archive so that a completed upload can be located if the final response is lost.
- **Upload:** Create an upload session for `snapshot.val_backup`. Send sequential chunks of 3,276,800 bytes (10 × 320 KiB, as Graph requires), with a smaller final chunk where necessary, using `Content-Range`. The returned upload URL is preauthenticated; the app does not attach the Graph bearer token to chunk uploads. This follows the [Graph upload-session protocol](https://learn.microsoft.com/en-us/graph/api/driveitem-createuploadsession?view=graph-rest-1.0).
- **Verify:** After the last chunk, read the archive's metadata, then download exactly that version once (`If-Match` with its ETag) and compare its SHA-256 and size with the local archive. If the archive changes in between, the download fails and the backup is not verified. A successful upload response alone does not make a backup verified. If the check is cut short, for example because the app is closed, the next backup finds that upload, checks its bytes against the recorded SHA-256 and size, and marks it verified if they match. That run then ends without making a new archive; changes made since go into the backup after it.
- **Mark verified:** Write the archive ID and the checked ETag to `metadata.json`, then read the metadata back. The bytes are not downloaded again. If the archive changes later, its ETag no longer matches and the backup is shown as unverified.
- **Apply retention:** Keep the five newest verified managed backups, encrypted or not, ordered by remote creation time, and delete older ones. OneDrive moves deleted files to its recycle bin, where they can still be recovered. Unverified backups are not counted. A copy still unverified three days after it was created, judged by trusted time, is deleted the same way, so a backup that another device may still be checking is never touched. After **Replace the key**, encrypted backups made with other keys are deleted once a backup with the new key is verified. Cleanup deletes only the known archive and metadata files, using version checks; it leaves the emptied directory and stops when a directory holds anything else. If cleanup fails, the new backup still counts as successful and the backup screen notes that cleanup is incomplete.

The remote layout is:

```text
Application folder resolved through approot/
  Valnook_backup/
    valnook-key.json                 (once backup encryption has been turned on)
    {backup-id}/
      snapshot.val_backup
      metadata.json
    bill_images/
      README_DO_NOT_EDIT.txt
      {sha256}.webp
      refs/
        {backup-id}.json
    bill_images_encrypted/
      {image-key-id}/
        README_DO_NOT_EDIT.txt
        {name}.bin
        refs/
          {backup-id}.bin
```

Metadata records the backup and attempt identifiers, the file name, the archive checksum, the snapshot time, the format, data-schema, and database-schema versions, the app version and build, whether the archive is encrypted and with which key ID, and the verification state. Once verified, it also records the archive ID and the ETag that was checked. Encrypted backups use format version 2, which earlier app versions do not accept, so they never try to restore one. Metadata is not encrypted and is not an additional copy of the financial records.

## Bill pictures

Bill pictures are not inside the archive. They go to a shared picture folder, `Valnook_backup/bill_images`, where each picture is stored once under the SHA-256 of its bytes, whichever backups and bills use it. While backup encryption is on, they go to `Valnook_backup/bill_images_encrypted/{image-key-id}` instead, described below.

- **When:** pictures go up as part of each backup, manual or automatic, once the user has read the backup screen's notice that pictures are included. Someone who has never added a picture gets no picture folder.
- **Order:** before the archive is uploaded, the app writes the list of pictures that snapshot holds to `refs/{backup-id}.json`. After the archive is uploaded and verified, it uploads each picture that bills use and OneDrive lacks, one at a time. The data backup counts as successful even if pictures are left; the rest go up with the next backup, and the backup screen shows the progress and a stop button.
- **Checks:** a picture whose bytes no longer match its name is not uploaded. Uploads never replace an existing file, since the same name means the same bytes. After each upload, the size and OneDrive's QuickXorHash are compared with the local file; a mismatch deletes the upload and fails the step.
- **Folder ownership:** each picture folder holds a notice file marking it as Valnook's. If a `bill_images` item exists without that notice and holds anything other than Valnook's own files, or is not a folder, the app leaves it alone, uploads no pictures, and reports the conflict. The encrypted folders are checked the same way.
- **Encryption:** in `bill_images_encrypted`, each picture is encrypted on the device and named by a keyed hash, so the name does not reveal the picture; lists are encrypted too and named `{backup-id}.bin`. Each image key generation has its own folder. Pictures uploaded before encryption was turned on are moved by later backups: each is encrypted, uploaded, and checked by size and QuickXorHash, and only then is the unencrypted copy deleted, its lists included. Each backup re-uploads at most 50 pictures this way, so a large collection takes several backups; the backup screen shows how many are left to move. After encryption is turned off, later backups on the device that turned it off move the pictures back to `bill_images` the same way and delete the emptied encrypted folders. The `bill_images` folder itself is kept. **Replace the key** does not move or re-encrypt any picture; see [Backup Encryption](ENCRYPTION.md#replacing-the-key-and-turning-encryption-off).
- **Clean-up in OneDrive:** after pictures are uploaded, a picture that no bill holds, and that neither a verified backup's list nor any list written in the last three days names, is deleted three days after it was uploaded, so a backup still being made on another device is never affected. If a verified backup has no list this device can read, no picture is deleted. Lists of backups that no longer exist are deleted after the same three days. Pictures the user chose to delete from OneDrive as well are deleted by the next backup, unless a bill holds them again. OneDrive keeps deleted files in its recycle bin.
- **On the device:** pictures can be cleared from the device by hand, optionally deleting the OneDrive copies too. Automatic clean-up, off by default, removes pictures older than the chosen period from the device only after they are confirmed in OneDrive, and never deletes them there.
- **Fetching back:** a picture that is not on the device is downloaded when its bill is opened, or all at once from the backup page. Each download is limited to the largest size a stored picture can have. An encrypted picture is decrypted on the device and needs the folder's key; until this device has it, the restore preview says to enter the passphrase or recovery key on the Encryption page first. A picture OneDrive no longer has is shown as missing.

Pictures upload as part of the backup, so they continue in the background too. Fetching pictures back does not: it stops when the app is switched away or the screen locks, and the next fetch brings back the rest. Before more than 20 pictures are uploaded or fetched by hand, the app suggests keeping the screen on and Valnook in front; the reminder can be turned off.

A bill holds up to four pictures, each stored as WebP at no more than 2 million pixels and 600 KB. The more pictures, the more space they take on the phone and in OneDrive, and the longer the first upload and fetching them back on a new phone take; local backup files hold no pictures. Adding pictures only to bills that need them as proof is recommended; the app says so in the picture menu, on AI cards and in the AI settings.

## Backup encryption

Backup encryption is optional and is turned on in Settings › Encryption. What it protects, the passphrase and recovery key, and the formats are described in [Backup Encryption](ENCRYPTION.md). This section covers how it works with OneDrive.

- **Key file:** `Valnook_backup/valnook-key.json` holds the folder's key ID, whether encryption is on, and the backup key locked by the passphrase and by the recovery key, never the key itself. It is signed with the backup key. All devices connected to the same OneDrive use it, so they share one key and one passphrase.
- **Writing it:** the app creates the key file only if none exists (`conflictBehavior=fail`) and replaces it only if it has not changed since it was read (`If-Match`). If another device changed it first, nothing is overwritten; the app reads it again and decides anew. Encryption changes made on the device, such as a new passphrase, are saved locally first and then uploaded by background work as soon as a network is available, or by the next backup.
- **Checks before each backup:** the device reads the key file and checks its signature with the key it holds, and refuses a file older than the last one it accepted. Depending on the result it backs up encrypted, backs up unencrypted (only when encryption is off on the device and the folder has no key file, or one marked as turned off that this device wrote, checked, or was told by the user to accept), takes over the locks from a passphrase change made on another device, or pauses. Content it cannot verify only ever pauses backups; it never switches the device to unencrypted backups and never deletes the key. After an unencrypted backup is uploaded, the key file is read once more; if encryption was turned on meanwhile, that backup is deleted (OneDrive keeps it in its recycle bin).
- **Pauses:** the backup screen shows why backups are paused and links to the encryption settings:
  - the folder's passphrase is needed, because another device encrypts this folder with its key, or the key was replaced;
  - another device turned encryption off;
  - the device must confirm that encryption was turned off for this folder;
  - the key file in OneDrive was changed, replaced by an older version, or cannot be understood (a key file that only cannot be fetched for now, for example without a network, does not pause backups);
  - the key file is gone from OneDrive;
  - the key on this device cannot be read.
- **Older versions:** versions before 0.0.20 list encrypted backups as incompatible, keep uploading unencrypted backups, and can delete encrypted backups when keeping their five newest. If an unencrypted backup is uploaded after encryption was turned on, the backup screen warns that a device still uploads unencrypted backups. Once the first encrypted backup is verified, the backup screen also points out unencrypted backups left in the folder, which the user can delete in OneDrive.

## APIs called

Graph paths below are relative to `https://graph.microsoft.com/v1.0`. Braced names are placeholders, not deployment values. `{pool}` is a picture folder: `bill_images`, or `bill_images_encrypted/{image-key-id}`.

| Method and endpoint | Purpose |
| --- | --- |
| `GET /me?$select=id,displayName,mail,userPrincipalName` | Display the connected account. |
| `GET /me/drive/special/approot` | Resolve the application's OneDrive folder. |
| `GET /me/drive/special/approot?$select=id` | Read the server time from the `Date` header when Android's network clock is unavailable. |
| `GET /drives/{drive}/items/{parent}:/{name}` | Find the backup root, an individual backup directory, the `bill_images_encrypted` folder, or a picture folder's `refs` folder. |
| `POST /drives/{drive}/items/{parent}/children` | Create a missing directory with conflict handling. |
| `GET /drives/{drive}/items/{folder}/children?$top=100` | List backup directories and follow Graph pagination. |
| `GET /drives/{drive}/items/{directory}/children` | Check that a directory holds only the archive and metadata before cleanup. |
| `GET /drives/{drive}/items/{directory}:/snapshot.val_backup` | Locate the uploaded archive. |
| `GET /drives/{drive}/items/{item}` | Check the backup directory's parent, and the archive's identity, parent, size, and ETag; read a picture's current version when deleting it meets a newer one. |
| `PUT /drives/{drive}/items/{directory}:/metadata.json:/content` | Create or update backup metadata. |
| `GET /drives/{drive}/items/{directory}:/metadata.json:/content` | Read backup metadata. |
| `POST /drives/{drive}/items/{directory}:/snapshot.val_backup:/createUploadSession` | Start archive upload. |
| `PUT {uploadUrl}` | Transfer sequential archive chunks. |
| `GET /drives/{drive}/items/{archive}/content` | Download a specific archive version (`If-Match`) for verification, local saving, or restoration. |
| `GET {downloadUrl}` | Follow a content redirect over HTTPS without forwarding the Graph token. |
| `DELETE /drives/{drive}/items/{item}` | Delete the archive and metadata files of an older or stale unverified backup during cleanup (`If-Match`), and pictures or picture lists no longer needed. OneDrive keeps them in its recycle bin. |
| `GET /drives/{drive}/items/{folder}:/valnook-key.json` | Find the key file and its ETag. |
| `GET /drives/{drive}/items/{key-file}/content` | Read exactly that version of the key file (`If-Match`). |
| `PUT /drives/{drive}/items/{folder}:/valnook-key.json:/content?@microsoft.graph.conflictBehavior=fail` | Create the key file without replacing an existing one. |
| `PUT /drives/{drive}/items/{folder}:/valnook-key.json:/content` | Replace the key file only if it is unchanged (`If-Match`). |
| `GET /drives/{drive}/items/{folder}:/{pool}` | Find a picture folder. |
| `GET /drives/{drive}/items/{pictures}/children?$top=200` | Check that a picture folder without a notice holds only Valnook's files, following Graph pagination. |
| `GET /drives/{drive}/items/{pictures}/children?$top=200&$select=id,name,size,file,folder,createdDateTime,eTag` | List pictures and picture lists, following Graph pagination. |
| `PUT /drives/{drive}/items/{pictures}:/{name}:/content?@microsoft.graph.conflictBehavior=fail` | Upload one picture (`{sha256}.webp` or `{name}.bin`) without replacing an existing file. |
| `GET /drives/{drive}/items/{pictures}:/{name}` | Read the size and hash of a picture that is already there. |
| `GET /drives/{drive}/items/{pictures}:/{name}:/content` | Download one picture. |
| `PUT /drives/{drive}/items/{refs}:/{backup-id}.json:/content` | Write the list of pictures a backup holds (`.bin` in an encrypted folder). |
| `GET /drives/{drive}/items/{pictures}:/refs/{backup-id}.json:/content` | Read a backup's picture list before clean-up (`.bin` in an encrypted folder). |
| `PUT` and `GET /drives/{drive}/items/{pictures}:/README_DO_NOT_EDIT.txt:/content` | Write and check the folder's notice file. |
| `GET /drives/{drive}/items/{pictures}/children?$top=200&$select=id,name,file,folder` | Check that an encrypted picture folder holds only its notice and an empty `refs` folder before deleting it. |
| `DELETE /drives/{drive}/items/{pictures}` | Delete an encrypted picture folder that later backups have emptied. |

Authentication calls use MSAL's `signIn`, `signInAgain`, `acquireTokenSilent` (with a forced refresh after a 401), and `signOut`. OAuth requests and token refresh are handled by MSAL rather than a custom token endpoint implementation.

## Listing, downloading, and restoring

- Listing reads the backup directories and their metadata. Directories that are not named after a backup identifier, have no archive, or have invalid metadata are skipped, and directories emptied by cleanup are skipped by their child count without further requests. Unverified backups and backups from a newer format are listed but cannot be restored. The app checks archive ancestry and does not trust a file reference supplied by the UI alone.
- The list is kept on the device, so it is available offline and after the app restarts, and the backup screen shows when it was last refreshed. It is refreshed when OneDrive is connected, after each backup, and when the user taps Refresh. If a listed backup has been removed elsewhere by the time it is downloaded or restored, the app says so and updates the list.
- Saving an original archive downloads it to the destination chosen through Android's document picker. Downloading a file does not restore it. An encrypted archive stays encrypted.
- Restoring first checks compatibility, downloads to private staging storage, and compares the archive size and SHA-256 with the remote metadata. For an encrypted archive, it also checks that the backup identifier, creation time, and key ID in the archive's header match the metadata, and that the file is encrypted exactly when the metadata says so, so an older archive cannot be passed off as a newer one. It then decrypts into private staging storage, asking for the passphrase or recovery key unless this device uses that backup's key.
- The shared restore pipeline validates the archive manifest, supported features, checksums, data limits, and record relationships, then presents a preview and requires explicit overwrite confirmation.
- A successful restore replaces the local portable dataset in a database transaction; it does not merge two ledgers. Validation failure or transaction rollback preserves the existing data.
- Restoring an encrypted backup from OneDrive can change this device's encryption, but only while the folder's key file is turned on and holds that backup's key: with encryption off, it is turned on with that key; if the device uses another key, the app first asks whether to use the backup's key, and declining cancels the restore. Otherwise, for example after encryption was turned off for the folder or its key was replaced, the restore only decrypts. Restoring a local file never changes it. The cases are listed in [Backup Encryption](ENCRYPTION.md#restoring-an-encrypted-backup).
- Successful restoration clears the card backs on the device and invalidates old private-card associations. If the backup includes card details, they can be brought back on the Encryption page with that backup's passphrase or recovery key and a fingerprint or the screen lock. If it includes the AI API key, that key replaces the one on the device. For each price source API key included (EODHD or Finnhub), that key replaces the one on the device and resets its verification state; providers absent from the backup keep the device's current key. From backup data version 21, appearance settings are restored to the device as well. Failed restoration preserves existing private content.
- After any successful restore, from OneDrive or from a local file, automatic backups pause until the user resumes them. Manual backups remain available during the pause.
- A restore brings back which bill holds which picture, not the picture files. Pictures already on the device show at once, pictures in OneDrive are fetched as described under Bill pictures, and the rest show as missing. The restore preview says so.

## Automatic backups and failure handling

- The default interval is 24 hours; supported intervals are 1–720 hours. WorkManager schedules network-constrained one-time work for the next cycle, so execution is not an exact wall-clock alarm.
- A backup starts only when Android reports a validated internet connection. If the network or trusted time is unavailable, the cycle waits and is retried later; nothing has been uploaded at that point. A failed upload is not replayed as a new upload in the same cycle.
- Workers check the connection and schedule generations and skip outdated work. Editing data does not cancel a scheduled backup.
- Cloud backup controls and encryption settings are unavailable in demo mode and while web management is active. Scheduled backups always archive the real data, never demo data.
- An uncertain upload result is recorded separately. On the next backup, the app searches for the existing attempt and verifies its bytes before deciding whether it can reuse that result. It does not assume a lost response means the remote file is absent.
- A failure before anything is uploaded, such as an expired sign-in or a missing network, keeps the scheduled cycle waiting and records the reason; automatic backups continue once the condition clears.
- While backups are paused for backup encryption, automatic and manual backups do not upload anything until the user resolves the pause on the Encryption page.
- When Graph throttles a request (HTTP 429), the app waits as long as `Retry-After` says (one second without it) and retries at most twice; when it asks for more than 30 seconds, the request fails at once. Authorization, quota, permission, verification, and cleanup failures are shown as distinct states.

## Disconnecting and data boundaries

Disconnecting clears the local cloud connection and the device's copy of the backup list, cancels scheduled work, invalidates in-flight generations, and signs out of the local MSAL client. When some pictures are only in OneDrive, the app asks first and can fetch them before disconnecting; if any is still not fetched, it stays connected. It does not delete existing OneDrive backups, pictures, or the key file, and it does not turn backup encryption off. Removing the server-side grant is a separate action through Microsoft's account consent-management page or the organizational My Apps portal; the backup screen links to the right page for the connected account.

The archive contains the supported financial records, including bills, bill categories, bill tags and which bill holds which picture, operation history (which may include the earlier values of edited records and records marked as deleted), instrument codes for price services, price history, exchange rate history, account icons, account groups, wallet-front images and built-in designs, the card face library with its names, card links, ordering, and portable settings, including appearance settings and AI settings. It excludes the picture files themselves, which are in the picture folder, OAuth tokens, authentication caches, Android Keystore keys, the passphrase and recovery key, AI conversations, price update status, and the card backs as stored on the device. By default it also excludes the AI API key, the price source API keys (EODHD and Finnhub), and all private card-back content: card numbers, cardholder names, expiry dates, CVVs, and back/edge colors. With backup encryption on, the user can choose to include encrypted copies of the card details, with or without CVVs, the AI API key, and the price source API keys; they are then included only in encrypted archives.

Local backup files contain the same data and no picture files. Pictures exist only on the device and in OneDrive's picture folders.

Without backup encryption, the `.val_backup` archive and the picture files are **not encrypted by Valnook**, and a person with access to the archive or the picture folder can read its contents. With backup encryption on, the archive, the pictures, and their lists are encrypted on the device; file names, sizes, times, `metadata.json`, and the key file remain readable in OneDrive. In both cases HTTPS protects transfers, and checksum verification checks consistency; it is not encryption or a digital signature. See [Backup Encryption](ENCRYPTION.md) and the [Privacy Policy](PRIVACY_POLICY_EN.md).

For implementation details, see [MicrosoftAuthorizationGateway](../app/src/main/java/dev/valnook/app/cloud/MicrosoftAuthorizationGateway.kt), [OneDriveRestApi](../core/data/src/main/kotlin/dev/valnook/data/cloud/OneDriveRestApi.kt), [CloudBackupCoordinator](../core/data/src/main/kotlin/dev/valnook/data/cloud/CloudBackupCoordinator.kt), [BackupContract](../core/data/src/main/kotlin/dev/valnook/data/portability/BackupContract.kt), and [`core/crypto`](../core/crypto/src/main/kotlin/dev/valnook/crypto/).

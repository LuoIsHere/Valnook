# Backup Encryption

Valnook can encrypt full backups on the device before they are saved or uploaded. Encryption is optional and off by default; turn it on in Settings › Encryption. The first part of this document explains what is protected and what is not. The second part describes the algorithms and file formats for readers who want to check them. How backups reach OneDrive is described in [How OneDrive Backup Works](ONEDRIVE_BACKUP.md).

## In short

- An encrypted backup opens only with your **passphrase** or your **recovery key**. Either one is enough.
- Valnook stores neither of them, on the device or anywhere else, and has no server. If both are lost, Valnook cannot reset or recover them, and the encrypted backups can no longer be opened.
- Before turning encryption on, consider saving a local backup in Settings › Backup & export. It restores without a passphrase, so the data as it was before encryption can still be restored if both the passphrase and the recovery key are lost. The file is not encrypted and holds no bill pictures; keep it somewhere safe and delete it once you no longer need it.
- Encryption covers backup files and the bill pictures in OneDrive. It does not encrypt the data on your phone, and it does not hide file names, sizes, times or backup information from someone with access to your OneDrive.
- All devices connected to the same OneDrive share one key and one passphrase.

## What is encrypted

| Content | When |
| --- | --- |
| Full backups uploaded to OneDrive | Every backup made while encryption is on. |
| Full backups saved to a location you choose | Every backup saved while encryption is on. If the key cannot be used, the backup is not saved, rather than saved unencrypted. |
| Bill pictures in OneDrive, their file names, and the list of pictures each backup uses | While encryption is on. Pictures uploaded earlier are moved into the encrypted folder by later backups, and the backup screen shows how many are left. |
| Card details: card number, expiry date, cardholder name, back and edge colors; CVV1 and CVV2 only with **Include CVVs** | Only if you turn on **Include card details**, and only inside encrypted backups. |
| The AI service's API key | Only if you turn on **Include the AI API key**, and only inside encrypted backups. |
| The price source API keys (EODHD and Finnhub) | Only if you turn on **Include the price source API keys**, and only inside encrypted backups. |

A backup is encrypted as a whole: financial records, bills, bill tags, operation history, wallet card fronts, the card face library and settings (including appearance settings) are all inside. The three switches for card details, the AI API key and the price source API keys are in Settings › Encryption › Sensitive data in backups. They are off by default, belong to each device, and are not changed by a restore. While a switch is on, the backups the device makes include that data, automatic backups too, without asking. Card details come from the copies described under [Device verification](#device-verification): after turning encryption on, joining another device's encryption or replacing the key, open a card back with saved details once so that later backups include them.

## What is not encrypted

- **Data on the device.** The database, bill pictures, settings and other data on the phone are protected by Android's app isolation and the device's own encryption, not by backup encryption. Card backs and the AI key have their own encryption on the device; see [Device verification](#device-verification).
- **Excel exports.** Workbooks are never encrypted.
- **Backups made without encryption.** Backups made before encryption was turned on, or after it was turned off, stay readable until they are deleted: by you, or in OneDrive by the rotation that keeps the five newest backups. Once the first encrypted backup is verified, the backup screen suggests deleting the unencrypted ones still in OneDrive. Backup files you saved elsewhere are not deleted for you; once encryption is on, the app reminds you to delete them when you no longer need them. OneDrive keeps deleted files in its recycle bin until it is emptied.
- **The LAN web interface.** It still uses HTTP without transport encryption.
- **What OneDrive can see.** Anyone with access to your OneDrive, including Microsoft, can see:
  - folder and file names, sizes and times, and how many backups and pictures there are;
  - each backup's `metadata.json`: its identifiers, the snapshot time, the app version and build, format and schema versions, whether it is encrypted, the key ID, the archive's checksum and the verification state;
  - the key file `valnook-key.json` and the header of each encrypted backup. These hold the key ID, the passphrase hashing parameters, and the keys locked by your passphrase and recovery key, never the keys themselves.

  The contents of backups, pictures and picture lists cannot be read from OneDrive without the key.

## Passphrase and recovery key

- **Passphrase.** You choose it when turning encryption on: 10 to 128 characters, using English letters, digits, spaces and ASCII symbols. It is case-sensitive. Valnook rejects one character repeated, a passphrase that is one run, such as `abcdefghij` or `9876543210`, and any of 1,000 common passwords. Passing these rules does not make a passphrase strong; several unrelated words are harder to guess than a short word with symbols.
- **Recovery key.** Valnook makes it from 32 random bytes and shows it once, as 55 characters in 11 groups of five. Write it down or keep it in a password manager. Encryption is already on when the key is shown; you then type two of its groups back to confirm that you saved it, and until you do, the Encryption page keeps a reminder. When you enter it later, case, spaces and dashes do not matter, and `O`, `I` and `L` are read as `0`, `1` and `1`. Copying it marks the clipboard content as sensitive and clears it after a minute or when you leave the step, but other apps may read the clipboard before then.
- **Forgot the passphrase?** On the Encryption page, choose **Forgot it? Reset with the recovery key**.
- **Lost the recovery key?** Choose **New recovery key** and enter the passphrase. The old recovery key no longer opens the key file or new backups, but still opens backups made before.
- **Change passphrase** asks for the current passphrase. Other devices pick up the new passphrase on their own.
- **Which passphrase opens an older backup?** A OneDrive backup made with the key in use opens with the current passphrase or recovery key, and with the ones in effect when it was made. A backup file saved elsewhere needs the passphrase or recovery key in effect when it was made, unless this device uses that backup's key (then nothing is asked) or you open it with valnook-decrypt and the current key file.
- **Lost both?** Valnook cannot recover them. A device that still holds the key keeps working and can still restore backups made with that key, but without the passphrase you cannot turn encryption off, replace the key or make a new recovery key, so no backup it makes can be opened on a device without this key or after reinstalling. Excel exports still work but cannot be restored.

The Encryption page and the dialogs that ask for the passphrase or recovery key block screenshots.

## Where the keys are

| Key | Where |
| --- | --- |
| Backup key (32 random bytes; called the root key below) | On each device that uses encryption, encrypted with a key held by Android Keystore. In OneDrive and in every encrypted backup, only locked by the passphrase and by the recovery key. |
| Passphrase | Only in your memory or your password manager. |
| Recovery key | Only where you wrote it down. |
| Picture keys | In the key file, locked by the root key. The device that turned encryption off also keeps them, encrypted with Android Keystore, until the pictures are moved back. |
| Wallet key pair (for card copies) | The public key is in the key file. The private key is in the key file, locked by the passphrase and by the recovery key only; the device's copy of the root key cannot open it. |

The device's copy of the backup key does not require you to verify yourself, so that automatic backups can run while the phone is locked. Anything that can run as Valnook on an unlocked or compromised device can therefore use it.

## Several devices

- The key belongs to the `Valnook_backup` folder in OneDrive. The device that turns encryption on uploads the key file `valnook-key.json`. Each other device connected to the same OneDrive asks once for the passphrase or recovery key before it backs up again, and then uses the same key.
- Encryption can be turned on before OneDrive is connected; the key file is uploaded once a folder is connected. If the folder already holds another device's key, this device asks for that key's passphrase or recovery key.
- A new passphrase or recovery key reaches the other devices on their own. After **Replace the key**, the other devices pause until you enter the new passphrase or recovery key on each.
- After **Turn off encryption** on one device, the others pause and offer **Turn off here too** or **Keep encrypting** (for every device). Both need the passphrase. A device that has encryption off and finds a key file saying encryption was turned off, which it cannot check on its own, asks you to **Confirm** with the passphrase or recovery key, or to **Back up without checking**.
- Before each backup, the device checks the key file's signature with its key. If the key file was changed by someone without the key, was replaced by an older version, or cannot be understood, backups pause and Valnook suggests checking the security of your Microsoft account. If it only cannot be read for now (for example, the network dropped), nothing pauses: an automatic backup tries again later, and a manual one reports the failure so you can retry. If the key file is gone, backups pause until you choose **Upload the key file again**. In none of these cases does Valnook switch to unencrypted backups or delete the key.
- Versions of Valnook before 0.0.20 cannot open encrypted backups and keep uploading unencrypted ones. Their cleanup, which keeps the five newest backups, can also delete encrypted backups. Update Valnook on every device connected to the same OneDrive before turning encryption on. If an unencrypted backup appears after encryption was turned on, the backup screen warns that a device still uploads unencrypted backups.

## Restoring an encrypted backup

- A backup made with the key this device uses restores without asking for anything.
- Otherwise, Valnook asks for that backup's passphrase or recovery key (see [which passphrase](#passphrase-and-recovery-key)).
- Restoring from OneDrive can also change this device's encryption, but only while the folder's key file is turned on and holds that backup's key. If encryption is off on this device, it is then turned on with that key. If this device uses another key, Valnook first asks **Use this backup's key?**. **Continue** switches this device to that key and its passphrase for every later backup. **Cancel** keeps this device's key and does not restore.
- In all other cases, restoring from OneDrive only decrypts the backup and this device's encryption stays as it is: when encryption was turned off for the folder, when the folder has since replaced the key, or when the key file is missing, cannot be understood, or is older than the one this device last took (for example, an old file was put back).
- Restoring a backup file from elsewhere only decrypts it; this device's encryption settings stay as they are.
- **AI API key:** if the backup includes one, it replaces the AI API key on this device; if not, the device keeps its own.
- **Price source API keys:** for each provider included in the backup (EODHD or Finnhub), the key replaces the one on this device and resets its verification state; providers absent from the backup keep the device's current key.
- **Card details:** any successful restore clears the card backs on the device, as before. If the backup includes card details, Settings › Encryption › Device verification shows how many can be brought back. **Bring back** asks for the passphrase or recovery key of that backup's key (the current one if this device uses that key, otherwise the one in effect when the backup was made), then for a fingerprint or the screen lock. This works whether encryption on this device is on or off. The copies are deleted when you clear them, or bring them back while encryption is off; with encryption on, they stay as this device's copies for recovery. Without **Include CVVs**, the CVVs come back empty.

## Replacing the key and turning encryption off

- **Replace the key** asks for the current passphrase and a new one, then creates a new root key, recovery key and wallet key pair and, if OneDrive is connected, makes a backup at once. Once that backup is verified, OneDrive backups made with other keys are deleted (OneDrive keeps them in its recycle bin); unencrypted backups are not touched. Pictures already uploaded are not encrypted again: their picture keys are now locked by the new key, but anyone with the old passphrase or recovery key and access to the OneDrive can still open them. Pictures uploaded later use a new picture key. Backup files saved elsewhere still open with the old passphrase or recovery key. If your backups include card details, open a card back with saved details afterwards: until then, new backups hold none.
- If you think someone learned your passphrase or recovery key, replace the key rather than only changing the passphrase. A changed passphrase protects the same key, and old copies of the key file and older backups still open with the old passphrase.
- **Turn off encryption** asks for the passphrase. Later backups made on this device are not encrypted, and they move the pictures in OneDrive back to unencrypted files; once a picture folder is empty, it is deleted. All three sensitive-data switches turn off, and this device deletes the backup key; it keeps the picture keys, encrypted, until the pictures have been moved back. The key file stays in OneDrive marked as turned off, and encrypted backups made before still need the passphrase or recovery key.
- **Turning encryption on again.** If encryption was turned off for the folder before, Valnook asks for the old passphrase or recovery key and goes on with the same key, or lets you choose **Use a new key**; backups made with the old key then still open only with its old passphrase or recovery key. While OneDrive is connected, turning encryption on needs a network connection, because the key file is read first.
- Turning off a sensitive-data switch does not change backups already made: they still contain that data. In OneDrive they are replaced over the next five backups. Backup files saved elsewhere keep it until you delete them.

## Device verification

These settings are at the bottom of the Encryption page.

- **Card backs.** Card details are encrypted with AES-256-GCM under an Android Keystore key that works only within 60 seconds after you verify with a fingerprint (or another strong biometric) or the screen lock. Valnook asks each time you turn over a card with saved details. The key can be created only while a screen lock is set, and removing the screen lock makes it unusable. Card backs saved by 0.0.19 or earlier move to this key the first time you open a card back with saved details or save any card back. The status shows **Active**, **No screen lock** or **Invalid**.
- **Copies for recovery.** While backup encryption is on, Valnook also keeps an encrypted copy of each card back on the device. Writing a copy needs only the wallet public key; reading it needs the passphrase or recovery key. If the card back key becomes invalid, for example because the screen lock was removed, these copies let you bring the details back; without them you can only clear the card backs and enter the details again. Card backs saved before encryption was turned on, or before this device's key changed, get their copies the next time you open a card back with saved details or save any card back.
- **App lock.** Off by default; turning it on or off asks for verification. When it is on, opening Valnook, or coming back after more than 30 seconds away, asks for a fingerprint, face or the screen lock, as the device allows. Pages Valnook opens itself, such as the file picker, Microsoft sign-in or system settings, do not count as leaving for up to 10 minutes. Valnook's screens are hidden in the recent-apps view, and demo data is locked too. App lock cannot be turned on without a screen lock; if the screen lock is removed later, it shows **Not in effect** until one is set again.
- **Sharing and shortcuts while locked.** Content shared into Valnook while it is locked, and the **New bill** and **AI bookkeeping** shortcuts on its launcher icon, open without verification, but only to record: earlier conversations, balances and remaining credit are not shown, AI queries are off, and only the bills recorded there can be edited. The New bill page opened this way closes once the bill is saved, and both pages close on Back; neither appears in recent apps.
- **Share pages opened while unlocked.** While App lock is in effect, a share page opened while Valnook is unlocked shows existing records. If you come back to it after more than 30 seconds away, or after Android closed Valnook in the background, it closes instead of showing them again. Pages it opens itself, such as the photo picker or the camera, do not count as leaving for up to 10 minutes.
- App lock controls access to the screens; it does not encrypt data. Its setting stays on the device, is not in backups, and is not reset by clearing data.

## Opening backups without Valnook

valnook-decrypt is a command-line tool for Windows, macOS and Linux that opens encrypted backups and pictures without the app, for example when no Android device is at hand. It needs Java 11 or later and works offline. It is attached to each release as `valnook-decrypt-<version>.zip`, whose README describes it in full; the source is in [`tools/decrypt`](../tools/decrypt/).

- `backup` turns an encrypted backup into an unencrypted one that Valnook restores. It needs the passphrase that was in effect when the backup was made, or the recovery key of that time; with `--key-file` and the current key file, today's passphrase or recovery key opens backups made with the same key. Card details, the AI API key and the price source API keys are left out, because Valnook restores them only from an encrypted backup; `--secure` saves them as plain text instead (`cards.json`, `ai-key.txt`, `quote-keys.txt`).
- `images` decrypts the bill pictures of a downloaded `Valnook_backup` folder with the folder's current passphrase or recovery key.
- `info` shows which key a backup or key file uses, without a passphrase.

What it writes is not encrypted: keep it out of synced folders and delete it when you no longer need it.

## Limits

- The passphrase is the weak point. Anyone who copies the key file or a backup can try passphrases offline. Argon2id makes each try slow, but it cannot protect a passphrase that is easy to guess.
- Backup encryption does not protect a phone that is unlocked, rooted or running malware.
- A backup is first built in Valnook's private temporary storage on the device and encrypted before it is saved or uploaded; a restore decrypts into the same kind of storage. These temporary files are deleted when the operation ends, and leftovers are removed before the next backup.
- Whoever holds the key, through the passphrase or the recovery key, can read backups and can also make new ones that Valnook accepts.
- Encrypted backups open in Valnook and in [valnook-decrypt](#opening-backups-without-valnook). The formats below are published so that they can be reviewed.

## Technical details

The implementation is in [`core/crypto`](../core/crypto/src/main/kotlin/dev/valnook/crypto/). Its formats are fixed: a change gets a new version number.

### Algorithms

| Use | Algorithm | Library |
| --- | --- | --- |
| Passphrase to key | Argon2id, version 0x13, 32-byte output | Bouncy Castle 1.87 |
| Deriving keys | HKDF-SHA256 with an empty salt and a fixed ASCII label as info; 32-byte output (64 bytes for picture content) | Tink 1.24.0 |
| Locking keys, picture lists, the AI key block | AES-256-GCM, 12-byte random IV, 16-byte tag | Tink |
| Backup archive | Streaming AES-256-GCM with HKDF-SHA256 (`AesGcmHkdfStreaming`), 1 MiB segments | Tink |
| Key file signature, picture names | HMAC-SHA256 | Java |
| Picture content | AES-SIV (RFC 5297) with a 64-byte key | Tink |
| Card copies | HPKE (RFC 9180) base mode: DHKEM(X25519, HKDF-SHA256), HKDF-SHA256, AES-256-GCM | Tink |
| Checksums | SHA-256 | Java |
| Storage on the device | AES-256-GCM under Android Keystore keys | Android |

Random keys, IVs and salts come from `SecureRandom`.

### Passphrase hashing

The passphrase is used as bytes: one byte per character, printable ASCII only, without trimming or normalization. Argon2id runs with 64 MiB of memory, 3 iterations, parallelism 1 and a 16-byte random salt; a new salt is drawn whenever the passphrase locks are made or rewritten. Parameters are stored next to each lock and are bounded before use, so an edited file cannot make the app run out of memory: memory 19–128 MiB, iterations 1–10, memory × iterations at most 512 MiB, parallelism exactly 1, salt exactly 16 bytes. Other values are rejected.

### Key hierarchy

```text
passphrase --Argon2id--> passphrase key --HKDF "valnook/v1/passphrase/root"---> root lock key
                                        \-HKDF "valnook/v1/passphrase/wallet"-> wallet lock key
recovery key (32 random bytes) ---------HKDF "valnook/v1/recovery/root"-----> root lock key
                                        \-HKDF "valnook/v1/recovery/wallet"---> wallet lock key

root key (32 random bytes; key ID = 16 random bytes as 32 lowercase hex)
  |-HKDF "valnook/v1/archive"        -> backup archive key
  |-HKDF "valnook/v1/keyfile-mac"    -> key file signature key
  |-HKDF "valnook/v1/image-key-wrap" -> locks of the picture keys
  |-HKDF "valnook/v1/ai-key"         -> AI key block key
  \-HKDF "valnook/v1/quote-keys"     -> price source keys block key

picture key (32 random bytes per generation, with its own ID)
  |-HKDF "valnook/v1/image-name"     -> picture name key
  |-HKDF "valnook/v1/image" (64 B)   -> picture content key
  \-HKDF "valnook/v1/image-list"     -> picture list key

wallet key pair (X25519): public key seals card copies; private key opens them
```

A lock is `IV (12) || ciphertext || tag (16)` with associated data `label || 0x00 || key ID`, so a lock opens only for one secret type, one purpose and one root key. A root key lock is 60 bytes.

### Encrypted backup file

The file keeps the `.val_backup` extension. Its first bytes tell it apart from an unencrypted backup, which is a ZIP file starting with `PK\x03\x04`.

```text
"VALNOOK" 0x01          8 bytes, magic
0x01                    1 byte, container version
header length           2 bytes, big-endian, 1..16384
header                  compact UTF-8 JSON
body                    the ZIP archive, encrypted with AesGcmHkdfStreaming
```

The header holds `keyId`, `kdf` (`algorithm`, `memoryKib`, `iterations`, `parallelism`, `salt`), `passphraseRoot` and `recoveryRoot` (the root key locked as it was when the backup was made, Base64), `backupId` and `createdAt` (ISO-8601, UTC). With these, a backup opens without the key file. The body is keyed by the archive key, and every header byte above it is associated data, so any change to the header makes decryption fail.

After encrypting, Valnook decrypts the file once and compares the result's SHA-256 with the archive before saving or uploading it. Decryption writes to a temporary file that is deleted if anything fails. Card copies, the AI key block, the price source keys block and the key file that opens the copies are stored only in encrypted archives, at `secure/wallet-copies.bin`, `secure/ai-key.bin`, `secure/quote-keys.bin` and `secure/wallet-key-file.json`; an unencrypted archive that contains them is rejected.

### Key file

`valnook-key.json` sits at the top of `Valnook_backup`, one per folder. It is UTF-8 JSON of at most 64 KiB with exactly these fields, in this order:

```json
{
  "formatVersion": 1,
  "revision": 4,
  "keyId": "<32 hex>",
  "status": "active",
  "kdf": {"algorithm": "argon2id", "memoryKib": 65536, "iterations": 3, "parallelism": 1, "salt": "<16 bytes>"},
  "passphraseRoot": "<60 bytes>",
  "recoveryRoot": "<60 bytes>",
  "walletPublicKey": "<32 bytes>",
  "passphraseWallet": "<60 bytes>",
  "recoveryWallet": "<60 bytes>",
  "imageKeys": [{"id": "<32 hex>", "lock": "<60 bytes>"}],
  "mac": "<32 bytes>"
}
```

Binary values are standard Base64. `status` is `active` or `disabled`; a turned-off file keeps its locks so that old backups stay openable. `imageKeys` lists the picture key generations, oldest first, and is absent until there is one; the last one is used for new pictures. `mac` is HMAC-SHA256 under the key file signature key over the other fields as compact JSON in the order above. Only a holder of the root key can produce it, and a file that fails the check is never acted on.

`revision` starts at 1 and goes up with every change, including a new root key. A device refuses a file whose revision is lower than the last one it accepted, so an older, validly signed file cannot be put back, for example to bring back a replaced recovery key. Valnook creates the file only if none exists, and replaces it only if it is unchanged since it was read (`If-Match`).

### Bill pictures

`image` below is the picture's lowercase hex SHA-256 before encryption.

- **Name:** `hex(HMAC-SHA256(name key, image)) + ".bin"`. The same picture always gets the same name under one picture key, so it is uploaded once; without the key, a name does not reveal the picture.
- **Content:** AES-SIV with associated data `"valnook/v1/image" || 0x00 || picture key ID || 0x00 || image`. It is deterministic, adds 16 bytes, and a picture moved under another picture's name fails to open.
- **List of a backup's pictures:** AES-256-GCM with associated data `"valnook/v1/image-list" || 0x00 || picture key ID || 0x00 || backup ID`. The plaintext is JSON with `protocolVersion` 2, `backupId`, `imageKeyId` and the sorted `images`.
- **Lock of a picture key** in the key file: AES-256-GCM under the root key's wrapping key, associated data `"valnook/v1/image-key-wrap" || 0x00 || root key ID || 0x00 || picture key ID`.

Each picture key generation has its own folder, `bill_images_encrypted/{picture key ID}/`. Replacing the root key locks the existing generations again and adds a new one, so no picture has to be uploaded again. Turning encryption on again with the same key also adds one. When pictures move between the unencrypted and the encrypted folder, each one is uploaded, its size and OneDrive's QuickXorHash are compared with the local bytes, and only then is the old copy deleted.

### Card copies and the AI key

- **Card copy**, one per card. A clear header, `version (1) || key ID (16 bytes) || card ID (8) || revision (8)`, is followed by sections, each `kind (1) || length (4) || HPKE output`. Kind 1 holds the details as JSON (number, expiry, holder, back and edge colors, number spacing); kind 2, optional, holds CVV1 and CVV2. Each section is sealed to the wallet public key with info `"valnook/v1/wallet-copy" || 0x00 || header || kind`, so a section moved to another card, key, revision or kind fails to open. Backups made without **Include CVVs** leave out the kind 2 section. In a backup, `secure/wallet-copies.bin` is `version (1) || count (4)`, then each copy as `length (4) || copy`: at most 2,000 copies, one per card. All integers are big-endian.
- **AI key block:** `version (1) || root key ID (16 bytes)`, then AES-256-GCM under the AI key block key with associated data `"valnook/v1/ai-key" || 0x00 || header`. The API key is sealed before it enters the archive, so it is never written unencrypted to the temporary archive file.
- **Price source keys block:** `version (1) || root key ID (16 bytes)`, then AES-256-GCM under the price source keys block key with associated data `"valnook/v1/quote-keys" || 0x00 || header`. Plaintext lines list each included provider as `PROVIDER=key\n` (`EODHD` and/or `FINNHUB`).

### On the device

| Data | Protection |
| --- | --- |
| Root key | AES-256-GCM under an Android Keystore key that needs no verification. In the no-backup part of Valnook's private storage. |
| Copies of the key file | As in OneDrive: the keys in it are locked. In the no-backup part of Valnook's private storage. |
| Card backs | AES-256-GCM under an Android Keystore key that needs verification within 60 seconds (strong biometric or screen lock) and exists only while a screen lock is set. Enrolling a new fingerprint does not invalidate it. |
| Card copies | HPKE, as above; opened only with the wallet private key. In the no-backup part of Valnook's private storage. |
| AI key | AES-GCM under an Android Keystore key that needs no verification. |
| Price source API keys (`quote_private`) | AES-GCM under an Android Keystore key that needs no verification. |
| Encryption state, key ID, sensitive-data switches, App lock switch | Unencrypted settings in Valnook's private storage. |

Valnook turns off Android's automatic backup and device transfer for its data, so none of this leaves the device that way.

### Checks when restoring

Before restoring an encrypted OneDrive backup, Valnook checks that the archive's size and SHA-256 match its metadata, that the backup ID, creation time and key ID in the header match the metadata, and that the file is encrypted exactly when the metadata says so. An older backup therefore cannot be passed off under a newer backup's name.

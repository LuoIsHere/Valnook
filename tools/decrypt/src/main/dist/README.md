# valnook-decrypt

Opens Valnook's encrypted backups and bill pictures on a computer, without the app. It needs the backup passphrase or the recovery key, works offline, and never changes the files it reads.

[中文说明](README_CN.md)

## Requirements

- Java 11 or later. Check with `java -version`. Any JDK or JRE works, for example Eclipse Temurin.
- Windows, macOS or Linux.

## Starting it

Unzip the archive anywhere, open a terminal in the unzipped folder and run:

- Windows: `bin\valnook-decrypt.bat help`
- macOS and Linux: `bin/valnook-decrypt help`

The examples below write `valnook-decrypt` for either. On Windows, use PowerShell, Command Prompt or Windows Terminal. In Git Bash and other terminals without a Windows console, what you type for the passphrase may show on screen.

## Which secret opens what

- A **backup** opens with the passphrase that was in effect when it was made, or with the recovery key of that time. After a passphrase change, older backups still need the old passphrase, unless you add `--key-file` (see [backup](#backup-decrypt-a-backup)). `info` shows when a backup was made.
- The **pictures** in a OneDrive folder open with the folder's current passphrase or recovery key.
- Add `--recovery-key` to type the recovery key instead of the passphrase. Case, spaces and dashes in the recovery key do not matter.

The tool asks for the secret after checking the files, and reads it from the keyboard (from standard input when there is no console), never from the command line.

## Getting the files

- **A backup saved on your phone or computer:** the file from Settings > Backup & export > Create local backup.
- **A backup in OneDrive:** Valnook keeps its backups in a `Valnook_backup` folder inside its app folder in OneDrive (under Apps). Each backup has a folder of its own with a `snapshot.val_backup` file in it. Download that file.
- **Pictures:** download the whole `Valnook_backup` folder. OneDrive's website downloads a folder as a ZIP file: unzip it first.

## Commands

### info: what a file is

```
valnook-decrypt info snapshot.val_backup
```

Shows a backup's ID, creation time and key ID, or a key file's key ID, revision and status. It needs no secret and writes nothing. An unencrypted backup is reported as one: it needs no decryption.

### backup: decrypt a backup

```
valnook-decrypt backup snapshot.val_backup
valnook-decrypt backup snapshot.val_backup --out my-backup.val_backup
valnook-decrypt backup snapshot.val_backup --recovery-key
```

Writes an unencrypted backup, by default `snapshot-decrypted.val_backup` next to the original. Restore it on a phone with Settings > Backup & export > Restore from backup. An existing file is replaced only with `--force`. When the passphrase is wrong or the file is damaged, nothing is written.

Card details and the AI service key are kept only in encrypted backups, so the decrypted backup leaves them out. To read them, add `--secure` and a new or empty folder:

```
valnook-decrypt backup snapshot.val_backup --secure secrets
```

- `cards.json`: one entry per card whose details the backup holds, with its ID and name, number, expiry, holder, CVVs (`cvv1`, `cvv2`; null when the card has none saved, or when the backup was made without **Include CVVs**) and display settings.
- `ai-key.txt`: the AI service key.

A file is written only if the backup holds that data.

If you no longer know the passphrase a backup was made with, add `--key-file` and the current key file: `valnook-key.json` from the `Valnook_backup` folder in OneDrive, or the downloaded folder itself. The backup then opens with today's passphrase or recovery key. This works for backups made with the same key; a backup made before the key was replaced still needs the passphrase or recovery key of its time.

```
valnook-decrypt backup snapshot.val_backup --key-file Valnook_backup
```

### images: decrypt bill pictures

```
valnook-decrypt images Valnook_backup --out pictures
valnook-decrypt images Valnook_backup --out pictures --backup <backup ID>
```

Point it at the downloaded `Valnook_backup` folder, or the folder that holds it. Each picture comes out as `<SHA-256>.webp`, the same name as in the backup's `data/bill_attachments.jsonl` (column `image_key`). Only pictures named in a backup's picture list can be found. `--backup` limits the run to one backup: the backup ID is the name of its folder. The output folder must be new or empty unless you add `--force`.

Pictures in `bill_images`, uploaded while encryption was off, are not encrypted: open them directly.

## Exit codes

| Code | Meaning |
| --- | --- |
| 0 | Done |
| 1 | A file could not be read or written, or not enough memory |
| 2 | Usage error, such as a wrong option, a file that does not exist, text that cannot be a Valnook passphrase or recovery key, or an existing output |
| 3 | Wrong passphrase or recovery key |
| 4 | A file is damaged or was changed after Valnook wrote it. With `images`, the pictures that could be opened are still written |
| 5 | A format this version cannot read, such as a file from a newer Valnook |

## Good to know

- Everything the tool writes is **not encrypted**. Keep it out of synced folders such as OneDrive, and delete it when you no longer need it.
- The tool does not connect to the network and keeps no log.
- Checking the passphrase takes about a second and up to 128 MiB of memory. If it reports too little memory, raise the limit and run it again:
  - Windows (PowerShell): `$env:VALNOOK_DECRYPT_OPTS = "-Xmx1g"`
  - Windows (Command Prompt): `set VALNOOK_DECRYPT_OPTS=-Xmx1g`
  - macOS and Linux: `export VALNOOK_DECRYPT_OPTS=-Xmx1g`

## License

valnook-decrypt is released under the MIT License (see `LICENSE`). The libraries in `lib/` keep their own licenses, listed in `THIRD_PARTY_NOTICES`.

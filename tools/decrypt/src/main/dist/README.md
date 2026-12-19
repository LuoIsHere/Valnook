# valnook-decrypt

Open Valnook's encrypted backups and bill pictures on a computer, without the app. You need the backup passphrase or recovery key. The tool works offline and never modifies the files it reads.

[简体中文](README_CN.md)

## Requirements

- Java 11 or later. Check with `java -version`. Any JDK or JRE works, such as Eclipse Temurin.
- Windows, macOS or Linux.

## Running it

Unpack the zip anywhere, open a terminal in the unpacked folder and run:

- Windows: `bin\valnook-decrypt.bat help`
- macOS and Linux: `bin/valnook-decrypt help`

The examples below write `valnook-decrypt`. On Windows, use PowerShell, Command Prompt or Windows Terminal; in terminals without a Windows console (such as Git Bash), the passphrase you type may be visible.

## Which secret to use

- **Backups** open with the passphrase that was in effect when the backup was made, or its recovery key. After changing the passphrase, an older backup still needs the old one unless you pass `--key-file` (see [backup](#backup-decrypt-a-backup)). `info` prints the date the backup was made.
- **Pictures** from a OneDrive folder open with the folder's current passphrase or recovery key.
- Pass `--recovery-key` to enter the recovery key instead. Letter case, spaces and dashes are ignored.

The tool asks for the secret only after checking the files, and reads it from the keyboard (or standard input when there is no console), never from command-line arguments.

## Getting the files

- **Local backup:** the file saved with Settings › Backup & export › Create local backup.
- **OneDrive backup:** Valnook keeps backups in `Valnook_backup` inside its app folder on OneDrive (under Apps). Each backup has its own folder; download `snapshot.val_backup` from it.
- **Pictures:** download the whole `Valnook_backup` folder. OneDrive's web site gives you a zip; unpack it first.

## Commands

### info: inspect a file

```
valnook-decrypt info snapshot.val_backup
```

Shows a backup's ID, date and key ID, or a key file's key ID, revision and status. Needs no passphrase and writes nothing. For an unencrypted backup, it says no decryption is needed.

### backup: decrypt a backup

```
valnook-decrypt backup snapshot.val_backup
```

Writes an unencrypted backup, by default `snapshot-decrypted.val_backup` next to the input. Restore it on your phone with Settings › Backup & export › Restore from backup.

Card details, the AI API key and price source API keys stored inside an encrypted backup are left out by default. To export them as plain text, pass `--secure` with a new or empty folder:

```
valnook-decrypt backup snapshot.val_backup --secure secure-out
```

That writes only the files the backup actually holds:
- `cards.json`: card details for each saved card back, including card number, cardholder name, expiry date, CVVs (`cvv1`, `cvv2`; `null` when absent or when Include CVVs was off) and color settings.
- `ai-key.txt`: the AI service's API key.
- `quote-keys.txt`: price source API keys, one per saved provider as `EODHD=<key>` or `FINNHUB=<key>`.

If you forgot the passphrase that was current when a backup was made, pass `--key-file` with the current `valnook-key.json` (from `Valnook_backup` in OneDrive, or pass the downloaded `Valnook_backup` folder itself). Today's passphrase or recovery key will then open the older backup, as long as both use the same key; if the key was replaced later, the older backup still needs its original passphrase or recovery key.

### images: decrypt bill pictures

```
valnook-decrypt images Valnook_backup --out pictures
```

Point it at the downloaded `Valnook_backup` folder or its parent folder. Pictures are written as `<SHA-256>.webp` and checked against their hashes. Only pictures listed in backup manifests can be found; add `--backup <id>` (the backup's folder name) to limit output to one backup.

## Options

| Option | Meaning |
| --- | --- |
| `--out <file\|folder>` | Output path. For `images`, must be a new or empty folder. |
| `--secure <folder>` | For `backup`: also save card details, the AI API key and price source API keys as plain text. |
| `--key-file <file\|folder>` | For `backup`: use the current `valnook-key.json` or `Valnook_backup` folder so today's secret opens an older backup of the same key. |
| `--backup <id>` | For `images`: decrypt only the pictures of this backup. |
| `--recovery-key` | Ask for the recovery key instead of the passphrase. |
| `--force` | Overwrite an existing file or write into a non-empty folder. |

## Exit codes

| Code | Meaning |
| --- | --- |
| `0` | Success. |
| `1` | Wrong passphrase or recovery key. |
| `2` | Usage error, or output exists without `--force`. |
| `3` | Damaged file, or altered after Valnook wrote it. For `images`, pictures that open are still written. |
| `4` | Unsupported format (for example, written by a newer version of Valnook). |

## Security notes

- Decrypted backups and `--secure` files are plain text and are not deleted automatically. Keep them out of synced folders and delete them when done.
- If `valnook-decrypt` and Valnook disagree about a file, check that their versions match; if reporting an issue, never upload your backup, passphrase or recovery key.

## License

Valnook and `valnook-decrypt` are released under the MIT License. See [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES).

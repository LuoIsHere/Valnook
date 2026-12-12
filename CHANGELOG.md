# Changelog

## 0.0.20

- Added optional backup encryption in Settings > Encryption, off by default. With a passphrase and a recovery key, OneDrive backups, saved backup files and bill pictures in OneDrive are encrypted on the device, and devices on the same OneDrive share one key.
- Encrypted backups can include card details, with or without CVVs, and the AI key. After a restore, card details come back with the passphrase or recovery key.
- Card backs now open only after you verify with a fingerprint or the screen lock. If they become unreadable, for example after the screen lock is removed, they can be brought back from an encrypted copy kept while backup encryption is on.
- Added App lock, off by default. Opening Valnook, or coming back after more than 30 seconds away, asks for verification. While it is locked, sharing and the app icon shortcuts can still record a bill without showing balances or earlier conversations.
- Added valnook-decrypt, a command-line tool attached to each release that opens encrypted backups and bill pictures on a computer with Java 11 or later.
- Credit card billing cycles are now also in the Bills page filter, the Wallet (By cycle or By month), web management and AI queries. Ask about bills is now called AI queries.
- A credit card can share the limit of a card in another main account, or in another currency at a fixed ratio.
- The Bills page filters stay above the list, and the totals count only the filtered bills. Transfers can swap their accounts and have a negative fee, and a transfer to a credit card is noted as a repayment.
- Term deposits can be deleted, accounts can be put in a group when created or edited, and offshore renminbi (CNH) is now a currency of its own.
- AI bookkeeping matches accounts by main account and subaccount name, and a bill that names only a date can take the current time.
- Back up now keeps running after you leave the app and shows its progress from the start.
- Full backups now use data format 18. Backups created with 0.0.20 cannot be restored in earlier versions. Update every device connected to the same OneDrive before turning on encryption, because earlier versions cannot open encrypted backups and may delete them.
- Fixed bill pictures not uploading while automatic backup was on, Valnook closing after saving a bill if you had left the app meanwhile, restores failing when bills used subcategories, and saved backup files getting an extra .zip extension. See the [full changelog](docs/CHANGELOG.md#0020) for details.

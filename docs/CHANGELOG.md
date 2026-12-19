# Changelog

## 0.0.21

### Automatic price updates
- Added Settings › Automatic price updates (`core:quote`, `feature:prices`). Connect your own API keys: Finnhub updates daily closing prices for US stocks and ETFs, and EODHD fetches historical closes and other markets on demand.
- Daily updates are off by default. After turning them on, Valnook checks Finnhub once per US trading day after UTC 22:00 when you open or return to the app (with at least 30 minutes between retries and no background requests). Turning daily updates on, saving or verifying the Finnhub key while on, tapping Update now or enabling daily updates for an instrument also refreshes it.
- EODHD requests always show the call count and ask for confirmation first. Remaining daily calls are shown in settings and refreshed before confirmations (checking quota does not consume calls).
- Added a connection test and a step-by-step quick guide. Possible missing trading days are listed in settings so you can backfill with EODHD or dismiss them.
- Price sources replace manual and trade-derived prices starting from the first fetched closing date; earlier prices stay untouched. While daily updates are active for an instrument, manual edits and trade-price updates are disabled on both the phone and web management. Switching symbols on the same service removes closes fetched for the old symbol.
- New instruments now require a symbol. Existing instruments without a symbol can fill it in once (locked after trades exist), and saving warns when another instrument shares the same symbol and currency.
- Price trends now let you choose a range from the past month to all time, with years shown across year boundaries.
- Price source API keys are encrypted on the device with Android Keystore and AES-GCM. They join encrypted backups only when Include the price source API keys is enabled in Settings › Encryption. The AI encryption switch was renamed to Include the AI API key, and all three switches were updated to consistent names.
- Expanded the AI and price update notices with third-party fee notes, API key handling guidance and disclaimers.

### Quick bookkeeping and screenshots
- Added the Bill from screen Quick Settings tile. After you approve the system screen-share prompt, it captures a single frame (cropped past system bars), saves it only to private cache and cleans it up when the editor closes (leftovers are cleared after a day). When AI is enabled and image checks pass, the screenshot goes into AI chat for a draft; otherwise it attaches to a new bill.
- Added Move original screenshot to bin in Settings › Quick entry (off by default). After saving the first bill from a shared screenshot, Valnook moves the original image from `Screenshots` to the system bin. Devices that share a copy leave the original in place and show a notice.
- Fixed the currency picker showing no base currency when opened from Share or the app icon shortcuts.
- Fixed the Share bill form losing entered text when rotating the screen, switching theme or font scale, or restoring after Android closed the app in the background.

### Bill tags
- Added bill tags (up to 10 per bill, 200 total) in database schema 36.
- Manage tags in Settings › Bill tags: create, rename, recolor, hide, merge and delete.
- Filter and search by tag on the Bills page, and view tags on bill details. Refunds and reimbursements follow the original bill's tags.
- Added By tag statistics under Expense and Income, with a dedicated monthly, yearly or all-time page per tag.
- Added optional auto-tagging in AI bookkeeping (off by default) using existing unhidden tags, and tag filtering and breakdowns in AI queries.
- Web management now displays bill tags and supports filtering, searching and By tag statistics (read-only; creating and editing tags stays on the phone).
- Excel exports (report format 5) add a Tags column to the Bills sheet.

### Bills and reimbursements
- A reimbursement payback can now exceed the original expense (for example when reimbursed at full price after a coupon). The extra amount is excluded from income and expense totals and shown separately on the bill detail page.
- Fixed the Bills header showing Expense when filtered to Income: it now displays the income total, hides the redundant income/balance sub-line on single-type views (Expense and Income), and transitions smoothly between filter modes.

### AI features
- Added optional Send balances and credit limits (off by default, requires AI queries, shows a notice each time it is enabled). When on, AI queries can answer questions about upcoming repayments, available cash, planned spending and historical balance changes. Term deposit and investment amounts are never sent. Turning AI queries off, changing the API address or restoring a backup turns this option off; conversations that used it become read-only when off.
- Fixed AI asset distribution lookups counting subaccounts that are hidden from the Accounts page.

### Appearance and liquid glass
- Added Settings › Appearance with preview-based theme selection, liquid glass (on by default), background glow (off by default) and Classic look in Battery Saver (on by default). High contrast always uses the classic look.
- Navigation bars, progressive gradient title bars (hosting fixed filter and tab bars), floating action buttons, the AI chat input bar and primary summary/wallet cards use liquid glass. Content flows beneath title bars, and title bar backing appears as you scroll.
- Added drag-to-switch on the navigation indicator and Bills type filter with damped spring motion and subtle stretch/deformation (instant when animations are disabled in Android). Glass buttons scale and illuminate under touch instead of showing a ripple.
- Added Light, Standard, Strong and Custom strength presets plus Advanced settings to tune 15 material and motion parameters with a live preview and reset-to-defaults.
- Appearance settings are included in backups and restored with them; restoring an older backup keeps the device's current appearance.
- Unified loading, error and empty states (with a consistent Retry button) and unified cloud, FX and price update banners.

### What's new and update checks
- Added a one-time What's new dialog shown after upgrading to a new version (never on fresh installs), summarizing key changes, privacy policy updates and a read-only link to AI notices when AI is enabled. Reopen it anytime from Settings › About › What's new.
- Added `core:update`, Check for updates and optional Check for updates automatically (off by default) in Settings › About. When enabled, Valnook queries GitHub Releases once per local day on the first visit to the main screen (no background requests). New versions show a dialog the first time and a banner thereafter; up-to-date checks stay silent.

### Backups, architecture and fixes
- Full backups now use data format 22 (schema 36). Backups created with 0.0.21 cannot be restored in 0.0.20 or earlier versions.
- Fixed cloud backup failure and FX banners disappearing behind the app lock screen.
- Raised the card face library limit to 150 faces, set the Wallet limit to 100 cards, switched the card face picker to lazy loading, and displayed both wallet card and face library counts on the Card face library page.
- Updated cloud backup failure notices to show the actual reason for failure.
- Fixed historical daily statistics not recalculating after the device time zone changed.
- Split automatic exchange rates and the LAN web server out of `core:data` into `core:fx` and `core:webadmin`, and added `core:quote`, `core:update` and `feature:prices`.
- `quickCheck` now also runs `detekt` and cross-platform code rules (`checkCodeRules`).
- Updated the Privacy Policy with the new Price Sources section, screenshot capture and bin handling, optional AI balances and auto-tagging, appearance backup, bill tags, GitHub update checks and expanded disclaimers.

## 0.0.20

### Backup encryption
- Added Settings > Encryption, with its status (Off, On, Syncing to OneDrive or Needs attention) shown in Settings. Backup encryption is off by default.
- Turning it on sets a passphrase of 10 to 128 letters, digits, spaces and ASCII symbols, which may not be one repeated character, a plain sequence or one of 1,000 common passwords. A recovery key is then shown once, to be copied and checked by two of its groups. Screenshots are blocked on the Encryption page, and a copied recovery key is cleared from the clipboard after a minute or when you leave the step.
- While encryption is on, OneDrive backups and saved backup files are encrypted on the device and open only with the passphrase or the recovery key. Excel exports are never encrypted. Earlier backups stay unencrypted, and Valnook reminds you to delete them once they are no longer needed.
- The first step suggests saving a backup file in Settings > Backup & export first. Restoring that file needs no passphrase.
- Bill pictures are uploaded encrypted, with encrypted file names, to a bill_images_encrypted folder in Valnook_backup. Pictures uploaded earlier move there over the following backups, up to 50 at a time, and move back to bill_images after encryption is turned off. The backup page shows how many are left and can stop the move.
- Devices on the same OneDrive share one key: another device joins with the folder's passphrase or recovery key. When the folder holds a key file that was turned off, encryption can be turned on again with the old passphrase, or with Use a new key.
- Added Change passphrase (reset with the recovery key if forgotten), New recovery key, Replace the key and Turn off encryption. After the key is replaced, backups made with the old key are deleted from OneDrive once a new backup is verified; pictures already uploaded are not encrypted again. An older backup still opens with the passphrase or recovery key that was current when it was made.
- Before each backup, Valnook reads and checks the key file in OneDrive (valnook-key.json, signed, with a revision that only goes up). If the key file was changed, replaced by an older one, cannot be understood or is missing, if another device turned encryption on, replaced the key or turned encryption off, or if the key on this device cannot be read, cloud backups pause and the Encryption page shows what to do. A key file that is only out of reach for a moment, for example while offline, does not pause backups; automatic backups try again later.
- Encryption changes are saved on the device first and uploaded to OneDrive in the background. If the upload gets stuck, the Encryption page shows the last error and Retry. Encryption cannot be turned on while OneDrive is connected but the device is offline.
- Restoring an encrypted backup asks for the passphrase or recovery key unless this device already uses its key, and a wrong one can be tried again. Restoring a file leaves this device's encryption settings as they are. Restoring from OneDrive also takes over the folder's key when the backup was made with it: encryption turns on if it was off, and if this device uses another key, Valnook first asks Use this backup's key?, and cancelling stops the restore. A key file that is turned off, or older than the one this device already has, is used only to decrypt.
- Added Sensitive data in backups, available while encryption is on, set on each device and off by default: Include card details (card number, expiry date, cardholder and colors), Include CVVs and Include the AI key. These go only into encrypted backups. After a restore, card backs come back with the passphrase or recovery key, and the AI key replaces the one on the device. Turning a switch off leaves existing backups as they are; in OneDrive they are replaced as backups rotate.
- The backup page shows Backup encryption at the top, linking to the Encryption page. It warns when a device still uploads unencrypted backups, and once OneDrive holds a verified encrypted backup, suggests deleting the old unencrypted ones.
- Encryption settings cannot be changed in demo mode or while web management is running.
- Clear data keeps the OneDrive connection and the settings and key on the Encryption page, and deletes card backs, their encrypted copies and the AI key.

### App lock and device verification
- Added a Device verification group to the Encryption page.
- Card backs are now kept under a key that needs verification: viewing or saving a card back asks for a fingerprint (or another strong biometric) or the screen lock. Adding a fingerprint later does not invalidate the key. Existing card backs move to it the first time they are used.
- Without a screen lock, cards still turn over, and the back explains how to set one. If the key stops working, for example after the screen lock is removed, card backs show Invalid. They can be brought back from an encrypted copy with the backup passphrase or recovery key (Bring back), or cleared and entered again (Clear); the cards and their faces stay.
- While backup encryption is on, each card back also has an encrypted copy on the device that only the passphrase or recovery key opens, kept for bringing it back.
- Added App lock, off by default. Turning it on or off asks for verification. It cannot be turned on without a screen lock, and shows Not in effect if the screen lock is removed later. When it is on, opening Valnook, or coming back after more than 30 seconds away, asks for a fingerprint, face or the screen lock. Pages Valnook opens itself, such as the photo picker or the camera, do not count as leaving for up to 10 minutes. Valnook's screens are hidden in recent apps.
- While Valnook is locked, sharing into it still records bills: a new conversation opens without earlier conversations, balances or remaining credit, AI queries do not run, and only the bills recorded there can be edited. A share page opened while unlocked closes when you come back to it after more than 30 seconds away or after Android closed Valnook.
- App lock controls access to the screens and does not encrypt data. Its setting stays on the device, is not in backups and is not reset by Clear data.

### Bills
- Redesigned the Bills page filters. All, Expense, Income and Transfer form a row of buttons, with Category, Account, Cycle and Counted below, and the filters stay above the list. Categories are grouped by expense and income with expandable subcategories, accounts are grouped by main account, and the totals show what is filtered with Clear filters, also when nothing matches.
- With filters on, the totals count only the filtered bills and show how many there are. Choosing a category sets the type to match it. Expense also lists the refunds and paybacks set against expenses, and Transfer alone shows only the count.
- When the account filter is a credit card with a statement day, a Cycle filter shows the card by month or by a single billing cycle. Paging, search and totals follow the cycle, and note search adds This cycle.
- Note search says when it has reached its limit of 500 bills and looked only in the latest ones.
- A transfer fee can be negative, such as a discount on a repayment, as long as the amount plus the fee stays above 0.
- A transfer to a credit card fills an empty note with Credit card repayment, and takes it out again if the transfer goes elsewhere or becomes another kind of bill, unless you changed it. AI drafts and the next bill recorded after saving follow the same rule.
- The transfer form adds Swap accounts, which also swaps the amounts and the rate between two currencies.
- The keypad is more compact: its rows are 48 to 52 dp high depending on the window, the whole key area can be tapped, and labels shrink instead of being cut off with large text.
- In landscape windows lower than 480 dp, the bill and refund forms put the keypad beside the form.
- The bill form, AI draft cards and the refund form no longer report a missing rate while the amount is empty or 0.
- Fixed Valnook closing after a bill was saved, when you had left the app while recording it.

### Bill pictures
- The picture menu in the bill form, the keep-pictures option on AI draft cards and the matching AI setting now note that pictures take space and backup time, so add them only when needed.
- While backup encryption is on, pictures in OneDrive are encrypted. See Backup encryption.
- Fixed bill pictures not being uploaded, and pictures marked for deletion from OneDrive not being deleted, while automatic backup was on.

### AI bookkeeping
- Ask about bills is now called AI queries. It can also look up credit card billing cycles: each cycle's dates and its spending, refund and repayment totals. Balances, amounts owed and limits are not sent, and the AI notice lists the cycle data that is.
- Accounts are matched by main account and subaccount name, as well as currency and any card digits in the name. A bill lookup can cover several accounts at once or group bills by main account, and each bill in it names its account. Lookups show the main account with the subaccount. The AI notice says main account names are sent.
- Default time can be Current time or Fixed time. With Current time, a bill that names only a date takes the time the message was sent, and a retried message keeps its original time.
- The AI key can go into encrypted backups (see Backup encryption), and the API key note in AI settings says so.
- The AI uses CNH only when the text says CNH or offshore renminbi.
- AI requests now name only Valnook as the sender. Before, they carried Android's default User-Agent, with the Android version, device model and build.

### Quick bookkeeping
- While App lock is in effect, the New bill and AI bookkeeping shortcuts on the app icon still record bills, with the same limits as sharing while locked. The New bill page closes once the bill is saved, and both close on Back; neither appears in recent apps or brings up the rest of the app.

### Accounts and credit cards
- A credit card can share the limit of a card in any main account, including one in another currency. For a source in another currency, enter this card's limit or a ratio, how much of the source card's limit one unit of this card's currency uses, and the ratio is kept. Used and available credit are worked out in the source card's currency and converted for each card, rounding used credit up and available credit down. Previously only cards in the same main account and currency could share a limit.
- The limit source list includes every main account, the current one first, with other currencies behind Show other currencies at the top. The Accounts page, the main account page and card details mark shared cards and how other currencies convert.
- Deleting a source card or its main account gives each card that shared its limit a limit of its own: the full limit in the same currency, or converted at the ratio. The deletion notice says so, and the change appears in those accounts' history.
- Accounts can be put in a group when created or edited, on the phone and in web management. A new account goes to the end of its group, and an account moved to another group goes to the end of that group.
- Cash entries from investment trades are now named Buy, Sell or Dividend with the instrument, and their details show the instrument, with quantity, price and fee for buys and sells.
- Delete buttons now say Delete account or Delete subaccount, and deleting a subaccount asks Delete this subaccount?. Amounts in deletion, balance, deposit and trade previews use digit grouping.

### Deposits
- Term deposits can be deleted, open or settled, on the phone and in web management. The principal taken when the deposit was opened goes back to the subaccount, and the amount paid out at settlement is taken back. The deletion notice explains the balance change, and the deletion appears in the history.

### Exchange rates
- Added offshore renminbi (CNH) beside CNY, with automatic rates. Existing CNY balances and bills stay CNY; to use CNH, add a CNH subaccount and transfer to it.

### Wallet
- Credit card details show balance changes By cycle or By month, By cycle by default, with each cycle's totals above. Savings cards stay by month.
- Wallet cards open, return, turn over and move with spring motion. Pressing Back while a card returns sends it back from where it is, a released card keeps the speed of your finger, cards behind blur slightly and tilt back while moving, the stack fans out when pulled past the top and moves up together when pulled past the bottom, and a card dragged down slides under the next one. With animations turned off in Android, cards go straight to the end.
- The card back note now says card details can go into encrypted backups and that App lock is on the Encryption page.
- Loading cards ahead now follows the window width, including in split screen.
- Fixed card details freezing, with Back, the toolbar and touch not responding, after pressing Back with a card back showing and leaving the app at once.
- Fixed a new card order not being saved after cards had been added or deleted elsewhere.

### Interface
- Drop-down menus share one style. A field's menu matches its width, opens below it, ticks the current item and scrolls to it, and the field shows an outline and an upward arrow while the menu is open. Filter and action menus use the same card, white in the light theme, with delete items in red. Near the bottom of the screen, menus open upward with the same spacing.
- The Bills page filters and the Statistics tabs take the top bar's color while the page scrolls.
- Clarified wording in Chinese and English, including what a restore brings back and what Clear data keeps. English text now uses the singular for one item.
- Fixed a collapsed navigation bar folding again when opened right after a fast fling.
- Fixed dialogs sizing to the whole screen instead of the app's window in split screen.

### Backups and OneDrive
- Full backups now use data format 18, which adds the AI default time choice, the ratios of limits shared across currencies, and CNH. Backups created with 0.0.20 cannot be restored in earlier versions; backups from earlier versions can still be restored and gain CNH.
- Back up now hands the backup to Android's background work, so it keeps running after you leave the app. Only one backup runs at a time, and tapping again does not queue another.
- Tapping Back up now shows Connecting to OneDrive at once. The current step and a progress bar appear under the button, which stays unavailable while the backup runs and while Valnook is Checking pictures in OneDrive afterwards. Uploading, moving and fetching pictures show their progress as a count.
- When Microsoft Graph rejects a request as unauthorized, Valnook refreshes the sign-in for the same account once and tries again, instead of asking to reconnect at once.
- Saved backup files keep their .val_backup name; file managers no longer add .zip.
- The space check before backing up and restoring counts cache that Android can clear as free space, and asks Android to clear it when needed, instead of reporting too little space.
- When an unencrypted backup is restored while encryption is off and the OneDrive folder also holds encrypted ones, the restore preview notes that its pictures may be encrypted and need the passphrase or recovery key on the Encryption page before they can be fetched.
- About OneDrive backup describes access with and without encryption, and says card backs and the AI key are uploaded only with their switches on.
- Fixed a restore failing and rolling back when the device already had bills in subcategories.
- Fixed the restore confirmation code, which contains letters, opening a number keypad.
- Fixed a backup cut short because Android closed Valnook still showing as in progress, such as Preparing backup, until another backup ran. It now shows as Canceled.
- Fixed the clean-up of temporary files at start-up affecting a cloud backup that was running.
- Fixed Valnook staying signed in to Microsoft when OneDrive was disconnected with Fetch them first.
- Fixed Fetch them first disconnecting OneDrive even when the fetch was stopped or some pictures did not arrive. Valnook now stays connected and says how many are left.
- The reminder before more than 20 pictures are uploaded says that uploading goes on in the background and that the system may end it early.

### Export
- In Excel exports, a card sharing a limit across currencies shows the ratio with its source, such as 1 USD = 7.2 CNY. A limit that cannot be worked out is left empty instead of stopping the export.

### Web management
- Credit card details show this cycle's spending, the last statement's balance and what is left to pay. Cycles that cross a year show the year at both ends.
- Shared limits work across main accounts and currencies, as on the phone: every main account in the source list, a switch for other currencies, and this card's limit or a ratio. Credit card rows show the source, the ratio, how many cards share it and how currencies convert, and deleting a source lists the cards that get limits of their own.
- A new account's first subaccount can be a credit card, with the same settings as credit cards added later, including a shared limit.
- Amounts can be typed with thousands separators, such as 1,234.56. When the phone refuses to save, the form marks the field and the reason.
- Accounts can be put in a group when created or edited, and term deposits can be deleted.
- On the Bills page, the summary counts only the filtered bills. Expense or Income lists only its own categories, choosing a category sets the type, and with Transfer the category filter is unavailable and income, expense and balance show a dash. Expense also lists refunds and paybacks, and a hidden category stays in the filter while selected.
- Negative transfer fees show the minus sign, new limits in deletion previews use digit grouping, and English counts use the singular for one.

### Decryption tool
- Added valnook-decrypt, attached to each release as a zip. It runs offline on Windows, macOS and Linux with Java 11 or later, and comes with an English and a Chinese README. Its source is in tools/decrypt.
- backup turns an encrypted backup into an unencrypted one that Valnook can restore. It needs the passphrase or recovery key that was current when the backup was made; with --key-file and the current key file, today's passphrase or recovery key also opens older backups made with the same key. Card details and the AI key are left out unless --secure saves them in plain text, and existing files are overwritten only with --force.
- images decrypts the bill pictures in a Valnook_backup folder downloaded to the computer, using the folder's current passphrase or recovery key. It checks each picture's hash, reports missing and damaged pictures, and can be limited to one backup with --backup.
- info shows which key a backup or key file uses, without a passphrase.

### Other fixes
- Release builds are smaller.
- Updated the privacy policy for backup encryption, sensitive data in backups, App lock, the biometric permission, AI queries and billing cycle data.

## 0.0.19

### Bills
- Added bookkeeping. A new Bills page lists expenses, income and transfers by day with daily subtotals, and shows the month's expense, income and balance with a month switch. Bills can be filtered by type, category, account and whether they count in income and expense.
- Searching bill notes covers the month on screen by default, or a chosen month, a chosen year, or all bills.
- A + button above the navigation bar on every main page opens a new bill with Expense, Income and Transfer tabs. The amount keypad accepts sums such as 35+12.5×2.
- A bill records an optional discount (or the amount paid instead), a time that can be in the past or future, a note with suggestions from earlier bills in the same category, and whether it counts in income and expense.
- An expense or income can be kept on No account, which changes no balance. Each category remembers the account last used with it.
- The account picker lists favorites first, has a search and a sortable favorites list, and shows each account's balance or a credit card's available credit.
- A bill paid in another currency shows the amount taken from the account. The rate is suggested from that day's rate, and can be replaced for this bill only or worked out from the actual amount taken.
- Transfers move money between your own accounts, including across currencies, or to and from an outside account with an optional name. A fee can be added on the sending side. The transfer form shows the balance under each of your accounts.
- Bill details show the rate with its source, and, when neither the bill's currency nor the account's currency is the base currency, the amount in the base currency at that day's rate. A bill can be edited, recorded again, or deleted, which moves the balance back. Long-pressing a bill also records it again.
- Added 88 built-in categories in Chinese and English with Font Awesome Free icons. Categories can be added, renamed, recolored, hidden, sorted and deleted. Deleting a category moves its bills to another category or deletes them; bills deleted this way keep their effect on balances and stay in the account history as deleted bills. Expense Other › Uncategorized and income Other cannot be deleted.
- Expenses can be refunded, in parts and to any account, including in another currency. Refunds are listed under the original bill and can be undone.
- An expense can be marked To be paid back with the name of who pays. Settings > Reimbursements shows the total still owed and lets you record one or several paybacks at once, filter by payer, waive a payback, or mark it as owed again. A waived bill counts the part not paid back.
- Bills with a discount show it in the list.
- Deleting an account or subaccount keeps its bills. Transfers that lose one side become transfers with an outside account, and the deletion preview shows how many bills are kept.

### Bill pictures
- A bill can hold up to 4 pictures from Photos or the camera. Valnook uses the system camera and does not ask for the camera permission. Pictures are stored as compressed WebP files without location or other metadata.
- Bill details show the pictures, which open full screen with swipe and zoom. The bill list marks bills with pictures.
- When OneDrive backup is connected, pictures are backed up to a separate bill_images folder inside Valnook_backup, and only new pictures are uploaded. A folder of the same name that Valnook did not make is reported and left untouched; the data backup still runs.
- Added Settings > Bill pictures, which shows the space used, clears pictures already in OneDrive from this device automatically after 1, 3, 6 or 12 months, clears pictures by age (optionally also from OneDrive), and fetches all pictures back from OneDrive.
- A picture that is only in OneDrive shows a cloud mark and is fetched when opened.

### AI bookkeeping
- Added optional AI bookkeeping in Settings > AI. It is off by default. You connect an OpenAI-compatible service of your choice with your own API key; Valnook does not provide or relay an AI service. A Quick start walks through the settings using DeepSeek as an example and can fill in the example values.
- The API key is encrypted on the device and is not included in backups, exports or web management. Plain http addresses are allowed only for the AI connection and are marked as unencrypted.
- Checks test the connection, tool calls, pictures and deep thinking. AI features can be turned on after the connection and tool call checks pass, and turn off again if the connection changes. Before AI is turned on, a notice explains what is sent, what is kept and who charges for it.
- AI bookkeeping turns a sentence or a screenshot into bill drafts. Nothing is saved until you confirm a draft. Drafts can be confirmed together, changed in the bill form, discarded, or undone after saving, and a saved card follows later edits to its bill.
- Drafts follow discounts, refunds, shared costs, currencies written on receipts, and a rate or amount you state. A rate far from the reference rate is flagged for checking.
- The AI receives the subaccounts shown on the Accounts page (name, currency, type and whether it is a favorite, up to 100), the categories, and optionally the notes and categories of the last 20 bills. Balances and account numbers are not sent.
- Ask about bills lets the AI look up bill totals, bill lists and the shares of your assets by account, asset type and currency to answer questions, in up to three lookup steps. The lookups are shown under the answer, with a link to the matching statistics. Asset amounts are not sent.
- The chat page has a deep thinking switch per conversation, shows each round's token use, keeps earlier conversations, and points to drafts waiting in other conversations. Settings also cover default time, account and categories, your own rules, avatars and nicknames, casual chat, whether pictures are kept with bills by default, and the full prompt.
- Conversations are kept on this device for 30 days, and usage records (time and tokens of each request) for about 13 months. Neither is included in backups. AI features are not available in demo mode.

### Quick bookkeeping
- Added Settings > Quick bookkeeping. Open to a new bill (off by default) opens a new bill or the AI chat when the app is started from its icon and was not running in the background.
- Record from sharing (on by default) adds Valnook to the system share menu for text and up to 4 pictures. With AI bookkeeping on, the shared content is sent to the AI chat; otherwise it opens a new bill with the text as its note and the pictures attached.
- Long-pressing the app icon offers New bill and, while the AI chat can be used, AI bookkeeping. A pinned AI bookkeeping shortcut opens a new bill and says why when the AI chat is not available.
- These settings stay on this device and are not included in backups.

### Statistics
- Statistics now have Assets, Expense and Income tabs that follow a swipe.
- The Expense and Income tabs show the month's total, the change from the previous month, a category ring with a ranking, daily bars, and the discounts saved. Dragging across the bars shows each day, and View bills opens that day's bills.
- A category opens Category details with its subcategory shares and the month's bills, including those not counted and the net amount of refunded or paid-back bills.
- Bills are counted at the exchange rate of each bill's own day, falling back to the current rate. Bills without any rate are left out and marked. The Bills page totals use the same rules.
- The Assets tab adds Distribution by account, asset type and currency, with the share and amount of each part.

### Accounts and credit cards
- Credit card subaccounts can now be read By cycle or By month. By cycle shows this cycle's spending, refunds and repayments, and how much was owed at the last statement, paid since and left to pay.
- Added a setting for whether spending on the statement day goes on that day's statement. Changing a saved card's statement day notes that past cycles are split again by the new day.
- Available credit now counts overpayments: limit minus amount owed plus overpayment, across a shared limit. A card is over its limit only when this is negative.
- Changing a balance can count the change in income and expense. It is saved as an expense or income under Other › Uncategorized and appears on the Bills page.
- Hand-made balance adjustments can now be deleted from the entry details, which moves the balance back.
- Balance changes from bills show the bill's note or category, and open the bill.
- The Accounts, Deposits and Investments sections of an account page follow a swipe.

### Wallet
- A card's balance changes include its bills, which open the bill details, and credit cards show the billing cycle.
- Opening the wallet with many cards is smoother: card faces are decoded at card size and the first screen of cards is loaded ahead.
- The wallet card edit dialogs keep their buttons in view.

### Interface
- New installs show Bills, Accounts, Wallet, Investments and Settings on the navigation bar, with Statistics under Settings > More pages. On upgrade, Bills is added first; Statistics moves to More pages only if all five places were already in use.
- Regrouped Settings into More pages, Bookkeeping, Interface and Data. Hidden pages are now listed first as More pages.
- Saving the navigation bar settings now returns to Settings.
- Buttons, text fields, switches, dialogs and bottom sheets now share one style across the app.
- Clarified wording throughout the app in Chinese and English.

### Demo
- Demo data now includes bills from the last three months, covering transfers, other currencies, discounts, refunds, reimbursements and pictures.
- Demo dates now move onto today when demo mode opens.

### Backups and OneDrive
- Full backups now use data format 16, which adds bills, categories, bill picture references, AI settings and the statement-day setting. Backups created with 0.0.19 cannot be restored in earlier versions; backups from earlier versions can still be restored and receive the built-in categories.
- Local backups do not include bill pictures. After a restore, pictures come back from OneDrive or show as missing.
- Restoring does not download pictures. They show as in OneDrive and can be fetched one by one or all at once.
- Connecting OneDrive now first shows About OneDrive backup, which lists what is uploaded and what is not. Pictures are uploaded only after it has been read.
- The screen stays on while a backup or a picture transfer runs, and uploading or fetching more than 20 pictures first reminds you to keep Valnook open. Disconnecting warns when some pictures are only in OneDrive.

### Export
- Excel exports now include a Bills sheet with refunds, reimbursements and the number of pictures on each bill.

### Web management
- Redesigned web management with a new layout, quick search (Ctrl K), and an option to hide amounts.
- Added a read-only Bills page with month, type, category and account filters, note search, and details with refunds and paybacks. Pictures are not sent; the page shows how many a bill has.
- Statistics add Expense and Income tabs, and the distribution shows amounts beside the shares.
- Records separate bill entries, which link to their bill, from other cash entries. Hand-made balance adjustments can be deleted.
- Instruments now show a price trend.
- Subaccount settings include the statement-day setting.
- Redesigned the web management page in the app, with the pairing steps and the usage notes.
- Closing the browser page now returns the phone to waiting after about 10 seconds.
- Fixed End sometimes not responding after the browser page was closed, leaving web management shown as connected.

### Other fixes
- Fixed automatic exchange rates failing every time when the earliest record was more than a year old.
- Fixed the first letter of Realized P/L to date being clipped.
- Fixed the wallet's title and navigation bar flashing when going back from entry details to a card.
- Fixed a dark placeholder flashing when opening a card after the app had been in the background.
- Fixed entry details, entry editing, trade details, dividend records and the trade form showing "Valnook" in the top bar.
- Fixed bottom sheets and the account groups page stopping above the navigation bar. Dialogs, the web management lock screen and the empty wallet now fit short screens.
- Updated the privacy policy for bookkeeping, bill pictures and AI.

## 0.0.18

### Exchange rates
- Valnook now runs on Android 13 or later (previously Android 16).
- Added automatic exchange rates from Frankfurter in Settings > Exchange rates and during setup. It is off by default and shows what is sent and stored before it is turned on, with an option not to show this again.
- When automatic rates are on, rates update once a day on first opening the app, after changing the base currency, when turned on, or with Update now. A failed update is retried no sooner than 30 minutes later, and a notice at the top of the screen names the cause and the rates still in use.
- While automatic rates are on, the rates are read-only. Turning them off keeps the last retrieved rates for editing.
- Retrieved rates are kept as daily history on the device and included in full backups. Statistics value each past day at that day's rate and fall back to the current rate where no history exists. The automatic rate switch stays as set on each device and is not restored from backups.
- Currencies without an exchange rate are now left out of totals and marked as missing, in both automatic and manual modes, instead of being counted at 1:1.
- Base currency and exchange rates are now edited on one page, saved from the toolbar. Leaving the page with unsaved rates asks first.
- Currency names now follow the interface language.

### Accounts and cash
- Redesigned the account page. The header with the balance collapses while scrolling, a three-month net assets trend shows the value of any day you touch, and credit cards are listed above savings with their limit and billing details.
- Redesigned the account edit page as grouped settings rows.
- Sub-account pages collapse like the account page. Balance changes are grouped by day with the balance after each change and the time of each entry.
- A wallet card's sub-account page now uses the same layout, with the card's note shown under the balance.
- Ledger and trade times follow the system's 12- or 24-hour setting.

### Investments
- Each instrument now has one page covering every account. The page leads with the current price, its update date, and an Update price button, followed by the total value, unrealized profit, holdings by account, and the trade history by month with an account filter. Its price trend shows one price per day.
- Buy, sell, and dividend forms now include an account row that opens a list of the accounts that can take the trade.
- A new trade can also set its price as the instrument's current price.
- Added dividends. A dividend records the after-tax amount, can be added to a sub-account's cash, and counts toward realized profit without changing units or cost.
- Added a realized profit breakdown by instrument, opened from the Investments page.
- Added a built-in Uncategorized asset class. Deleting an asset class moves its instruments to Uncategorized.
- Instruments with trades can now be deleted after entering a confirmation code. The cash they moved is kept and labelled as belonging to a deleted instrument.
- All instruments and an account's holdings are now shown as single cards, with asset class filters and search.

### Deposits
- Redesigned the Deposits tab, the deposit form, and the deposit details.
- Fixed terms that start at the end of a month, such as 31 October to 30 April, not being recognised as six months.
- Changing a deposit's currency now clears a sub-account of the old currency and picks the new currency's only sub-account.

### Interface
- The bottom navigation now shows icons with names. It folds to the current page while a page scrolls down and opens again with a tap. Long names are kept whole.
- Redesigned the navigation settings page. Leaving it with unsaved changes asks first.
- Replaced the app's icons with Font Awesome Free icons.
- About now shows the version code beside the version name, the internal build, the full MIT License, and third-party notices.
- Setup now explains that a base currency is needed to finish, and that automatic rates can be turned on later.
- Wallet card back copy buttons now sit beside their text.
- Clarified wording throughout the app and web management in Chinese and English.
- Scrolling, the keyboard, and long lists are smoother, and statistics work only for the page on screen.

### Backups and OneDrive
- The OneDrive backup list is now kept on the device and shows when it was last refreshed. A backup removed elsewhere is reported and dropped from the list.
- Uploads whose check was interrupted are settled on the next backup, and copies left unverified for three days are moved to the OneDrive recycle bin.
- Fixed automatic backups stopping after an access or network error, and a scheduled backup being replaced when the app started.
- Local backups and Excel exports now report the file name as saved.
- Backups and exports no longer hold up editing while they are written.
- Full backups now use data format 10, which adds exchange rate history. Backups created with 0.0.18 cannot be restored in earlier versions; backups from earlier versions can still be restored.
- Removed the unused Google Drive code. Google Drive backup has been disabled since 0.0.17.

### Web management
- Added the Uncategorized class, cash moved by deleted instruments, and dividends, which are read-only.
- Pairing is more reliable and recovers after an interruption. Timeouts are reported, and record pages follow the filters that were applied.
- The live connection now opens with a one-time ticket instead of the session credential.

### Other fixes
- Fixed the cursor jumping when switching an amount between positive and negative.
- Fixed demo names staying in English after switching the language back to the system default.
- Fixed the last point of trend charts being cut in half.
- Fixed the open page and unsaved drafts being lost when Android closed the app in the background.
- Fixed the app keeping the time zone it started in after the device time zone changed.
- Fixed account photos replaced earlier being left on the device.
- Amounts in statistics and holdings are rounded and grouped like other amounts, and a value shown as zero has no sign or color.
- Updated the privacy policy for automatic exchange rates and current backup behavior.

## 0.0.17

- Added account groups. Main accounts can be sorted into named groups that fold and unfold with an animation on the Accounts page, with a total in each group header. A group manager creates, renames, reorders, and deletes groups and moves accounts between them.
- Added account groups to web management, and included them in full backups. Clear data removes them and leaves a fresh default group.
- Added a cardholder name of up to 26 characters to wallet card backs. Like the other card-back details, it is encrypted on the device and excluded from backups, exports, and web management.
- Added a card face library in Settings > Card faces. It keeps up to 50 named faces, including faces a card no longer uses, lets you save a face to a location you choose, and is included in full backups.
- Cards scrolled upward now stack under the toolbar. The navigation bar slides away when card details open and returns with the card, and card details glow with the card's edge colors as the card opens, flips, and collapses its header.
- Added an asset-type filter to All instruments in the app and in web management.
- Balance change lists now show a record's note in place of its source when a note exists.
- Backup times are shown in the device time zone with their UTC offset, and the latest cloud backup result shows why it failed.
- Made OneDrive backups faster by checking each upload with a single download and by listing the backup folder only once after a successful backup.
- Lined up instrument symbols on the left and names on the right when adding a holding in web management, with the currency shown beside the symbol.
- Redesigned the demo data around a typical personal ledger with ten years of history, available in Chinese and English. Demo text follows the app language.
- Full backups now use data format 9. Backups created with 0.0.17 cannot be restored in earlier versions; backups from earlier versions can still be restored.
- Fixed a crash on some devices when adjusting a card face right after choosing an image.
- Fixed the card-back editor so its color and save buttons clear the text focus and keyboard, and fixed the card editor's shared-subaccount notice not updating when the card list changed.
- Fixed gaps in net worth and investment value trends when trades were recorded before an instrument's first price. Changes are now measured from zero before history begins, and percentages are shown when the earlier value is zero or negative.
- Fixed holding costs so purchases are valued at the unrounded trade amount, avoiding average costs such as 69.29407 for a 69.294 purchase. Profit or loss smaller than one cent is no longer colored as a loss or shown as +0.00.
- Fixed web investment pages. Asset types now open a list where types can be viewed and renamed, choosing an instrument for a new holding no longer asks to discard changes, and accounts whose trades were all deleted no longer appear. Quantities, trade prices, and average costs show full precision, holdings with more than 100 trades show all of them, adding an instrument without an asset type explains that one is needed first, and statistics curves no longer jump from zero in the month history begins.
- Fixed the backup screen so local backup progress, results, restore previews, and errors appear above the OneDrive section. The cloud backup failure banner no longer covers the whole screen, and remaining "Drive" wording now refers to OneDrive.
- Fixed automatic backups being skipped, or retried indefinitely while waiting for a network, after data had changed since they were scheduled. A cancelled backup no longer leaves the status at Uploading.
- Fixed the on-screen keyboard covering input fields and buttons, such as the restore confirmation code and exchange-rate settings.
- Converted totals, including account totals, available cash, account details, and investment values, now use the same thousands separators as other amounts.
- Updated the OneDrive backup guide, replaced the Google Drive guide with a short notice that it is disabled, and updated the privacy policy.

## 0.0.16

- Added built-in wallet card backgrounds, geometric patterns, and customizable colors, with clearer horizontal scrolling in the artwork picker.
- Added subaccount balance sparklines and a daily balance chart covering the past three months. Historical values can be inspected by touch or drag.
- Refined charts with yellow lines in light mode, blue lines in dark mode, a touch guide with colored and gray segments, and a smooth reveal of both the curve and its filled area.
- Show zero before recorded history begins and extend current statistics into future dates with a horizontal dashed line, without treating future dates as recorded values.
- Added current-month available cash and investment value charts to the account and investment home screens, and moved the asset summary to Statistics.
- Updated statistics readouts with the selected value, daily or monthly change, and percentage where available.
- Redesigned balance editing with a larger amount field, the previous balance, the adjustment amount, and a separate note. Standardized account editing icons and grouped term-deposit actions.
- Added an account-specific closed-position entry and corrected empty investment layouts.
- Included built-in card designs in full backups while keeping private card-back data excluded. Updated demo data with 15 built-in card designs.
- Updated the English and Chinese documentation, screenshots, wallet animations, and privacy policy.

## 0.0.15

- Reorganized web account details into separate translucent subaccount cards, with properly wrapped notes and a single account editing entry point.
- Fixed subaccount name editing and separated existing subaccounts from the add-subaccount form. Newly created subaccounts appear at the end of the list.
- Set the LAN web management port to `8765`, with a clear error when the port is unavailable.
- Added softer transitions for web cards, charts, distribution bars, navigation, side panels, expandable sections, and notifications, with support for reduced motion.
- Reduced loading flicker, preserved existing content during refresh, and prevented outdated responses from replacing the active view.
- Made web side panels resizable by dragging their edge, with a shared width across panels during the page session.
- Made account editing return to the parent account panel after saving, cancelling, or closing. Deposit, holding, and trade panels now follow the same navigation hierarchy and preserve the parent scroll position.

## 0.0.14

- Added animated card flipping and editable card backs with a card number, expiry date, CVV1, CVV2, and configurable back and edge colors.
- Encrypted private card-back content locally using AES-GCM with keys managed by Android Keystore. This content is excluded from backups, exports, and web management, and is unavailable in demo mode.
- Added a privacy warning before editing and updated the privacy policy to explain local storage, backup exclusions, and the risks of storing card details.
- Added optional card-number spacing, support for up to 38 characters, and automatic two-line layout. Empty fields are hidden, and each CVV accepts up to four digits.
- Added copy actions with sensitive-clipboard handling and a confirmation that does not display the copied value.
- Protected private card screens from screenshots and cleared visible private content when the app moves to the background. Returning to the wallet flips the card to its front first.
- Preserved private content across normal restarts and card edits. Deleting a card or clearing all data removes its private content; a successful backup restore leaves restored card backs empty, while a failed restore preserves existing content.

## 0.0.13

- Added Wallet as a configurable navigation destination, with named cards, optional custom images, and optional links to existing savings or credit subaccounts.
- Added local image import with fixed-ratio cropping, zoom, and rotation. Added static JPEG, PNG, and WebP support for card images and account icons, including web account-icon uploads.
- Added a vertical card stack with animated selection and return, coordinated background-card movement, and a detail panel that slides up from below.
- Added drag sorting with haptic feedback, automatic order saving, and restoration of the wallet's browsing position during the app session.
- Added linked-account summaries and monthly funds activity, including credit limits and billing-date information. Cards reuse existing account data without duplicating balances or records.
- Added a collapsing card header while browsing activity and preserved the selected month when returning from record details.
- Included card images, account links, and ordering in full backups. Deleting a linked account keeps the card and removes its link; deleting a card leaves account data unchanged.
- Expanded demo data with approximately 15 sample cards.

## 0.0.12

- Added account display controls and the option to exclude selected savings subaccounts from available cash without changing total assets.
- Simplified balance editing and toolbar actions, and improved drag sorting stability.
- Added searchable investment-instrument selection and creation of a holding together with its first trade.
- Improved credit-account validation, including support for a zero credit limit.
- Added confirmed deletion of main accounts and subaccounts, with handling for linked cash records and shared credit limits.
- Added monthly record browsing and corrected month boundaries and historical statistics after account deletion.
- Updated backups, exports, web management, and demo data for the account changes.

## 0.0.11

- Added Microsoft Entra authentication support for release builds to enable Microsoft account sign-in for OneDrive backups.

## 0.0.10

- Added first-launch setup for privacy-policy acceptance, base currency, and optional exchange rates.
- Added language selection during setup and preserved entered values when switching languages.
- Added an About page with English and Chinese privacy policies and a link to the project repository.
- Refined glass inputs, dialogs, and navigation bars, including toolbar backgrounds that appear as content scrolls underneath.
- Added batch investment-price editing and collapsible investment-account groups in web management.

## 0.0.9

- Switched the cloud backup destination from Google Drive to the application's dedicated folder in OneDrive.
- Added Microsoft account sign-in for OneDrive backup and restore, while retaining automatic backup scheduling and backup retention controls.

## 0.0.8

- Introduced neutral glass styling, translucent asset summaries and navigation bars, and more compact secondary information.
- Added system, light, and dark theme settings, along with animated navigation capsules and smoother panel transitions.
- Added circular account icons using bundled Material Symbols or imported images, with image cropping and backup support.
- Standardized account names and icons across account and investment pages, with better handling of long names.
- Redesigned web management and fixed layout issues, failed saves, and duplicate icons.
- Kept the phone screen awake during web management and retained automatic disconnection after five minutes without user activity.
- Added the app logo to Android and web management.
- Fixed a flashing loading indicator when switching months in investment-value charts.

## 0.0.7

- Added credit subaccounts with independent or shared credit limits, outstanding debt, overpayments, available credit, and over-limit indicators.
- Added statement and payment dates with billing-calendar reminders.
- Included credit balances in net assets while excluding them from available cash and investment or deposit funding selections.
- Extended backups, exports, and web management to support credit accounts.
- Added account-detail tabs and persistent ordering for main accounts and subaccounts.
- Improved chart readouts and compact selection controls, and fixed press feedback extending beyond rounded component bounds.
- Expanded demo data with savings, credit, and brokerage examples.

## 0.0.6

- Added LAN web management for accounts, funds activity, investment instruments, holdings, trades, and term deposits, with read-only statistics.
- Added QR-code and pairing-code access, with one active browser management session and an app lock screen while that session is active.
- Added responsive web layouts with English and Chinese text and light and dark themes.
- Added record filtering and paginated browsing in web management.
- Improved chart layouts and adaptive axis scaling, and refined settings and cloud-backup controls.

## 0.0.5

- Added full local backup and restore, including archive validation before replacing existing data.
- Added Excel export with account summaries, assets, and records in English or Chinese.
- Added Google Drive backups with manual backup and restore, automatic scheduling, and retention of the latest five backups.
- Added cloud-account reconnection and disconnection controls, and paused automatic backups after a restore.

## 0.0.4

- Added daily and monthly charts for total assets, available cash, and investment value, plus the current month's asset change.
- Added configurable navigation order and visibility, with continued access to hidden pages.
- Added bilingual demo data with two years of financial history.
- Improved chart labels and selection behavior while scrolling.
- Corrected historical accounting and holding lifecycle calculations.

## 0.0.3

- Added independent cash subaccounts, including multiple subaccounts in the same currency.
- Linked trades and term deposits to specific cash subaccounts, with balance corrections when a link changes.
- Added negative cash balances and improved account and investment record views.
- Added English and Chinese interfaces, configurable gain/loss colors, and base-currency and exchange-rate settings.
- Added an isolated demo mode and confirmed data clearing, and fixed repeated activity recreation when switching languages.
- **Breaking change:** The new subaccount model resets financial data, base-currency settings, and exchange rates when upgrading from the previous database format.

## 0.0.2

- Added a shared investment-instrument library with common prices and asset types across accounts.
- Added consolidated asset, cash, and investment valuations using a base currency and manually configured exchange rates.
- Corrected moving-average cost calculations for partial sales, closed positions, and subsequent purchases, without rewriting previously realized gains.
- Improved linked cash adjustments when editing trades and term deposits, and clearly identified unavailable cost information.
- Added compact account layouts, floating navigation, and clearer holding and record details.

## 0.0.1

- Added account management with multicurrency cash balances and funds activity.
- Added investment instruments, holdings, buy and sell records, and realized and unrealized profit calculations.
- Added term-deposit creation and settlement with optional cash-account linkage.
- Added record details and editing for cash activity, trades, and term deposits, with corresponding balance updates.

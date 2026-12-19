<p align="center">
  <img src="docs/images/valnook.svg" width="96" height="96" alt="Valnook logo">
</p>

<h1 align="center">Valnook</h1>

<p align="center">An Android personal finance app that keeps your records on your phone.</p>

<p align="center">
  <a href="https://github.com/LuoIsHere/Valnook/releases"><img src="https://img.shields.io/github/v/release/LuoIsHere/Valnook" alt="Latest release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/Android-13%2B-3DDC84" alt="Android 13 or later">
  <a href="https://github.com/LuoIsHere/Valnook/actions/workflows/ci.yml"><img src="https://github.com/LuoIsHere/Valnook/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
</p>

<p align="center">English · <a href="docs/README_CN.md">简体中文</a></p>

Valnook tracks what you have, what you owe and where your money goes across bank accounts, credit cards, term deposits, investments and daily bills, in 55 currencies. There is no account to create and no server operated by the developer. Your records stay on the device; the app connects to the internet only when you turn on OneDrive backup, automatic exchange rates, automatic price updates or AI features, or when you check for updates.

## What it does

<table>
  <tr><th>AI bookkeeping</th><th>Investments</th><th>Wallet</th></tr>
  <tr>
    <td><img src="docs/images/ai-en.gif" width="240" alt="Sending a sentence in AI chat and confirming the draft bill"></td>
    <td><img src="docs/images/investments-en.gif" width="240" alt="Opening an instrument to see its price, holdings and trades"></td>
    <td><img src="docs/images/wallet-en.gif" width="240" alt="Opening a credit card in the wallet and stepping through billing cycles"></td>
  </tr>
</table>

**Bills**
- Record expenses, income and transfers across 88 built-in categories that you can rename, hide, reorder or add to.
- Add discounts, notes, up to 10 tags and up to 4 pictures per bill; bills do not have to belong to an account.
- Organize bills with tags: filter and search by tag on the Bills page, and create, rename, recolor, hide, merge or delete tags in Settings › Bill tags.
- Foreign-currency bills convert at that day's rate or one you enter for the bill. Transfers work across currencies and support fees.
- Refund an expense in full or in parts, or mark it as reimbursable and track what is still owed in Reimbursements. A payback can exceed the expense; the extra is excluded from totals and shown on the bill detail page.
- Quick entry: launch straight into the bill form, share text or pictures from another app, or use the app icon shortcuts.
- Bill from screen: a Quick Settings tile captures the current screen for bookkeeping without saving it to the gallery. In Settings › Quick entry you can also turn on Move original screenshot to bin (off by default) to move shared screenshots from `Screenshots` to the system bin after saving.

**AI bookkeeping** (optional, off by default)
- Bring your own AI service: connect any OpenAI-compatible API with your own API key. Valnook neither provides nor relays an AI service. The built-in quick guide walks through setting up DeepSeek.
- Type "taxi 32 yesterday", share a message or picture, or capture the current screen from Quick Settings, and the AI drafts a bill for you to confirm. Nothing is saved until you approve it, and saved bills can still be edited or undone. With auto-tagging enabled (off by default), drafts can also pick from your existing unhidden tags.
- AI queries: ask about spending or credit card billing cycles, such as "how much did I spend on food last month", including breakdowns by tag. Lookups run on your phone and show what data was checked.
- Optional account balances and credit limits (off by default, requires AI queries): ask about upcoming card repayments, available cash and balance changes.
- Requests go straight from your phone to the service you configure. Your API key is encrypted on the device; balances and credit limits stay off unless you opt in, and account numbers are never sent. See the [Privacy Policy](docs/PRIVACY_POLICY_EN.md#6-ai-features) for the exact list.

**Accounts and cash**
- Organize savings and credit subaccounts in multiple currencies under main accounts (such as a bank or broker). Group main accounts and fold away groups you do not need to see.
- The Accounts page shows a 3-month net worth trend, and cash movements group by day with the balance after each entry.
- Credit cards track limits, statement days and due days, and can share another card's limit even across main accounts and currencies (at a ratio you set).
- View credit cards by billing cycle: this cycle's spending, last statement balance and what is left to pay. The Bills page can filter a card by cycle too.

**Investments**
- Record buys, sells (with fees) and dividends, with average cost, realized and unrealized gains and holding values calculated automatically.
- Each instrument has a single summary page combining all accounts: current price, holdings per account, monthly trade history and a price trend (from the past month to all time).
- Group instruments by asset class and inspect realized gains per instrument.
- Prices can be entered by hand, or fetched with your own [Finnhub](https://finnhub.io) and [EODHD](https://eodhd.com) API keys in Settings › Automatic price updates: Finnhub updates US stock and ETF closing prices once you open the app after market close (no background requests), and EODHD fetches historical closes and other markets on demand. Possible missing trading days are listed in settings so you can backfill or dismiss them.

**Term deposits**
- Track principal, term and interest rate. Fund a deposit directly from a subaccount, settle it at maturity or delete it.

**Exchange rates**
- Totals convert to your chosen base currency. Enter rates manually or turn on automatic updates to fetch them from [Frankfurter](https://frankfurter.dev) the first time you open the app each day.
- History is valued at each day's rate. Currencies without a rate are excluded from totals and flagged instead of treated as 1:1.

**Statistics**
- Daily and monthly trends for net worth, available cash and investment value, plus asset distribution by account, asset class and currency.
- Monthly expense and income charts: category ring, daily bars and By tag statistics (with each tag's own monthly, yearly or all-time page). Tap a category or tag to inspect the bills behind it.

**Wallet**
- Browse cards in a stack with built-in artwork or your own images stored in the card face library.
- Link a card to a subaccount to see its balance and activity (by cycle for credit cards).
- Card back details (such as card number and CVV) are encrypted on the device and require fingerprint or screen lock verification to open.

**Web management**
- Scan a QR code or enter a six-digit pairing code to connect a browser on the same local network, manage accounts, records and investments, and inspect bills and statistics.
- On the Bills page and statistics you can view, filter and search by tag; creating and editing tags stays on the phone.

**Backup and export**
- Save local backup files, back up to OneDrive manually or on a schedule, and export Excel workbooks (the Bills sheet includes a Tags column). Every backup is read back and verified wherever the storage location allows it.
- Bill pictures back up to OneDrive and can be downloaded back when needed; uploaded pictures can be cleared from the phone manually or automatically.
- Optional backup encryption (Settings › Encryption, off by default): OneDrive backups, saved backup files and bill pictures in OneDrive are encrypted on the device and require your passphrase or recovery key on another device or reinstall. You can also opt in to Include card details, Include the AI API key and Include the price source API keys; these go only into encrypted backups. See [Backup Encryption](docs/ENCRYPTION.md).
- Every release ships `valnook-decrypt`, a command-line tool that decrypts backups and bill pictures offline on a computer with Java 11 or later. See [Opening backups without Valnook](docs/ENCRYPTION.md#opening-backups-without-valnook).

**App lock** (optional, off by default)
- Require fingerprint, face or screen lock verification when opening Valnook or returning after more than 30 seconds away. Sharing and app icon shortcuts still record bills while locked without showing balances, remaining credit or past conversations.

**Interface and updates**
- Simplified Chinese and English, light and dark themes (following the system by default), and a demo mode with sample data.
- Settings › Appearance adds liquid glass (on by default), background glow (off by default) and Classic look in Battery Saver (on by default); high contrast always uses the classic look. Choose Light, Standard or Strong presets, or fine-tune 15 material and motion parameters with a live preview in Advanced settings. Appearance settings are included in backups.
- After an update, a What's new dialog summarizes changes and privacy policy updates once. Settings › About lets you reopen it, check GitHub for updates manually or turn on daily automatic checks (off by default).

## Design principles

- **Local first.** Records stay on your device. There is no Valnook account and no Valnook server.
- **Networking is your choice.** OneDrive backup, automatic exchange rates, automatic price updates, AI features and automatic update checks stay off by default; manual update checks run only when tapped. Web management runs only on your local network.
- **Card details stay protected.** Card backs are encrypted with an Android Keystore key that unlocks only after verification. They never enter exports or web management, and join encrypted backups only when you opt in.
- **Your data stays portable.** Backup formats are documented ([database](docs/DATABASE.md), [encryption](docs/ENCRYPTION.md)), and accounts, deposits, investments and bills export to Excel.
- **No ads, no tracking.** Valnook includes no ad or analytics SDKs.

## Requirements

- Android 13 or later.

## Install

1. Download the latest APK from the [Releases page](https://github.com/LuoIsHere/Valnook/releases).
2. Open it on your phone. Allow your browser or file manager to install unknown apps if prompted.
3. Launch Valnook and follow the setup guide.

**Updating:** Install the new APK over the existing one; your records stay intact. Note that backups made by a newer version cannot be restored on older versions (v0.0.21 uses backup format 22).

## Quick start

1. Pick your language and accept the privacy policy.
2. Choose a base currency. Turn on automatic exchange rates now or later in Settings.
3. Tap **+** on Accounts to add a main account and its subaccounts with currencies and opening balances.
4. Tap **+** on main pages to add bills, cash movements, trades and term deposits. Configure chat or screenshot bookkeeping in Settings › AI.
5. Want to try it first? Turn on Settings › Demo mode to explore with temporary sample data.

## Before you start

- Exchange rates default to manual entry and come from Frankfurter when automatic updates are enabled. Prices can be entered manually or fetched through your own Finnhub and EODHD accounts; fetched prices are for reference only and are subject to each provider's terms and pricing. See [Automatic Exchange Rates](docs/PRIVACY_POLICY_EN.md#4-automatic-exchange-rates) and [Price Sources](docs/PRIVACY_POLICY_EN.md#5-price-sources) in the Privacy Policy.
- AI drafts can make mistakes; review every entry before saving. Messages, shares and screenshots you send go straight to your chosen AI service under its own terms and charges; Valnook charges nothing.
- Cloud backup supports OneDrive only. Google Drive backup is [disabled](docs/GOOGLE_DRIVE_BACKUP.md).
- Backups are encrypted only when backup encryption is turned on, and Excel exports are never encrypted. Keep these files safe. Local backups exclude bill pictures; pictures back up only to OneDrive.
- Encrypted backups require your passphrase or recovery key on another device or after reinstalling. Valnook stores neither and cannot reset them; if both are lost, those backups cannot be opened. Before enabling encryption, update every device using the same OneDrive folder, because older versions cannot open encrypted backups and may delete them.
- Card backs enter encrypted backups only with Include card details on (CVVs require Include CVVs). Restoring clears local card backs; after a restore, uninstall or device change, they can only be recovered from an encrypted backup that included them. Removing the screen lock makes local card backs unreadable; while encryption is on, they can be recovered from the local encrypted copy.
- App lock controls access to screens and does not encrypt the database.
- Web management uses unencrypted HTTP. Use it only on trusted networks and devices.
- Valnook is a tracking and calculation tool, not investment or financial advice. Double-check important figures yourself.

## Build from source

Requires Android Studio, JDK 17 or later and Android SDK Platform 37 (Android Studio's bundled JDK works).

```bash
./gradlew :app:assembleDebug
```

```bash
./gradlew quickCheck
```

`quickCheck` builds every module, runs JVM unit tests, Android lint, `detekt` and cross-platform code rules (`checkCodeRules`), compiles device tests and syntax-checks web management scripts with Node.js. CI runs the same task on pushes and pull requests to `main`.

The app is built with Kotlin, Jetpack Compose, Material 3, Room, Hilt and Navigation 3. Web management serves HTML, CSS and JavaScript from an embedded Ktor server. OneDrive sign-in is tied to the project's signing key, so builds signed with another key cannot sign in to OneDrive.

<details>
<summary>Modules</summary>

| Module | What it holds |
| --- | --- |
| `app` | Startup, navigation, dependency wiring and data session. |
| `core:domain` | Models, financial rules and repository interfaces (plain Kotlin/JVM). |
| `core:crypto` | Backup encryption: keys, passphrase rules and formats for encrypted backups, key files and pictures. |
| `core:data` | Storage, repositories and backup/restore. |
| `core:fx` | Automatic exchange rates from Frankfurter. |
| `core:quote` | EODHD and Finnhub clients and price updates. |
| `core:webadmin` | Local-network web management server and pairing. |
| `core:update` | GitHub Releases latest-version check client. |
| `core:designsystem` | Shared theme, liquid glass, icons and UI components. |
| `feature:*` | Accounts, cash, deposits, investments, price sources, bills, AI, wallet, statistics, settings, backup, encryption and web management screens. |
| `tools:decrypt` | `valnook-decrypt`, the offline command-line tool for opening encrypted backups and pictures. |

</details>

## Documentation

- [CHANGELOG.md](CHANGELOG.md): highlights for each release.
- [docs/CHANGELOG.md](docs/CHANGELOG.md): full changelog.
- [docs/DATABASE.md](docs/DATABASE.md): database schema and backup format.
- [docs/ENCRYPTION.md](docs/ENCRYPTION.md): backup encryption design and specification.
- [docs/ONEDRIVE_BACKUP.md](docs/ONEDRIVE_BACKUP.md): how OneDrive backup and image sync work.
- [docs/PRIVACY_POLICY_EN.md](docs/PRIVACY_POLICY_EN.md): privacy policy and disclaimer.

## License and acknowledgements

Valnook is released under the [MIT License](LICENSE). The license does not cover the Valnook name or logo: you are welcome to fork or modify the code, but please use your own name and logo and do not publish forks as the official app.

Third-party libraries and icon attributions are listed in [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES). Exchange rates come from [Frankfurter](https://frankfurter.dev), and price data comes through your own [EODHD](https://eodhd.com) and [Finnhub](https://finnhub.io) accounts.

Microsoft, OneDrive, Google Drive, DeepSeek, OpenAI, EODHD, Finnhub and GitHub are trademarks of their respective owners. Valnook is not affiliated with or endorsed by any of them.

## Contributing

Keeping track of your own money should not sit behind a paywall or require trusting software you cannot inspect. Valnook is still young and rough around the edges; if something feels awkward or breaks, please [open an issue](https://github.com/LuoIsHere/Valnook/issues).

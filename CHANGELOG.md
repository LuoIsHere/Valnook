# Changelog

## 0.0.21

- Added automatic price updates in Settings › Automatic price updates. Using your own API keys, Finnhub updates US stock and ETF closing prices after market close and EODHD fetches historical closes and other markets on demand. Instruments now require a symbol, and possible missing trading days are listed in settings.
- Added the Bill from screen Quick Settings tile to capture the current screen for bookkeeping without saving it to the gallery, and an option in Settings › Quick entry to move shared original screenshots from `Screenshots` to the system bin after saving.
- Added bill tags (up to 10 per bill, 200 total) with filtering and search on the Bills page, By tag statistics, Settings › Bill tags, optional AI auto-tagging, read-only web management filtering and a Tags column in Excel exports.
- Added optional AI access to account balances and credit limits (off by default) for repayment, available-cash and balance-change questions. Expanded the AI and price update notices with fee, API key and disclaimer details.
- Added Settings › Appearance with liquid glass (on by default), background glow (off by default), Classic look in Battery Saver and Light, Standard, Strong and Custom presets, plus 15 adjustable material and motion parameters with a live preview. Appearance settings are included in backups.
- Added a one-time What's new dialog after updates, plus Check for updates and optional daily automatic update checks (off by default) in Settings › About.
- Reimbursements can now exceed the original expense; the extra amount is excluded from totals and shown on the bill detail page.
- Full backups now use data format 22 (database schema 36) and cannot be restored in 0.0.20 or earlier versions.
- Fixed the Bills header showing Expense when filtered to Income, the currency picker showing no base currency when opening from Share or app icon shortcuts, the share form losing draft text on rotation or process recreation, and cloud and FX banners disappearing behind the app lock screen. See the [full changelog](docs/CHANGELOG.md#0021) for details.

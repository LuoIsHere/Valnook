# Valnook Database Structure

This document describes how Valnook stores data on the device. It covers database schema 36, used by Valnook 0.0.21.

The database is the app's internal storage, not a stable interface. Tables and columns can change in any version, and the app migrates existing data automatically when it is updated. The exported Room schema, [`36.json`](../core/data/schemas/dev.valnook.data.database.ValnookDatabase/36.json), is the authoritative definition; this document explains what the tables mean.

## Storage overview

- **Main database:** `valnook.db` in the app's private storage, an SQLite database managed by Room in write-ahead logging mode.
- **Demo data:** demo mode copies a bundled database into a separate temporary file and never touches `valnook.db`. The copy, and the demo bill pictures beside it, are removed when demo mode ends, or the next time it starts if the app was closed in it.
- **AI conversations:** `valnook_ai_chat.db`, a separate Room database (version 3) holding conversations, messages, draft cards, small copies of pictures sent, lookups the AI ran, and token usage. It belongs to the device: it is never included in backups, conversations are deleted 30 days after their last message, and usage records after about 13 months. Losing it loses nothing that was saved as a bill. Demo mode and tests use a temporary one.
- **Outside the database:**
  - Private card-back details (card number, cardholder name, expiry date, CVVs, and back and edge colors) are encrypted with AES-GCM using a key held in Android Keystore, and stored in the app's no-backup directory. The key works only within 60 seconds after the user verifies with a fingerprint (or another strong biometric) or the screen lock, and can exist only while a screen lock is set. Card backs saved by 0.0.19 or earlier stay under the previous key, which needs no verification, until a card back with saved details is next opened or any card back is saved; then all of them move to this key. The database only keeps a random link to each file in `local_wallet_identity`. While backup encryption is on, opening or saving a card back also writes encrypted copies of all card backs to the no-backup directory; only the backup passphrase or recovery key opens them. Copies brought by a restore stay there until they are brought back or cleared.
  - Bill pictures are WebP files in `files/bill_images/`, each named by the SHA-256 of its bytes, so bills with the same picture share one file. `bill_attachments` records which bill holds which picture; `bill_image_files` records what this device knows about each file.
  - The AI service's API key is encrypted with AES-GCM under its own Keystore key, which needs no verification, and stored in the no-backup directory.
  - The price source API keys (EODHD and Finnhub) are encrypted with AES-GCM under their own Keystore key (`quote_private`), which needs no verification, and stored in the no-backup directory.
  - While backup encryption is on, the backup key is kept in the no-backup directory, encrypted under a Keystore key that needs no verification, together with the key file as this device last read or wrote it. After encryption is turned off, the picture keys are kept the same way until the pictures in OneDrive are unencrypted again. See [Backup Encryption](ENCRYPTION.md#on-the-device).
  - The first-launch setup state, the App lock switch and the backup encryption state (whether it is on, the key ID and the switches for sensitive data in backups) are kept in Android shared preferences, together with the automatic clean-up period for bill pictures, the Quick bookkeeping start page, the result of the last AI service check (with the address, model and parameters it was made for), the progress of moving pictures in OneDrive, and which notices were read. Appearance settings (`appearance`: theme, liquid glass, page glow, classic look in Battery Saver, strength preset and 15 custom values) are stored separately and included in full backups from backup data version 21. Update-check state (`app_updates`: last seen release notes version, automatic update-check switch, last check day and last announced version) is kept locally, excluded from backups, and kept across Clear data.
  - The chat avatars of the user and the AI are WebP files in `files/ai_avatars/`. They are never sent or backed up, and Clear data deletes them.
  - Microsoft sign-in tokens are kept by Microsoft's sign-in library (MSAL) in its own cache.
  - Web management sessions exist only in memory.
- **Protection:** the database itself is not encrypted. It relies on Android's app isolation and device security, and Android system backup and device transfer are turned off for it. Backup encryption covers backups, not the data on the device. See the [Privacy Policy](PRIVACY_POLICY_EN.md) and [Backup Encryption](ENCRYPTION.md).

## Conventions

| Pattern | Meaning |
| --- | --- |
| `*_minor` | Money as a whole number of the currency's smallest unit. The number of decimals comes from `currencies.fraction_digits` (2 for `CNY`, 0 for `JPY`). |
| `*_e8`, `*_e5` | Fixed-point numbers multiplied by 10^8 or 10^5: quantities and trade prices use `_e8`, current and historical prices use `_e5`, deposit rates use `annual_rate_percent_e8`, and the ratio of a shared credit limit uses `limit_ratio_e8`. |
| Decimal strings | Some exact values are stored as text, such as exchange rates, remaining costs, and statistics values. |
| `*_ms`, `*_utc_ms` | Milliseconds since the Unix epoch, in UTC. |
| `*_epoch_day` | A local calendar date as days since 1970-01-01. |
| `revision` | Optimistic concurrency. A change must name the revision it read; a stale revision is rejected. |
| `is_deleted` | Soft delete. The row stays so that history remains consistent. |
| `operation_id` | The receipt of the write that created the row; see `operations`. |
| Booleans | Stored as `INTEGER` 0 or 1. |
| Single-row tables | `app_settings`, `statistics_state`, `audit_metadata`, `local_maintenance_state`, `cloud_backup_state`, and `fx_local_state` have one row with `id` 1. `app_settings` has none until a setting is first saved, and `statistics_state` none after Clear data until statistics are next read. |

## Relationships

The diagram shows the main links. Every money and instrument table also holds a currency code, most as a foreign key to `currencies`, and most rows that come from a write also refer to `operations`; these links are left out for readability.

```mermaid
erDiagram
    account_groups ||--o{ savings_accounts : groups
    savings_accounts ||--o{ cash_accounts : holds
    savings_accounts ||--o{ term_deposits : holds
    savings_accounts ||--o{ investments : holds
    cash_accounts ||--o| credit_account_profiles : "credit settings"
    cash_accounts ||--o{ cash_entries : "history"
    cash_accounts ||--o{ cash_movements : "applied changes"
    asset_types ||--o{ instruments : classifies
    instruments ||--o{ investments : "held as"
    instruments ||--o{ instrument_price_history : prices
    instruments ||--o| instrument_quote_links : "price codes"
    investments ||--o{ investment_trades : trades
    cash_accounts |o--o{ investment_trades : "pays or receives"
    cash_accounts |o--o{ wallet_cards : "linked card"
    cash_accounts |o--o{ bill_entries : "moves"
    bill_categories ||--o{ bill_categories : subcategories
    bill_categories |o--o{ bill_entries : classifies
    bill_entries ||--o{ bill_entries : "refunds and reimbursements"
    bill_entries ||--o{ bill_attachments : pictures
    bill_entries ||--o{ bill_tag_links : tagged
    bill_tags ||--o{ bill_tag_links : "used by"
    wallet_card_images |o--o{ wallet_cards : "face"
    wallet_cards ||--o| local_wallet_identity : "private link"
    audit_events ||--o{ audit_event_accounts : touches
```

Delete rules:

- Most foreign keys use `RESTRICT`, so a row cannot be deleted while other rows still point to it. The app deletes dependent rows first, inside one transaction.
- `wallet_cards.bound_cash_account_id` uses `SET NULL`: deleting a subaccount keeps the card and marks its link as lost.
- `local_wallet_identity` and `audit_event_accounts` use `CASCADE`: they disappear with their card or event.
- `savings_accounts.group_id` is not a declared foreign key. Accounts whose group is missing sort with the default group.

## Tables

Types are SQLite type affinities. "Null" marks columns that may be empty. "PK" marks the primary key.

### Accounts

#### `account_groups`

Named groups of main accounts on the Accounts page. Row `1` is the default group; it has an empty name and is labelled in the app language.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Group ID. `1` is the default group. |
| `name` | TEXT |  | Group name. Empty for the default group. |
| `display_order` | INTEGER |  | Position of the group on the Accounts page. |
| `collapsed` | INTEGER |  | Boolean. Whether the group is folded. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |

#### `savings_accounts`

Main accounts, such as a bank or a broker. Each holds subaccounts, term deposits and holdings.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Account ID. |
| `name` | TEXT |  | Account name. |
| `note` | TEXT |  | Free-text note. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `display_order` | INTEGER |  | Global order of accounts: group order first, then position inside the group. |
| `icon_type` | TEXT |  | `SYMBOL` for a built-in icon, `IMAGE` for an imported picture. |
| `icon_value` | TEXT |  | Built-in icon name, or the ID of a row in `account_icon_images`. |
| `show_deposit_summary` | INTEGER |  | Boolean. Show the term-deposit summary on the account. |
| `show_investment_summary` | INTEGER |  | Boolean. Show the investment summary on the account. |
| `group_id` | INTEGER |  | The account's group (`account_groups.id`). Not a declared foreign key; accounts whose group is missing sort with the default group. |

#### `account_icon_images`

Imported account icon pictures, stored once and shared by content. A picture is removed as soon as no account shows it.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | TEXT |  | SHA-256 of the image bytes. |
| `data` | BLOB |  | Cropped, re-encoded image. |

#### `cash_accounts`

Subaccounts: one balance in one currency inside a main account. Savings and credit subaccounts share this table; credit ones also have a row in `credit_account_profiles`.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `savings_account_id` | INTEGER |  | Main account (`savings_accounts.id`). |
| `currency_code` | TEXT |  | Currency of the balance. |
| `balance_minor` | INTEGER |  | Current balance in minor units. Negative values are allowed, for example on credit cards. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `id` (PK) | INTEGER |  | Subaccount ID. |
| `name` | TEXT |  | Subaccount name. |
| `note` | TEXT |  | Free-text note. |
| `currency_locked` | INTEGER |  | Boolean. The currency can no longer be changed. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `display_order` | INTEGER |  | Position inside the main account. |
| `include_in_available_cash` | INTEGER |  | Boolean. Count this balance in available cash. Total assets always include it. Credit subaccounts are never counted in available cash. |
| `show_on_accounts_page` | INTEGER |  | Boolean. Show the subaccount on the Accounts page. |
| `is_favorite` | INTEGER |  | Boolean. Pinned at the top of the account picker in the bill form. |
| `favorite_order` | INTEGER |  | Position among pinned subaccounts. |

Keys: `savings_account_id` → `savings_accounts` (on delete: RESTRICT). `currency_code` → `currencies` (on delete: RESTRICT).

#### `credit_account_profiles`

Credit-card settings for credit subaccounts.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `account_id` (PK) | INTEGER |  | The credit subaccount (`cash_accounts.id`). |
| `credit_limit_minor` | INTEGER | yes | Own credit limit in minor units. Empty when the limit is shared from another card. |
| `statement_day` | INTEGER |  | Day of the month the statement is issued. |
| `due_rule_type` | TEXT |  | `FIXED_DAY_OF_MONTH` or `AFTER_STATEMENT_DAYS`. |
| `due_rule_value` | INTEGER |  | The due day of the month, or the number of days after the statement. |
| `limit_source_account_id` | INTEGER | yes | Subaccount whose limit this card shares, if any. |
| `statement_day_included` | INTEGER |  | Boolean. Spending on the statement day itself goes on that day's statement; otherwise it goes on the next one. Changing it also regroups past cycles. |
| `limit_ratio_e8` | INTEGER | yes | For a card sharing the limit of a card in another currency: how many units of the source card's currency one unit of this card's currency uses, times 10^8. Empty for a card with its own limit or sharing in the same currency. |

Keys: `account_id` → `cash_accounts` (on delete: RESTRICT). `limit_source_account_id` → `cash_accounts` (on delete: RESTRICT).

### Term deposits

#### `term_deposits`

Term deposits held in a main account.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Deposit ID. |
| `savings_account_id` | INTEGER |  | Main account. |
| `currency_code` | TEXT |  | Deposit currency. |
| `principal_minor` | INTEGER |  | Principal in minor units. |
| `annual_rate_percent_e8` | INTEGER |  | Annual rate in percent, times 10^8 (3% is `300000000`). |
| `start_epoch_day` | INTEGER |  | Start date (local date as epoch day). |
| `end_epoch_day` | INTEGER |  | Maturity date (local date as epoch day). |
| `interest_rule` | TEXT |  | Interest convention. Currently `ACT_365F_SIMPLE`: simple interest on actual days over a fixed 365-day year. |
| `calculation_version` | INTEGER |  | Version of the interest calculation that produced `expected_interest_minor`. |
| `rounding_mode` | TEXT |  | Rounding used for interest, such as `HALF_UP`. |
| `expected_interest_minor` | INTEGER |  | Interest at maturity in minor units. |
| `status` | TEXT |  | `OPEN` or `CLOSED`. |
| `open_cash_linked` | INTEGER |  | Boolean. Opening the deposit took the principal from a subaccount. |
| `close_cash_linked` | INTEGER | yes | Boolean. Closing paid principal and interest into a subaccount. Empty while open. |
| `open_cash_account_id` | INTEGER | yes | Subaccount debited on opening, if linked. |
| `close_cash_account_id` | INTEGER | yes | Subaccount credited on closing, if linked. |
| `open_operation_id` | TEXT |  | Receipt of the opening operation. |
| `close_operation_id` | TEXT | yes | Receipt of the closing operation. |
| `closed_at_ms` | INTEGER | yes | When the deposit was closed (UTC ms). |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |

Keys: Unique: (`open_operation_id`). Unique: (`close_operation_id`). `savings_account_id` → `savings_accounts` (on delete: RESTRICT). `currency_code` → `currencies` (on delete: RESTRICT). `open_operation_id` → `operations` (on delete: RESTRICT). `close_operation_id` → `operations` (on delete: RESTRICT). `open_cash_account_id` → `cash_accounts` (on delete: RESTRICT). `close_cash_account_id` → `cash_accounts` (on delete: RESTRICT).

### Investments

#### `asset_types`

Asset types, such as stocks or funds, used to group instruments. One row is the built-in Uncategorized type: its `normalized_name` is `~default` and its stored `name` is `未分类`, shown in the app language. It cannot be renamed or deleted, and the app adds it when it is missing. Deleting another type moves its instruments to Uncategorized.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Type ID. |
| `name` | TEXT |  | Type name. |
| `normalized_name` | TEXT |  | Lower-cased name; unique, so two types cannot differ only by case. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |

Keys: Unique: (`normalized_name`).

#### `instruments`

Investment instruments and their current price.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Instrument ID. |
| `asset_type_id` | INTEGER |  | Asset type. |
| `name` | TEXT |  | Instrument name. |
| `symbol` | TEXT |  | Ticker or code. Required when an instrument is saved; empty only for one from an earlier version. Two instruments may share a symbol and currency: the app warns before saving but does not refuse. |
| `currency_code` | TEXT |  | Trading currency. |
| `current_price_e5` | INTEGER |  | Current price times 10^5. |
| `currency_locked` | INTEGER |  | Boolean. Set once the instrument is added to an account; the currency can no longer change. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `symbol_locked` | INTEGER |  | Boolean. Set after the first trade; the symbol can no longer change, except that an empty one can be filled in once. |
| `price_updated_at_ms` | INTEGER |  | The time the current price applies from: when it was entered, or the time of the trade it came from (UTC ms). |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |

Keys: `asset_type_id` → `asset_types` (on delete: RESTRICT). `currency_code` → `currencies` (on delete: RESTRICT).

#### `investments`

Holdings: one instrument in one main account. Quantities and costs are rebuilt from the trades.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Holding ID. |
| `savings_account_id` | INTEGER |  | Main account. |
| `instrument_id` | INTEGER |  | Instrument. |
| `opening_quantity_e8` | INTEGER |  | Legacy opening quantity. Unused since schema 8, which turned opening balances into trades. |
| `holding_quantity_e8` | INTEGER |  | Quantity held now, times 10^8. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `opening_cost_price_e8` | INTEGER | yes | Legacy opening cost price. Unused since schema 8. |
| `opening_at_ms` | INTEGER |  | Legacy opening time. Unused since schema 8. |
| `remaining_cost` | TEXT | yes | Cost of the quantity held, as a decimal string in the instrument currency. |
| `realized_profit` | TEXT | yes | Realized profit or loss so far, including dividends, as a decimal string. |
| `chronology_valid` | INTEGER |  | Boolean. False when the trades cannot be replayed in date order, for example a sale before the purchase. |
| `algorithm_version` | INTEGER |  | Version of the cost rule used for `remaining_cost` and `realized_profit`. |
| `position_state` | TEXT |  | `PENDING` (no trades yet), `HOLDING`, or `CLOSED` (traded, nothing held). |
| `last_activity_at_ms` | INTEGER |  | Time of the latest trade, used for ordering (UTC ms). |

Keys: Unique: (`savings_account_id`, `instrument_id`). `savings_account_id` → `savings_accounts` (on delete: RESTRICT). `instrument_id` → `instruments` (on delete: RESTRICT).

#### `investment_trades`

Buys, sells and dividends of a holding. A dividend moves no units: its `quantity_e8`, `execution_price_e8` and `fee_minor` are 0, and `amount_minor` is the amount received after tax.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Trade ID. |
| `investment_id` | INTEGER |  | Holding. |
| `operation_id` | TEXT |  | Receipt of the operation that created the trade. |
| `direction` | TEXT |  | `BUY`, `SELL` or `DIVIDEND`. |
| `quantity_e8` | INTEGER |  | Quantity times 10^8. |
| `execution_price_e8` | INTEGER |  | Execution price times 10^8. |
| `amount_minor` | INTEGER |  | Trade amount, quantity times price rounded to the currency, in minor units. Excludes the fee. |
| `currency_code` | TEXT |  | Trade currency (the instrument currency). |
| `cash_linked` | INTEGER |  | Boolean. The trade moved money in a subaccount. |
| `cash_account_id` | INTEGER | yes | Subaccount charged or credited, if linked. |
| `occurred_at_ms` | INTEGER |  | Trade time (UTC ms). |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `is_deleted` | INTEGER |  | Boolean. Soft delete: the row is kept for history but no longer counts. |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `fee_minor` | INTEGER |  | Fee in minor units. A buy costs amount plus fee; a sale returns amount minus fee. |

Keys: Unique: (`operation_id`). `investment_id` → `investments` (on delete: RESTRICT). `operation_id` → `operations` (on delete: RESTRICT). `currency_code` → `currencies` (on delete: RESTRICT). `cash_account_id` → `cash_accounts` (on delete: RESTRICT).

#### `instrument_price_history`

Prices of an instrument over time: one whenever the current price is set by hand or from a trade, and one for each close a price service gives, dated the start of that trading day in the device's time zone. An instrument has at most one close a trading day.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Price ID. |
| `instrument_id` | INTEGER |  | Instrument. |
| `price_e5` | INTEGER |  | Price times 10^5. |
| `currency_code` | TEXT |  | Currency. |
| `effective_at_ms` | INTEGER |  | When the price applies from (UTC ms). |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `is_deleted` | INTEGER |  | Boolean. Soft delete: the row is kept for history but no longer counts. |
| `source` | TEXT |  | `MANUAL` (typed), `TRADE` (a trade's price set as the current price), `EODHD` or `FINNHUB` (a close from that service). Rows from before schema 34 read as `MANUAL`. |
| `close_day` | INTEGER | yes | The trading day of a close from a price service, as epoch day. Empty for other prices. `effective_at_ms` follows it when the device changes its time zone. |

Keys: `instrument_id` → `instruments` (on delete: RESTRICT). `currency_code` → `currencies` (on delete: RESTRICT).

#### `instrument_quote_links`

An instrument's codes at the price services. An instrument without a row has no link. At least one code is set, and `auto_update` needs a Finnhub code. The API keys are not stored here; see Storage overview.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `instrument_id` (PK) | INTEGER |  | Instrument. |
| `eodhd_symbol` | TEXT | yes | Code at EODHD, such as `SPY.US` or `600519.SHG`. Empty when the instrument has no EODHD code. |
| `finnhub_symbol` | TEXT | yes | Code at Finnhub, such as `SPY`. Empty when the instrument has no Finnhub code. |
| `eodhd_currency` | TEXT | yes | The currency EODHD prices that code in, which must be the instrument's. Empty when unknown, as for codes chosen before schema 35. |
| `auto_update` | INTEGER |  | Boolean. The instrument's own daily update switch. While `quote_local_state.auto_enabled` is on too, Finnhub updates the price every trading day and it cannot be set by hand. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |

Keys: `instrument_id` → `instruments` (on delete: RESTRICT).

### Balance history and operation receipts

#### `operations`

Receipts of write operations. Each write carries a random operation ID; repeating it with the same request returns the first result instead of applying it twice.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `operation_id` (PK) | TEXT |  | Operation ID chosen by the caller. |
| `kind` | TEXT |  | Operation kind, such as `CASH_SET`, `TRADE_EDIT` or `TERM_OPEN`. |
| `request_fingerprint` | TEXT |  | Digest of the request. Reusing an ID with a different request is rejected. |
| `result_kind` | TEXT | yes | Kind of record the operation produced. |
| `result_id` | INTEGER | yes | ID of that record. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |

#### `cash_movements`

Balance changes as they were applied, with the balance before and after. Together with `cash_entries` it explains every balance.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Movement ID. |
| `operation_id` | TEXT |  | Receipt of the operation. |
| `savings_account_id` | INTEGER |  | Main account. |
| `currency_code` | TEXT |  | Currency. |
| `cash_account_id` | INTEGER |  | Subaccount. |
| `reason` | TEXT |  | What caused the change, such as `CASH_SET`, `BUY`, `SELL`, `DIVIDEND`, `TERM_OPEN` or `TERM_CLOSE`. |
| `delta_minor` | INTEGER |  | Change in minor units. |
| `balance_before_minor` | INTEGER |  | Balance before. |
| `balance_after_minor` | INTEGER |  | Balance after. |
| `created_at_ms` | INTEGER |  | When the change was applied (UTC ms). |

Keys: Unique: (`operation_id`, `cash_account_id`). `operation_id` → `operations` (on delete: RESTRICT). `cash_account_id` → `cash_accounts` (on delete: RESTRICT).

#### `cash_entries`

The records shown in a subaccount's history, dated by when they happened. Each points to its source.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Record ID. |
| `original_operation_id` | TEXT |  | Receipt of the operation that created the record. |
| `savings_account_id` | INTEGER |  | Main account. |
| `currency_code` | TEXT |  | Currency. |
| `cash_account_id` | INTEGER |  | Subaccount. |
| `source_kind` | TEXT |  | `CASH_SET` (balance adjustment), `TRADE`, `DIVIDEND`, `TERM_OPEN`, `TERM_CLOSE`, `BILL` (a bill's own side) or `BILL_TRANSFER_IN` (the receiving side of a transfer). `TRADE_REMOVED` and `DIVIDEND_REMOVED` mark cash moved by an instrument that was later deleted, and `BILL_REMOVED` the cash of bills deleted together with their category, whose balances were kept. |
| `source_id` | INTEGER | yes | ID of the trade, dividend, deposit or bill behind the record. Empty for balance adjustments, and once that record is gone: a deleted instrument or deposit, or bills deleted with their category. |
| `delta_minor` | INTEGER |  | Change in minor units. |
| `occurred_at_ms` | INTEGER |  | When it happened (UTC ms). |
| `note` | TEXT |  | Note. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `is_deleted` | INTEGER |  | Boolean. Soft delete: the row is kept for history but no longer counts. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |

Keys: Unique: (`original_operation_id`, `cash_account_id`). Unique: (`source_kind`, `source_id`). `cash_account_id` → `cash_accounts` (on delete: RESTRICT). `original_operation_id` → `operations` (on delete: RESTRICT).

### Bills

#### `bill_categories`

Expense and income categories for bills, two levels deep. Presets keep a built-in key, and their name follows the app language until renamed.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Category ID. |
| `kind` | TEXT |  | `EXPENSE` or `INCOME`. |
| `parent_id` | INTEGER | yes | Parent category for a subcategory; empty for a top-level category. |
| `builtin_key` | TEXT | yes | Key of a preset category; empty for categories the user added. |
| `custom_name` | TEXT | yes | Name set by the user. Empty while a preset keeps its translated name. |
| `icon_key` | TEXT |  | Icon, named after its Font Awesome icon. |
| `color_key` | TEXT |  | Color from the app's category palette. |
| `sort_order` | INTEGER |  | Position among its siblings. |
| `hidden` | INTEGER |  | Boolean. Hidden from the bill form; existing bills keep it. |
| `last_cash_account_id` | INTEGER | yes | Subaccount last used with this category, offered first next time. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |

Keys: Unique: (`builtin_key`). `parent_id` → `bill_categories` (on delete: RESTRICT). `last_cash_account_id` → `cash_accounts` (on delete: RESTRICT).

#### `bill_entries`

Bills: expenses, income, transfers, and refunds and reimbursements of expenses. A bill that moves money has rows in `cash_entries` with `source_kind` `BILL` (and `BILL_TRANSFER_IN` for a transfer's receiving side) and `source_id` set to the bill ID.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Bill ID. |
| `operation_id` | TEXT |  | Receipt of the write that created the bill. |
| `type` | TEXT |  | `EXPENSE`, `INCOME`, `TRANSFER`, `REFUND` or `REIMBURSEMENT`. |
| `occurred_at_ms` | INTEGER |  | When the bill happened (UTC ms). |
| `amount_minor` | INTEGER |  | Amount in `currency_code`, before any discount. For a transfer, the amount sent, without the fee, or the amount received for a transfer from outside. |
| `currency_code` | TEXT |  | Currency the bill was paid in. |
| `discount_minor` | INTEGER |  | Discount in `currency_code`. The amount paid is `amount_minor` minus this. |
| `cash_account_id` | INTEGER | yes | Subaccount the money moved in. Empty for an expense or income kept on no account, for a transfer from outside, and after the subaccount was deleted. |
| `account_currency_code` | TEXT |  | Currency of that subaccount, or of the bill when there is none. |
| `account_amount_minor` | INTEGER |  | How much the subaccount moved, in its own currency. For a transfer, the same as `amount_minor`, without the fee. For a bill on no account, the amount paid. |
| `rate` | TEXT |  | Decimal text: units of the account currency per unit of the bill currency; for a transfer, units of the receiving currency per unit of the source currency. |
| `rate_source` | TEXT |  | Where the rate came from: `SAME` (same currency), `AUTO` (the app's rate), `MANUAL` (the app's rate in manual mode), `ONE_TIME` (entered for this bill) or `DERIVED` (worked out from the amount the account moved). |
| `transfer_kind` | TEXT | yes | For transfers: `INTERNAL`, `TO_EXTERNAL` or `FROM_EXTERNAL`. |
| `to_cash_account_id` | INTEGER | yes | Receiving subaccount of a transfer. |
| `to_currency_code` | TEXT | yes | Currency of the receiving subaccount. |
| `to_amount_minor` | INTEGER | yes | Amount the receiving subaccount gained. |
| `fee_minor` | INTEGER |  | Transfer fee taken from the source subaccount, in its currency. It can be negative, such as a discount on a repayment, but the amount plus the fee stays above 0. Always 0 for other bills and for transfers from outside. |
| `counterparty` | TEXT |  | The outside party of a transfer to or from outside (the account's name if that side was a deleted subaccount), or who is to pay back a reimbursable expense. Empty for other bills. |
| `category_id` | INTEGER | yes | Category (`bill_categories.id`). Refunds and reimbursements carry their expense's category. |
| `sub_category_id` | INTEGER | yes | Subcategory, if any. |
| `count_in_stats` | INTEGER |  | Boolean. Counted in income and expense statistics. |
| `reimbursable` | INTEGER |  | Boolean. An expense someone is to pay back. |
| `reimburse_state` | TEXT |  | `NONE`, `PENDING`, `PARTIAL`, `DONE` or `WAIVED` (paying back was given up; what was not paid back then counts as the user's own spending). |
| `parent_id` | INTEGER | yes | For a refund or reimbursement, the expense it belongs to. |
| `batch_id` | TEXT | yes | Groups reimbursements recorded together in one step. |
| `note` | TEXT |  | Free-text note. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `is_deleted` | INTEGER |  | Boolean. Soft delete. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `account_deleted` | INTEGER |  | Boolean. `cash_account_id` was emptied because the subaccount was deleted, as opposed to a bill kept on no account. |

Keys: Unique: (`operation_id`). `operation_id` → `operations` (on delete: RESTRICT). `currency_code` → `currencies` (on delete: RESTRICT). `account_currency_code` → `currencies` (on delete: RESTRICT). `to_currency_code` → `currencies` (on delete: RESTRICT). `cash_account_id` → `cash_accounts` (on delete: RESTRICT). `to_cash_account_id` → `cash_accounts` (on delete: RESTRICT). `category_id` → `bill_categories` (on delete: RESTRICT). `sub_category_id` → `bill_categories` (on delete: RESTRICT). `parent_id` → `bill_entries` (on delete: RESTRICT).

#### `bill_attachments`

Pictures on bills, in order. The picture files are kept outside the database, named by content; see Storage overview.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Attachment ID. |
| `bill_id` | INTEGER |  | The bill (`bill_entries.id`). |
| `image_key` | TEXT |  | SHA-256 of the picture file. Bills with the same picture share one file. |
| `byte_size` | INTEGER |  | File size in bytes. |
| `width` | INTEGER |  | Width in pixels. |
| `height` | INTEGER |  | Height in pixels. |
| `sort_order` | INTEGER |  | Position on the bill, from 0. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |

Keys: Unique: (`bill_id`, `sort_order`). Unique: (`bill_id`, `image_key`). `bill_id` → `bill_entries` (on delete: RESTRICT).

#### `bill_image_files`

What this device knows about each picture file: whether it is on the device and what OneDrive last showed for it.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `image_key` (PK) | TEXT |  | SHA-256 of the picture file. |
| `local_saved_at_ms` | INTEGER | yes | When the file was saved on this device or fetched back (UTC ms). Empty while it is not on the device. Automatic clean-up counts from here. |
| `cloud_size` | INTEGER | yes | Size of the copy in OneDrive's picture folder, if one was seen. |
| `cloud_quick_xor` | TEXT | yes | OneDrive's QuickXorHash of that copy. |
| `cloud_seen_at_ms` | INTEGER | yes | When that copy was last seen (UTC ms). |
| `cloud_delete_requested_at_ms` | INTEGER | yes | When the user asked to delete the OneDrive copy as well (UTC ms); the next backup deletes it. |
| `cloud_pool` | TEXT | yes | Which OneDrive picture folder holds that copy: empty for the unencrypted folder, otherwise the ID of the picture key whose encrypted folder holds it. |

#### `bill_tags`

User-created tags for grouping bills across categories (up to 200 total).

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Tag ID. |
| `name` | TEXT |  | Display name (1–20 characters). |
| `normalized_name` | TEXT |  | Lowercased normalized name used to enforce uniqueness. |
| `color_key` | TEXT |  | Color palette key shown on tag chips. |
| `sort_order` | INTEGER |  | Position in the tag list. |
| `hidden` | INTEGER |  | Boolean. Hidden tags are omitted from new-bill pickers; existing bills keep them. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |

Keys: Unique: (`normalized_name`).

#### `bill_tag_links`

Many-to-many links between bills and tags (up to 10 tags per bill). Soft-deleting a bill removes its links in the same transaction.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `bill_id` (PK) | INTEGER |  | Bill (`bill_entries.id`). |
| `tag_id` (PK) | INTEGER |  | Tag (`bill_tags.id`). |

Keys: Primary key: (`bill_id`, `tag_id`). `bill_id` → `bill_entries` (on delete: RESTRICT). `tag_id` → `bill_tags` (on delete: RESTRICT).

### Wallet

#### `wallet_cards`

Wallet cards. Card backs are not stored here; see Storage overview.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Card ID. |
| `name` | TEXT |  | Card name. |
| `image_key` | TEXT | yes | Face picture (`wallet_card_images.id`). Empty for a built-in design. |
| `bound_cash_account_id` | INTEGER | yes | Linked subaccount, if any. Cleared when the subaccount is deleted. |
| `display_order` | INTEGER |  | Position in the wallet. |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `binding_lost` | INTEGER |  | Boolean. The linked subaccount was deleted. |
| `face_style` | TEXT | yes | Built-in design as `1\|background\|pattern\|base\|secondary\|accent`, with colors in hexadecimal ARGB. Empty when a picture is used. |

Keys: `image_key` → `wallet_card_images` (on delete: RESTRICT). `bound_cash_account_id` → `cash_accounts` (on delete: SET NULL).

#### `wallet_card_images`

The card face library. A picture can be used by several cards and stays after no card uses it.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | TEXT |  | SHA-256 of the image bytes. |
| `data` | BLOB |  | WebP image, re-encoded on the device. |
| `width` | INTEGER |  | Width in pixels. |
| `height` | INTEGER |  | Height in pixels. |
| `tint` | INTEGER |  | Muted average color of the image (ARGB). |
| `label` | TEXT |  | Name shown in the library. |
| `added_at_ms` | INTEGER |  | When the face was added (UTC ms). |

#### `local_wallet_identity`

Links a card to its encrypted card-back file with a random token. Holds no private values.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `card_id` (PK) | INTEGER |  | Card. Deleting the card deletes the link. |
| `token` | TEXT |  | Random token naming the encrypted file. |

Keys: Unique: (`token`). `card_id` → `wallet_cards` (on delete: CASCADE).

### Settings and currencies

#### `currencies`

Supported currencies, seeded when the database is created. Schema 33 adds offshore renminbi (`CNH`), beside `CNY`, to existing databases.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `code` (PK) | TEXT |  | The ISO 4217 code, such as `CNY`, or `CNH` for offshore renminbi, which has no ISO code. |
| `fraction_digits` | INTEGER |  | Decimal places used for `*_minor` amounts in this currency. |

#### `app_settings`

A single row (`id` 1) of app settings.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Always `1`. |
| `base_currency` | TEXT | yes | Currency totals are converted into. Empty until set. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `language` | TEXT |  | `SYSTEM`, `ZH_HANS` or `ENGLISH`. |
| `gain_loss_scheme` | TEXT |  | `GREEN_GAIN` or `RED_GAIN`. |
| `navigation_order` | TEXT |  | Comma-separated order of `BILLS`, `ACCOUNTS`, `WALLET`, `INVESTMENTS`, `STATISTICS`, `SETTINGS`. |
| `navigation_visible` | TEXT |  | Comma-separated destinations shown in the navigation bar. |

Keys: `base_currency` → `currencies` (on delete: RESTRICT).

#### `fx_rates`

The current exchange rates used for totals: entered by the user, or written by automatic exchange rates while they are on.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `source_currency` (PK) | TEXT |  | Currency converted from. |
| `target_currency` (PK) | TEXT |  | Currency converted to. |
| `rate` | TEXT |  | Decimal string: one unit of the source currency equals `rate` units of the target currency. |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |

Keys: Primary key: (`source_currency`, `target_currency`). `source_currency` → `currencies` (on delete: RESTRICT). `target_currency` → `currencies` (on delete: RESTRICT).

#### `fx_rate_history`

Daily exchange rates retrieved by automatic exchange rates, used to value each past day in statistics. Only rows for the current base currency are kept; changing the base currency deletes the others.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `base_currency` (PK) | TEXT |  | The base currency. |
| `quote_currency` (PK) | TEXT |  | The other currency. |
| `local_day` (PK) | INTEGER |  | The local date the rate applies to, as epoch day. |
| `source_date` | INTEGER |  | The date the source published the rate, as epoch day. It is on or before `local_day`, for example on weekends. |
| `rate` | TEXT |  | Decimal string exactly as the source returned it: one unit of the base currency equals `rate` units of the quote currency. |
| `fetched_at_ms` | INTEGER |  | When the rate was retrieved (UTC ms). |

Rows are never changed once written. Keys: Primary key: (`base_currency`, `quote_currency`, `local_day`). `base_currency` → `currencies` (on delete: RESTRICT). `quote_currency` → `currencies` (on delete: RESTRICT).

#### `ai_settings`

AI settings: a single row with `id` 1, or none while the defaults apply. The API key is not stored here; see Storage overview. Default account and category IDs are not declared foreign keys: one deleted later is skipped when used.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Always `1`. |
| `preset_id` | TEXT | yes | Example the connection was filled from, if any. |
| `base_url` | TEXT |  | Base URL of the OpenAI-compatible service. |
| `model` | TEXT |  | Model name. |
| `extra_params` | TEXT |  | JSON object added to every request. |
| `thinking_off_params` | TEXT |  | JSON object added while deep thinking is off. |
| `thinking_on_params` | TEXT |  | JSON object added while deep thinking is on. |
| `enabled` | INTEGER |  | Boolean. AI features are on. |
| `bill_chat` | INTEGER |  | Boolean. Bookkeeping by chat. |
| `share_text` | INTEGER |  | Boolean. No longer used, kept for backups: while AI is on, shared text always goes to it. |
| `share_image` | INTEGER |  | Boolean. No longer used, kept for backups: while AI is on, shared pictures go to it once the model has passed the picture check. |
| `query_enabled` | INTEGER |  | Boolean. AI queries: the AI may look up bills, credit card billing cycles and how assets are spread (shares only) to answer questions. |
| `thinking` | INTEGER |  | Boolean. Deep thinking for new conversations. |
| `chat` | INTEGER |  | Boolean. Casual chat: fuller replies, not limited to bookkeeping. |
| `send_habits` | INTEGER |  | Boolean. Each request includes the notes and categories of the last 20 bills. |
| `default_time_minutes` | INTEGER |  | Time of day, in minutes after midnight, used when a bill names a date but no time and `default_time_now` is off. |
| `default_cash_account_id` | INTEGER | yes | Subaccount used when the AI cannot tell. |
| `default_expense_category_id` | INTEGER | yes | Expense category used when the AI cannot tell. |
| `default_income_category_id` | INTEGER | yes | Income category used when the AI cannot tell. |
| `my_rules` | TEXT |  | The user's own instructions, sent with requests. |
| `user_nickname` | TEXT |  | What the AI calls the user. |
| `ai_nickname` | TEXT |  | The AI's name in the chat. |
| `revision` | INTEGER |  | Revision for optimistic concurrency; increases on every change. |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `default_keep_images` | INTEGER |  | Boolean. New draft cards keep their pictures on the bill by default. |
| `default_time_now` | INTEGER |  | Boolean. A bill that names a date but no time takes the time the message was sent, instead of `default_time_minutes`. |
| `auto_tag` | INTEGER |  | Boolean. Lets AI bookkeeping pick applicable unhidden existing tags for drafts; off by default. |

### Statistics cache

#### `statistics_state`

A single row describing the statistics cache.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Always `1`. |
| `source_revision` | INTEGER |  | Increases when source data changes. A value computed at an older revision is not stored; rows already stored stay valid, and the affected days are deleted. |
| `rule_version` | INTEGER |  | Version of the statistics rules the cache was built with. |
| `baseline_at_ms` | INTEGER |  | Start of the statistics history (UTC ms). |
| `earliest_invalidated_epoch_day` | INTEGER | yes | Earliest day whose cached values must be recomputed. Empty when the cache is current. |

#### `statistics_baseline_items`

Values recorded when statistics started. They are kept and backed up but no longer read: history is computed from the records and `statistics_state.baseline_at_ms`.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `item_kind` (PK) | TEXT |  | What the item describes, such as a balance or a holding. |
| `reference_id` (PK) | INTEGER |  | ID of that record. |
| `account_id` | INTEGER | yes | Related account, if any. |
| `instrument_id` | INTEGER | yes | Related instrument, if any. |
| `currency_code` | TEXT |  | Currency. |
| `amount_long` | INTEGER |  | Main value (an amount or quantity in its fixed-point unit). |
| `secondary_long` | INTEGER | yes | Second value where the kind needs one. |

Keys: Primary key: (`item_kind`, `reference_id`).

#### `statistics_cache`

Computed daily values for the statistics charts. Rebuilt from source data when invalid.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `metric` (PK) | TEXT |  | `TOTAL_ASSETS`, `AVAILABLE_CASH` or `INVESTMENT_VALUE`. |
| `epoch_day` (PK) | INTEGER |  | Local date as epoch day. |
| `value_decimal` | TEXT | yes | Value in the base currency as a decimal string. Empty when it cannot be computed. |
| `reliable` | INTEGER |  | Boolean. False when the value could not be computed (`value_decimal` is empty). Days before history starts are not stored. |
| `source_revision` | INTEGER |  | `statistics_state.source_revision` the value was computed from. |
| `rule_version` | INTEGER |  | Statistics rule version. |
| `computed_at_ms` | INTEGER |  | When the value was computed (UTC ms). |
| `complete` | INTEGER |  | Boolean. False when a currency had no exchange rate that day and was left out of the value. |

Keys: Primary key: (`metric`, `epoch_day`).

### Operation history

#### `audit_events`

Operation history: one event per change, with the record before and after. Deleting a main account also deletes the earlier events that concern only that account, except those of bills; deleting an instrument deletes the earlier events of the instrument and its holdings, trades and prices.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `event_id` (PK) | TEXT |  | Event ID. |
| `event_schema_version` | INTEGER |  | Version of the event format. |
| `correlation_id` | TEXT |  | Groups events that belong to one user action. |
| `operation_id` | TEXT | yes | Receipt of the operation, if any. |
| `action` | TEXT |  | `CREATE`, `UPDATE` or `DELETE`. |
| `entity_kind` | TEXT |  | Kind of record changed. |
| `entity_id` | TEXT | yes | ID of the record changed. |
| `business_at_ms` | INTEGER | yes | Business time of the change, such as the trade time (UTC ms). |
| `business_local_date` | TEXT | yes | Business date as `YYYY-MM-DD`. |
| `recorded_at_ms` | INTEGER |  | When the event was recorded (UTC ms). |
| `before_json` | TEXT | yes | The record before the change, as JSON. Empty for creations, and where no single record stands for the state before, such as deleting a main account or an instrument. |
| `after_json` | TEXT | yes | The record after the change, as JSON. When a record is removed for good or several rows change, a short description of the command instead. |
| `changed_fields_json` | TEXT |  | JSON array of the fields that changed. |
| `cash_effects_json` | TEXT |  | JSON array of the balance changes caused. |
| `source` | TEXT |  | `USER` for the app, `WEB_ADMIN` for web management, or `SYSTEM` for rates written by automatic exchange rates. |

Keys: Unique: (`operation_id`).

#### `audit_event_accounts`

Index from events to the main accounts they touch.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `event_id` (PK) | TEXT |  | Event. Deleting the event deletes these rows. |
| `account_id` (PK) | INTEGER |  | Main account. |

Keys: Primary key: (`event_id`, `account_id`). `event_id` → `audit_events` (on delete: CASCADE).

#### `audit_metadata`

A single row describing how complete the operation history is.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Always `1`. |
| `protocol_version` | INTEGER |  | Version of the history format. |
| `tracking_start_ms` | INTEGER |  | When history recording started (UTC ms). |
| `tracking_start_database_version` | INTEGER |  | Always `9`, the schema version that introduced the operation history. |
| `complete_since_start` | INTEGER |  | Boolean. Every change since the start has an event. |
| `legacy_history_before_start` | INTEGER |  | Boolean. Data from before recording started exists without events. |

### Device-local state

#### `local_maintenance_state`

A single row of device-local state for restores and data changes.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Always `1`. |
| `dataset_generation` | INTEGER |  | Increases when records, settings, current exchange rates, wallet cards or card faces change, and on Clear data and restores; used to tell whether a preview or a restore is out of date. Changes to AI settings and folding a group do not count. |
| `maintenance_in_progress` | INTEGER |  | Boolean. A restore is running. Reset each time the database is opened. |
| `last_restore_attempt_id` | TEXT | yes | ID of the last committed restore. |
| `last_restore_backup_sha256` | TEXT | yes | Checksum of the backup that was restored. |
| `last_restore_committed_at_ms` | INTEGER | yes | When the last restore was committed (UTC ms). |
| `upload_pause_reason` | TEXT | yes | Set to `RESTORED_DATASET_REQUIRES_USER_UPLOAD` by a restore and not cleared later. Whether backups are paused now is in `cloud_backup_state.pause_reason`. |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |

#### `cloud_backup_state`

A single row with the cloud backup connection and schedule.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Always `1`. |
| `account_reference` | TEXT | yes | Microsoft account reference used to request tokens. Not a token. |
| `account_display` | TEXT | yes | Name and email shown on the backup screen. |
| `folder_id` | TEXT | yes | Reference to the backup folder in OneDrive. |
| `connection_generation` | INTEGER |  | Increases on every connect or disconnect, so work for an older connection stops. |
| `automatic_enabled` | INTEGER |  | Boolean. Automatic backup is on. |
| `interval_hours` | INTEGER |  | Automatic backup interval, 1 to 720 hours. |
| `pause_reason` | TEXT |  | `NONE`, `AFTER_RESTORE`, or, while backup encryption holds backups back, `KEY_REQUIRED`, `KEY_DISABLED_ELSEWHERE`, `KEY_DISABLED_UNCONFIRMED`, `KEY_TAMPERED`, `KEY_MISSING` or `KEY_UNAVAILABLE`. |
| `schedule_generation` | INTEGER |  | Increases on every schedule change, so work for an older schedule stops. |
| `next_due_at_utc_ms` | INTEGER | yes | When the next automatic backup is due (UTC ms). |
| `scheduled_cycle_id` | TEXT | yes | ID of the scheduled cycle. |
| `attempt_state` | TEXT |  | Status shown on the backup screen, such as `IDLE`, `UPLOADING`, `SUCCEEDED` or `FAILED`. |
| `latest_error` | TEXT | yes | Error of the latest attempt, if any. |
| `last_attempt_at_utc_ms` | INTEGER | yes | Start of the latest attempt (UTC ms). |
| `last_success_at_utc_ms` | INTEGER | yes | Time of the latest successful backup (UTC ms). |
| `cleanup_incomplete` | INTEGER |  | Boolean. The latest cleanup of older backups did not finish. |
| `pending_banner_event_id` | TEXT | yes | Failure banner waiting to be shown, if any. |
| `pending_banner_error` | TEXT | yes | Error that banner reports. |
| `observed_restore_attempt_id` | TEXT | yes | Last restore already taken into account by the scheduler. |
| `updated_at_ms` | INTEGER |  | When the row was last changed (UTC ms). |
| `provider` | TEXT |  | Cloud provider: `ONEDRIVE` once OneDrive has been connected. Until then it holds the column default `GOOGLE_DRIVE`, on new databases as well, and the row counts as not connected. |
| `backups_refreshed_at_utc_ms` | INTEGER | yes | When the cloud backup list in `cloud_backup_index` was last fetched (UTC ms). Empty until it is fetched. |

#### `cloud_backup_attempts`

Cloud backup attempts, kept so an upload whose result was lost can be found and checked later.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `attempt_id` (PK) | TEXT |  | Attempt ID. |
| `cycle_id` | TEXT |  | Backup cycle; one attempt per cycle. |
| `backup_id` | TEXT |  | Backup ID, also used as the remote folder name. |
| `data_generation` | INTEGER |  | `dataset_generation` when the archive was created. Recorded only. |
| `connection_generation` | INTEGER |  | Connection generation of the attempt. |
| `schedule_generation` | INTEGER |  | Schedule generation of the attempt. |
| `folder_id` | TEXT |  | Backup folder reference. |
| `planned_drive_file_id` | TEXT | yes | Unused by OneDrive; kept from the Google Drive adapter. |
| `drive_file_id` | TEXT | yes | Reference to the uploaded archive. |
| `local_archive_path` | TEXT |  | Path of the temporary archive. The file is deleted when the attempt ends; anything an interrupted attempt left behind is removed before the next backup starts. |
| `archive_sha256` | TEXT |  | SHA-256 of the archive. |
| `archive_md5` | TEXT |  | MD5 of the archive. |
| `archive_size` | INTEGER |  | Archive size in bytes. |
| `started_at_utc_ms` | INTEGER |  | Start time (UTC ms). |
| `finished_at_utc_ms` | INTEGER | yes | End time (UTC ms). |
| `state` | TEXT |  | Result, such as `SUCCEEDED`, `FAILED`, `UNKNOWN_RESULT` or `CANCELLED`. |
| `error` | TEXT | yes | Error, if any. |
| `provider` | TEXT |  | Cloud provider, as in `cloud_backup_state`. |

Keys: Unique: (`cycle_id`).

#### `fx_local_state`

A single row with this device's automatic exchange rate setting and the result of the latest update.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Always `1`. |
| `auto_enabled` | INTEGER |  | Boolean. Automatic exchange rates are on. Off by default. |
| `notice_dismissed` | INTEGER |  | Boolean. The notice shown before turning automatic rates on is no longer shown. |
| `last_success_day` | INTEGER | yes | Local date of the latest successful update, as epoch day. |
| `last_success_at_ms` | INTEGER | yes | Time of the latest successful update (UTC ms). |
| `last_attempt_at_ms` | INTEGER | yes | Time of the latest attempt, successful or not (UTC ms). |
| `last_error` | TEXT | yes | Why the latest attempt failed, such as `NETWORK` or `RATE_LIMITED`. Empty after a success. |
| `data_date` | INTEGER | yes | The latest publication date among the rates retrieved by the latest successful update, as epoch day. |

#### `cloud_backup_index`

The cloud backup list as last fetched from OneDrive, kept so it is available offline and after a restart. It is cleared when OneDrive is disconnected.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `file_id` (PK) | TEXT |  | Reference to the backup file in OneDrive. |
| `provider` | TEXT |  | Cloud provider, as in `cloud_backup_state`. |
| `account_reference` | TEXT |  | The Microsoft account the list belongs to. Rows of another account are not shown. |
| `folder_id` | TEXT |  | Reference to the backup folder. |
| `position` | INTEGER |  | Position in the list, newest first. |
| `file_name` | TEXT |  | File name offered when the backup is downloaded. |
| `snapshot_created_at_utc` | TEXT |  | When the backup was created, as an ISO 8601 UTC time. |
| `drive_created_at_utc` | TEXT |  | When OneDrive stored the file, as an ISO 8601 UTC time. |
| `byte_count` | INTEGER |  | File size in bytes. |
| `app_version` | TEXT |  | Version of the app that made the backup. |
| `internal_build_revision` | TEXT |  | Internal build of the app that made the backup. |
| `database_schema_version` | INTEGER |  | Database schema of the app that made the backup. |
| `format_version` | INTEGER |  | Backup format version: `1` for an unencrypted backup, `2` for an encrypted one, whose archive inside is format 1. |
| `data_schema_version` | INTEGER |  | Backup data version. |
| `verification_state` | TEXT |  | Whether the upload was read back and checked, as recorded with the file. |

#### `quote_local_state`

A single row with this device's price data switch and the result of the latest daily update; none until something is saved.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Always `1`. |
| `auto_enabled` | INTEGER |  | Boolean. Daily updates from Finnhub are on. Off by default. |
| `notice_dismissed` | INTEGER |  | Boolean. The notice shown before turning daily updates on is no longer shown. |
| `eodhd_key_verified` | INTEGER |  | Boolean. The EODHD key on this device passed a check. Cleared when the key changes or a restore replaces it. |
| `finnhub_key_verified` | INTEGER |  | Boolean. The Finnhub key on this device passed a check. Cleared when the key changes or a restore replaces it. |
| `last_checked_day` | INTEGER | yes | The latest trading day whose closes were asked for, as epoch day. |
| `last_run_at_ms` | INTEGER | yes | When the latest daily update ran (UTC ms). |
| `last_error` | TEXT | yes | Why the latest daily update stopped, such as `NO_KEY`, `KEY_INVALID` or `NETWORK`. Empty after one that finished. |
| `closes_zone` | TEXT |  | The time zone stored closes are dated in and daily statistics were computed for. When the device zone changes, both are recomputed. |

#### `instrument_quote_state`

Each linked instrument's daily update record on this device. Not a declared foreign key: rows of a deleted instrument are removed with it.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `instrument_id` (PK) | INTEGER |  | Instrument. |
| `last_close_day` | INTEGER | yes | The latest trading day a close was stored for, as epoch day. |
| `last_checked_at_ms` | INTEGER | yes | When the instrument's price was last asked for (UTC ms). |
| `last_error` | TEXT | yes | Why the latest request failed, such as `NOT_FOUND` or `NOT_COVERED`. Empty after a success. |

#### `quote_gaps`

US trading days without a close, detected when a later close arrives. Follows regular exchange holidays; unexpected closures appear too and can be filled from EODHD or ignored.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `id` (PK) | INTEGER |  | Gap ID. |
| `instrument_id` | INTEGER |  | Instrument. |
| `from_day` | INTEGER |  | First trading day without a close, as epoch day. |
| `to_day` | INTEGER |  | Last trading day without a close, as epoch day. |
| `status` | TEXT |  | `PENDING` until filled from EODHD (`FILLED`) or dismissed (`IGNORED`). |
| `created_at_ms` | INTEGER |  | When the row was created (UTC ms). |

### Demo data

#### `demo_labels`

Chinese and English text of the bundled demo data. Changing the language swaps demo text that still matches one of the two. Empty in real data.

| Column | Type | Null | Description |
| --- | --- | --- | --- |
| `entity_kind` (PK) | TEXT |  | `ACCOUNT`, `CASH`, `ENTRY`, `BILL`, `GROUP`, `CARD`, `FACE`, `TYPE` or `INSTRUMENT`. |
| `entity_id` (PK) | INTEGER |  | ID of the row (the SQLite `rowid` for card faces). |
| `field_name` (PK) | TEXT |  | `NAME`, `NOTE`, `LABEL` or `COUNTERPARTY`. |
| `zh_hans` | TEXT |  | Simplified Chinese text. |
| `english` | TEXT |  | English text. |

Keys: Primary key: (`entity_kind`, `entity_id`, `field_name`).

## Source data, derived data, and device-local state

- **Source data** is what you entered, or what automatic exchange rates or price services retrieved: accounts, groups, subaccounts, credit settings, deposits, asset types, instruments, instrument codes, holdings, trades and dividends, balance records, bills, bill categories, bill tags and the pictures on bills, prices, settings including appearance and AI settings, exchange rates and their history, wallet cards and faces, operation receipts, and operation history.
- **Derived data** can be rebuilt from source data at any time: `statistics_cache`, from the records and the start time kept in `statistics_state`. The holding fields `holding_quantity_e8`, `remaining_cost`, `realized_profit`, and `position_state` are also recomputed from the trades whenever they change.
- **Device-local state** belongs to this installation and never leaves it: `local_maintenance_state`, `cloud_backup_state`, `cloud_backup_attempts`, `cloud_backup_index`, `fx_local_state`, `quote_local_state`, `instrument_quote_state`, `quote_gaps`, `bill_image_files`, and `local_wallet_identity`, as well as the AI conversation database and `app_updates`. API keys and card-back details stay on the device too, except inside encrypted backups made with the matching switches on.
- **Demo text** lives in `demo_labels`, which is only filled in the bundled demo database.

## Backups

A full backup (`.val_backup`) is a ZIP archive with a manifest and one file per kind of data. Rows are written as JSON lines. While backup encryption is on, the whole archive is encrypted on the device; the file keeps the `.val_backup` name, and decrypting it gives the same ZIP archive. The encrypted file is described in [Backup Encryption](ENCRYPTION.md#encrypted-backup-file).

| Table | In full backups |
| --- | --- |
| `account_groups` | `data/account_groups.jsonl` |
| `savings_accounts` | `data/accounts.jsonl` |
| `account_icon_images` | `data/account_icon_images.jsonl` |
| `cash_accounts` | `data/cash_accounts.jsonl` |
| `credit_account_profiles` | `data/credit_account_profiles.jsonl` |
| `term_deposits` | `data/term_deposits.jsonl` |
| `asset_types` | `data/asset_classes.jsonl` |
| `instruments` | `data/instruments.jsonl` |
| `investments` | `data/opening_positions.jsonl` |
| `investment_trades` | `data/investment_trades.jsonl` |
| `instrument_price_history` | `data/price_history.jsonl`; `price_source` from data version 19 and `close_date` from version 20 (0.0.21) |
| `instrument_quote_links` | `data/instrument_quote_links.jsonl`, from backup data version 19 (0.0.21); `eodhd_currency` from version 20. API keys go into `secure/quote-keys.bin` only in encrypted backups. |
| `quote_local_state` | Not included. Device-local; a restore keeps the daily update switch, clears the latest result and re-dates closes in this device's time zone. |
| `instrument_quote_state` | Not included. Device-local; a restore empties it. |
| `quote_gaps` | Not included. Device-local; a restore empties it. |
| `operations` | `data/operation_receipts.jsonl` |
| `cash_movements` | `data/cash_movements.jsonl` |
| `cash_entries` | `data/cash_entries.jsonl` |
| `bill_categories` | `data/bill_categories.jsonl`, from backup data version 11 (0.0.19) |
| `bill_entries` | `data/bill_entries.jsonl`, from backup data version 11 (0.0.19) |
| `bill_attachments` | `data/bill_attachments.jsonl`, from backup data version 13 (0.0.19). The picture files are not in the archive. |
| `bill_tags` | `data/bill_tags.jsonl`, from backup data version 22 (0.0.21) |
| `bill_tag_links` | `data/bill_tag_links.jsonl`, from backup data version 22 (0.0.21) |
| `bill_image_files` | Not included. Device-local. |
| `wallet_cards` | `data/wallet_cards.jsonl` |
| `wallet_card_images` | `data/wallet_card_images.jsonl` |
| `local_wallet_identity` | Not included. Device-local; restored cards start with empty backs, which can be brought back from an encrypted backup that includes card details. |
| `currencies` | `data/currencies.json`, listing exactly the currencies of the backup data version (`CNH` from version 18) |
| `app_settings` | `preferences/financial.json` and `preferences/appearance.json` |
| `fx_rates` | `preferences/financial.json` |
| `fx_rate_history` | `data/fx_rate_history.jsonl`, from backup data version 10 (0.0.18) |
| `ai_settings` | `data/ai_settings.jsonl`, from backup data version 14 (0.0.19). The API key is not in this file; an encrypted backup can carry it in `secure/ai-key.bin`. |
| `statistics_state` | `data/valuation_baselines.jsonl` |
| `statistics_baseline_items` | `data/valuation_baselines.jsonl` |
| `statistics_cache` | Not included. Rebuilt after a restore. |
| `audit_events` | `data/audit_events.jsonl` |
| `audit_event_accounts` | `data/audit_event_accounts.jsonl` |
| `audit_metadata` | `data/audit_metadata.json` |
| `local_maintenance_state` | Not included. Device-local. |
| `cloud_backup_state` | Not included. Device-local. |
| `cloud_backup_attempts` | Not included. Device-local. |
| `fx_local_state` | Not included. Device-local; a restore keeps the automatic rate switch and clears the latest update result. |
| `cloud_backup_index` | Not included. Device-local; a restore leaves it as it is. |
| `demo_labels` | Not included. Demo only. |

The archive also contains `verification/snapshot_totals.json`, which lets a restore confirm that totals match. Restoring replaces the local data in one transaction, rebuilds the statistics cache, and leaves card backs empty.

An encrypted archive can also contain `secure/wallet-copies.bin` (card details, with **Include card details** on), `secure/wallet-key-file.json` (the key file that opens those copies), `secure/ai-key.bin` (the AI API key, with **Include the AI API key** on) and `secure/quote-keys.bin` (the EODHD and Finnhub API keys, with **Include the price source API keys** on). Each secret in them is encrypted again on its own. They are not listed in the manifest and do not change the backup data version, and an unencrypted archive that contains them is rejected. After a restore, the card details can be brought back in Settings › Encryption › Device verification with that backup's passphrase or recovery key, and any included API key replaces the matching key on the device. See [Backup Encryption](ENCRYPTION.md#restoring-an-encrypted-backup).

Bill picture files are not in the archive, only the list of which bill holds which picture. The restore preview says so. After a restore, pictures on the device are used at once, pictures in OneDrive's picture folder are fetched when a bill is opened or all at once from the backup page, and the rest are shown as missing. While backup encryption is on, the pictures in OneDrive are encrypted too. See [How OneDrive Backup Works](ONEDRIVE_BACKUP.md).

Backups from earlier versions can be restored. A backup without exchange rate history restores with an empty history, and one without bills restores with the preset bill categories, no bills and default AI settings. A backup from before data version 17 restores with the fixed AI default time, and one from before version 18 gains `CNH` when restored. Backups from 0.0.21 use backup data version 22 and cannot be restored by 0.0.20 or earlier versions.

| Backup data version | Version | Adds |
| --- | --- | --- |
| 10 | 0.0.18 | Exchange rate history. |
| 11 | 0.0.19 | Bills, bill categories, and pinned subaccounts for the bill form. |
| 12 | 0.0.19 | Bills kept on no account, told apart from bills whose subaccount was deleted. |
| 13 | 0.0.19 | Bill pictures (`bill_attachments`). |
| 14 | 0.0.19 | AI settings, without the API key. |
| 15 | 0.0.19 | Whether new AI draft cards keep their pictures. |
| 16 | 0.0.19 | Whether a credit card's statement day belongs to that day's statement. |
| 17 | 0.0.20 | Whether the AI default time is the current time, and the ratio of a credit limit shared across currencies. |
| 18 | 0.0.20 | Offshore renminbi (`CNH`) in the currency list. |
| 19 | 0.0.21 (testing) | Price source links (`instrument_quote_links`) and `price_source` on `price_history.jsonl`. |
| 20 | 0.0.21 (testing) | `close_date` on `price_history.jsonl` and `eodhd_currency` on `instrument_quote_links`. |
| 21 | 0.0.21 (testing) | Appearance settings in `preferences/appearance.json`. |
| 22 | 0.0.21 | Bill tags (`bill_tags`, `bill_tag_links`) and `auto_tag` on `ai_settings`. |

## How the app writes data

- Changes to financial records and settings go through the app's commands, each inside a single database transaction. Web management uses the same commands.
- Each command on financial records carries an operation ID. Its receipt in `operations` makes retries safe: the same request returns the first result, and a different request with the same ID is rejected. Settings changes have no operation ID and are guarded by `revision`.
- Each command and each settings change records an event in `audit_events`, and so do current rates written by automatic exchange rates. Wallet changes are written in their own transactions without receipts or history events. Changes to AI settings, folding a group, the automatic-rate switch and retrieved rate history are not recorded either.
- Changes that record an event, changes to wallet cards and card faces, Clear data and restores advance `local_maintenance_state.dataset_generation`.
- Balance changes are written twice: as an applied change with the balance before and after (`cash_movements`), and as a dated record in the subaccount's history (`cash_entries`).
- Changes mark the affected days of the statistics cache as invalid; they are recomputed the next time statistics are read.
- Bills change balances through `cash_entries` like other records. Deleting a bill moves its balances back; deleting a category together with its bills keeps the balances and marks their entries `BILL_REMOVED`.
- Clear data deletes all source data and history, including bills, bill tags, exchange rates and their history, bill pictures on the device, instrument quote links and update state, quote gaps, AI settings, AI and price source API keys, AI conversations, and card backs with their encrypted copies. It keeps language, appearance settings, gain/loss colors, navigation bar, quick bookkeeping, automatic bill picture cleanup, `app_updates`, the cloud connection, and the settings and key on the Encryption page; recreates the default account group, the Uncategorized asset type and the preset bill categories; and turns automatic exchange rates and daily price updates off. Pictures already in OneDrive are not deleted by it.

## Schema history

| Schema | Main change |
| --- | --- |
| 1 → 2 | Revisions and soft delete for trades and deposits; subaccount balance history. |
| 2 → 3 | Holding states and last activity time. |
| 3 → 4 | Instruments, trades, settings, and exchange rates restructured. |
| 4 → 5 | Subaccounts, applied balance changes, and operation receipts. Tables were rebuilt empty: existing data was not kept. |
| 5 → 6 | Trade fees. |
| 6 → 7 | Price history, statistics cache, demo labels, and navigation settings. |
| 7 → 8 | Opening balances converted into ordinary trades. |
| 8 → 9 | Operation history and device-local maintenance state. |
| 9 → 10 | Cloud backup state and attempts. |
| 10 → 11 | Credit-card settings. |
| 11 → 12 | Account and subaccount order. |
| 12 → 13 | Account icons. |
| 13 → 14 | Cloud provider column. |
| 14 → 15 | Account display options and the available-cash flag. |
| 15 → 16 | Wallet cards and card images. |
| 16 → 17 | Links to private card backs. |
| 17 → 18 | Built-in card designs. |
| 18 → 19 | Holding costs recomputed with cost rule 5; no table changes. |
| 19 → 20 | Account groups. |
| 20 → 21 | Names and dates in the card face library. |
| 21 → 22 | Exchange rate history, the device-local automatic rate state, and the completeness flag in the statistics cache. |
| 22 → 23 | Device-local copy of the cloud backup list, and when it was last fetched. |
| 23 → 24 | Account photos no account shows are removed; no table changes. |
| 24 → 25 | Bills and bill categories with the presets; pinned subaccounts for the bill form. |
| 25 → 26 | A flag that tells bills kept on no account apart from bills whose subaccount was deleted. |
| 26 → 27 | Bill pictures and the device's picture file state. |
| 27 → 28 | AI settings. |
| 28 → 29 | Whether new AI draft cards keep their pictures. |
| 29 → 30 | Whether a credit card's statement day belongs to that day's statement. |
| 30 → 31 | Which OneDrive picture folder, unencrypted or encrypted, holds each picture. |
| 31 → 32 | Whether the AI default time is the current time, and the ratio of a credit limit shared across currencies. |
| 32 → 33 | Offshore renminbi (`CNH`) added to the currencies; no table changes. |
| 33 → 34 | Price sources: `instrument_quote_links`, `quote_local_state`, `instrument_quote_state`, `quote_gaps`, and `source` on `instrument_price_history`. |
| 34 → 35 | Trading day (`close_day`) on `instrument_price_history`, `eodhd_currency` on `instrument_quote_links`, and `closes_zone` on `quote_local_state`. |
| 35 → 36 | Bill tags (`bill_tags`, `bill_tag_links`) and `auto_tag` on `ai_settings`. |

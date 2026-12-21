package dev.valnook.app.webadmin

import android.content.Context
import dev.valnook.app.di.AppSessionManager
import dev.valnook.webadmin.WebHttpRequest
import dev.valnook.webadmin.WebHttpResponse
import dev.valnook.domain.calculation.AssetValuation
import dev.valnook.domain.calculation.InvestmentProfitCalculator
import dev.valnook.domain.calculation.CreditBillingCalendar
import dev.valnook.domain.calculation.CreditCycle
import dev.valnook.domain.calculation.CreditCycleSummary
import dev.valnook.domain.calculation.CreditLimitCalculator
import dev.valnook.domain.calculation.CreditLimitRatio
import dev.valnook.domain.model.*
import dev.valnook.domain.money.DecimalRules
import dev.valnook.domain.repository.*
import dev.valnook.domain.webadmin.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import dev.valnook.domain.quote.PriceSource
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

internal class WebAdminApiRouter(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val sessions: AppSessionManager,
    private val onDataChanged: suspend (Long) -> Unit
) {
    private val reads get() = sessions.webAdminReads()
    private val ledgerZone: ZoneId get() = sessions.webAdminClock().zone
    private val bills = WebBillRoutes { sessions.webAdminBills() }

    suspend fun handle(webSessionId: String, request: WebHttpRequest): WebHttpResponse = try {
        withContext(Dispatchers.IO) { route(webSessionId, request) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: FieldError) {
        failure(400, error.code.name, field = error.field)
    } catch (error: DomainException) {
        domainError(error.code)
    } catch (error: WebAdminException) {
        webError(error.error)
    } catch (_: IllegalArgumentException) {
        failure(400, "FORMAT")
    } catch (_: Exception) {
        failure(500, "INTERNAL")
    }

    private suspend fun route(sessionId: String, request: WebHttpRequest): WebHttpResponse {
        val path = request.path.removeSuffix("/").ifEmpty { "/" }
        val method = request.method
        if (method == "GET" && path.startsWith("/api/v1/account-icons/")) {
            val key = path.substringAfterLast('/')
            if (!key.matches(Regex("[a-f0-9]{64}"))) return failure(404, "NOT_FOUND")
            val bytes = reads.accountIconImage(key) ?: return failure(404, "NOT_FOUND")
            val mime = if (bytes.firstOrNull() == 0x89.toByte()) "image/png" else "image/webp"
            return WebHttpResponse(200, mime, bytes, mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"))
        }
        if (method == "GET" && path == "/api/v1/session") return sessionState()
        if (method == "GET" && path == "/api/v1/accounts") return accounts()
        if (method == "POST" && path == "/api/v1/account-deletion-preview") {
            val body = body(request)
            val p = sessions.previewWebAccountDeletion(sessionId, body.long("accountId"), body.optionalLong("balanceAccountId"))
            return success(buildJsonObject {
                put("ticket", p.ticket); put("code", p.code); put("name", p.name); put("revision", p.revision)
                put("dataGeneration", reads.generation()); put("cashCount", p.cashCount); put("entryCount", p.entryCount)
                put("depositCount", p.depositCount); put("tradeCount", p.tradeCount); put("billCount", p.billCount)
                put("recurringCount", p.recurringCount)
                put("balance", p.balanceMinor?.let { DecimalRules.format_units(it, Currency.of(requireNotNull(p.currencyCode)).fraction_digits) })
                put("currencyCode", p.currencyCode)
                put("transfers", buildJsonArray { p.transfers.forEach { value -> add(buildJsonObject {
                    put("name", value.name); put("currencyCode", value.currencyCode)
                    put("limit", DecimalRules.format_units(value.limitMinor, Currency.of(value.currencyCode).fraction_digits))
                }) } })
            })
        }
        if (method == "POST" && path == "/api/v1/account-deletion-cancel") {
            sessions.cancelWebAccountDeletion(sessionId, body(request).text("ticket"))
            return success(buildJsonObject { put("status", "cancelled") })
        }
        ACCOUNT.matchEntire(path)?.let { match ->
            if (method == "GET") return account(match.groupValues[1].toLong())
            if (method == "PUT") return saveAccount(sessionId, match.groupValues[1].toLong(), request)
            if (method == "DELETE") {
                val body = body(request)
                return save(sessionId, body, DeleteAccount(body.operationId(), match.groupValues[1].toLong(),
                    body.long("expectedRevision"), DeletionConfirmation(body.text("ticket"), body.text("code"))))
            }
        }
        BALANCE_ACCOUNT.matchEntire(path)?.let { match ->
            if (method == "DELETE") return deleteBalanceAccount(sessionId, match.groupValues[1].toLong(), request)
        }
        if (method == "POST" && path == "/api/v1/accounts") return saveAccount(sessionId, null, request)
        accountGroupRoute(sessionId, method, path, request)?.let { return it }
        if (method == "GET" && path == "/api/v1/records") return records(request)
        CASH_ENTRY.matchEntire(path)?.let {
            if (method == "PUT") return editCashEntry(sessionId, it.groupValues[1].toLong(), request)
            if (method == "DELETE") return deleteCashEntry(sessionId, it.groupValues[1].toLong(), request)
        }
        if (method == "GET" && path == "/api/v1/asset-types") return assetTypes()
        if (method == "POST" && path == "/api/v1/asset-types") return saveAssetType(sessionId, null, request)
        ASSET_TYPE.matchEntire(path)?.let { if (method == "PUT")
            return saveAssetType(sessionId, it.groupValues[1].toLong(), request) }
        if (method == "GET" && path == "/api/v1/instruments") return instruments()
        if (method == "PUT" && path == "/api/v1/instrument-prices") return updateInstrumentPrices(sessionId, request)
        if (method == "POST" && path == "/api/v1/instruments") return saveInstrument(sessionId, null, request)
        INSTRUMENT.matchEntire(path)?.let { match ->
            if (method == "PUT") return saveInstrument(sessionId, match.groupValues[1].toLong(), request)
        }
        INSTRUMENT_PRICES.matchEntire(path)?.let { match ->
            if (method == "GET") return instrumentPrices(match.groupValues[1].toLong())
        }
        if (method == "GET" && path == "/api/v1/positions") return positions()
        if (method == "POST" && path == "/api/v1/trades") return recordTrade(sessionId, 0L, request)
        if (method == "POST" && path == "/api/v1/positions") return createPosition(sessionId, request)
        POSITION.matchEntire(path)?.let { match ->
            if (method == "GET") return position(match.groupValues[1].toLong())
        }
        POSITION_TRADES.matchEntire(path)?.let {
            if (method == "GET") return positionTrades(it.groupValues[1].toLong(), request)
            if (method == "POST") return recordTrade(sessionId, it.groupValues[1].toLong(), request)
        }
        TRADE.matchEntire(path)?.let {
            if (method == "PUT") return editTrade(sessionId, it.groupValues[1].toLong(), request)
            if (method == "DELETE") return deleteTrade(sessionId, it.groupValues[1].toLong(), request)
        }
        if (method == "POST" && path == "/api/v1/deposits") return openDeposit(sessionId, request)
        DEPOSIT.matchEntire(path)?.let {
            if (method == "PUT") return editDeposit(sessionId, it.groupValues[1].toLong(), request)
            if (method == "DELETE") return deleteDeposit(sessionId, it.groupValues[1].toLong(), request)
        }
        DEPOSIT_CLOSE.matchEntire(path)?.let { if (method == "POST")
            return closeDeposit(sessionId, it.groupValues[1].toLong(), request) }
        OPERATION.matchEntire(path)?.let { if (method == "GET")
            return operationResult(sessionId, it.groupValues[1]) }
        if (method == "GET" && path == "/api/v1/statistics/summary") return statisticsSummary()
        if (method == "GET" && path == "/api/v1/statistics/history") return statisticsHistory(request)
        if (method == "GET" && path == "/api/v1/statistics/distribution") return distributions()
        // Bills are read-only here; a write to a bill path is not a route and answers 404.
        bills.route(method, path, query(request.query))?.let { value ->
            return success(buildJsonObject { put("dataGeneration", reads.generation()); value.forEach { (k, v) -> put(k, v) } })
        }
        return failure(404, "NOT_FOUND")
    }

    private suspend fun sessionState(): WebHttpResponse {
        val snapshot = reads.snapshot()
        return success(buildJsonObject {
            put("status", "active")
            put("apiVersion", WEB_API_VERSION)
            put("assetVersion", WEB_ASSET_VERSION)
            put("dataGeneration", reads.generation())
            put("dataMode", sessions.session.value.mode.name)
            put("language", snapshot.settings.language.name)
            put("gainLossColors", snapshot.settings.gainLossColors.name)
            put("baseCurrency", snapshot.settings.baseCurrency?.code)
            put("ledgerTimeZone", ledgerZone.id)
        })
    }

    private suspend fun accounts(): WebHttpResponse {
        val snapshot = reads.snapshot()
        val overview = AssetValuation.calculate(snapshot)
        // Like the app, an account pointing at a missing group is shown in the default group.
        val known = snapshot.groups.map { it.id }.toSet()
        fun groupOf(account: SavingsAccount) = account.groupId.takeIf { it in known } ?: AccountGroup.DEFAULT_ID
        val sections = overview.accounts.groupBy { groupOf(it.account) }
        return success(buildJsonObject {
            put("dataGeneration", reads.generation())
            put("baseCurrency", snapshot.settings.baseCurrency?.code)
            put("items", buildJsonArray { overview.accounts.forEach { row -> add(buildJsonObject {
                put("id", row.account.id); put("revision", row.account.revision)
                put("name", row.account.name); put("note", row.account.note); put("icon", icon(row.account.icon))
                put("groupId", groupOf(row.account))
                put("cash", decimal(row.cash.amount)); put("availableCash", decimal(row.availableCash.amount)); put("creditBalance", decimal(row.creditBalance.amount))
                put("deposits", decimal(row.depositValue.amount))
                put("investments", decimal(row.investmentValue.amount)); put("total", decimal(row.total.amount))
                put("realized", decimal(row.realized.amount)); put("unrealized", decimal(row.floating.amount))
                put("investmentComplete", row.investmentValue.complete && row.realized.complete && row.floating.complete)
                put("complete", row.total.complete)
            }) } })
            put("groups", buildJsonArray { snapshot.groups.forEach { group -> add(buildJsonObject {
                val rows = sections[group.id].orEmpty()
                val total = AssetValuation.sum(rows.map { it.total }, overview.total.currency)
                put("id", group.id); put("name", group.name); put("isDefault", group.isDefault)
                put("collapsed", group.collapsed)
                put("accountIds", buildJsonArray { rows.forEach { add(it.account.id) } })
                put("total", decimal(total.amount)); put("complete", total.complete)
            }) } })
            // A new account's first subaccount may be a card sharing one of these limits.
            put("creditSourceCandidates", creditSourceCandidates(snapshot, null))
        })
    }

    /** Group changes are commands like any other web write; the body carries operationId and dataGeneration. */
    private suspend fun accountGroupRoute(sessionId: String, method: String, path: String,
        request: WebHttpRequest): WebHttpResponse? {
        fun id(pattern: Regex) = pattern.matchEntire(path)?.groupValues?.get(1)?.toLong()
        val group = id(ACCOUNT_GROUP); val members = id(ACCOUNT_GROUP_ACCOUNTS); val order = id(ACCOUNT_GROUP_ORDER)
        // Parsed only once the route matches, so unknown paths still answer 404.
        val json by lazy { body(request) }
        val command = when {
            method == "POST" && path == "/api/v1/account-groups" ->
                SaveAccountGroup(json.operationId(), null, json.text("name"))
            method == "PUT" && path == "/api/v1/account-groups/order" ->
                ReorderAccountGroups(json.operationId(), json.longs("groupIds"))
            method == "PUT" && group != null -> SaveAccountGroup(json.operationId(), group, json.text("name"))
            method == "DELETE" && group != null -> DeleteAccountGroup(json.operationId(), group)
            method == "POST" && members != null ->
                MoveAccountsToGroup(json.operationId(), members, json.longs("accountIds"))
            method == "PUT" && order != null ->
                ReorderGroupAccounts(json.operationId(), order, json.longs("accountIds"))
            else -> return null
        }
        return save(sessionId, json, command)
    }

    private suspend fun account(id: Long): WebHttpResponse {
        val snapshot = reads.snapshot()
        val account = snapshot.accounts.firstOrNull { it.id == id } ?: return failure(404, "NOT_FOUND")
        val deposits = reads.deposits(id)
        val cycles = snapshot.cash.filter { it.account_id == id && it.creditProfile != null }
            .associate { it.id to sessions.webAdminCreditCycle(it) }
        return success(buildJsonObject {
            put("dataGeneration", reads.generation())
            put("account", buildJsonObject {
                put("id", account.id); put("revision", account.revision); put("name", account.name); put("note", account.note); put("icon", icon(account.icon)); put("showDepositSummary", account.showDepositSummary); put("showInvestmentSummary", account.showInvestmentSummary); put("groupId", account.groupId.takeIf { id -> snapshot.groups.any { it.id == id } } ?: AccountGroup.DEFAULT_ID)
            })
            put("cash", buildJsonArray {
                snapshot.cash.filter { it.account_id == id }.forEach { add(cash(it, snapshot, cycles[it.id])) }
            })
            put("creditSourceCandidates", creditSourceCandidates(snapshot, id))
            put("deposits", buildJsonArray { deposits.forEach { add(deposit(it)) } })
            put("positions", buildJsonArray { snapshot.positions.filter { it.account_id == id }.forEach { add(position(it)) } })
        })
    }

    /** Cards with their own limit in every main account, [accountId]'s first, as the app lists them. */
    private fun creditSourceCandidates(snapshot: AssetSnapshot, accountId: Long?) = buildJsonArray {
        val names = snapshot.accounts.associate { it.id to it.name }
        snapshot.cash.filter { it.type == BalanceAccountType.CREDIT && it.creditProfile?.limitSourceAccountId == null }
            .sortedBy { if (it.account_id == accountId) 0 else 1 }
            .forEach { value -> add(buildJsonObject {
                put("id", value.id); put("name", value.name); put("currencyCode", value.currency.code)
                put("accountId", value.account_id); put("accountName", names[value.account_id].orEmpty())
                put("label", "${names[value.account_id].orEmpty()} · ${value.name}")
                put("creditLimit", value.creditProfile?.creditLimitMinor?.let {
                    DecimalRules.format_units(it, value.currency.fraction_digits) })
            }) }
    }

    private suspend fun saveAccount(sessionId: String, id: Long?, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        // A page from before the statement-day switch sends none: the card keeps what it has.
        val cashRows = reads.snapshot().cash.associateBy { it.id }
        val profiles = cashRows.mapValues { it.value.creditProfile }
        val changes = body["cashChanges"]?.jsonArray?.map { value ->
            val row = value.jsonObject
            val currency = row.currency()
            val type = row.optionalText("type")?.let(BalanceAccountType::valueOf) ?: BalanceAccountType.SAVINGS
            val credit = if (type == BalanceAccountType.CREDIT) {
                val value = row["credit"]?.jsonObject ?: throw IllegalArgumentException()
                val source = value.optionalLong("limitSourceAccountId")
                // A source in another currency takes the ratio as typed or as this card's limit; without either the
                // card keeps the ratio it has while its source stays.
                val ratio = value.optionalText("limitRatio")?.let { parsed("limitRatio") { DecimalRules.parse_e8(it, positive = true) } }
                    ?: value.optionalText("ratioLimit")?.let { text ->
                        val sourceRow = source?.let(cashRows::get) ?: throw DomainException(ErrorCode.CREDIT_SOURCE_INVALID)
                        CreditLimitRatio.fromLimits(sourceRow.creditProfile?.creditLimitMinor
                            ?: throw DomainException(ErrorCode.CREDIT_SOURCE_INVALID), sourceRow.currency,
                            parsed("ratioLimit") { DecimalRules.parse_minor(text, currency, positive = true) }, currency)
                    }
                val due = value["dueRule"]?.jsonObject ?: throw IllegalArgumentException()
                CreditAccountInput(
                    if (source == null) value.minor("creditLimit", currency) else null,
                    value.long("statementDay").toInt(),
                    when (due.text("type")) {
                        "AFTER_STATEMENT_DAYS" -> CreditDueRule.AfterStatementDays(due.long("value").toInt())
                        "FIXED_DAY_OF_MONTH" -> CreditDueRule.FixedDayOfMonth(due.long("value").toInt())
                        else -> throw IllegalArgumentException()
                    }, source,
                    value.optionalBoolean("statementDayIncluded")
                        ?: row.optionalLong("cashAccountId")?.let { profiles[it]?.statementDayIncluded } ?: true,
                    ratio)
            } else null
            CashBalanceChange(currency.code, row.signedMinor("balance", currency),
                row.optionalLong("expectedRevision"), row.optionalLong("cashAccountId"),
                row.optionalText("name") ?: currency.code, row.optionalText("note").orEmpty(), type, credit,
                includeInAvailableCash = row.optionalBoolean("includeInAvailableCash"), showOnAccountsPage = row.optionalBoolean("showOnAccountsPage"))
        }.orEmpty()
        return save(sessionId, body, SaveAccount(body.operationId(), id, body.optionalLong("expectedRevision"),
            body.text("name"), body.optionalText("note").orEmpty(), changes, iconChange(body),
            body.optionalBoolean("showDepositSummary"), body.optionalBoolean("showInvestmentSummary"),
            groupId = body.optionalLong("groupId")))
    }

    private fun icon(value: AccountIcon) = buildJsonObject {
        put("type", value.type.name); put("value", value.value)
    }

    private fun iconChange(body: JsonObject): AccountIconChange? {
        val value = body["iconChange"]?.takeUnless { it == JsonNull }?.jsonObject ?: return null
        return when (value.text("type")) {
            "SYMBOL" -> AccountIconChange(AccountIcon(AccountIconType.SYMBOL, value.text("value")))
            "IMAGE" -> {
                val encoded = value["imageBase64"]?.jsonPrimitive?.takeIf { it.isString }?.content
                    ?: throw IllegalArgumentException()
                require(encoded.length <= ((AccountSymbols.MAX_IMAGE_BYTES + 2) / 3) * 4)
                val bytes = java.util.Base64.getDecoder().decode(encoded)
                require(bytes.size <= AccountSymbols.MAX_IMAGE_BYTES)
                val key = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                AccountIconChange(AccountIcon(AccountIconType.IMAGE, key), bytes)
            }
            else -> throw IllegalArgumentException()
        }
    }

    private suspend fun deleteBalanceAccount(sessionId: String, id: Long, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        return save(sessionId, body, DeleteBalanceAccount(body.operationId(), body.long("accountId"), id,
            body.long("expectedRevision"), DeletionConfirmation(body.text("ticket"), body.text("code"))))
    }

    private suspend fun records(request: WebHttpRequest): WebHttpResponse {
        val query = query(request.query)
        val cursor = query["cursor"]?.let { value ->
            val split = value.split('|', limit = 2)
            if (split.size != 2) throw IllegalArgumentException()
            WebRecordCursor(split[0].toLong(), split[1])
        }
        val zone = ledgerZone
        val fromMs = query["fromDay"]?.takeIf { it.isNotBlank() }?.let { day ->
            LocalDate.parse(day).atStartOfDay(zone).toInstant().toEpochMilli()
        } ?: query["from"]?.toLongOrNull()
        val toMs = query["toDay"]?.takeIf { it.isNotBlank() }?.let { day ->
            LocalDate.parse(day).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
        } ?: query["to"]?.toLongOrNull()
        val page = reads.records(WebRecordFilter(
            fromMs = fromMs,
            toMs = toMs,
            accountId = query["accountId"]?.toLongOrNull(),
            kind = query["type"]?.uppercase()?.let(WebRecordKind::valueOf),
            query = query["query"].orEmpty(),
            cursor = cursor,
            pageSize = query["pageSize"]?.toIntOrNull() ?: 50))
        return success(buildJsonObject {
            put("dataGeneration", reads.generation())
            put("items", buildJsonArray { page.items.forEach { add(record(it)) } })
            put("nextCursor", page.nextCursor?.let { "${it.businessAtMs}|${it.stableKey}" })
        })
    }

    private fun JsonObject.occurredAtMs(): Long =
        optionalText("occurredAtLocal")?.takeIf { it.isNotBlank() }?.let { raw ->
            LocalDateTime.parse(raw).atZone(ledgerZone).toInstant().toEpochMilli()
        } ?: long("occurredAtMs")

    private suspend fun editCashEntry(sessionId: String, id: Long, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        val currency = body.currency()
        return save(sessionId, body, EditCashEntry(body.operationId(), id, body.long("expectedRevision"),
            body.signedMinor("amount", currency), body.occurredAtMs(),
            body.optionalText("note").orEmpty()))
    }

    /** Only a hand-made balance adjustment can be deleted; the command refuses entries a bill or trade made. */
    private suspend fun deleteCashEntry(sessionId: String, id: Long, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        return save(sessionId, body, DeleteCashEntry(body.operationId(), id, body.long("expectedRevision")))
    }

    private suspend fun assetTypes(): WebHttpResponse = success(buildJsonObject {
        put("dataGeneration", reads.generation())
        put("items", buildJsonArray { reads.assetTypes().forEach { add(buildJsonObject {
            put("id", it.id); put("name", it.name); put("isDefault", it.isDefault)
        }) } })
    })

    private suspend fun saveAssetType(sessionId: String, id: Long?, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        return save(sessionId, body, SaveAssetType(body.operationId(), id, body.text("name")))
    }

    private suspend fun instruments(): WebHttpResponse {
        val snapshot = reads.snapshot()
        return success(buildJsonObject {
            put("dataGeneration", reads.generation())
            put("items", buildJsonArray { snapshot.instruments.forEach { add(instrument(it)) } })
        })
    }

    /** The price trend the phone draws: the last price of each of the latest days that have one, oldest first. */
    private suspend fun instrumentPrices(id: Long): WebHttpResponse {
        if (reads.snapshot().instruments.none { it.id == id }) return failure(404, "NOT_FOUND")
        val points = sessions.webAdminPriceHistory(id).sortedBy { it.atMs }
        return success(buildJsonObject {
            put("dataGeneration", reads.generation())
            // source: MANUAL, TRADE, EODHD or FINNHUB, so the page can name the services its chart shows.
            put("items", buildJsonArray { points.forEach { add(buildJsonObject {
                put("atMs", it.atMs); put("price", DecimalRules.format_units(it.priceE5, 5)); put("source", it.source.name) }) } })
        })
    }

    private suspend fun saveInstrument(sessionId: String, id: Long?, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        val command = SaveInstrument(body.operationId(), id, body.optionalLong("expectedRevision"),
            body.text("name"), body.text("symbol"), body.long("typeId"), body.text("currencyCode"),
            body.units("currentPrice", 5), body.optionalBoolean("currencyPriceConfirmed") ?: false)
        return save(sessionId, body, command)
    }

    private suspend fun updateInstrumentPrices(sessionId: String, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        val changes = (body["changes"]?.jsonArray ?: throw IllegalArgumentException()).map {
            val row = it.jsonObject
            InstrumentPriceChange(row.long("instrumentId"), row.long("expectedRevision"),
                row.units("price", 5))
        }
        return save(sessionId, body, UpdateInstrumentPrices(body.operationId(), changes))
    }

    private suspend fun positions(): WebHttpResponse {
        val snapshot = reads.snapshot()
        return success(buildJsonObject {
            put("dataGeneration", reads.generation())
            put("items", buildJsonArray { snapshot.positions.forEach { add(position(it)) } })
        })
    }

    private suspend fun position(id: Long): WebHttpResponse {
        val value = reads.snapshot().positions.firstOrNull { it.id == id } ?: return failure(404, "NOT_FOUND")
        val trades = sessions.webAdminReads().records(WebRecordFilter(kind = WebRecordKind.TRADE,
            accountId = value.account_id, childId = id, pageSize = 100))
        return success(buildJsonObject {
            put("dataGeneration", reads.generation())
            put("position", position(value))
            put("trades", buildJsonArray { trades.items.forEach { add(record(it)) } })
            put("nextCursor", trades.nextCursor?.let { "${it.businessAtMs}|${it.stableKey}" })
        })
    }

    private suspend fun positionTrades(id: Long, request: WebHttpRequest): WebHttpResponse {
        val value = reads.snapshot().positions.firstOrNull { it.id == id } ?: return failure(404, "NOT_FOUND")
        val values = query(request.query)
        val cursor = values["cursor"]?.let { encoded ->
            val split = encoded.split('|', limit = 2)
            if (split.size != 2) throw IllegalArgumentException()
            WebRecordCursor(split[0].toLong(), split[1])
        }
        val page = reads.records(WebRecordFilter(kind = WebRecordKind.TRADE, accountId = value.account_id,
            childId = id, cursor = cursor, pageSize = values["pageSize"]?.toIntOrNull() ?: 50))
        return success(buildJsonObject {
            put("dataGeneration", reads.generation())
            put("items", buildJsonArray { page.items.forEach { add(record(it)) } })
            put("nextCursor", page.nextCursor?.let { "${it.businessAtMs}|${it.stableKey}" })
        })
    }

    private suspend fun createPosition(sessionId: String, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        return save(sessionId, body, CreateInvestmentPosition(body.operationId(), body.long("accountId"),
            body.long("instrumentId")))
    }

    private suspend fun recordTrade(sessionId: String, positionId: Long, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        val currency = body.currency()
        return save(sessionId, body, RecordInvestmentTrade(body.operationId(), positionId,
            Direction.valueOf(body.text("direction").uppercase()), body.units("quantity", 8, true),
            body.units("executionPrice", 8, true), body.occurredAtMs(),
            body.optionalBoolean("cashLinked") ?: false, body.optionalLong("cashAccountId"),
            parsed("fee") { DecimalRules.parse_minor(body.optionalText("fee") ?: "0", currency) },
            body.optionalLong("accountId"), body.optionalLong("instrumentId"),
            setAsCurrentPrice = body.optionalBoolean("setAsCurrentPrice") ?: false))
    }

    private suspend fun editTrade(sessionId: String, id: Long, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        val currency = body.currency()
        return save(sessionId, body, EditInvestmentTrade(body.operationId(), id, body.long("expectedRevision"),
            Direction.valueOf(body.text("direction").uppercase()), body.units("quantity", 8, true),
            body.units("executionPrice", 8, true), body.occurredAtMs(),
            body.optionalBoolean("cashLinked") ?: false, body.optionalLong("cashAccountId"),
            parsed("fee") { DecimalRules.parse_minor(body.optionalText("fee") ?: "0", currency) }))
    }

    private suspend fun deleteTrade(sessionId: String, id: Long, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        return save(sessionId, body, DeleteInvestmentTrade(body.operationId(), id, body.long("expectedRevision")))
    }

    private suspend fun openDeposit(sessionId: String, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        val currency = body.currency()
        return save(sessionId, body, OpenTermDeposit(body.operationId(), body.long("accountId"), currency.code,
            body.minor("principal", currency, true),
            body.units("annualRatePercent", 8), body.long("startEpochDay"),
            body.long("endEpochDay"), body.optionalBoolean("cashLinked") ?: false,
            body.optionalLong("cashAccountId")))
    }

    private suspend fun editDeposit(sessionId: String, id: Long, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        val currency = body.currency()
        return save(sessionId, body, EditTermDeposit(body.operationId(), id, body.long("expectedRevision"),
            body.minor("principal", currency, true),
            body.units("annualRatePercent", 8), body.long("startEpochDay"),
            body.long("endEpochDay"), body.optionalBoolean("openCashLinked") ?: false,
            body.optionalBoolean("closeCashLinked"), body.optionalLong("openCashAccountId"),
            body.optionalLong("closeCashAccountId")))
    }

    /** Open or settled; the cash its opening and settling moved goes back, as on the phone. */
    private suspend fun deleteDeposit(sessionId: String, id: Long, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        return save(sessionId, body, DeleteTermDeposit(body.operationId(), id, body.long("expectedRevision")))
    }

    private suspend fun closeDeposit(sessionId: String, id: Long, request: WebHttpRequest): WebHttpResponse {
        val body = body(request)
        return save(sessionId, body, CloseTermDeposit(body.operationId(), id,
            body.optionalBoolean("cashLinked") ?: false, body.optionalLong("cashAccountId")))
    }

    private suspend fun operationResult(sessionId: String, operationId: String): WebHttpResponse {
        UUID.fromString(operationId)
        val result = sessions.webOperationResult(sessionId, operationId) ?: return failure(404, "NOT_FOUND")
        return success(buildJsonObject { put("status", "saved"); put("kind", result.kind); put("id", result.id)
            put("operationId", operationId); put("dataGeneration", reads.generation()) })
    }

    private suspend fun statisticsSummary(): WebHttpResponse {
        val value = reads.currentStatistics()
        return success(buildJsonObject {
            put("dataGeneration", reads.generation()); put("currency", value.currency?.code)
            put("totalAssets", value.totalAssets?.let(::decimal)); put("availableCash", value.availableCash?.let(::decimal))
            put("investmentValue", value.investmentValue?.let(::decimal))
            put("monthlyChange", value.monthlyChange.value?.let(::decimal)); put("complete", value.complete)
        })
    }

    private suspend fun statisticsHistory(request: WebHttpRequest): WebHttpResponse {
        val values = query(request.query)
        val granularity = StatisticsGranularity.valueOf(values["granularity"]?.uppercase() ?: "DAILY")
        val today = LocalDate.now(ledgerZone)
        val period = StatisticsPeriod(
            granularity = granularity,
            year = values["year"]?.toIntOrNull() ?: today.year,
            month = if (granularity == StatisticsGranularity.DAILY) {
                values["month"]?.toIntOrNull() ?: today.monthValue
            } else null
        )
        val metric = StatisticsMetric.valueOf(values["metric"]?.uppercase() ?: "TOTAL_ASSETS")
        val series = reads.statisticsSeries(StatisticsRequest(metric, period))
        return success(buildJsonObject {
            put("dataGeneration", reads.generation()); put("currency", series.currency?.code)
            put("items", buildJsonArray { series.points.forEach { point -> add(buildJsonObject {
                put("date", point.date.toString()); put("value", point.value?.let(::decimal))
                put("reliable", point.reliable); put("future", point.future)
            }) } })
        })
    }

    private suspend fun distributions(): WebHttpResponse {
        val snapshot = reads.snapshot()
        val distribution = dev.valnook.domain.calculation.AssetDistribution.calculate(snapshot)
        fun parts(values: List<dev.valnook.domain.calculation.DistributionPart>) = buildJsonArray {
            values.forEach { part -> add(buildJsonObject {
                put("label", part.label); put("value", decimal(part.value))
                part.native?.let { put("native", decimal(it)) }
            }) }
        }
        return success(buildJsonObject {
            put("dataGeneration", reads.generation()); put("currency", distribution.currency?.code)
            put("accounts", parts(distribution.accounts))
            put("assetTypes", parts(distribution.assetTypes)); put("currencies", parts(distribution.currencies))
        })
    }

    private suspend fun save(sessionId: String, body: JsonObject, command: FinancialCommand): WebHttpResponse {
        val receipt = sessions.executeWebCommand(sessionId, body.long("dataGeneration"), command)
        onDataChanged(receipt.dataGeneration)
        return success(buildJsonObject {
            put("status", "saved"); put("revision", body.optionalLong("expectedRevision")?.plus(1))
            put("kind", receipt.result.kind); put("id", receipt.result.id)
            put("operationId", command.operation_id); put("dataGeneration", receipt.dataGeneration)
        })
    }

    /** A sub-account; a credit one with its [cycle] (this cycle and the last statement) when it has one. */
    private fun cash(value: CashAccount, snapshot: AssetSnapshot, cycle: CreditCycleSummary? = null) = buildJsonObject {
        put("includeInAvailableCash", value.includeInAvailableCash); put("showOnAccountsPage", value.showOnAccountsPage)
        put("id", value.id); put("accountId", value.account_id); put("revision", value.revision)
        put("name", value.name); put("note", value.note); put("currencyCode", value.currency.code)
        put("balance", DecimalRules.format_units(value.balance_minor, value.currency.fraction_digits))
        put("currencyLocked", value.currencyLocked)
        put("type", value.type.name)
        if (value.creditProfile == null) put("credit", JsonNull) else {
            val profile = requireNotNull(value.creditProfile)
            val today = LocalDate.now(ledgerZone)
            val summary = runCatching { CreditLimitCalculator.calculate(value.id, snapshot.cash, today.toEpochDay()) }.getOrNull()
            val billing = CreditBillingCalendar.calculate(today, profile.statementDay, profile.dueRule)
            val source = profile.limitSourceAccountId?.let { id -> snapshot.cash.firstOrNull { it.id == id } }
            put("credit", buildJsonObject {
                put("limitSourceAccountId", profile.limitSourceAccountId)
                // The source in any main account, as "account · card"; a ratio only with a source in another currency.
                put("limitSourceName", source?.let { from ->
                    "${snapshot.accounts.firstOrNull { it.id == from.account_id }?.name.orEmpty()} · ${from.name}" })
                put("limitSourceCurrencyCode", source?.currency?.code)
                put("limitRatio", profile.limitRatioE8?.let(CreditLimitRatio::format))
                put("sharedCount", summary?.takeIf { it.rootAccountId == value.id }?.sharedWithCount ?: 0)
                put("conversions", buildJsonArray {
                    summary?.takeIf { it.ratioE8 == null }?.conversions?.forEach { conversion -> add(buildJsonObject {
                        put("currencyCode", conversion.currency.code); put("ratio", CreditLimitRatio.format(conversion.ratioE8))
                    }) }
                })
                put("creditLimit", profile.creditLimitMinor?.let {
                    DecimalRules.format_units(it, value.currency.fraction_digits) })
                put("statementDay", profile.statementDay)
                put("statementDayIncluded", profile.statementDayIncluded)
                put("dueRule", buildJsonObject {
                    put("type", if (profile.dueRule is CreditDueRule.FixedDayOfMonth)
                        "FIXED_DAY_OF_MONTH" else "AFTER_STATEMENT_DAYS")
                    put("value", profile.dueRule.value)
                })
                put("used", summary?.usedLimitMinor?.movePointLeft(value.currency.fraction_digits)?.let(::decimal))
                put("available", summary?.availableLimitMinor?.movePointLeft(value.currency.fraction_digits)?.let(::decimal))
                put("totalLimit", summary?.totalLimitMinor?.movePointLeft(value.currency.fraction_digits)?.let(::decimal))
                put("overLimit", summary?.overLimitMinor?.movePointLeft(value.currency.fraction_digits)?.let(::decimal))
                put("focus", billing.focus.name); put("focusDate", billing.focusDate.toString())
                put("daysRemaining", billing.daysRemaining)
                put("cycle", cycle?.let { cycleJson(it, value.currency.fraction_digits) } ?: JsonNull)
            })
        }
    }

    /** Amounts in the card's currency, positive; what the last statement left owing is null before the card existed. */
    private fun cycleJson(summary: CreditCycleSummary, digits: Int) = buildJsonObject {
        fun amount(minor: Long) = DecimalRules.format_units(minor, digits)
        fun JsonObjectBuilder.dates(cycle: CreditCycle) {
            put("start", cycle.start.toString()); put("end", cycle.end.toString())
            put("statement", cycle.statement.toString()); put("due", cycle.due.toString())
        }
        val totals = summary.currentTotals
        put("current", buildJsonObject {
            dates(summary.current)
            put("spent", amount(totals.spentMinor)); put("refunded", amount(totals.refundedMinor))
            put("repaid", amount(totals.repaidMinor)); put("netSpent", amount(totals.netSpentMinor))
        })
        put("previous", buildJsonObject {
            dates(summary.previous)
            put("owed", summary.previousOwedMinor?.let(::amount)); put("repaid", amount(summary.previousRepaidMinor))
            put("remaining", summary.previousRemainingMinor?.let(::amount))
        })
    }

    private fun deposit(value: TermDeposit) = buildJsonObject {
        put("id", value.id); put("accountId", value.account_id); put("revision", value.revision)
        put("currencyCode", value.currency.code)
        put("principal", DecimalRules.format_units(value.principal_minor, value.currency.fraction_digits))
        put("annualRatePercent", DecimalRules.format_units(value.annual_rate_percent_e8, 8))
        put("startEpochDay", value.start_epoch_day); put("endEpochDay", value.end_epoch_day)
        put("startDate", LocalDate.ofEpochDay(value.start_epoch_day).toString())
        put("endDate", LocalDate.ofEpochDay(value.end_epoch_day).toString())
        put("expectedInterest", DecimalRules.format_units(value.expected_interest_minor, value.currency.fraction_digits))
        put("closed", value.closed); put("openCashLinked", value.open_cash_linked)
        put("closeCashLinked", value.close_cash_linked); put("openCashAccountId", value.openCashAccountId)
        put("closeCashAccountId", value.closeCashAccountId)
    }

    private fun instrument(value: Instrument) = buildJsonObject {
        put("id", value.id); put("revision", value.revision); put("name", value.name); put("symbol", value.symbol)
        put("typeId", value.typeId); put("typeName", value.typeName); put("currencyCode", value.currency.code)
        put("currentPrice", DecimalRules.format_units(value.currentPriceE5, 5)); put("priceUpdatedAtMs", value.priceUpdatedAtMs)
        put("currencyLocked", value.currencyLocked); put("symbolLocked", value.symbolLocked)
        // AUTO: Finnhub updates the price daily and it cannot be set by hand. LINKED: it has a service code, but is not
        // updated daily now; the phone gets closes from EODHD when asked. MANUAL: no code. The phone sets the codes.
        val link = value.quoteLink
        put("priceSource", when { value.priceSynced -> "AUTO"; link != null -> "LINKED"; else -> "MANUAL" })
        put("eodhdSymbol", link?.eodhdSymbol); put("finnhubSymbol", link?.finnhubSymbol)
        // A close is dated by its trading day, stored as that day's start in the phone's zone; the browser may be in
        // another zone, so the day is named here.
        val quoted = value.priceSource == PriceSource.EODHD || value.priceSource == PriceSource.FINNHUB
        put("closeSource", if (quoted) value.priceSource.name else null)
        put("closeDate", if (quoted) Instant.ofEpochMilli(value.priceUpdatedAtMs).atZone(ledgerZone).toLocalDate().toString()
            else null)
    }

    private fun position(value: Investment) = buildJsonObject {
        val profit = InvestmentProfitCalculator.fromReadModel(value)
        put("id", value.id); put("revision", value.revision); put("accountId", value.account_id)
        put("instrumentId", value.instrumentId); put("name", value.name); put("symbol", value.symbol)
        put("typeName", value.type_name); put("currencyCode", value.currency.code)
        put("quantity", DecimalRules.format_e8(value.holding_quantity_e8))
        put("currentPrice", DecimalRules.format_e8(value.current_price_e8))
        put("marketValue", decimal(AssetValuation.marketValue(value)))
        put("averageCost", profit.average_cost?.let(::decimal)); put("remainingCost", profit.remainingCost?.let(::decimal))
        put("realized", profit.realized?.let(::decimal)); put("unrealized", profit.unrealized?.let(::decimal))
        put("unrealizedPercent", profit.unrealizedPercent?.let(::decimal)); put("chronologyValid", profit.chronology_valid)
        put("lastActivityAtMs", value.last_activity_at_ms); put("closed", value.isClosed)
    }

    private fun record(value: WebRecord) = buildJsonObject {
        put("kind", value.kind.name); put("id", value.id); put("revision", value.revision)
        put("businessAtMs", value.businessAtMs); put("accountId", value.accountId); put("accountName", value.accountName)
        put("childId", value.childId); put("childName", value.childName); put("action", value.action)
        put("objectName", value.objectName); put("amount", value.amount); put("currencyCode", value.currencyCode)
        put("quantity", value.quantity); put("unitPrice", value.unitPrice); put("fee", value.fee)
        put("cashLinked", value.cashLinked); put("linkedCashAccountId", value.linkedCashAccountId)
        put("sourceId", value.sourceId); put("sourceParentId", value.sourceParentId)
        put("note", value.note); put("updatedAtMs", value.updatedAtMs)
        put("bill", value.bill?.let { b -> buildJsonObject {
            put("type", b.type); put("note", b.note); put("categoryId", b.categoryId); put("subCategoryId", b.subCategoryId)
            put("transferKind", b.transferKind); put("counterparty", b.counterparty); put("parentNote", b.parentNote)
            put("tagIds", buildJsonArray { b.tagIds.forEach { add(it) } })
            put("recurringId", b.recurringId); put("recurringName", b.recurringName); put("recurringIndex", b.recurringIndex)
        } } ?: JsonNull)
    }

    private fun body(request: WebHttpRequest): JsonObject {
        val value = Json.parseToJsonElement(request.body.toString(Charsets.UTF_8))
        if (depth(value) > 16) throw IllegalArgumentException()
        return value.jsonObject
    }

    private fun depth(value: JsonElement): Int = when (value) {
        is JsonArray -> 1 + (value.maxOfOrNull(::depth) ?: 0)
        is JsonObject -> 1 + (value.values.maxOfOrNull(::depth) ?: 0)
        else -> 1
    }

    private fun query(value: String): Map<String, String> {
        if (value.isBlank()) return emptyMap()
        return value.split('&').associate { part ->
            val pieces = part.split('=', limit = 2)
            URLDecoder.decode(pieces[0], StandardCharsets.UTF_8) to
                URLDecoder.decode(pieces.getOrElse(1) { "" }, StandardCharsets.UTF_8)
        }
    }

    private fun JsonObject.operationId(): String = text("operationId").also(UUID::fromString)
    private fun JsonObject.text(name: String): String = this[name]?.jsonPrimitive?.content
        ?.takeIf { it.length <= 500 } ?: throw FieldError(name)
    private fun JsonObject.optionalText(name: String): String? = this[name]?.let {
        if (it is JsonNull) null else it.jsonPrimitive.content.takeIf { value -> value.length <= if (name == "note") 2000 else 500 }
            ?: throw FieldError(name)
    }
    private fun JsonObject.long(name: String): Long = this[name]?.jsonPrimitive?.longOrNull ?: throw FieldError(name)
    private fun JsonObject.optionalLong(name: String): Long? = this[name]?.let {
        if (it is JsonNull) null else it.jsonPrimitive.longOrNull ?: throw FieldError(name)
    }
    private fun JsonObject.longs(name: String): List<Long> = (this[name] as? JsonArray ?: throw FieldError(name))
        .map { it.jsonPrimitive.longOrNull ?: throw FieldError(name) }
    private fun JsonObject.optionalBoolean(name: String): Boolean? = this[name]?.let {
        if (it is JsonNull) null else it.jsonPrimitive.booleanOrNull ?: throw FieldError(name)
    }
    private fun JsonObject.currency(name: String = "currencyCode"): Currency = parsed(name) { Currency.of(text(name)) }
    private fun JsonObject.minor(name: String, currency: Currency, positive: Boolean = false): Long =
        parsed(name) { DecimalRules.parse_minor(text(name), currency, positive) }
    private fun JsonObject.signedMinor(name: String, currency: Currency): Long =
        parsed(name) { DecimalRules.parse_signed_minor(text(name), currency) }
    private fun JsonObject.units(name: String, scale: Int, positive: Boolean = false): Long =
        parsed(name) { DecimalRules.parse_units(text(name), scale, positive) }

    /**
     * Runs [parse] for the request field [name]: a value it refuses (format, decimal places, sign, range, currency)
     * is answered with that field's JSON name, so the page can point at the input the user typed it in.
     */
    private inline fun <T> parsed(name: String, parse: () -> T): T = try {
        parse()
    } catch (error: DomainException) {
        throw FieldError(name, error.code)
    }

    private fun success(value: JsonObject) = WebHttpResponse(200, "application/json; charset=utf-8", value.toString())

    /** [field]: the JSON name of the request field that was refused, when one was. */
    private fun failure(status: Int, code: String, refresh: Boolean = false, field: String? = null) = WebHttpResponse(status,
        "application/json; charset=utf-8", buildJsonObject { put("error", buildJsonObject {
            put("code", code); put("messageKey", code.lowercase()); put("refreshRequired", refresh)
            if (field != null) put("field", field)
        }) }.toString())

    private fun domainError(code: ErrorCode): WebHttpResponse = when (code) {
        ErrorCode.SESSION_EXPIRED -> failure(401, code.name, true)
        ErrorCode.NOT_FOUND -> failure(404, code.name)
        ErrorCode.STALE_RECORD, ErrorCode.STALE_BALANCE, ErrorCode.OPERATION_CONFLICT,
        ErrorCode.HISTORY_CONFLICT -> failure(409, code.name, true)
        ErrorCode.WEB_ADMIN_ACTIVE, ErrorCode.MAINTENANCE_ACTIVE -> failure(423, code.name)
        ErrorCode.CURRENCY_LOCKED, ErrorCode.SYMBOL_LOCKED, ErrorCode.INSUFFICIENT_CASH,
        ErrorCode.INSUFFICIENT_HOLDING, ErrorCode.CASH_ACCOUNT_IN_USE, ErrorCode.ALREADY_CLOSED,
        ErrorCode.CREDIT_SOURCE_INVALID, ErrorCode.CREDIT_SOURCE_CURRENCY,
        ErrorCode.CREDIT_SOURCE_CHAIN,
        ErrorCode.CREDIT_SOURCE_CYCLE, ErrorCode.CREDIT_LIMIT_IN_USE,
        ErrorCode.PRICE_SYNCED ->
            failure(409, code.name)
        else -> failure(400, code.name)
    }

    private fun webError(error: WebAdminError): WebHttpResponse = when (error) {
        WebAdminError.SESSION_BUSY -> failure(409, error.name)
        WebAdminError.MAINTENANCE_ACTIVE -> failure(423, error.name)
        else -> failure(500, error.name)
    }

    private fun decimal(value: BigDecimal): String = value.stripTrailingZeros().toPlainString()

    private companion object {
        val ACCOUNT = Regex("/api/v1/accounts/([0-9]+)")
        val BALANCE_ACCOUNT = Regex("/api/v1/balance-accounts/([0-9]+)")
        val ACCOUNT_GROUP = Regex("/api/v1/account-groups/([0-9]+)")
        val ACCOUNT_GROUP_ACCOUNTS = Regex("/api/v1/account-groups/([0-9]+)/accounts")
        val ACCOUNT_GROUP_ORDER = Regex("/api/v1/account-groups/([0-9]+)/accounts/order")
        val CASH_ENTRY = Regex("/api/v1/cash-entries/([0-9]+)")
        val ASSET_TYPE = Regex("/api/v1/asset-types/([0-9]+)")
        val INSTRUMENT = Regex("/api/v1/instruments/([0-9]+)")
        val INSTRUMENT_PRICES = Regex("/api/v1/instruments/([0-9]+)/prices")
        val POSITION = Regex("/api/v1/positions/([0-9]+)")
        val POSITION_TRADES = Regex("/api/v1/positions/([0-9]+)/trades")
        val TRADE = Regex("/api/v1/trades/([0-9]+)")
        val DEPOSIT = Regex("/api/v1/deposits/([0-9]+)")
        val DEPOSIT_CLOSE = Regex("/api/v1/deposits/([0-9]+)/close")
        val OPERATION = Regex("/api/v1/operations/([0-9a-fA-F-]{36})")
    }
}

/** A request field the phone could not take, by its JSON name; answered as [code] with that name. */
private class FieldError(val field: String, val code: ErrorCode = ErrorCode.FORMAT) : RuntimeException(field)

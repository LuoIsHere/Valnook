package dev.valnook.data

import dev.valnook.data.database.DATABASE_SCHEMA_VERSION
import dev.valnook.data.database.ValnookDatabase
import dev.valnook.data.portability.AppBuildInfo
import dev.valnook.domain.model.Direction
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import dev.valnook.domain.repository.CreateInvestmentPosition
import dev.valnook.domain.repository.FinancialCommands
import dev.valnook.domain.repository.RecordInvestmentTrade
import dev.valnook.domain.repository.SaveAccount
import dev.valnook.domain.repository.SaveAssetType
import dev.valnook.domain.repository.SaveInstrument
import java.util.UUID
import org.junit.Assert.assertEquals

/**
 * A build of the current database schema, as the app itself is: backups it makes and reads go through the same
 * compatibility checks as in the app. Tests about older or newer builds name those versions themselves.
 */
internal fun testBuild(label: String = "test") =
    AppBuildInfo("valnook", "0.0.20", 20, "20261206.1", label, DATABASE_SCHEMA_VERSION)

internal fun testOperationId():String=UUID.randomUUID().toString()

internal suspend fun FinancialCommands.testAccount(name:String="A",note:String=""):Long=
    execute(SaveAccount(testOperationId(),null,null,name,note,emptyList())).id

internal suspend fun FinancialCommands.testType(name:String="类型"):Long=
    execute(SaveAssetType(testOperationId(),null,name)).id

internal suspend fun FinancialCommands.testInstrument(name:String,symbol:String,typeId:Long,
    currencyCode:String,currentPriceE8:Long):Long=execute(SaveInstrument(testOperationId(),null,null,
    name,symbol,typeId,currencyCode,currentPriceE8/1_000L)).id

internal suspend fun FinancialCommands.testInvestment(accountId:Long,name:String,symbol:String,typeId:Long,
    currencyCode:String,quantityE8:Long,currentPriceE8:Long,costPriceE8:Long?):Long {
    val instrumentId=testInstrument(name,symbol,typeId,currencyCode,currentPriceE8)
    val positionId = execute(CreateInvestmentPosition(testOperationId(), accountId, instrumentId)).id
    if (quantityE8 > 0) execute(RecordInvestmentTrade(testOperationId(), positionId, Direction.BUY,
        quantityE8, requireNotNull(costPriceE8), Long.MIN_VALUE, false))
    return positionId
}

internal suspend fun FinancialCommands.testUpdatePrice(database:ValnookDatabase,positionId:Long,
    currentPriceE8:Long) {
    val position=requireNotNull(database.positions().investment(positionId))
    val instrument=requireNotNull(database.instruments().instrument(position.instrument_id))
    execute(SaveInstrument(testOperationId(),instrument.id,instrument.revision,instrument.name,
        instrument.symbol,instrument.asset_type_id,instrument.currency_code,currentPriceE8/1_000L))
}

/** Runs [block], which must throw a [T]; returns what it threw for further checks. */
internal inline fun <reified T : Throwable> expectFailure(block: () -> Unit): T {
    try {
        block()
    } catch (error: Throwable) {
        if (error is T) return error
        throw AssertionError("Expected ${T::class.java.simpleName} but got $error", error)
    }
    throw AssertionError("Expected ${T::class.java.simpleName} but nothing was thrown")
}

/** Runs [block], which must be refused with [code]. */
internal inline fun expectDomainError(code: ErrorCode, block: () -> Unit) {
    assertEquals(code, expectFailure<DomainException>(block).code)
}

/** Runs [block], which must refuse an archive with [code]. */
internal inline fun expectPortabilityError(code: PortabilityErrorCode, block: () -> Unit) {
    assertEquals(code, expectFailure<PortabilityException>(block).errorCode)
}

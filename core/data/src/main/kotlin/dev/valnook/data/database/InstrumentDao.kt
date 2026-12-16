package dev.valnook.data.database

import androidx.room.*
import dev.valnook.domain.model.AssetTypeRules
import kotlinx.coroutines.flow.Flow

/**
 * An instrument with its class, its price-service codes if it has any, whether its price updates daily now
 * ([QuoteDao.priceSynced]), and where its newest price came from.
 */
const val INSTRUMENT_PROJECTION = "SELECT s.*,t.name AS type_name,q.eodhd_symbol AS quote_eodhd_symbol," +
    "q.finnhub_symbol AS quote_finnhub_symbol,q.auto_update AS quote_auto_update," +
    "q.eodhd_currency AS quote_eodhd_currency," +
    "(COALESCE(q.auto_update,0)=1 AND EXISTS(SELECT 1 FROM quote_local_state l WHERE l.id=1 AND l.auto_enabled=1)) " +
    "AS price_synced," +
    "(SELECT h.source FROM instrument_price_history h WHERE h.instrument_id=s.id AND h.is_deleted=0 " +
    "ORDER BY h.effective_at_ms DESC,h.id DESC LIMIT 1) AS latest_price_source " +
    "FROM instruments s JOIN asset_types t ON t.id=s.asset_type_id " +
    "LEFT JOIN instrument_quote_links q ON q.instrument_id=s.id"

@Dao
interface InstrumentDao {
    @Query(INSTRUMENT_PROJECTION + " ORDER BY s.name,s.id")
    fun instruments(): Flow<List<InstrumentWithType>>
    @Query(INSTRUMENT_PROJECTION + " WHERE s.id=:id")
    fun observeInstrument(id: Long): Flow<InstrumentWithType?>
    @Query("SELECT * FROM instruments WHERE id=:id")
    suspend fun instrument(id: Long): InstrumentEntity?
    @Insert suspend fun insertInstrument(value: InstrumentEntity): Long
    @Update suspend fun updateInstrument(value: InstrumentEntity): Int
    @Query("UPDATE instruments SET currency_locked=1 WHERE id=:id")
    suspend fun lockCurrency(id: Long): Int
    @Query("UPDATE instruments SET currency_locked=1,symbol_locked=1 WHERE id=:id")
    suspend fun lockTradeIdentity(id: Long): Int
    @Query("""UPDATE instruments SET current_price_e5=:price,price_updated_at_ms=:effective,
        revision=revision+1,updated_at_ms=:now WHERE id=:id""")
    suspend fun updateCurrentPriceFromHistory(id: Long, price: Long, effective: Long, now: Long): Int
    /** A change beside the row itself (its price-service codes): the revision moves, so stale edits fail. */
    @Query("UPDATE instruments SET revision=revision+1,updated_at_ms=:now WHERE id=:id AND revision=:expected")
    suspend fun touch(id: Long, expected: Long, now: Long): Int
    /** The default class last, after the user's own. */
    @Query("SELECT * FROM asset_types ORDER BY normalized_name='" + AssetTypeRules.DEFAULT_KEY + "',normalized_name,id")
    fun types(): Flow<List<TypeEntity>>
    @Query("SELECT * FROM asset_types WHERE id=:id")
    suspend fun type(id: Long): TypeEntity?
    @Query("SELECT id FROM asset_types WHERE normalized_name=:normalized")
    suspend fun type_by_name(normalized: String): Long?
    @Insert suspend fun insert_type(value: TypeEntity): Long
    @Query("UPDATE instruments SET asset_type_id=:target,revision=revision+1,updated_at_ms=:now WHERE asset_type_id=:source")
    suspend fun move_type(source: Long, target: Long, now: Long): Int
    @Query("DELETE FROM asset_types WHERE id=:id")
    suspend fun delete_type(id: Long): Int
    @Query("DELETE FROM demo_labels WHERE entity_kind='TYPE' AND entity_id=:id")
    suspend fun delete_type_labels(id: Long): Int
    @Query("UPDATE asset_types SET name=:name,normalized_name=:normalized,updated_at_ms=:now WHERE id=:id")
    suspend fun edit_type(id: Long, name: String, normalized: String, now: Long): Int
}

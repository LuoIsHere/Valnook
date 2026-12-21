package dev.valnook.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.database.*
import dev.valnook.data.portability.*
import dev.valnook.data.repository.*
import dev.valnook.domain.model.AppLanguage
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.repository.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.nio.ByteBuffer
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class WalletPrivateDataTest {
    private val context=ApplicationProvider.getApplicationContext<Context>()
    private val clock=Clock.fixed(Instant.parse("2026-10-08T04:00:00Z"),ZoneOffset.UTC)
    private lateinit var db:ValnookDatabase
    private lateinit var wallet:RoomWallet
    private lateinit var vault:LocalWalletPrivateRepository
    private val directoryName="wallet-private-test-${UUID.randomUUID()}"
    private val legacyName="$directoryName-legacy"
    private val fixture=WalletPrivateContent("TEST-ONLY-1234567890123456789012345678","PRIVATE-EXP","9876","8765",0xff1234abL,0xffa1b2c3L,showNumberSpacing=false,holder="PRIVATE HOLDER")
    @Before fun prepare(){
        db=Room.inMemoryDatabaseBuilder(context,ValnookDatabase::class.java).addCallback(ValnookDatabase.seed).build()
        wallet=RoomWallet(db,clock);vault=repository()
    }
    @After fun close(){
        db.close()
        File(context.noBackupFilesDir,directoryName).deleteRecursively();context.deleteSharedPreferences(directoryName)
        File(context.noBackupFilesDir,legacyName).deleteRecursively()
        java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null)
            deleteEntry("${context.packageName}.$directoryName");deleteEntry("${context.packageName}.$legacyName")}
    }
    /**
     * Its own files, keys and preferences, so no test sees another's. The key is not bound to the user here: the tests
     * that need a screen lock and the system prompt run only on request (WalletScreenLockTest).
     */
    private fun repository()=
        LocalWalletPrivateRepository(context,db,directoryName=directoryName,preferencesName=directoryName,
            legacyDirectoryName=legacyName,userAuthentication=false)
    /** Where an earlier app version kept card backs, under a key not bound to the user. */
    private fun legacy()=
        EncryptedPrivateRecords(File(context.noBackupFilesDir,legacyName),"${context.packageName}.$legacyName")
    /** Writes [write]'s plaintext for card [id] as an earlier app version stored it; links a token if it has none. */
    private suspend fun writeLegacyRecord(id:Long,write:DataOutputStream.()->Unit):String {
        val token=db.walletPrivateIdentity().token(id)
            ?:UUID.randomUUID().toString().also{db.walletPrivateIdentity().insert(WalletPrivateIdentity(id,it))}
        legacy().write(token,ByteArrayOutputStream().apply{DataOutputStream(this).use(write)}.toByteArray())
        return token
    }
    /** [value] in the plaintext layout the store uses now (version 3). */
    private fun version3(value:WalletPrivateContent):DataOutputStream.()->Unit = {
        writeInt(3);writeUTF(value.number);writeUTF(value.expiry);writeUTF(value.cvv1);writeUTF(value.cvv2)
        writeLong(value.backColor);writeLong(value.edgeColor);writeLong(value.revision)
        writeBoolean(value.showNumberSpacing);writeUTF(value.holder)
    }
    private suspend fun expectNoScreenLock(block:suspend()->Unit) {
        val failure=runCatching{block()}.exceptionOrNull()
        assertEquals(WalletPrivateProblem.NO_SCREEN_LOCK,(failure as? WalletPrivateException)?.problem)
    }
    private suspend fun card()=wallet.save(null,null,"Private fixture",null,null)
    private fun engine()=RoomPortabilityEngine(context,db,clock,AppBuildInfo("valnook","0.0.13",13,"20261008.2","20261008.2",DATABASE_SCHEMA_VERSION))
    private fun unpack(bytes:ByteArray):Map<String,String> = ZipInputStream(ByteArrayInputStream(bytes)).use{zip->
        buildMap{while(true){val entry=zip.nextEntry?:break;put(entry.name,zip.readBytes().toString(Charsets.UTF_8))}}
    }
    /** Every JSON value in a backup's entries and every cell in a workbook's sheets, as text. */
    private fun values(entries:Map<String,String>):Set<String> = buildSet {
        fun walk(value:Any?) { when(value) {
            is JSONObject -> value.keys().forEach{walk(value.get(it))}
            is JSONArray -> (0 until value.length()).forEach{walk(value.get(it))}
            null,JSONObject.NULL -> Unit
            else -> add(value.toString())
        } }
        entries.forEach { (name,text) -> when {
            name.endsWith(".jsonl") -> text.lineSequence().filter{it.isNotBlank()}.forEach{walk(JSONTokener(it).nextValue())}
            name.endsWith(".json") -> walk(JSONTokener(text).nextValue())
            name.endsWith(".xml") -> Regex("<([tv])(?: [^>]*)?>([^<]*)</\\1>").findAll(text).forEach{add(it.groupValues[2])}
        } }
    }
    @Test fun reopening_disk_database_preserves_identity_ciphertext_key_and_warning_preference()=runBlocking {
        // Isolated on-disk fixture; never reopen or clear the application's real database.
        // 独立磁盘数据库验证重启边界，绝不读取或清理用户实际数据库。
        val databaseName="private-reopen-${UUID.randomUUID()}.db"
        fun open()=Room.databaseBuilder(context,ValnookDatabase::class.java,databaseName)
            .addCallback(ValnookDatabase.seed).build()
        db.close();db=open()
        try {
            wallet=RoomWallet(db,clock);vault=repository()
            val id=card();val saved=vault.save(id,fixture);vault.dismissWarning()
            val token=db.walletPrivateIdentity().token(id)!!
            val file=File(context.noBackupFilesDir,"$directoryName/$token.bin")
            val encrypted=file.readBytes()
            db.close();db=open()
            vault=repository()
            vault.cleanup()
            assertEquals(token,db.walletPrivateIdentity().token(id))
            assertEquals(saved,vault.read(id));assertTrue(vault.warningDismissed())
            assertArrayEquals(encrypted,file.readBytes())
            assertEquals(saved.copy(revision=2),vault.save(id,saved))
        } finally { db.close();context.deleteDatabase(databaseName) }
    }
    @Test fun encrypted_roundtrip_fresh_nonce_and_recreated_repository_preserve_values()=runBlocking {
        val id=card();val saved=vault.save(id,fixture)
        val token=db.walletPrivateIdentity().token(id)!!
        val path=File(context.noBackupFilesDir,"$directoryName/$token.bin")
        val first=path.readBytes();assertFalse(first.toString(Charsets.UTF_8).contains(fixture.number))
        assertEquals(saved,repository().read(id))
        val again=vault.save(id,saved);assertFalse(first.contentEquals(path.readBytes()))
        assertEquals(again,vault.read(id));expectDomainError(ErrorCode.STALE_RECORD){vault.save(id,saved)}
        wallet.save(id,1,"Renamed",null,null)
        assertEquals(again,vault.read(id))
        assertEquals(0,db.audit().generation().compareTo(3L)) // create + rename only; private writes do not audit.
    }
    @Test fun independent_crypto_verification_proves_aes256_gcm_nonexportable_key_and_card_binding(): Unit = runBlocking {
        val id=card();val saved=vault.save(id,fixture)
        val token=db.walletPrivateIdentity().token(id)!!
        val file=File(context.noBackupFilesDir,"$directoryName/$token.bin")
        val encrypted=file.readBytes()
        listOf(fixture.number,fixture.expiry,fixture.cvv1,fixture.cvv2,fixture.holder).forEach { marker->
            assertFalse("Sensitive value found in stored file",encrypted.toString(Charsets.UTF_8).contains(marker))
        }
        val key=java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
            .getKey("${context.packageName}.$directoryName",null) as javax.crypto.SecretKey
        assertEquals("AES",key.algorithm);assertNull("Keystore key must not be exportable",key.encoded)
        val info=javax.crypto.SecretKeyFactory.getInstance("AES","AndroidKeyStore")
            .getKeySpec(key,android.security.keystore.KeyInfo::class.java) as android.security.keystore.KeyInfo
        assertEquals(256,info.keySize);assertTrue(info.blockModes.contains("GCM"))
        // Independent verifier, not the repository decoder: prove nonce/tag layout and authenticated plaintext.
        // 独立于仓库解码代码核验真实文件：只有正确 Keystore 密钥 + nonce + 卡片 AAD 才能解密。
        // Format 2 | revision (8 bytes) | IV (12) | ciphertext; the associated data adds the format and the revision.
        assertEquals(2.toByte(),encrypted[0]);assertEquals(1L,ByteBuffer.wrap(encrypted,1,8).long)
        fun decrypt(aad:String,revision:Long=1):ByteArray=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").run {
            init(javax.crypto.Cipher.DECRYPT_MODE,key,javax.crypto.spec.GCMParameterSpec(128,encrypted.copyOfRange(9,21)))
            updateAAD(aad.toByteArray(Charsets.UTF_8)+ByteBuffer.allocate(9).put(2).putLong(revision).array())
            doFinal(encrypted,21,encrypted.size-21)
        }
        val plaintext=decrypt(token)
        try { DataInputStream(ByteArrayInputStream(plaintext)).use { input->
            assertEquals(3,input.readInt());assertEquals(fixture.number,input.readUTF());assertEquals(fixture.expiry,input.readUTF())
            assertEquals(fixture.cvv1,input.readUTF());assertEquals(fixture.cvv2,input.readUTF())
            assertEquals(fixture.backColor,input.readLong());assertEquals(fixture.edgeColor,input.readLong())
            assertEquals(1L,input.readLong());assertFalse(input.readBoolean());assertEquals(fixture.holder,input.readUTF())
            assertEquals(0,input.available())
        } } finally { plaintext.fill(0) }
        // Wrong card or a changed revision must fail authentication.
        expectFailure<javax.crypto.AEADBadTagException>{decrypt(UUID.randomUUID().toString())}
        expectFailure<javax.crypto.AEADBadTagException>{decrypt(token,2)}
        vault.save(id,saved)
        assertFalse("Each save needs a fresh GCM IV",encrypted.copyOfRange(9,21).contentEquals(file.readBytes().copyOfRange(9,21)))
        val second=card();vault.save(second,fixture)
        val secondToken=db.walletPrivateIdentity().token(second)!!
        File(context.noBackupFilesDir,"$directoryName/$secondToken.bin").writeBytes(encrypted)
        // Swapped card files must fail authentication; that card's back then counts as one that can never be read.
        assertFailedCheck{vault.read(second)}
    }
    private inline fun assertFailedCheck(block:()->Unit) {
        val failure=expectFailure<WalletPrivateException>(block)
        assertEquals(WalletPrivateProblem.KEY_INVALIDATED,failure.problem)
        assertTrue(failure.cause is javax.crypto.AEADBadTagException)
    }
    @Test fun corrupted_ciphertext_and_missing_key_fail_closed_without_plaintext_fallback()=runBlocking {
        val id=card();vault.save(id,fixture)
        val token=db.walletPrivateIdentity().token(id)!!;val file=File(context.noBackupFilesDir,"$directoryName/$token.bin")
        val original=file.readBytes();file.writeBytes(original.copyOf().apply{this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte()})
        assertFailedCheck{vault.read(id)}
        file.writeBytes(original)
        java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null);deleteEntry("${context.packageName}.$directoryName")}
        expectFailure<IllegalStateException>{vault.read(id)}
        expectFailure<IllegalStateException>{vault.save(id,fixture)}
        assertArrayEquals(original,file.readBytes())
    }
    @Test fun legacy_encrypted_records_default_to_spacing_and_require_valid_cvv_on_next_save()=runBlocking {
        val id=card()
        val token=writeLegacyRecord(id) {
            writeInt(1);writeUTF(fixture.number);writeUTF(fixture.expiry)
            writeUTF("OLD-CVV");writeUTF("")
            writeLong(fixture.backColor);writeLong(fixture.edgeColor);writeLong(1)
        }
        val legacy=vault.read(id)
        assertTrue(legacy.showNumberSpacing);assertEquals("OLD-CVV",legacy.cvv1);assertEquals("",legacy.holder)
        // Written back from its copy after the new key is lost, the old CVV stays readable the same way.
        java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null)
            deleteEntry("${context.packageName}.$directoryName")}
        assertEquals(listOf(id),vault.lostBacks().map{it.cardId})
        assertEquals(1,vault.restoreBacks(listOf(RestoredBack(token,id,legacy))))
        assertEquals(legacy,repository().read(id))
        expectFailure<IllegalArgumentException>{vault.save(id,legacy)}
        val updated=vault.save(id,legacy.copy(cvv1="0004",showNumberSpacing=false))
        assertEquals(updated,repository().read(id))
        assertFalse(updated.showNumberSpacing);assertEquals("0004",updated.cvv1)
    }
    @Test fun version_two_records_read_without_a_holder_and_save_one_as_version_three(): Unit = runBlocking {
        val id=card()
        writeLegacyRecord(id) {
            writeInt(2);writeUTF(fixture.number);writeUTF(fixture.expiry);writeUTF(fixture.cvv1);writeUTF(fixture.cvv2)
            writeLong(fixture.backColor);writeLong(fixture.edgeColor);writeLong(1);writeBoolean(false)
        }
        val legacy=vault.read(id)
        assertEquals(fixture.copy(revision=1,holder=""),legacy)
        val updated=vault.save(id,legacy.copy(holder="LI LEI"))
        assertEquals(updated,repository().read(id))
        assertEquals("LI LEI",updated.holder)
        expectFailure<IllegalArgumentException>{vault.save(id,updated.copy(holder="A".repeat(27)))}
    }
    @Test fun backup_and_workbook_exclude_values_colors_identity_and_ciphertext()=runBlocking {
        val id=card();vault.save(id,fixture);vault.dismissWarning()
        val token=db.walletPrivateIdentity().token(id)!!
        val out=ByteArrayOutputStream();engine().createBackup(UUID.randomUUID().toString(),out){}
        val workbook=ByteArrayOutputStream();engine().exportWorkbook(UUID.randomUUID().toString(),AppLanguage.ENGLISH,false,workbook){}
        listOf(unpack(out.toByteArray()),unpack(workbook.toByteArray())).forEach { entries ->
            val all=entries.entries.joinToString("\n"){"${it.key}\n${it.value}"}
            listOf(fixture.number,fixture.expiry,fixture.holder,fixture.backColor.toString(),fixture.edgeColor.toString(),token,
                "local_wallet_identity","wallet-private","backColor","edgeColor","showNumberSpacing").forEach { assertFalse("Export contains private marker",all.contains(it)) }
            // Four digits can occur by chance in a hash, an id or a time, so codes are matched against whole values.
            val values=values(entries);assertTrue("No values read",values.isNotEmpty())
            listOf(fixture.cvv1,fixture.cvv2).forEach { code -> assertFalse("Export contains a card code",code in values) }
        }
        assertTrue("Card name not read from the backup","Private fixture" in values(unpack(out.toByteArray())))
        assertFalse(BackupContract.tables.any{it.table=="local_wallet_identity"})
        assertEquals(fixture.copy(revision=1),vault.read(id))
    }
    @Test fun successful_restore_revokes_old_identity_even_when_card_id_is_reused()=runBlocking {
        val id=card();vault.save(id,fixture)
        val engine=engine();val out=ByteArrayOutputStream();engine.createBackup(UUID.randomUUID().toString(),out){}
        val oldToken=db.walletPrivateIdentity().token(id)!!
        val staged=engine.prepareRestore(ByteArrayInputStream(out.toByteArray()),"private-test.val_backup"){}
        try{engine.commitRestore(staged){}}finally{engine.close(staged)}
        assertEquals(id,wallet.observeCards().first().single().id)
        assertNull(db.walletPrivateIdentity().token(id));assertEquals(WalletPrivateContent(),vault.read(id))
        vault.cleanup();assertFalse(File(context.noBackupFilesDir,"$directoryName/$oldToken.bin").exists())
        vault.save(id,fixture);assertNotEquals(oldToken,db.walletPrivateIdentity().token(id))
    }
    @Test fun corrupt_archive_and_injected_restore_rollback_preserve_original_private_data()=runBlocking {
        val id=card();val saved=vault.save(id,fixture);val token=db.walletPrivateIdentity().token(id)
        val engine=engine();val out=ByteArrayOutputStream();engine.createBackup(UUID.randomUUID().toString(),out){}
        expectPortabilityError(PortabilityErrorCode.INVALID_ARCHIVE){engine.prepareRestore(ByteArrayInputStream(out.toByteArray().copyOf(40)),"broken") {}}
        val staged=engine.prepareRestore(ByteArrayInputStream(out.toByteArray()),"private-test.val_backup"){}
        try {
            val importer=RestoreImporter(db,clock){point->if(point==RestorePoint.AFTER_CANDIDATE_COPY)error("Injected rollback")}
            expectFailure<IllegalStateException>{importer.commit(staged,staged.generationAtPreview)}
        }finally{engine.close(staged)}
        assertEquals(token,db.walletPrivateIdentity().token(id));assertEquals(saved,vault.read(id))
    }
    @Test fun deletion_and_clear_revoke_links_and_cleanup_orphans_and_preferences()=runBlocking {
        val id=card();val second=card();vault.save(id,fixture);val saved=vault.save(second,fixture);vault.dismissWarning()
        wallet.delete(id,1);assertNull(db.walletPrivateIdentity().token(id));expectFailure<IllegalStateException>{vault.read(id)}
        vault.cleanup();assertEquals(saved,vault.read(second));assertTrue(vault.warningDismissed())
        RoomDataMaintenance(db, java.time.Clock.systemUTC()).clearBusinessData();vault.cleanup(clearPreferences=true)
        assertTrue(db.walletPrivateIdentity().tokens().isEmpty());assertFalse(vault.warningDismissed())
        assertTrue(File(context.noBackupFilesDir,directoryName).listFiles().orEmpty().isEmpty())
        assertFalse(java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null)}.containsAlias("${context.packageName}.$directoryName"))
    }
    @Test fun maintenance_blocks_reads_and_writes_and_warning_is_device_local()=runBlocking {
        val id=card();vault.save(id,fixture);vault.dismissWarning()
        assertTrue(repository().warningDismissed())
        db.audit().setMaintenance(true,clock.millis())
        expectFailure<IllegalStateException>{vault.read(id)};expectFailure<IllegalStateException>{vault.save(id,fixture)}
        db.audit().setMaintenance(false,clock.millis())
        assertEquals(fixture.copy(revision=1),vault.read(id))
    }
    @Test fun warning_moves_from_the_old_encrypted_record_to_preferences_and_clear_resets_it()=runBlocking {
        // Earlier versions kept the flag as an encrypted record named "preferences", under the old card key.
        val record=File(context.noBackupFilesDir,"$legacyName/preferences.bin")
        val old=legacy()
        val id=card();vault.save(id,fixture);old.write("preferences",byteArrayOf(1))
        // Moved on the next start, and kept after another restart; the card is untouched.
        vault=repository();vault.cleanup()
        assertFalse(record.exists());assertTrue(vault.warningDismissed());assertTrue(repository().warningDismissed())
        assertEquals(fixture.copy(revision=1),vault.read(id))
        // Clearing the data resets it, and an old record left beside it goes too instead of turning it back on.
        old.write("preferences",byteArrayOf(1));vault.cleanup(clearPreferences=true)
        assertFalse(record.exists());assertFalse(vault.warningDismissed());assertFalse(repository().warningDismissed())
        // An old record that can never be read is dropped, and the warning shows once more.
        record.writeBytes(ByteArray(40))
        assertFalse(vault.warningDismissed());assertFalse(record.exists())
    }
    @Test fun a_record_too_large_to_read_back_is_refused_before_anything_is_written(){
        val records=legacy();val name=UUID.randomUUID().toString()
        // The largest file a read takes is 8192 bytes: the format byte, the IV and the tag around the record.
        val largest=ByteArray(8192-29){7}
        records.write(name,largest.copyOf())
        assertArrayEquals(largest,records.read(name))
        val tooLarge=ByteArray(largest.size+1){9}
        val error=runCatching{records.write(name,tooLarge)}.exceptionOrNull()
        assertTrue("$error",error is IllegalArgumentException)
        assertTrue("cleared like any record written",tooLarge.all{it==0.toByte()})
        assertArrayEquals("the record before stays",largest,records.read(name))
    }
    @Test fun old_records_move_to_the_new_store_on_the_first_read_then_the_old_files_and_key_go()=runBlocking {
        val first=card();val second=card()
        val firstToken=writeLegacyRecord(first,version3(fixture.copy(revision=4)))
        val secondToken=writeLegacyRecord(second,version3(fixture.copy(number="TEST-ONLY-2",revision=2)))
        legacy().write("preferences",byteArrayOf(1))
        // A record no card links to any more goes with the rest.
        legacy().write(UUID.randomUUID().toString(),byteArrayOf(5))
        assertEquals(fixture.copy(revision=4),vault.read(first))
        // Both moved at once, in the new format with the revision in the clear.
        listOf(firstToken to 4L,secondToken to 2L).forEach{(token,revision)->
            val bytes=File(context.noBackupFilesDir,"$directoryName/$token.bin").readBytes()
            assertEquals(2.toByte(),bytes[0]);assertEquals(revision,ByteBuffer.wrap(bytes,1,8).long)
        }
        assertTrue(File(context.noBackupFilesDir,legacyName).listFiles().orEmpty().isEmpty())
        assertFalse(java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
            .containsAlias("${context.packageName}.$legacyName"))
        assertTrue(vault.warningDismissed())
        assertEquals(fixture.copy(number="TEST-ONLY-2",revision=2),repository().read(second))
        assertEquals(fixture.copy(revision=5),vault.save(first,fixture.copy(revision=4)))
    }
    @Test fun a_move_cut_short_goes_on_where_it_stopped_and_the_new_store_is_read_first()=runBlocking {
        val first=card();val second=card()
        val firstToken=writeLegacyRecord(first,version3(fixture.copy(revision=1)))
        writeLegacyRecord(second,version3(fixture.copy(number="TEST-ONLY-2",revision=1)))
        // The first card is in the new store already, as after a move the process did not finish; what it holds
        // there differs, to show which store is read.
        val moved=fixture.copy(holder="TEST MOVED",revision=1)
        EncryptedCardBackRecords(File(context.noBackupFilesDir,directoryName),
            "${context.packageName}.$directoryName",false)
            .write(firstToken,
                ByteArrayOutputStream().apply{DataOutputStream(this).use(version3(moved))}.toByteArray(),1)
        assertEquals(fixture.copy(number="TEST-ONLY-2",revision=1),vault.read(second))
        assertEquals(moved,vault.read(first))
        assertTrue(File(context.noBackupFilesDir,legacyName).listFiles().orEmpty().isEmpty())
    }
    @Test fun without_a_screen_lock_card_backs_are_neither_read_nor_moved_nor_saved()=runBlocking {
        val id=card();val token=writeLegacyRecord(id,version3(fixture.copy(revision=1)))
        val locked=LocalWalletPrivateRepository(context,db,directoryName=directoryName,preferencesName=directoryName,
            legacyDirectoryName=legacyName,screenLockSet={false})
        val file=File(context.noBackupFilesDir,"$legacyName/$token.bin");val before=file.readBytes()
        expectNoScreenLock{locked.read(id)}
        // A card with nothing on its back yet says the same, so its back is not offered either.
        val empty=card()
        expectNoScreenLock{locked.read(empty)};expectNoScreenLock{locked.save(empty,fixture)}
        expectNoScreenLock{locked.save(id,fixture.copy(revision=1))}
        assertArrayEquals(before,file.readBytes())
        assertTrue(File(context.noBackupFilesDir,directoryName).listFiles().orEmpty().isEmpty())
        assertTrue(locked.lostBacks().isEmpty())
        // Once there is a lock, they move and read as before.
        assertEquals(fixture.copy(revision=1),vault.read(id))
    }
    @Test fun account_deletion_and_web_projections_never_expose_or_remove_private_content()=runBlocking {
        val commands=dev.valnook.data.transaction.RoomFinancialCommands(db,clock)
        val account=commands.testAccount("Linked account")
        commands.execute(SetCashBalance(testOperationId(),account,"USD",100,null))
        val cash=RoomOverview(db).snapshot().cash.single()
        val id=wallet.save(null,null,"Linked card",cash.id,null);val saved=vault.save(id,fixture)
        val reads=dev.valnook.webadmin.RoomWebAdminReadRepository(db,RoomOverview(db),RoomStatistics(db,clock),RoomDeposits(db.deposits()),RoomInvestments(db))
        val snapshot=reads.snapshot().toString()
        assertFalse(snapshot.contains(fixture.number));assertFalse(snapshot.contains(fixture.cvv1))
        assertNull(reads.accountIconImage(db.walletPrivateIdentity().token(id)!!))
        val preview=commands.previewAccountDeletion(account,cash.id)
        commands.execute(DeleteBalanceAccount(testOperationId(),account,cash.id,cash.revision,DeletionConfirmation(preview.ticket,preview.code)))
        assertEquals(saved,vault.read(id));assertNull(wallet.observeCards().first().single().boundCashAccountId)
    }
}

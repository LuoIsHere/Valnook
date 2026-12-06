package dev.valnook.data.cloud

import dev.valnook.crypto.ImageKey
import dev.valnook.crypto.KeyFile
import dev.valnook.crypto.KeyId
import dev.valnook.crypto.RootKey
import java.io.Closeable

/**
 * The picture pools one piece of picture work uses, with the image keys they need: where new pictures and lists go
 * ([target]), which pools this device can read ([readable]), which ones pictures move out of ([migrating]), and how a
 * picture is named, stored and opened in each.
 *
 * Built from this device's key file and retired image keys at the time of use and closed after it; the image keys
 * are opened once here and cleared on [close].
 */
internal class PicturePools private constructor(
    val target: ImagePool,
    /** Image keys: the retired generations first, then the key file's, oldest first. */
    private val keys: LinkedHashMap<KeyId, ImageKey>,
    /** Generations of key files turned off on this device that the current one lacks: their pictures move out. */
    val retired: Set<KeyId>,
) : Closeable {
    /** Whether new pictures are encrypted. */
    val encrypting: Boolean get() = target is ImagePool.Encrypted

    /** The plain pool, then every generation this device holds the key of: retired ones, then the key file's. */
    val readable: List<ImagePool> = listOf<ImagePool>(ImagePool.Plain) + keys.keys.map { ImagePool.Encrypted(it) }

    /**
     * The pools whose pictures move to the target: the retired generations' and, while encrypting, the plain pool.
     * The key file's own older generations stay where they are.
     */
    val migrating: List<ImagePool> =
        (if (encrypting) listOf<ImagePool>(ImagePool.Plain) else emptyList()) + retired.map { ImagePool.Encrypted(it) }

    /** Whether the pool [record] names ([dev.valnook.data.database.BillImageFileEntity.cloud_pool]) is readable. */
    fun canRead(record: String?): Boolean = record == null || keys.keys.any { it.hex == record }

    /**
     * How good a pool is as the one a picture's record names, when the picture is in more than one: the target first,
     * then the key file's other generations, newest first, then retired ones, the plain pool last while encrypting.
     * -1 for a pool this device cannot read.
     */
    fun rank(record: String?): Int {
        if (record == null) return if (encrypting) 0 else keys.size + 1
        val index = keys.keys.indexOfFirst { it.hex == record }
        return if (index < 0) -1 else index + 1
    }

    /** The file name of [image] in [pool]. */
    fun name(pool: ImagePool, image: String): String = when (pool) {
        ImagePool.Plain -> ImagePool.Plain.pictureName(image)
        is ImagePool.Encrypted -> pool.pictureName(key(pool), image)
    }

    /** [pool]'s file names of [images]: name to picture. */
    fun names(pool: ImagePool, images: Collection<String>): Map<String, String> = when (pool) {
        ImagePool.Plain -> images.associateBy { ImagePool.Plain.pictureName(it) }
        is ImagePool.Encrypted -> key(pool).let { key -> images.associateBy { pool.pictureName(key, it) } }
    }

    /** The bytes that go up for picture [image] with content [plain]. */
    fun seal(pool: ImagePool, image: String, plain: ByteArray): ByteArray = when (pool) {
        ImagePool.Plain -> plain
        is ImagePool.Encrypted -> key(pool).seal(image, plain)
    }

    /**
     * The picture [stored] holds; the caller still checks its hash against [image].
     *
     * @throws dev.valnook.crypto.CorruptedDataException when an encrypted picture does not open.
     */
    fun open(pool: ImagePool, image: String, stored: ByteArray): ByteArray = when (pool) {
        ImagePool.Plain -> stored
        is ImagePool.Encrypted -> key(pool).open(image, stored)
    }

    /** The size a picture of [plainSize] bytes has in [pool]. */
    fun storedSize(pool: ImagePool, plainSize: Long): Long =
        plainSize + if (pool is ImagePool.Encrypted) ImageKey.SEAL_OVERHEAD else 0

    fun encodeList(pool: ImagePool, backupId: String, images: Collection<String>): ByteArray = when (pool) {
        ImagePool.Plain -> ImagePool.Plain.encodeList(backupId, images)
        is ImagePool.Encrypted -> pool.encodeList(key(pool), backupId, images)
    }

    /** The pictures a list names, or null when it is not a valid list of [backupId] in [pool]. */
    fun decodeList(pool: ImagePool, bytes: ByteArray, backupId: String): Set<String>? = when (pool) {
        ImagePool.Plain -> ImagePool.Plain.decodeList(bytes, backupId)
        is ImagePool.Encrypted -> pool.decodeList(key(pool), bytes, backupId)
    }

    private fun key(pool: ImagePool.Encrypted): ImageKey =
        keys[pool.keyId] ?: throw IllegalArgumentException("no key for picture pool ${pool.keyId}")

    override fun close() = keys.values.forEach { it.close() }

    companion object {
        /** Encryption is off: new pictures are plain, and pictures of [retired] image keys move back. Takes them. */
        fun plain(retired: List<ImageKey> = emptyList()): PicturePools {
            val keys = linkedMapOf<KeyId, ImageKey>()
            retired.forEach { key -> if (keys.putIfAbsent(key.id, key) != null) key.close() }
            return PicturePools(ImagePool.Plain, keys, keys.keys.toSet())
        }

        /**
         * The pools of key file [file], which [root] signed: new pictures go to its current image key generation, and
         * every generation it holds can be read, as can those of [retired] keys it lacks, whose pictures move to the
         * current one. Null when the file has no image key yet. Takes [retired] and closes it then.
         *
         * @throws dev.valnook.crypto.CorruptedDataException when an image key does not open with [root].
         */
        fun encrypting(file: KeyFile, root: RootKey, retired: List<ImageKey> = emptyList()): PicturePools? {
            val keys = linkedMapOf<KeyId, ImageKey>()
            try {
                val current = file.currentImageKeyId ?: return null.also { retired.forEach { it.close() } }
                retired.forEach { key ->
                    if (key.id in file.imageKeyIds || keys.putIfAbsent(key.id, key) != null) key.close()
                }
                val left = keys.keys.toSet()
                file.imageKeyIds.forEach { id -> keys[id] = checkNotNull(file.openImageKey(root, id)) }
                return PicturePools(ImagePool.Encrypted(current), keys, left)
            } catch (error: Throwable) {
                keys.values.forEach { it.close() }
                throw error
            }
        }
    }
}

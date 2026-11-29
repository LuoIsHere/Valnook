package dev.valnook.crypto

internal fun hex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun bytes(size: Int, value: Int) = ByteArray(size) { value.toByte() }

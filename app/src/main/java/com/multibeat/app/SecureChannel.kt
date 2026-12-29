package com.multibeat.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Ordered AES-256-GCM records over the already-authenticated TCP socket.
 * Each record has a monotonically increasing sequence number and a fresh IV.
 */
internal class SecureChannel(
    private val input: DataInputStream,
    private val output: DataOutputStream,
    keyBytes: ByteArray
) {
    private val key = SecretKeySpec(keyBytes, "AES")
    private val random = SecureRandom()
    private var sendSequence = 0L
    private var readSequence = 0L
    val writeLock = Any()

    fun sendText(value: String) = sendBytes(value.toByteArray(StandardCharsets.UTF_8))

    fun readText(): String = String(readBytes(), StandardCharsets.UTF_8)

    fun sendBytes(plain: ByteArray) {
        require(plain.size <= MAX_PLAINTEXT) { "Secure record is too large" }
        synchronized(writeLock) {
            val sequence = sendSequence++
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(ByteBuffer.allocate(8).putLong(sequence).array())
            val encrypted = cipher.doFinal(plain)
            output.writeLong(sequence)
            output.writeInt(encrypted.size)
            output.write(iv)
            output.write(encrypted)
            output.flush()
        }
    }

    fun readBytes(): ByteArray {
        val sequence = input.readLong()
        if (sequence != readSequence) throw SecurityException("Invalid or replayed secure record")
        val encryptedLength = input.readInt()
        if (encryptedLength !in 16..(MAX_PLAINTEXT + 16)) throw SecurityException("Invalid secure record length")
        val iv = ByteArray(12)
        input.readFully(iv)
        val encrypted = ByteArray(encryptedLength)
        input.readFully(encrypted)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(ByteBuffer.allocate(8).putLong(sequence).array())
        val plain = cipher.doFinal(encrypted)
        readSequence++
        return plain
    }

    companion object { private const val MAX_PLAINTEXT = 72 * 1024 }
}

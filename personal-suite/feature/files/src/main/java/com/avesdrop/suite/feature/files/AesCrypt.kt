package com.avesdrop.suite.feature.files

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A password is wrong, or the start of the file was altered; the format can't tell the two apart. */
internal class AesCryptPasswordException : IOException("Wrong password")

/**
 * The AES Crypt file format (aescrypt.com), so files made here open with the PC tools and the other way round.
 * Writes version 3 (PBKDF2-HMAC-SHA512, AES-256-CBC, HMAC-SHA256) and reads versions 1 to 3.
 * Decrypted bytes reach [OutputStream] before the final check, so the caller must discard them when this throws.
 */
internal object AesCrypt {
    private const val ITERATIONS = 300_000
    private const val MAX_ITERATIONS = 5_000_000
    private const val BLOCK = 16
    private const val MAC_SIZE = 32
    private const val CHUNK = 64 * 1024

    /** The version of an AES Crypt file from its first bytes, or null when it is something else. */
    fun version(head: ByteArray): Int? {
        if (head.size < 5 || head[0] != 'A'.code.toByte() || head[1] != 'E'.code.toByte() || head[2] != 'S'.code.toByte()) return null
        val version = head[3].toInt()
        return version.takeIf { it in 0..3 && (it == 0 || head[4] == 0.toByte()) }
    }

    /** [onBytes] gets the number of plain bytes handled so far; it may throw to stop the work. */
    fun encrypt(
        input: InputStream,
        output: OutputStream,
        password: CharArray,
        iterations: Int = ITERATIONS,
        onBytes: (Long) -> Unit = {},
    ) {
        require(password.isNotEmpty()) { "A password is needed" }
        val random = SecureRandom()
        val publicIv = ByteArray(BLOCK).also(random::nextBytes)
        val session = ByteArray(BLOCK + 32).also(random::nextBytes) // the payload's IV, then its key
        val key = deriveKey(password, publicIv, iterations, onBytes)

        val out = DataOutputStream(output)
        out.write(byteArrayOf('A'.code.toByte(), 'E'.code.toByte(), 'S'.code.toByte(), 3, 0))
        out.writeShort(0) // no extensions
        out.writeInt(iterations)
        out.write(publicIv)
        val sealed = cipher(Cipher.ENCRYPT_MODE, key, publicIv).doFinal(session)
        out.write(sealed)
        val headerMac = mac(key)
        headerMac.update(sealed)
        headerMac.update(3.toByte())
        out.write(headerMac.doFinal())

        val sessionKey = session.copyOfRange(BLOCK, session.size)
        val body = cipher(Cipher.ENCRYPT_MODE, sessionKey, session.copyOfRange(0, BLOCK))
        val bodyMac = mac(sessionKey)
        fun emit(bytes: ByteArray?) {
            if (bytes == null || bytes.isEmpty()) return
            bodyMac.update(bytes)
            out.write(bytes)
        }
        val buffer = ByteArray(CHUNK)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            emit(body.update(buffer, 0, count))
            total += count
            onBytes(total)
        }
        val padding = BLOCK - (total % BLOCK).toInt()
        emit(body.doFinal(ByteArray(padding) { padding.toByte() }))
        out.write(bodyMac.doFinal())
        out.flush()
    }

    fun decrypt(input: InputStream, output: OutputStream, password: CharArray, onBytes: (Long) -> Unit = {}) {
        val source = DataInputStream(input)
        try {
            val head = ByteArray(5).also(source::readFully)
            val version = version(head) ?: throw IOException("Not an AES Crypt file")
            if (version == 0) throw IOException("AES Crypt version 0 files aren't supported")
            if (version >= 2) {
                while (true) { // extensions: a length, then that many bytes; zero ends them
                    val length = source.readUnsignedShort()
                    if (length == 0) break
                    source.readFully(ByteArray(length))
                }
            }
            val iterations = if (version == 3) source.readInt() else 0
            if (version == 3 && iterations !in 1..MAX_ITERATIONS) throw IOException("The file is damaged")
            val publicIv = ByteArray(BLOCK).also(source::readFully)
            val sealed = ByteArray(BLOCK + 32).also(source::readFully)
            val expected = ByteArray(MAC_SIZE).also(source::readFully)

            val key = if (version == 3) deriveKey(password, publicIv, iterations, onBytes) else legacyKey(password, publicIv)
            val headerMac = mac(key)
            headerMac.update(sealed)
            if (version == 3) headerMac.update(3.toByte())
            if (!MessageDigest.isEqual(headerMac.doFinal(), expected)) throw AesCryptPasswordException()

            val session = cipher(Cipher.DECRYPT_MODE, key, publicIv).doFinal(sealed)
            val sessionKey = session.copyOfRange(BLOCK, session.size)
            val body = cipher(Cipher.DECRYPT_MODE, sessionKey, session.copyOfRange(0, BLOCK))
            decryptBody(source, output, body, mac(sessionKey), version, onBytes)
        } catch (e: EOFException) {
            throw IOException("The file is cut short")
        }
    }

    /** Holds back the last block and what follows it, which are only known to be last at the end of the file. */
    private fun decryptBody(
        source: InputStream,
        output: OutputStream,
        cipher: Cipher,
        mac: Mac,
        version: Int,
        onBytes: (Long) -> Unit,
    ) {
        // Before version 3 a byte with the plain length modulo 16 sits between the data and its check.
        val trailer = if (version == 3) MAC_SIZE else MAC_SIZE + 1
        val buffer = ByteArray(CHUNK + 2 * trailer)
        var have = 0
        var total = 0L
        while (true) {
            val count = source.read(buffer, have, buffer.size - have)
            if (count < 0) break
            have += count
            val ready = (have - trailer - BLOCK) / BLOCK * BLOCK
            if (ready > 0) {
                mac.update(buffer, 0, ready)
                cipher.update(buffer, 0, ready)?.let(output::write)
                buffer.copyInto(buffer, 0, ready, have)
                have -= ready
                total += ready
                onBytes(total)
            }
        }
        val rest = have - trailer
        if (rest < 0 || rest % BLOCK != 0 || version == 3 && rest == 0) throw IOException("The file is cut short")
        mac.update(buffer, 0, rest)
        if (!MessageDigest.isEqual(mac.doFinal(), buffer.copyOfRange(have - MAC_SIZE, have))) {
            throw IOException("The file is damaged or was altered")
        }
        val last = cipher.doFinal(buffer, 0, rest)
        val drop = when {
            version == 3 -> {
                val padding = last.last().toInt()
                if (padding !in 1..BLOCK || (last.size - padding until last.size).any { last[it] != padding.toByte() }) {
                    throw IOException("The file is damaged")
                }
                padding
            }
            rest == 0 -> 0
            else -> (BLOCK - (buffer[rest].toInt() and 0x0F)) % BLOCK
        }
        output.write(last, 0, last.size - drop)
        output.flush()
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray): Cipher =
        Cipher.getInstance("AES/CBC/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }

    private fun mac(key: ByteArray): Mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }

    /** PBKDF2-HMAC-SHA512 over the UTF-8 password, for a 32-byte key (so one PBKDF2 block is enough). */
    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int, onBytes: (Long) -> Unit): ByteArray {
        val bytes = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(password)).let { ByteArray(it.remaining()).also(it::get) }
        val mac = Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(bytes, "HmacSHA512")) }
        bytes.fill(0)
        mac.update(salt)
        var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
        val result = u.copyOf()
        for (round in 1 until iterations) {
            if (round % 20_000 == 0) onBytes(0) // lets a cancelled job stop
            u = mac.doFinal(u)
            for (i in result.indices) result[i] = (result[i].toInt() xor u[i].toInt()).toByte()
        }
        return result.copyOf(32)
    }

    /** The key of versions 1 and 2: 8192 rounds of SHA-256 over the UTF-16LE password. */
    private fun legacyKey(password: CharArray, iv: ByteArray): ByteArray {
        val bytes = String(password).toByteArray(Charsets.UTF_16LE)
        val sha = MessageDigest.getInstance("SHA-256")
        var digest = iv.copyOf(32)
        repeat(8192) {
            sha.update(digest)
            digest = sha.digest(bytes)
        }
        bytes.fill(0)
        return digest
    }
}

package com.scanx.app

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password encryption for backups that leave the phone (folder or WebDAV sync). The backup zip is
 * cut into 1 MiB chunks, each sealed with AES-256-GCM under a key derived from the password with
 * PBKDF2-HMAC-SHA256. Every chunk has its own nonce (random prefix + counter) and carries its
 * index and a "last chunk" flag as associated data, so chunks can't be reordered, dropped or cut
 * off without the restore failing. Streams in constant memory, so large backups don't fill RAM.
 *
 * Layout: "SCANXENC1" | salt (16) | iterations (int) | nonce prefix (8) | chunks,
 * each chunk = ciphertext length (int) | ciphertext with its 16-byte tag.
 * Pure JVM: tested in unit tests.
 */
object SecureBackup {
    private val MAGIC = "SCANXENC1".toByteArray(Charsets.US_ASCII)
    const val CHUNK = 1 shl 20
    const val ITERATIONS = 150_000
    private const val TAG_BITS = 128
    private const val MAX_CIPHER_CHUNK = CHUNK + 16

    class WrongPasswordException : IOException("Wrong password or damaged backup")

    /** True when [head] (at least 9 bytes) starts an encrypted ScanX backup. */
    fun isEncrypted(head: ByteArray): Boolean =
        head.size >= MAGIC.size && MAGIC.indices.all { head[it] == MAGIC[it] }

    fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(raw, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun nonce(prefix: ByteArray, counter: Int) =
        ByteBuffer.allocate(12).put(prefix).putInt(counter).array()

    private fun aad(counter: Int, last: Boolean) =
        ByteBuffer.allocate(5).putInt(counter).put(if (last) 1 else 0).array()

    /** Wraps [out]; everything written is encrypted. Closing it writes the final chunk and closes [out]. */
    fun encrypt(out: OutputStream, password: String, iterations: Int = ITERATIONS): OutputStream =
        EncryptingStream(out, password, iterations)

    /** Reads the header from [input] and checks nothing yet; a wrong password shows on the first read. */
    fun decrypt(input: InputStream, password: String): InputStream = DecryptingStream(input, password)

    private class EncryptingStream(out: OutputStream, password: String, iterations: Int) : FilterOutputStream(out) {
        private val random = SecureRandom()
        private val salt = ByteArray(16).also { random.nextBytes(it) }
        private val prefix = ByteArray(8).also { random.nextBytes(it) }
        private val key = deriveKey(password.toCharArray(), salt, iterations)
        private val buf = ByteArray(CHUNK)
        private var len = 0
        private var counter = 0
        private var closed = false
        private val data = java.io.DataOutputStream(out)

        init {
            data.write(MAGIC)
            data.write(salt)
            data.writeInt(iterations)
            data.write(prefix)
        }

        private fun seal(last: Boolean) {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce(prefix, counter)))
            c.updateAAD(aad(counter, last))
            val sealed = c.doFinal(buf, 0, len)
            data.writeInt(sealed.size)
            data.write(sealed)
            counter++
            len = 0
        }

        override fun write(b: Int) {
            if (len == CHUNK) seal(false)
            buf[len++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, n: Int) {
            var o = off
            var left = n
            while (left > 0) {
                if (len == CHUNK) seal(false)
                val take = minOf(left, CHUNK - len)
                System.arraycopy(b, o, buf, len, take)
                len += take; o += take; left -= take
            }
        }

        override fun flush() = data.flush()

        override fun close() {
            if (closed) return
            closed = true
            try {
                seal(true)
                data.flush()
            } finally {
                out.close()
            }
        }
    }

    private class DecryptingStream(input: InputStream, password: String) : InputStream() {
        private val data = DataInputStream(input)
        private val key: SecretKeySpec
        private val prefix = ByteArray(8)
        private var counter = 0
        private var chunk = ByteArray(0)
        private var pos = 0
        private var finished = false

        init {
            val magic = ByteArray(MAGIC.size)
            data.readFully(magic)
            if (!isEncrypted(magic)) throw IOException("Not an encrypted ScanX backup")
            val salt = ByteArray(16)
            data.readFully(salt)
            val iterations = data.readInt()
            if (iterations < 1000 || iterations > 10_000_000) throw IOException("Damaged backup")
            data.readFully(prefix)
            key = deriveKey(password.toCharArray(), salt, iterations)
        }

        /** Reads the next chunk; returns false at the end. */
        private fun next(): Boolean {
            if (finished) return false
            val size = try { data.readInt() } catch (e: EOFException) { throw IOException("Backup is cut short") }
            if (size < 16 || size > MAX_CIPHER_CHUNK) throw IOException("Damaged backup")
            val sealed = ByteArray(size)
            try { data.readFully(sealed) } catch (e: EOFException) { throw IOException("Backup is cut short") }
            // The last chunk is the one whose tag checks out with the "last" flag set.
            chunk = open(sealed, last = false) ?: (open(sealed, last = true)?.also { finished = true }
                ?: throw WrongPasswordException())
            pos = 0
            counter++
            if (finished && data.read() != -1) throw IOException("Unexpected data after the backup")
            return true
        }

        private fun open(sealed: ByteArray, last: Boolean): ByteArray? = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce(prefix, counter)))
            c.updateAAD(aad(counter, last))
            c.doFinal(sealed)
        } catch (e: AEADBadTagException) {
            null
        } catch (e: javax.crypto.BadPaddingException) {
            null
        }

        override fun read(): Int {
            while (pos >= chunk.size) if (!next()) return -1
            return chunk[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= chunk.size) if (!next()) return -1
            val n = minOf(len, chunk.size - pos)
            System.arraycopy(chunk, pos, b, off, n)
            pos += n
            return n
        }

        override fun close() = data.close()
    }

    /** Encrypts a whole byte array (tests, small payloads). */
    fun encryptBytes(plain: ByteArray, password: String, iterations: Int = ITERATIONS): ByteArray {
        val bytes = ByteArrayOutputStream()
        encrypt(bytes, password, iterations).use { it.write(plain) }
        return bytes.toByteArray()
    }

    fun decryptBytes(sealed: ByteArray, password: String): ByteArray =
        decrypt(sealed.inputStream(), password).use { it.readBytes() }
}

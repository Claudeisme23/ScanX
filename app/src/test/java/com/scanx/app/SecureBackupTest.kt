package com.scanx.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class SecureBackupTest {
    private val iterations = 2_000 // the app uses many more; tests stay fast

    @Test
    fun roundTripsAcrossChunkSizes() {
        val r = java.util.Random(7)
        for (n in listOf(0, 1, 1000, SecureBackup.CHUNK, SecureBackup.CHUNK + 1, 2 * SecureBackup.CHUNK + 17)) {
            val plain = ByteArray(n).also { r.nextBytes(it) }
            val sealed = SecureBackup.encryptBytes(plain, "correct horse", iterations)
            assertTrue(SecureBackup.isEncrypted(sealed))
            assertArrayEquals(plain, SecureBackup.decryptBytes(sealed, "correct horse"))
        }
    }

    @Test
    fun wrongPasswordIsRefused() {
        val sealed = SecureBackup.encryptBytes("hello".toByteArray(), "right", iterations)
        try {
            SecureBackup.decryptBytes(sealed, "wrong")
            fail()
        } catch (_: SecureBackup.WrongPasswordException) {
        }
    }

    @Test
    fun cutOrTamperedBackupsFail() {
        val plain = ByteArray(SecureBackup.CHUNK * 2 + 5) { it.toByte() }
        val sealed = SecureBackup.encryptBytes(plain, "pw", iterations)
        for (bad in listOf(sealed.copyOf(sealed.size - 1), sealed.copyOf(sealed.size / 2),
            sealed.copyOf().also { it[100] = (it[100] + 1).toByte() })) {
            try {
                SecureBackup.decryptBytes(bad, "pw")
                fail()
            } catch (_: IOException) {
            }
        }
    }

    @Test
    fun plainZipIsNotEncrypted() {
        assertTrue(!SecureBackup.isEncrypted(byteArrayOf(0x50, 0x4B, 3, 4, 0, 0, 0, 0, 0)))
    }
}

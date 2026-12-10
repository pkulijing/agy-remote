package dev.agyremote.app.data

import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import org.junit.Test

class KeystoreCipherTest {
    private val cipher = KeystoreCipher("agy_remote_test_key")

    @Test
    fun roundTripsAToken() {
        val token = "test-token_0123456789-ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        assertEquals(token, cipher.decrypt(cipher.encrypt(token)))
    }

    @Test
    fun ciphertextIsNotThePlaintextAndDiffersEachTime() {
        val a = cipher.encrypt("same")
        val b = cipher.encrypt("same")
        assertNotEquals("same", a)
        assertNotEquals(a, b) // IV 随机
    }

    @Test
    fun corruptedOrForeignDataDecryptsToNullInsteadOfThrowing() {
        assertNull(cipher.decrypt("not base64 !!"))
        assertNull(cipher.decrypt("AAAA"))
        val good = cipher.encrypt("x")
        assertNull(cipher.decrypt(good.dropLast(4) + "AAAA")) // 篡改密文，GCM 校验失败
    }
}

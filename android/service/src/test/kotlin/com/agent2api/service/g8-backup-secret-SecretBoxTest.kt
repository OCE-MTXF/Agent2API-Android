package com.agent2api.service

import com.agent2api.data.secret.KeystoreSecretBox
import com.agent2api.data.secret.MasterKeyProvider
import com.agent2api.data.secret.SecretDecryptException
import com.agent2api.data.secret.SecretScope
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * g8-backup-secret：用 JVM 内存 AES-256 密钥代替 Android Keystore，验证 SecretBox 的信封层
 * （随机 IV、作用域 AAD 绑定、篡改/损坏信封拒绝、密钥更换后的干净失败）。
 * 不覆盖 AndroidKeyStore 的密钥生成/持久化路径（JVM 单测无法实例化它）。
 */
class G8BackupSecretSecretBoxTest {

    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val box = KeystoreSecretBox(MasterKeyProvider { key })

    @Test
    fun `round trips and uses a fresh random iv per seal`() {
        val plaintext = "sk-secret-凭证".toByteArray()
        val first = box.seal(SecretScope.ACCOUNT_CREDENTIALS, plaintext)
        val second = box.seal(SecretScope.ACCOUNT_CREDENTIALS, plaintext)

        assertTrue(first.startsWith(KeystoreSecretBox.PREFIX))
        assertNotEquals(first, second)
        assertArrayEquals(plaintext, box.open(SecretScope.ACCOUNT_CREDENTIALS, first))
        assertArrayEquals(plaintext, box.open(SecretScope.ACCOUNT_CREDENTIALS, second))
        assertFalse(first.contains("sk-secret"))
    }

    @Test
    fun `round trips an empty plaintext`() {
        val envelope = box.seal(SecretScope.PROVIDER_SECRET, ByteArray(0))
        assertArrayEquals(ByteArray(0), box.open(SecretScope.PROVIDER_SECRET, envelope))
    }

    @Test
    fun `binds ciphertext to its scope as aad`() {
        val envelope = box.seal(SecretScope.ACCOUNT_CREDENTIALS, "v1".toByteArray())
        assertArrayEquals("v1".toByteArray(), box.open(SecretScope.ACCOUNT_CREDENTIALS, envelope))
        assertThrows(SecretDecryptException::class.java) {
            box.open(SecretScope.GATEWAY_API_KEY, envelope)
        }
    }

    @Test
    fun `rejects tampered ciphertext`() {
        val envelope = box.seal(SecretScope.PROVIDER_SECRET, "payload".toByteArray())
        val packed = Base64.getDecoder().decode(envelope.removePrefix(KeystoreSecretBox.PREFIX))
        val tampered = packed.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        val tamperedEnvelope = KeystoreSecretBox.PREFIX + Base64.getEncoder().encodeToString(tampered)
        assertThrows(SecretDecryptException::class.java) {
            box.open(SecretScope.PROVIDER_SECRET, tamperedEnvelope)
        }

        val truncated = packed.copyOfRange(0, packed.size - 1)
        val truncatedEnvelope = KeystoreSecretBox.PREFIX + Base64.getEncoder().encodeToString(truncated)
        assertThrows(SecretDecryptException::class.java) {
            box.open(SecretScope.PROVIDER_SECRET, truncatedEnvelope)
        }
    }

    @Test
    fun `rejects malformed envelopes`() {
        val onlyIv = KeystoreSecretBox.PREFIX + Base64.getEncoder().encodeToString(ByteArray(12))
        for (bad in listOf("", "plain-text", "enc2:AAAA", "enc1:@@@", "enc1:", onlyIv)) {
            assertThrows(SecretDecryptException::class.java) {
                box.open(SecretScope.PROVIDER_SECRET, bad)
            }
        }
    }

    @Test
    fun `fails cleanly when the master key changed`() {
        val envelope = box.seal(SecretScope.GATEWAY_API_KEY, "a2a-key".toByteArray())
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val otherBox = KeystoreSecretBox(MasterKeyProvider { otherKey })
        assertThrows(SecretDecryptException::class.java) {
            otherBox.open(SecretScope.GATEWAY_API_KEY, envelope)
        }
    }
}
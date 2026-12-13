package org.litote.motis.mastodon

import org.litote.mastodon.ktor.sdk.push.PushKeys
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A Mastodon server sending Web Push messages (RFC 8291 aes128gcm, signed with VAPID, RFC 8292), for the tests. */
class PushSender {
    private val p256: ECParameterSpec =
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    private val vapid: KeyPair = keyPair()

    /** The VAPID public key, as `server_key` of a subscription. */
    val serverKey: String = (vapid.public as ECPublicKey).point().base64Url()

    fun authorization(audience: String, expiry: Instant = Instant.now().plusSeconds(3600)): String {
        val header = """{"typ":"JWT","alg":"ES256"}""".toByteArray().base64Url()
        val claims = """{"aud":"$audience","exp":${expiry.epochSecond},"sub":"mailto:admin@example.social"}""".toByteArray().base64Url()
        val signature =
            Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initSign(vapid.private)
                update("$header.$claims".toByteArray())
                sign()
            }
        return "vapid t=$header.$claims.${signature.base64Url()}, k=$serverKey"
    }

    fun encrypt(receiver: PushKeys, plaintext: String): ByteArray {
        val sender = keyPair()
        val senderPublic = (sender.public as ECPublicKey).point()
        val receiverPublic = Base64.getUrlDecoder().decode(receiver.p256dh)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val ecdh =
            KeyAgreement.getInstance("ECDH").run {
                init(sender.private)
                doPhase(publicKey(receiverPublic), true)
                generateSecret()
            }
        val ikm = hmac(hmac(Base64.getUrlDecoder().decode(receiver.auth), ecdh), "WebPush: info\u0000".toByteArray() + receiverPublic + senderPublic + 1)
        val prk = hmac(salt, ikm)
        val cek = hmac(prk, "Content-Encoding: aes128gcm\u0000".toByteArray() + 1).copyOf(16)
        val nonce = hmac(prk, "Content-Encoding: nonce\u0000".toByteArray() + 1).copyOf(12)
        val record =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
                doFinal(plaintext.toByteArray() + 2)
            }
        val header = ByteBuffer.allocate(16 + 4 + 1 + senderPublic.size).put(salt).putInt(4096).put(senderPublic.size.toByte()).put(senderPublic).array()
        return header + record
    }

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(p256) }.generateKeyPair()

    private fun publicKey(point: ByteArray): ECPublicKey {
        val spec = ECPublicKeySpec(ECPoint(BigInteger(1, point.copyOfRange(1, 33)), BigInteger(1, point.copyOfRange(33, 65))), p256)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    private fun ECPublicKey.point(): ByteArray = byteArrayOf(4) + w.affineX.fixed() + w.affineY.fixed()

    private fun BigInteger.fixed(): ByteArray = toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    private fun ByteArray.base64Url(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
}

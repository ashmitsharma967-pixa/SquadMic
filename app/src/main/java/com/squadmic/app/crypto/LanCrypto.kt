package com.squadmic.app.crypto

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Zero-dependency end-to-end encryption & authentication helper for Offline LAN mode.
 *
 * Uses built-in Android JCA primitives (0 KB extra APK size, minSdk 24+):
 * - ECDH P-256 ephemeral key agreement + AES-256-GCM key wrap to deliver the 256-bit
 *   party `lanSessionKey` over LAN TCP without exposing it in plaintext.
 * - AES-256-GCM per-packet voice encryption (`SQME`) with deterministic 12-byte nonce
 *   `[peerIdHash(4) || seq(8)]`, AAD bound to `[magic || seq || peerId]`, and a
 *   64-packet sliding anti-replay window.
 * - HMAC-SHA256 migration proofs so an attacker on Wi-Fi knowing only the 6-char party
 *   code CANNOT hijack a peer slot, spoof `joinSeq`, or bypass `partyLocked`.
 *
 * Pure RAM only: helper methods explicitly zero-fill temporary key/shared-secret arrays.
 */
object LanCrypto {
    const val KEY_BYTES = 32
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = 16
    const val NONCE_BYTES = 12
    const val HEADER_FIXED_BYTES = 4 + 8 + 1 // magic(4) + seq(8) + idLen(1)
    private const val EC_CURVE = "secp256r1"
    private const val AES_GCM = "AES/GCM/NoPadding"
    private const val HMAC_ALG = "HmacSHA256"

    val MAGIC_E2EE = byteArrayOf('S'.code.toByte(), 'Q'.code.toByte(), 'M'.code.toByte(), 'E'.code.toByte())
    private val WRAP_CONTEXT = "SQUADMIC_LAN_WRAP_V1".toByteArray(Charsets.UTF_8)
    private val random = SecureRandom()

    fun generateSessionKey(): ByteArray {
        val key = ByteArray(KEY_BYTES)
        random.nextBytes(key)
        return key
    }

    fun generateEphemeralEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(EC_CURVE), random)
        return kpg.generateKeyPair()
    }

    fun encodePublicKey(keyPair: KeyPair): String = encodeHex(keyPair.public.encoded)

    fun deriveWrapKey(localKeyPair: KeyPair, remotePubKeyHex: String, partyCode: String): ByteArray {
        val pubBytes = decodeHex(remotePubKeyHex) ?: throw SecurityException("Invalid public key encoding")
        val kf = KeyFactory.getInstance("EC")
        val remotePub = kf.generatePublic(X509EncodedKeySpec(pubBytes))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(localKeyPair.private)
        ka.doPhase(remotePub, true)
        val sharedSecret = ka.generateSecret()
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(WRAP_CONTEXT)
            md.update(sharedSecret)
            md.update(partyCode.toByteArray(Charsets.UTF_8))
            md.digest()
        } finally {
            sharedSecret.fill(0)
            pubBytes.fill(0)
        }
    }

    data class WrappedKey(val ciphertextHex: String, val nonceHex: String)

    fun wrapSessionKey(sessionKey: ByteArray, wrapKey: ByteArray, partyCode: String): WrappedKey {
        val nonce = ByteArray(NONCE_BYTES)
        random.nextBytes(nonce)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(wrapKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(partyCode.toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(sessionKey)
        return WrappedKey(
            ciphertextHex = encodeHex(ct),
            nonceHex = encodeHex(nonce)
        )
    }

    fun unwrapSessionKey(ciphertextHex: String, nonceHex: String, wrapKey: ByteArray, partyCode: String): ByteArray {
        val ct = decodeHex(ciphertextHex) ?: throw SecurityException("Invalid wrapped key encoding")
        val nonce = decodeHex(nonceHex) ?: throw SecurityException("Invalid wrap nonce encoding")
        if (nonce.size != NONCE_BYTES) throw SecurityException("Invalid wrap nonce length")
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(wrapKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(partyCode.toByteArray(Charsets.UTF_8))
        val plain = cipher.doFinal(ct)
        if (plain.size != KEY_BYTES) {
            plain.fill(0)
            throw SecurityException("Invalid unwrapped session key length")
        }
        return plain
    }

    /**
     * Encrypts one ADPCM voice frame for UDP transmission:
     * `[MAGIC_E2EE(4) | seq(8 BE) | idLen(1) | peerId(idLen) | aesGcmCiphertext+Tag]`
     * Nonce (12 bytes) = `[SHA256(peerId)[0..3] | seq(8 BE)]` -> unique per (peer, packet).
     */
    fun encryptAudioPacket(
        sessionKey: ByteArray,
        peerId: String,
        seq: Long,
        payload: ByteArray
    ): ByteArray {
        val idBytes = peerId.toByteArray(Charsets.UTF_8)
        require(idBytes.isNotEmpty() && idBytes.size <= 32) { "Invalid peerId length" }
        val nonce = buildNonce(idBytes, seq)
        val aad = buildAad(seq, idBytes)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(payload)
        val out = ByteBuffer.allocate(HEADER_FIXED_BYTES + idBytes.size + ciphertext.size)
        out.put(MAGIC_E2EE)
        out.putLong(seq)
        out.put(idBytes.size.toByte())
        out.put(idBytes)
        out.put(ciphertext)
        nonce.fill(0)
        aad.fill(0)
        ciphertext.fill(0)
        return out.array()
    }

    data class DecryptedPacket(val peerId: String, val seq: Long, val payload: ByteArray)

    fun decryptAudioPacket(
        sessionKey: ByteArray,
        buf: ByteArray,
        length: Int
    ): DecryptedPacket? {
        if (length < HEADER_FIXED_BYTES + 1 + GCM_TAG_BYTES + 4) return null
        if (buf[0] != MAGIC_E2EE[0] || buf[1] != MAGIC_E2EE[1] || buf[2] != MAGIC_E2EE[2] || buf[3] != MAGIC_E2EE[3]) {
            return null
        }
        val seq = ByteBuffer.wrap(buf, 4, 8).long
        if (seq <= 0L) return null
        val idLen = buf[12].toInt() and 0xFF
        if (idLen <= 0 || idLen > 32) return null
        val ctOffset = HEADER_FIXED_BYTES + idLen
        val ctLen = length - ctOffset
        if (ctLen < GCM_TAG_BYTES + 4) return null

        val idBytes = buf.copyOfRange(HEADER_FIXED_BYTES, ctOffset)
        val peerId = String(idBytes, Charsets.UTF_8)
        val nonce = buildNonce(idBytes, seq)
        val aad = buildAad(seq, idBytes)
        return try {
            val cipher = Cipher.getInstance(AES_GCM)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(buf, ctOffset, ctLen)
            DecryptedPacket(peerId, seq, plain)
        } catch (_: Exception) {
            null
        } finally {
            nonce.fill(0)
            aad.fill(0)
        }
    }

    /** Compute HMAC-SHA256 proof binding migration rejoin to knowledge of `lanSessionKey`. */
    fun computeMigrationProof(
        sessionKey: ByteArray,
        partyCode: String,
        peerId: String,
        joinSeq: Long
    ): String {
        val mac = Mac.getInstance(HMAC_ALG)
        mac.init(SecretKeySpec(sessionKey, HMAC_ALG))
        val msg = "REJOIN|$partyCode|$peerId|$joinSeq".toByteArray(Charsets.UTF_8)
        val digest = mac.doFinal(msg)
        return try {
            encodeHex(digest)
        } finally {
            digest.fill(0)
        }
    }

    fun verifyMigrationProof(
        sessionKey: ByteArray,
        partyCode: String,
        peerId: String,
        joinSeq: Long,
        providedProofHex: String
    ): Boolean {
        if (providedProofHex.isEmpty()) return false
        val expected = decodeHex(computeMigrationProof(sessionKey, partyCode, peerId, joinSeq)) ?: return false
        val provided = decodeHex(providedProofHex) ?: return false
        return try {
            MessageDigest.isEqual(expected, provided)
        } finally {
            expected.fill(0)
            provided.fill(0)
        }
    }

    fun encodeHex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }

    fun decodeHex(hex: String): ByteArray? {
        if (hex.isEmpty() || (hex.length and 1) != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hex[i * 2].digitToIntOrNull(16) ?: return null
            val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /**
     * 64-packet sliding anti-replay window per peerId (tolerates normal UDP reordering
     * while blocking replayed or forged old packets).
     */
    class ReplayWindow {
        private var highestSeq: Long = 0L
        private var seenMask: Long = 0L

        @Synchronized
        fun accept(seq: Long): Boolean {
            if (seq <= 0L) return false
            if (highestSeq == 0L) {
                highestSeq = seq
                seenMask = 1L
                return true
            }
            if (seq > highestSeq) {
                val shift = seq - highestSeq
                seenMask = if (shift >= 64L) 1L else (seenMask shl shift.toInt()) or 1L
                highestSeq = seq
                return true
            }
            val diff = highestSeq - seq
            if (diff >= 64L) return false
            val bit = 1L shl diff.toInt()
            if ((seenMask and bit) != 0L) return false
            seenMask = seenMask or bit
            return true
        }

        @Synchronized
        fun reset() {
            highestSeq = 0L
            seenMask = 0L
        }
    }

    class PeerReplayTracker {
        private val windows = ConcurrentHashMap<String, ReplayWindow>()
        fun accept(peerId: String, seq: Long): Boolean =
            windows.getOrPut(peerId) { ReplayWindow() }.accept(seq)
        fun remove(peerId: String) {
            windows.remove(peerId)?.reset()
        }
        fun retainOnly(activePeerIds: Set<String>) {
            windows.keys.retainAll(activePeerIds)
        }
        fun clear() {
            windows.values.forEach { it.reset() }
            windows.clear()
        }
    }

    private fun buildNonce(idBytes: ByteArray, seq: Long): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(idBytes)
        val nonce = ByteArray(NONCE_BYTES)
        System.arraycopy(digest, 0, nonce, 0, 4)
        ByteBuffer.wrap(nonce, 4, 8).putLong(seq)
        digest.fill(0)
        return nonce
    }

    private fun buildAad(seq: Long, idBytes: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(4 + 8 + idBytes.size)
        buf.put(MAGIC_E2EE)
        buf.putLong(seq)
        buf.put(idBytes)
        return buf.array()
    }
}

package com.dimbacast.dimbacast.stream

import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ===== SHARED ENUMS =====
// Declared once here; removed from AudioEncoder.kt and VideoEncoder.kt to fix redeclaration errors.
enum class SrtpProfile { AES_GCM_128, AES_CM_128_HMAC_SHA1_80 }
enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING, FAILED }

// ===== SRTP SESSION =====
// COMPLETED: this used to be a pass-through stub whose protect() did nothing, so every
// "protected" packet was actually sent as plain, unencrypted, unauthenticated RTP.
// This now performs real SRTP-style encryption/authentication using AES-128-GCM
// (RFC 7714, "AES-GCM Authenticated Encryption in SRTP"), built entirely on
// javax.crypto — no external libsrtp/JNI or Bouncy Castle dependency required, since
// Android's built-in crypto provider supports AES/GCM natively (API 19+).
//
// NOTE ON KEY EXCHANGE: SRTP itself only defines how to use a shared master key/salt
// to protect packets — it says nothing about how the two ends agree on that key. This
// class generates a random master key/salt per session (see Builder.build()) and
// exposes them via [masterKeyBase64]/[masterSaltBase64] so the caller can hand them to
// the remote decrypting endpoint over the already-authenticated TLS control channel
// (see MainActivity's SSLSocket) before the first RTP packet is sent. Without that
// exchange step the remote side has no way to decrypt the stream — this class only
// covers the "protect a packet" half of SRTP, same as the previous stub's contract.
class SrtpSession private constructor(
    val profile: SrtpProfile,
    private val masterKey: ByteArray,
    private val masterSalt: ByteArray
) {
    companion object {
        // Profile constants matching the original usage
        const val SRTP_PROFILE_AES_GCM_128: Int = 0x0007
        const val SRTP_PROFILE_AES128_CM_SHA1_80: Int = 0x0001

        const val AUTH_TAG_LENGTH = 16   // 128-bit GCM tag appended after every protected packet (RFC 7714 §8.1)
        private const val KEY_LENGTH  = 16   // AES-128 key
        private const val SALT_LENGTH = 12   // 96-bit salt used to build the 96-bit GCM IV
    }

    // Derived once per session from the master key/salt (RFC 3711 §4.3 key derivation,
    // simplified to a single AES-CTR pass keyed by the master key — label 0x00 for the
    // session key, label 0x02 for the session salt, matching the reference SRTP KDF).
    private val sessionKey: SecretKeySpec
    private val sessionSalt: ByteArray
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

    // Rollover-counter state for building unique GCM nonces (see buildIv). protect()
    // is only ever called on freshly-generated packets in strictly increasing
    // sequence-number order (cached NACK retransmissions re-send an already-protected
    // packet rather than calling protect() again), so a wrap of the 16-bit RTP
    // sequence number can be detected just by watching for a large backward jump.
    private var lastSeq = -1
    private var roc = 0L

    init {
        val (key, salt) = deriveSessionKeyAndSalt(masterKey, masterSalt)
        sessionKey = SecretKeySpec(key, "AES")
        sessionSalt = salt
        if (profile != SrtpProfile.AES_GCM_128) {
            // Only AES-GCM is implemented. AES_CM_128_HMAC_SHA1_80 falls back to the
            // same GCM path rather than silently sending plaintext — callers that
            // specifically need the CM/HMAC profile still need it added here.
            ArenaLogger.w("SrtpSession: profile $profile not implemented, using AES-GCM-128 instead")
        }
    }

    /**
     * Encrypts and authenticates an RTP packet in place using AES-128-GCM.
     *  - Bytes [offset, offset+12) — the RTP header — are passed as GCM "additional
     *    authenticated data": they stay in the clear on the wire (a receiver needs
     *    the sequence number/SSRC to even find the right decryption context) but any
     *    tampering with them will be detected and rejected.
     *  - Bytes [offset+12, offset+length) — the RTP payload — are encrypted in place.
     *  - A 16-byte GCM authentication tag is appended immediately after the payload.
     *
     * Returns the new total valid length (original `length` + [AUTH_TAG_LENGTH]), or
     * -1 if protection failed (e.g. the buffer has no room for the tag, or too short
     * to contain an RTP header). [packet] must have at least
     * `offset + length + AUTH_TAG_LENGTH` bytes of capacity — callers reserve this
     * headroom when they allocate the packet buffer (see CameraPlugin's getBuffer()).
     */
    @Synchronized
    fun protect(packet: ByteArray, offset: Int, length: Int): Int {
        if (length < 12) return -1
        if (packet.size < offset + length + AUTH_TAG_LENGTH) return -1
        return try {
            val ssrc = ((packet[offset + 8].toInt() and 0xFF) shl 24) or
                    ((packet[offset + 9].toInt() and 0xFF) shl 16) or
                    ((packet[offset + 10].toInt() and 0xFF) shl 8) or
                    (packet[offset + 11].toInt() and 0xFF)
            val seq = ((packet[offset + 2].toInt() and 0xFF) shl 8) or
                    (packet[offset + 3].toInt() and 0xFF)

            // A big backward jump in the 16-bit sequence number means it wrapped
            // (65535 -> 0); bump the rollover counter so the derived IV/nonce never
            // repeats for this SSRC — nonce reuse completely breaks GCM's security.
            if (lastSeq >= 0 && seq < lastSeq - 32768) roc++
            lastSeq = seq

            val iv = buildIv(sessionSalt, ssrc, roc, seq)
            cipher.init(Cipher.ENCRYPT_MODE, sessionKey, GCMParameterSpec(AUTH_TAG_LENGTH * 8, iv))
            cipher.updateAAD(packet, offset, 12)

            val payloadLen = length - 12
            val written = cipher.doFinal(packet, offset + 12, payloadLen, packet, offset + 12)
            12 + written   // == length + AUTH_TAG_LENGTH
        } catch (e: Exception) {
            ArenaLogger.w("SRTP protect failed", e)
            -1
        }
    }

    /** Base64 copies of the session's key material, for handing to the remote
     *  decrypting endpoint over the existing TLS control channel (see class doc). */
    val masterKeyBase64: String get() = Base64.encodeToString(masterKey, Base64.NO_WRAP)
    val masterSaltBase64: String get() = Base64.encodeToString(masterSalt, Base64.NO_WRAP)

    /**
     * RFC 7714 §8.1 IV formation: a 96-bit IV built from the session salt XORed with
     * (48 zero bits || 32-bit SSRC || 32-bit ROC || 16-bit sequence number), laid out
     * big-endian across 12 bytes.
     */
    private fun buildIv(salt: ByteArray, ssrc: Int, roc: Long, seq: Int): ByteArray {
        val ivBase = ByteArray(12)
        // bytes 0-1 left as zero
        ivBase[2] = (ssrc shr 24).toByte(); ivBase[3] = (ssrc shr 16).toByte()
        ivBase[4] = (ssrc shr 8).toByte();  ivBase[5] = ssrc.toByte()
        ivBase[6] = (roc shr 24).toByte();  ivBase[7] = (roc shr 16).toByte()
        ivBase[8] = (roc shr 8).toByte();   ivBase[9] = roc.toByte()
        ivBase[10] = (seq shr 8).toByte();  ivBase[11] = seq.toByte()
        return ByteArray(12) { i -> (ivBase[i].toInt() xor salt[i].toInt()).toByte() }
    }

    /**
     * Simplified SRTP key derivation function (RFC 3711 §4.3): AES-CTR-encrypts an
     * all-zero block keyed by the master key, with the CTR input built from
     * (label XORed into the master salt || zero counter). Label 0x00 derives the
     * session key, label 0x02 derives the session salt — the same labels the
     * reference SRTP KDF uses for those two outputs.
     */
    private fun deriveSessionKeyAndSalt(masterKey: ByteArray, masterSalt: ByteArray): Pair<ByteArray, ByteArray> {
        fun prf(label: Int, outLen: Int): ByteArray {
            val ctrCipher = Cipher.getInstance("AES/CTR/NoPadding")
            val x = ByteArray(14)
            System.arraycopy(masterSalt, 0, x, 0, minOf(masterSalt.size, 14))
            x[7] = (x[7].toInt() xor label).toByte()
            val ivBlock = ByteArray(16)
            System.arraycopy(x, 0, ivBlock, 0, 14) // top 112 bits from x; bottom 16 bits = zero counter
            ctrCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(masterKey, "AES"), IvParameterSpec(ivBlock))
            return ctrCipher.doFinal(ByteArray(outLen))
        }
        val key = prf(0x00, KEY_LENGTH)
        val salt = prf(0x02, SALT_LENGTH)
        return key to salt
    }

    /** Builder mirrors the original SrtpSession.Builder() call pattern. */
    class Builder {
        private var profile: SrtpProfile = SrtpProfile.AES_GCM_128
        private var masterKey: ByteArray? = null
        private var masterSalt: ByteArray? = null

        fun setSrtpProtectionProfile(profileConstant: Int): Builder {
            profile = when (profileConstant) {
                SRTP_PROFILE_AES_GCM_128 -> SrtpProfile.AES_GCM_128
                else -> SrtpProfile.AES_CM_128_HMAC_SHA1_80
            }
            return this
        }

        /** Optional — supply master key/salt exchanged out-of-band (e.g. received
         *  over the TLS control channel from a peer that generated them). If not
         *  supplied, a fresh random key/salt is generated in build(). */
        fun setMasterKeyMaterial(key: ByteArray, salt: ByteArray): Builder {
            masterKey = key; masterSalt = salt; return this
        }

        fun build(): SrtpSession {
            val key = masterKey ?: ByteArray(KEY_LENGTH).also { SecureRandom().nextBytes(it) }
            val salt = masterSalt ?: ByteArray(SALT_LENGTH).also { SecureRandom().nextBytes(it) }
            return SrtpSession(profile, key, salt)
        }
    }
}
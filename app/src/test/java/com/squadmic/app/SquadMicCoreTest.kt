package com.squadmic.app

import com.squadmic.app.audio.ImaAdpcm
import com.squadmic.app.util.AppPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SquadMicCoreTest {

    @Test
    fun imaAdpcm_compresses4to1_andPreservesVoiceSignal() {
        val sampleCount = 320 // 20ms @ 16kHz
        val pcm = ShortArray(sampleCount) { i ->
            (sin(2.0 * PI * 440.0 * i / 16000.0) * 12000.0).toInt().toShort()
        }

        val encoded = ImaAdpcm.encode(pcm, sampleCount)
        assertEquals(164, encoded.size) // 4-byte header + 160 bytes nibbles (~4:1 vs 640 bytes PCM)

        val decoded = ShortArray(sampleCount)
        val outCount = ImaAdpcm.decode(encoded, 0, encoded.size, decoded)
        assertEquals(sampleCount, outCount)

        // Verify waveform correlation via average absolute error (< 12% of peak)
        var totalError = 0.0
        for (i in 0 until sampleCount) {
            totalError += abs(pcm[i].toInt() - decoded[i].toInt())
        }
        val avgError = totalError / sampleCount
        assertTrue("Average ADPCM error too high: $avgError", avgError < 1500.0)
    }

    @Test
    fun imaAdpcm_handlesSilenceAndWipesBuffers() {
        val sampleCount = 320
        val silence = ShortArray(sampleCount)
        val encoded = ImaAdpcm.encode(silence, sampleCount)
        val decoded = ShortArray(sampleCount)
        ImaAdpcm.decode(encoded, 0, encoded.size, decoded)
        assertTrue(decoded.all { abs(it.toInt()) < 10 })

        encoded.fill(0)
        decoded.fill(0)
        assertTrue(encoded.all { it == 0.toByte() })
        assertTrue(decoded.all { it == 0.toShort() })
    }

    @Test
    fun partyCode_generationAndNormalization() {
        val code = AppPrefs.generatePartyCode()
        assertEquals(6, code.length)
        assertTrue(code.all { it.isLetterOrDigit() && it !in listOf('I', 'O', '0', '1') })

        assertEquals("ABC234", AppPrefs.normalizeCode(" ab-c 234! "))
        assertEquals("12345678", AppPrefs.normalizeCode("1234567890"))
    }

    @Test
    fun privacyAudit_noAudioFileSavingApisInAndroidSource() {
        val sourceRoot = File("src/main/java")
        assertTrue("Expected Android source root at ${sourceRoot.absolutePath}", sourceRoot.exists())

        val forbiddenPatterns = listOf(
            "FileOutputStream",
            "FileWriter",
            "RandomAccessFile",
            "openFileOutput",
            "writeBytes(",
            "writeText(",
            "MediaRecorder(",
            "startAudioRecording",
            "startRtcEventLog",
            "createTempFile",
            ".wav",
            ".mp3",
            ".m4a",
            ".pcm",
            ".aac"
        )

        val violations = mutableListOf<String>()
        sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val text = file.readText()
                forbiddenPatterns.forEach { pattern ->
                    if (text.contains(pattern)) {
                        violations.add("${file.path} contains forbidden pattern '$pattern'")
                    }
                }
            }

        assertFalse("Audio persistence API violation:\n${violations.joinToString("\n")}", violations.isNotEmpty())
    }

    @Test
    fun lanCrypto_ecdhWrap_aesGcmAudio_tamper_replay_andHmacProof() {
        val partyCode = "K9M4P2"
        val sessionKey = com.squadmic.app.crypto.LanCrypto.generateSessionKey()
        val hostEc = com.squadmic.app.crypto.LanCrypto.generateEphemeralEcKeyPair()
        val clientEc = com.squadmic.app.crypto.LanCrypto.generateEphemeralEcKeyPair()

        // ECDH P-256 key wrap/unwrap
        val hostWrapKey = com.squadmic.app.crypto.LanCrypto.deriveWrapKey(
            hostEc,
            com.squadmic.app.crypto.LanCrypto.encodePublicKey(clientEc),
            partyCode
        )
        val wrapped = com.squadmic.app.crypto.LanCrypto.wrapSessionKey(sessionKey, hostWrapKey, partyCode)

        val clientWrapKey = com.squadmic.app.crypto.LanCrypto.deriveWrapKey(
            clientEc,
            com.squadmic.app.crypto.LanCrypto.encodePublicKey(hostEc),
            partyCode
        )
        val unwrapped = com.squadmic.app.crypto.LanCrypto.unwrapSessionKey(
            wrapped.ciphertextHex,
            wrapped.nonceHex,
            clientWrapKey,
            partyCode
        )
        assertTrue(sessionKey.contentEquals(unwrapped))

        // AES-256-GCM voice packet round-trip
        val payload = ByteArray(164) { (it * 3).toByte() }
        val packet = com.squadmic.app.crypto.LanCrypto.encryptAudioPacket(unwrapped, "peer_alpha", 7L, payload)
        val decrypted = com.squadmic.app.crypto.LanCrypto.decryptAudioPacket(sessionKey, packet, packet.size)
        assertTrue(decrypted != null && decrypted.peerId == "peer_alpha" && decrypted.seq == 7L)
        assertTrue(decrypted!!.payload.contentEquals(payload))

        // Bit-flip tamper MUST fail authentication
        val tampered = packet.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        assertEquals(null, com.squadmic.app.crypto.LanCrypto.decryptAudioPacket(sessionKey, tampered, tampered.size))

        // Wrong session key MUST fail authentication
        val wrongKey = com.squadmic.app.crypto.LanCrypto.generateSessionKey()
        assertEquals(null, com.squadmic.app.crypto.LanCrypto.decryptAudioPacket(wrongKey, packet, packet.size))

        // Anti-replay sliding window: accept 7, accept out-of-order 6, reject replay 7, accept 80, reject too-old 1
        val tracker = com.squadmic.app.crypto.LanCrypto.PeerReplayTracker()
        assertTrue(tracker.accept("peer_alpha", 7L))
        assertTrue(tracker.accept("peer_alpha", 6L))
        assertFalse(tracker.accept("peer_alpha", 7L))
        assertTrue(tracker.accept("peer_alpha", 80L))
        assertFalse(tracker.accept("peer_alpha", 1L))

        // HMAC-SHA256 migration proof verification + forgery rejection
        val proof = com.squadmic.app.crypto.LanCrypto.computeMigrationProof(unwrapped, partyCode, "peer_alpha", 3L)
        assertTrue(com.squadmic.app.crypto.LanCrypto.verifyMigrationProof(sessionKey, partyCode, "peer_alpha", 3L, proof))
        assertFalse(com.squadmic.app.crypto.LanCrypto.verifyMigrationProof(sessionKey, partyCode, "peer_alpha", 1L, proof))
        assertFalse(com.squadmic.app.crypto.LanCrypto.verifyMigrationProof(wrongKey, partyCode, "peer_alpha", 3L, proof))

        sessionKey.fill(0)
        unwrapped.fill(0)
        wrongKey.fill(0)
        hostWrapKey.fill(0)
        clientWrapKey.fill(0)
    }

    @Test
    fun manifestAudit_blocksGlobalCleartextAndBackups() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("usesCleartextTraffic=\"true\""))
        assertTrue(manifest.contains("allowBackup=\"false\""))
        assertTrue(manifest.contains("networkSecurityConfig=\"@xml/network_security_config\""))
        assertTrue(manifest.contains("dataExtractionRules=\"@xml/data_extraction_rules\""))
    }

    @Test
    fun defaultsAudit_lanModeFirstAndNoEmulatorIpDefault() {
        val defaultState = com.squadmic.app.model.PartyUiState()
        assertEquals(com.squadmic.app.model.ConnectionMode.LAN, defaultState.mode)
        assertEquals(8, com.squadmic.app.model.PartyUiState.MAX_PEERS)
        assertFalse(defaultState.isInParty)
        assertEquals(null, defaultState.voiceWarning)

        val prefsSource = File("src/main/java/com/squadmic/app/util/AppPrefs.kt").readText()
        assertTrue(prefsSource.contains("getString(KEY_SERVER_URL, \"\")"))
        assertTrue(prefsSource.contains("getString(KEY_LAST_MODE, \"LAN\")"))
        assertTrue(prefsSource.contains("migrated_v2_lan_default"))
    }

    @Test
    fun layoutAudit_allDrawablesExistAndNoEmojiUiClutter() {
        val layoutDir = File("src/main/res/layout")
        val drawableDir = File("src/main/res/drawable")
        assertTrue(layoutDir.exists() && drawableDir.exists())

        val drawableNames = drawableDir.listFiles()
            ?.filter { it.isFile }
            ?.map { it.nameWithoutExtension }
            ?.toSet()
            ?: emptySet()

        val drawableRefRegex = Regex("@drawable/([a-zA-Z0-9_]+)")
        val bannedEmojis = listOf("👑", "🔒", "🔓", "🎧", "🎙", "🔇")
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        val builder = factory.newDocumentBuilder()

        layoutDir.listFiles()
            ?.filter { it.isFile && it.extension == "xml" }
            ?.forEach { xml ->
                // Must parse cleanly as valid XML
                builder.parse(xml)
                val text = xml.readText()
                drawableRefRegex.findAll(text).forEach { match ->
                    val name = match.groupValues[1]
                    assertTrue("${xml.name} references missing drawable '$name'", name in drawableNames)
                }
                bannedEmojis.forEach { emoji ->
                    assertFalse("${xml.name} contains raw emoji '$emoji'", text.contains(emoji))
                }
            }
    }

    @Test
    fun signalingAudit_onPartyJoinedDecoupledFromBindTryCatch() {
        val lanSource = File("src/main/java/com/squadmic/app/net/LanSignalingClient.kt").readText()
        assertTrue(lanSource.contains("return@execute\n            }\n            listener.onPartyJoined(selfPeerId, snapshot)"))
        val serviceSource = File("src/main/java/com/squadmic/app/service/VoiceChatService.kt").readText()
        val connectedIdx = serviceSource.indexOf("status = ConnectionStatus.CONNECTED")
        val engineStartIdx = serviceSource.indexOf("voiceEngine?.start(selfPeerId)")
        assertTrue("Expected CONNECTED state update before voiceEngine.start()", connectedIdx in 1 until engineStartIdx)
    }
}


package com.securedrop.app

import com.securedrop.app.crypto.AdaptiveConcurrencyGate
import com.securedrop.app.crypto.HybridCrypto
import com.securedrop.app.crypto.ReplayWindow
import com.securedrop.app.crypto.toHex
import com.securedrop.app.net.SlidingSpeedTracker
import com.securedrop.app.net.formatEta
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.SecureRandom
import java.util.Base64

class HybridCryptoTest {

    @Test
    fun mlkem768RoundTripAndTamperRejection() {
        val rng = SecureRandom()
        val kpg = MLKEMKeyPairGenerator()
        kpg.init(MLKEMKeyGenerationParameters(rng, MLKEMParameters.ml_kem_768))
        val kp = kpg.generateKeyPair()
        val pub = kp.public as MLKEMPublicKeyParameters
        val priv = kp.private as MLKEMPrivateKeyParameters

        assertEquals(HybridCrypto.MLKEM_EK_BYTES, pub.encoded.size)
        val encap = MLKEMGenerator(rng).generateEncapsulated(pub)
        assertEquals(HybridCrypto.MLKEM_CT_BYTES, encap.encapsulation.size)
        assertEquals(32, encap.secret.size)

        val decSecret = MLKEMExtractor(priv).extractSecret(encap.encapsulation)
        assertArrayEquals(encap.secret, decSecret)

        val tampered = encap.encapsulation.copyOf()
        tampered[0] = (tampered[0].toInt() xor 0xFF).toByte()
        val rejected = MLKEMExtractor(priv).extractSecret(tampered)
        assertFalse(encap.secret.contentEquals(rejected))
    }

    @Test
    fun localIpv4FilterRejectsPublicAndMalformedAddresses() {
        assertTrue(HybridCrypto.isLocalIpv4("https://192.168.1.42:8443"))
        assertTrue(HybridCrypto.isLocalIpv4("https://10.0.0.5:8443"))
        assertTrue(HybridCrypto.isLocalIpv4("https://172.16.4.8:8443"))
        assertFalse(HybridCrypto.isLocalIpv4("https://8.8.8.8:8443"))
        assertFalse(HybridCrypto.isLocalIpv4("https://1.1.1.1:8443"))
        assertFalse(HybridCrypto.isLocalIpv4("https://example.com:8443"))
        assertFalse(HybridCrypto.isLocalIpv4("http://192.168.1.42:8443"))
    }

    @Test
    fun treeRootDeterministicAndOrderSensitive() {
        val h0 = HybridCrypto.sha256("chunk0".toByteArray())
        val h1 = HybridCrypto.sha256("chunk1".toByteArray())
        val r1 = HybridCrypto.treeRoot(12L, listOf(h0, h1))
        val r2 = HybridCrypto.treeRoot(12L, listOf(h0, h1))
        val rSwapped = HybridCrypto.treeRoot(12L, listOf(h1, h0))
        assertEquals(64, r1.length)
        assertEquals(r1, r2)
        assertNotEquals(r1, rSwapped)
    }

    @Test
    fun slidingSpeedTrackerReflectsRecentThroughputAndEta() {
        val tr = SlidingSpeedTracker(windowMs = 4000L)
        tr.reset(0L)
        // Fast start: 40 MB/s for 2 seconds
        tr.record(40L * 1048576L, 1000L)
        val (fastMbps, _) = tr.record(80L * 1048576L, 2000L)
        assertTrue("Expected ~40 MB/s, got $fastMbps", fastMbps in 30.0..50.0)

        // Speed drops to 5 MB/s over the next 4+ seconds -> window forgets old 40 MB/s history!
        tr.record(85L * 1048576L, 3000L)
        tr.record(90L * 1048576L, 4000L)
        tr.record(95L * 1048576L, 5000L)
        tr.record(100L * 1048576L, 6000L)
        val (slowMbps, _) = tr.record(105L * 1048576L, 7000L)
        assertTrue("Expected sliding speed near 5 MB/s, got $slowMbps", slowMbps in 3.5..9.0)

        val eta = tr.estimateEtaSec(50L * 1048576L)
        assertTrue("Expected ETA ~10s, got $eta", eta in 6L..15L)
        assertEquals("ост. 45 с", formatEta(45L))
        assertEquals("ост. 2 мин 5 с", formatEta(125L))
    }

    @Test
    fun adaptiveConcurrencyScalesUpOnFastWifiAndBacksOffOnWeakWifi() {
        val gate = AdaptiveConcurrencyGate(maxLimit = 6, initialLimit = 2)
        assertEquals(2, gate.currentLimit())
        // Fast Wi-Fi (< 450 ms per 512 KB chunk) ramps up
        repeat(6) { gate.onSuccess(80L) }
        assertTrue("Expected ramp up >= 4, got ${gate.currentLimit()}", gate.currentLimit() >= 4)
        // Weak Wi-Fi error halves concurrency immediately, and slow chunks drop it down to 1
        gate.onFailure()
        assertTrue(gate.currentLimit() <= 2)
        gate.onSuccess(2500L)
        assertEquals(1, gate.currentLimit())
    }

    @Test
    fun replayWindowAllowsOutOfOrderParallelAndRejectsDuplicates() {
        val rw = ReplayWindow(256)
        assertFalse(rw.checkAndMark(0L))
        assertFalse(rw.checkAndMark(-5L))
        assertTrue(rw.checkAndMark(10L))
        assertFalse(rw.checkAndMark(10L)) // immediate replay
        assertTrue(rw.checkAndMark(7L))   // out-of-order parallel worker
        assertFalse(rw.checkAndMark(7L))  // replayed out-of-order
        assertTrue(rw.checkAndMark(300L)) // advances window past 1..44
        assertFalse(rw.checkAndMark(40L)) // too old -> rejected
        assertTrue(rw.checkAndMark(299L)) // inside new window -> accepted
        assertFalse(rw.checkAndMark(299L))
    }

    /**
     * Live cross-language FIPS 203 interoperability test:
     * Python mlkem768.py <-> JVM BouncyCastle 1.79 MLKEMParameters.ml_kem_768
     * AND Python sd_crypto.py <-> Kotlin HybridCrypto HKDF/transcript combiner!
     */
    @Test
    fun crossLanguagePythonBouncyCastleMlkem768Interop() {
        val cwd = File(System.getProperty("user.dir") ?: ".").canonicalFile
        val pcDir = sequenceOf(cwd, cwd.parentFile, cwd.parentFile?.parentFile)
            .filterNotNull()
            .firstOrNull { File(it, "mlkem768.py").isFile }
            ?: return

        val pythonCmd = listOfNotNull(
            System.getenv("SECUREDROP_PYTHON")?.takeIf { it.isNotBlank() },
            File(pcDir.parentFile, ".venv/Scripts/python.exe").takeIf { it.isFile }?.absolutePath,
            File(pcDir, ".venv/Scripts/python.exe").takeIf { it.isFile }?.absolutePath,
            File(pcDir, ".venv/bin/python").takeIf { it.isFile }?.absolutePath,
            "python3",
            "python"
        ).firstOrNull { cmd ->
            try {
                val p = ProcessBuilder(cmd, "-c", "import cryptography").redirectErrorStream(true).start()
                p.waitFor() == 0
            } catch (_: Exception) {
                false
            }
        } ?: return

        val rng = SecureRandom()
        val kpg = MLKEMKeyPairGenerator()
        kpg.init(MLKEMKeyGenerationParameters(rng, MLKEMParameters.ml_kem_768))
        val kp = kpg.generateKeyPair()
        val bcPub = kp.public as MLKEMPublicKeyParameters
        val bcPriv = kp.private as MLKEMPrivateKeyParameters
        val bcEkB64 = Base64.getEncoder().encodeToString(bcPub.encoded)

        val script = """
            import base64, json, sys
            sys.path.insert(0, sys.argv[1])
            import mlkem768, sd_crypto
            bc_ek = base64.b64decode(sys.argv[2])
            ss_py_to_bc, ct_py_to_bc = mlkem768.encaps(bc_ek)
            py_ek, py_dk = mlkem768.keygen()
            print(json.dumps({
                'ss_py_to_bc': base64.b64encode(ss_py_to_bc).decode(),
                'ct_py_to_bc': base64.b64encode(ct_py_to_bc).decode(),
                'py_ek': base64.b64encode(py_ek).decode(),
                'py_dk': base64.b64encode(py_dk).decode(),
                'tree_ref': sd_crypto.tree_root(12, [sd_crypto.hashlib.sha256(b'chunk0').digest(), sd_crypto.hashlib.sha256(b'chunk1').digest()]),
                'hkdf_ref': sd_crypto.derive_auth_key(bytes(range(32)), 'ab'*32).hex(),
            }))
        """.trimIndent()

        val proc = ProcessBuilder(pythonCmd, "-c", script, pcDir.absolutePath, bcEkB64)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        assertEquals("Python interop script failed: $out", 0, proc.waitFor())

        val json = org.json.JSONObject(out)
        val ssPyToBc = Base64.getDecoder().decode(json.getString("ss_py_to_bc"))
        val ctPyToBc = Base64.getDecoder().decode(json.getString("ct_py_to_bc"))
        val pyEk = Base64.getDecoder().decode(json.getString("py_ek"))
        val pyDkB64 = json.getString("py_dk")

        // 1. Direction A: Python encaps -> BouncyCastle decaps
        val ssBcDec = MLKEMExtractor(bcPriv).extractSecret(ctPyToBc)
        assertArrayEquals("Python encaps -> BC decaps mismatch!", ssPyToBc, ssBcDec)

        // 2. Direction B: BouncyCastle encaps -> Python decaps
        val bcEncap = MLKEMGenerator(rng).generateEncapsulated(MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, pyEk))
        val bcCtB64 = Base64.getEncoder().encodeToString(bcEncap.encapsulation)
        val decScript = """
            import base64, sys
            sys.path.insert(0, sys.argv[1])
            import mlkem768
            dk = base64.b64decode(sys.argv[2])
            ct = base64.b64decode(sys.argv[3])
            print(base64.b64encode(mlkem768.decaps(dk, ct)).decode())
        """.trimIndent()
        val proc2 = ProcessBuilder(pythonCmd, "-c", decScript, pcDir.absolutePath, pyDkB64, bcCtB64)
            .redirectErrorStream(true)
            .start()
        val out2 = proc2.inputStream.bufferedReader().readText().trim()
        assertEquals("Python decaps failed: $out2", 0, proc2.waitFor())
        val ssPyDec = Base64.getDecoder().decode(out2)
        assertArrayEquals("BC encaps -> Python decaps mismatch!", bcEncap.secret, ssPyDec)

        // 3. Tree root & HKDF byte-for-byte parity
        val kotlinTree = HybridCrypto.treeRoot(
            12L,
            listOf(HybridCrypto.sha256("chunk0".toByteArray()), HybridCrypto.sha256("chunk1".toByteArray()))
        )
        assertEquals(json.getString("tree_ref"), kotlinTree)

        val psk = ByteArray(32) { it.toByte() }
        val kotlinAuthKey = HybridCrypto.deriveAuthKey(psk, "ab".repeat(32)).toHex()
        assertEquals(json.getString("hkdf_ref"), kotlinAuthKey)
    }

    @Test
    fun imageMetadataStrippingRemovesExifXmpAndTextChunks() {
        fun pngChunk(tag: String, data: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val len = data.size
            out.write((len ushr 24) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(tag.toByteArray(Charsets.US_ASCII))
            out.write(data)
            out.write(ByteArray(4))
            return out.toByteArray()
        }

        val png = java.io.ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            write(pngChunk("IHDR", ByteArray(13)))
            write(pngChunk("tEXt", "Author\u0000SecretName".toByteArray()))
            write(pngChunk("eXIf", "GPS=55.75".toByteArray()))
            write(pngChunk("IDAT", byteArrayOf(1, 2, 3, 4)))
            write(pngChunk("IEND", ByteArray(0)))
        }.toByteArray()
        val cleanPng = com.securedrop.app.explorer.FileExplorerRepo.stripPngMetadata(png)
        val cleanPngStr = String(cleanPng, Charsets.ISO_8859_1)
        assertFalse(cleanPngStr.contains("SecretName"))
        assertFalse(cleanPngStr.contains("GPS=55.75"))
        assertTrue(cleanPngStr.contains("IHDR") && cleanPngStr.contains("IDAT") && cleanPngStr.contains("IEND"))

        val jpg = java.io.ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, 0x06))
            write("JFIF".toByteArray())
            write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0x00, 0x0C))
            write("ExifSecret".toByteArray())
            write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x09))
            write("Comment".toByteArray())
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x11, 0x22))
            write("SCAN".toByteArray())
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        val cleanJpg = com.securedrop.app.explorer.FileExplorerRepo.stripJpegMetadata(jpg)
        val cleanJpgStr = String(cleanJpg, Charsets.ISO_8859_1)
        assertFalse(cleanJpgStr.contains("ExifSecret"))
        assertFalse(cleanJpgStr.contains("Comment"))
        assertTrue(cleanJpgStr.contains("JFIF") && cleanJpgStr.contains("SCAN"))
    }
}

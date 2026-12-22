package com.securedrop.app.net

import com.securedrop.app.crypto.EphemeralTlsCert
import com.securedrop.app.crypto.HostNetworkUtils
import com.securedrop.app.crypto.HostSessionManager
import com.securedrop.app.crypto.HttpStatusException
import com.securedrop.app.crypto.HybridCrypto
import com.securedrop.app.crypto.ParsedLink
import com.securedrop.app.crypto.toHex
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

class PhoneHostServerTest {

    @Test
    fun fullPhoneToPhoneTls13PqHandshakeUploadDownloadAndOneTimeQr() {
        val rng = SecureRandom()
        val tmpRoot = Files.createTempDirectory("sd_p2p_test").toFile()
        val stagingDir = File(tmpRoot, "staging").apply { mkdirs() }
        val receivedDir = File(tmpRoot, "received").apply { mkdirs() }

        // Prepare a 1.2 MB outbox payload on Phone A (spans 3 chunks of 512 KB)
        val outboxPayload = ByteArray(1_200_000).also { rng.nextBytes(it) }
        val outboxFid = HybridCrypto.sha256("outbox_sample.bin".toByteArray()).toHex().take(16)
        val outboxItem = HostOutboxEntry(
            fid = outboxFid,
            name = "Photos/host_sample.bin",
            size = outboxPayload.size.toLong(),
            readChunk = { off, maxLen ->
                val start = off.toInt()
                val end = minOf(outboxPayload.size, start + maxLen)
                outboxPayload.copyOfRange(start, end)
            }
        )

        val identity = EphemeralTlsCert.generate()
        assertEquals(64, identity.fingerprintHex.length)

        val psk = ByteArray(32).also { rng.nextBytes(it) }
        var pairedCallbackIp: String? = null
        val sm = HostSessionManager(psk, identity.fingerprintHex) { ip -> pairedCallbackIp = ip }
        val receivedEvents = CopyOnWriteArrayList<ReceivedFile>()

        val server = ProtocolV2HttpServer(
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            tlsIdentity = identity,
            sessionManager = sm,
            stagingDir = stagingDir,
            publishReceivedFile = { part, rel ->
                val dst = File(receivedDir, rel)
                dst.parentFile?.mkdirs()
                part.copyTo(dst, overwrite = true)
                Pair(dst.absolutePath, null)
            },
            checkExistingFile = { rel, size ->
                val f = File(receivedDir, rel)
                f.isFile && f.length() == size
            },
            outboxProvider = { listOf(outboxItem) },
            allowLoopback = true,
            onFileReceived = { rf -> receivedEvents.add(rf) }
        )

        server.start()
        val client = HybridCrypto.buildPinnedClient(identity.fingerprintHex)
        try {
            val baseUrl = "https://127.0.0.1:${server.actualPort}"
            val link = ParsedLink(baseUrl, "127.0.0.1:${server.actualPort}", identity.fingerprintHex, psk, 2)

            // Verify QR link format for LAN IPs
            val lanQr = HostNetworkUtils.buildQrLink("192.168.1.55", server.actualPort, identity.fingerprintHex, psk)
            assertTrue(lanQr.startsWith("https://192.168.1.55:${server.actualPort}/?fp=${identity.fingerprintHex}&v=2#"))
            assertTrue(HybridCrypto.isLocalIpv4("https://192.168.1.55:${server.actualPort}"))

            // 1. Phone B performs full ML-KEM-768 + X25519 + PSK handshake over pinned TLS 1.3
            val session = HybridCrypto.establishSession(client, link)
            assertEquals("127.0.0.1", pairedCallbackIp)
            assertTrue(sm.status().first)

            // 2. One-Time QR security: a 2nd phone trying to pair with the same QR MUST get 403
            try {
                HybridCrypto.establishSession(client, link)
                fail("Expected 403 when second device tries to reuse one-time QR")
            } catch (e: HttpStatusException) {
                assertEquals(403, e.code)
            }

            // 3. Phone B -> Phone A multi-chunk encrypted upload (1.15 MB across 3 chunks)
            val uploadData = ByteArray(1_150_000).also { rng.nextBytes(it) }
            val upFid = HybridCrypto.sha256("client_upload.bin".toByteArray()).toHex().take(16)
            val qReq = JSONArray().put(
                JSONObject().put("id", upFid).put("name", "Camera/clip.bin").put("size", uploadData.size)
            )
            val qResp = JSONObject(String(session.callCtrl(client, baseUrl, "/q", qReq.toString().toByteArray()), Charsets.UTF_8))
            val chunkSize = qResp.getInt("chunk")
            assertEquals(HybridCrypto.CHUNK_SIZE, chunkSize)
            assertEquals("new", qResp.getJSONObject("items").getJSONObject(upFid).getString("s"))

            val totalChunks = (uploadData.size + chunkSize - 1) / chunkSize
            val upHashes = ArrayList<ByteArray>(totalChunks)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            for (idx in 0 until totalChunks) {
                val off = idx * chunkSize
                val len = minOf(chunkSize, uploadData.size - off)
                val slice = uploadData.copyOfRange(off, off + len)
                upHashes.add(HybridCrypto.sha256(slice))

                val metaJson = JSONObject()
                    .put("id", upFid)
                    .put("name", "Camera/clip.bin")
                    .put("idx", idx)
                    .put("total", totalChunks)
                    .put("off", off.toLong())
                    .put("size", uploadData.size.toLong())
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                val sealedMeta = session.sealMeta(metaJson)
                val nonce = HybridCrypto.makeNonce(HybridCrypto.DIR_C2S, HybridCrypto.PURPOSE_CHUNK, session.nextSeq())
                cipher.init(Cipher.ENCRYPT_MODE, session.uploadKeySpec(upFid), GCMParameterSpec(128, nonce))
                cipher.updateAAD(session.sessionId + HybridCrypto.sha256(sealedMeta))
                val ct = cipher.doFinal(slice)
                val resp = HybridCrypto.postRaw(
                    client = client,
                    url = "$baseUrl/u",
                    body = nonce + ct,
                    headers = mapOf(
                        "X-SD-Session" to session.sessionHex,
                        "X-M" to Base64.getEncoder().encodeToString(sealedMeta)
                    )
                )
                assertEquals("ok", String(resp, Charsets.US_ASCII))
            }

            val rootSha = HybridCrypto.treeRoot(uploadData.size.toLong(), upHashes)
            val fReq = JSONObject().put("id", upFid).put("sha", rootSha).toString().toByteArray(Charsets.UTF_8)
            val fResp = JSONObject(String(session.callCtrl(client, baseUrl, "/f", fReq), Charsets.UTF_8))
            assertEquals("ok", fResp.getString("s"))
            assertEquals(1, receivedEvents.size)
            val savedFile = File(receivedDir, "Camera/clip.bin")
            assertTrue(savedFile.isFile)
            assertArrayEquals(uploadData, savedFile.readBytes())

            // 4. Phone A -> Phone B multi-chunk encrypted download (/l -> /d -> /h)
            val listResp = JSONObject(String(session.callCtrl(client, baseUrl, "/l", "ls".toByteArray(Charsets.US_ASCII)), Charsets.UTF_8))
            val filesArr = listResp.getJSONArray("files")
            assertEquals(1, filesArr.length())
            val listed = filesArr.getJSONObject(0)
            assertEquals(outboxFid, listed.getString("id"))
            assertEquals(outboxPayload.size.toLong(), listed.getLong("size"))

            val dnChunks = (outboxPayload.size + chunkSize - 1) / chunkSize
            val dnOut = ByteArrayOutputStream(outboxPayload.size)
            val dnHashes = ArrayList<ByteArray>(dnChunks)
            for (idx in 0 until dnChunks) {
                val reqPlain = JSONObject().put("id", outboxFid).put("idx", idx).toString().toByteArray(Charsets.UTF_8)
                val reqBlob = session.sealCtrl("/d", reqPlain)
                val respBlob = HybridCrypto.postRaw(
                    client = client,
                    url = "$baseUrl/d",
                    body = reqBlob,
                    headers = mapOf("X-SD-Session" to session.sessionHex)
                )
                val plainChunk = session.openDownloadChunk(outboxFid, reqBlob, respBlob)
                dnOut.write(plainChunk)
                dnHashes.add(HybridCrypto.sha256(plainChunk))
            }
            assertArrayEquals(outboxPayload, dnOut.toByteArray())

            // Poll /h until hash is ready and verify SD-TREE-V2 parity
            var remoteSha: String? = null
            for (attempt in 0 until 20) {
                val hPlain = JSONObject().put("id", outboxFid).toString().toByteArray(Charsets.UTF_8)
                val hResp = JSONObject(String(session.callCtrl(client, baseUrl, "/h", hPlain), Charsets.UTF_8))
                if (hResp.getString("s") == "ok") {
                    remoteSha = hResp.getString("sha")
                    break
                }
                Thread.sleep(50)
            }
            assertNotNull(remoteSha)
            assertEquals(HybridCrypto.treeRoot(outboxPayload.size.toLong(), dnHashes), remoteSha)

            // 5. Rotating QR invalidates old session (403) and lets a fresh peer pair
            val psk2 = ByteArray(32).also { rng.nextBytes(it) }
            sm.rotate(psk2, identity.fingerprintHex)
            assertFalse(sm.status().first)
            try {
                session.callCtrl(client, baseUrl, "/l", "ls".toByteArray(Charsets.US_ASCII))
                fail("Old session must be rejected after QR rotation")
            } catch (e: HttpStatusException) {
                assertEquals(403, e.code)
            }

            val link2 = ParsedLink(baseUrl, "127.0.0.1:${server.actualPort}", identity.fingerprintHex, psk2, 2)
            val session2 = HybridCrypto.establishSession(client, link2)
            assertTrue(session2.sessionHex.length == 32)
            assertTrue(sm.status().first)
        } finally {
            server.stop()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            tmpRoot.deleteRecursively()
        }
    }
}

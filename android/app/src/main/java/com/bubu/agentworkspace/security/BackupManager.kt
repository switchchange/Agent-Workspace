package com.bubu.agentworkspace.security

import android.content.Context
import android.util.Base64
import com.bubu.agentworkspace.data.local.AppDatabase
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Enterprise v1.5 — Encrypted Backup & LAN Sync.
 *
 * Bundle = JSON { dbBase64, secrets{slot:value}, createdAt, appVersion }.
 * The whole bundle is AES-256-GCM encrypted with a key derived from the
 * USER PASSPHRASE (PBKDF2-HMAC-SHA256, 210k iterations, random 16-byte
 * salt) — Android Keystore keys cannot move between devices, so a
 * passphrase is what makes the file portable. API keys / cookies inside
 * are therefore only as safe as the passphrase. Never logged.
 *
 * File format: "AWBK1" magic + salt(16) + iv(12) + ciphertext.
 * LAN sync: one-shot local TCP server (random token + 5-minute expiry)
 * serving the same encrypted bundle; QR/manual code carries
 * host:port:token. The bundle stays passphrase-encrypted in transit.
 */
@Singleton
class BackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val apiKeyStore: ApiKeyStore,
    private val appDatabase: AppDatabase,
) {
    companion object {
        private const val MAGIC = "AWBK1"
        private const val ITERATIONS = 210_000
        const val LAN_TIMEOUT_MS = 5 * 60 * 1000L
    }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, 256)
        val bytes = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return SecretKeySpec(bytes, "AES")
    }

    /** Build the encrypted bundle bytes. Caller writes/shares them. */
    suspend fun exportEncrypted(passphrase: String): ByteArray = withContext(Dispatchers.IO) {
        require(passphrase.length >= 8) { "passphrase_too_short" }
        val dbFile = context.getDatabasePath(AppDatabase.DATABASE_NAME)
        // Flush WAL via Room's live writable connection so the copied DB file is complete.
        runCatching {
            appDatabase.openHelper.writableDatabase
                .query("PRAGMA wal_checkpoint(TRUNCATE)")
                .use { it.moveToFirst() }
        }
        val bundle = JSONObject()
            .put("format", 1)
            .put("createdAtMillis", System.currentTimeMillis())
            .put("dbBase64", Base64.encodeToString(dbFile.readBytes(), Base64.NO_WRAP))
            .put("secrets", JSONObject(apiKeyStore.exportAllSecrets()))
        val plain = bundle.toString().toByteArray(Charsets.UTF_8)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt))
        MAGIC.toByteArray() + salt + cipher.iv + cipher.doFinal(plain)
    }

    /**
     * Decrypt + restore. Closes the active Room connection, replaces the DB file,
     * and re-encrypts every secret into THIS device's Keystore. Returns secret count.
     * App must be restarted after a successful import (caller must not write to Room afterwards).
     */
    suspend fun importEncrypted(data: ByteArray, passphrase: String): Int = withContext(Dispatchers.IO) {
        val magic = MAGIC.toByteArray()
        require(data.size > magic.size + 28 && data.copyOfRange(0, magic.size).contentEquals(magic)) {
            "not_a_backup"
        }
        val salt = data.copyOfRange(magic.size, magic.size + 16)
        val iv = data.copyOfRange(magic.size + 16, magic.size + 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(128, iv))
        val plain = try {
            cipher.doFinal(data.copyOfRange(magic.size + 28, data.size))
        } catch (_: Exception) {
            throw IllegalArgumentException("wrong_passphrase")
        }
        val bundle = JSONObject(String(plain, Charsets.UTF_8))
        val dbBytes = Base64.decode(bundle.getString("dbBase64"), Base64.NO_WRAP)
        val dbFile = context.getDatabasePath(AppDatabase.DATABASE_NAME)
        dbFile.parentFile?.mkdirs()
        // Close the live Room instance before overwriting the underlying SQLite file.
        runCatching { appDatabase.close() }
        // Remove WAL/SHM so the restored file is authoritative.
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
        dbFile.writeBytes(dbBytes)
        val secretsJson = bundle.optJSONObject("secrets") ?: JSONObject()
        val secrets = mutableMapOf<String, String>()
        secretsJson.keys().forEach { k -> secrets[k] = secretsJson.getString(k) }
        apiKeyStore.importSecrets(secrets)
    }

    /**
     * v1.7.1 P2 non-destructive self-test: AES-256-GCM round-trip of a
     * DUMMY payload through a temp file in cacheDir (same format/key
     * derivation as real backups). The live Room DB and secrets are
     * never read or touched. Returns (cipherBytes, millis).
     */
    suspend fun selfTestRoundTrip(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val passphrase = "self-test-dummy-passphrase"
        val dummy = JSONObject()
            .put("format", 1)
            .put("dummy", "agent-workspace-self-test")
            .put("createdAtMillis", started)
            .toString().toByteArray(Charsets.UTF_8)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val enc = Cipher.getInstance("AES/GCM/NoPadding")
        enc.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt))
        val blob = MAGIC.toByteArray() + salt + enc.iv + enc.doFinal(dummy)
        val tmp = File(context.cacheDir, "aw-selftest-backup.awbk")
        try {
            tmp.writeBytes(blob)
            val data = tmp.readBytes()
            val magic = MAGIC.toByteArray()
            require(data.copyOfRange(0, magic.size).contentEquals(magic)) { "bad_magic" }
            val dec = Cipher.getInstance("AES/GCM/NoPadding")
            dec.init(
                Cipher.DECRYPT_MODE,
                deriveKey(passphrase, data.copyOfRange(magic.size, magic.size + 16)),
                GCMParameterSpec(128, data.copyOfRange(magic.size + 16, magic.size + 28)),
            )
            val plain = dec.doFinal(data.copyOfRange(magic.size + 28, data.size))
            require(plain.contentEquals(dummy)) { "roundtrip_mismatch" }
            blob.size to (System.currentTimeMillis() - started)
        } finally {
            tmp.delete()
        }
    }

    data class LanOffer(val host: String, val port: Int, val token: String) {
        fun code(): String = "$host:$port:$token"
        companion object {
            fun parse(raw: String): LanOffer? {
                val parts = raw.trim().split(":")
                if (parts.size != 3) return null
                val port = parts[1].toIntOrNull() ?: return null
                if (port !in 1..65535) return null
                if (parts[0].isBlank() || parts[2].length < 8) return null
                return LanOffer(parts[0], port, parts[2])
            }
        }
    }

    private fun readBoundedToken(input: java.io.InputStream, maxBytes: Int = 256): String {
        val buf = java.io.ByteArrayOutputStream()
        var count = 0
        while (count < maxBytes) {
            val b = input.read()
            if (b == -1 || b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            count++
        }
        return buf.toString(Charsets.UTF_8.name()).trim()
    }

    fun localIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    /**
     * Serve [bundle] once on a random LAN port. Blocks (IO) until one
     * authenticated download completes or [LAN_TIMEOUT_MS] passes.
     * [onOffer] is called with the code to show as QR / manual text.
     */
    suspend fun serveLanOnce(bundle: ByteArray, onOffer: (LanOffer) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val host = localIpv4() ?: return@withContext false
            val token = ByteArray(9).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
            val expectedBytes = token.toByteArray(Charsets.UTF_8)
            ServerSocket(0).use { server ->
                server.soTimeout = LAN_TIMEOUT_MS.toInt()
                onOffer(LanOffer(host, server.localPort, token))
                val deadline = System.currentTimeMillis() + LAN_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    val socket = try {
                        server.accept()
                    } catch (_: Exception) {
                        return@withContext false
                    }
                    socket.use { s ->
                        s.soTimeout = 15_000
                        val line = readBoundedToken(s.getInputStream())
                        val receivedBytes = line.toByteArray(Charsets.UTF_8)
                        if (java.security.MessageDigest.isEqual(receivedBytes, expectedBytes)) {
                            val out = s.getOutputStream()
                            out.write(bundle)
                            out.flush()
                            return@withContext true
                        }
                    }
                }
                false
            }
        }

    /** Download an encrypted bundle from a LAN offer (still passphrase-encrypted). */
    suspend fun fetchLan(offer: LanOffer): ByteArray = withContext(Dispatchers.IO) {
        Socket(offer.host, offer.port).use { socket ->
            socket.soTimeout = 30_000
            socket.getOutputStream().write((offer.token + "\n").toByteArray())
            socket.getOutputStream().flush()
            socket.getInputStream().readBytes()
        }
    }
}

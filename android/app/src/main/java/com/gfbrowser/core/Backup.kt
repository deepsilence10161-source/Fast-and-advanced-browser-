package com.gfbrowser.core

import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted `.abb` profile backup — byte-compatible with the Python agent-browser
 * stack (v0.2.0): MAGIC || nonce(12) || AES-256-GCM(ciphertext) || tag(16), where the
 * plaintext is a ZIP holding `agent-browser-manifest.json` + payload files.
 */
class BackupError(message: String) : Exception(message)

object AbbBackup {
    private val MAGIC = "AGENT-BROWSER-BACKUP\u0001".toByteArray(Charsets.ISO_8859_1)
    private const val MANIFEST_NAME = "agent-browser-manifest.json"
    private const val NONCE_SIZE = 12
    private const val TAG_BITS = 128
    private val SKIP_NAMES = setOf(
        "singletoncookie", "singletonlock", "singletonsocket", "devtoolsactiveport",
        ".gf-lock", "gf-backup-runner.lock",
    )

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun sha256File(file: File): String = sha256Hex(file.readBytes())

    data class CreateResult(val path: String, val sha256: String, val files: Int, val bytes: Long)

    /** Creates an encrypted `.abb` from `sources` (each item = file, or directory walked recursively). */
    fun create(sources: List<Pair<File, String>>, destination: File, key: ByteArray): CreateResult {
        if (key.size != 32) throw BackupError("A 32-byte (64 hex or base64url) backup key is required.")
        val manifestFiles = LinkedHashMap<String, Map<String, Any?>>()
        val skipped = ArrayList<String>()
        val plainZipBytes = ByteArrayOutputStream()
        ZipOutputStream(plainZipBytes).use { zip ->
            for ((root, prefix) in sources) {
                if (!root.exists()) continue
                val entries: List<Pair<File, String>> = if (root.isFile) {
                    listOf(root to prefix)
                } else {
                    root.walkTopDown().filter { it.isFile }.map { file ->
                        file to (if (prefix.isEmpty()) file.relativeTo(root).path else "$prefix/${file.relativeTo(root).path}")
                    }.toList()
                }
                for ((file, name) in entries) {
                    if (file.name.lowercase() in SKIP_NAMES) {
                        skipped += name
                        continue
                    }
                    val safeName = safeMember(name)
                    if (safeName == null) {
                        skipped += name
                        continue
                    }
                    val bytes = file.readBytes()
                    zip.putNextEntry(ZipEntry(safeName))
                    zip.write(bytes)
                    zip.closeEntry()
                    manifestFiles[safeName] = linkedMapOf(
                        "sha256" to sha256Hex(bytes),
                        "size" to bytes.size.toLong(),
                    )
                }
            }
            val manifest = Json.obj(
                "version" to 1,
                "created_at" to java.time.Instant.now().toString(),
                "source_name" to "gf-browser-android",
                "files" to manifestFiles,
                "skipped" to skipped,
            ).toString()
            zip.putNextEntry(ZipEntry(MANIFEST_NAME))
            zip.write(manifest.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        destination.parentFile?.mkdirs()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val nonce = ByteArray(NONCE_SIZE).also { SecureRandom().nextBytes(it) }
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(MAGIC)
        val ciphertext = cipher.doFinal(plainZipBytes.toByteArray())
        FileOutputStream(destination).use { out ->
            out.write(MAGIC)
            out.write(nonce)
            out.write(ciphertext)
        }
        val fileBytes = destination.readBytes()
        return CreateResult(destination.absolutePath, sha256Hex(fileBytes), manifestFiles.size, fileBytes.size.toLong())
    }

    data class VerifyResult(val files: Int, val createdAt: String?, val sourceName: String?)

    fun verify(backup: File, key: ByteArray): VerifyResult {
        val plain = decrypt(backup, key)
        return try { verifyZip(plain) } finally { plain.fill(0) }
    }

    /** Verifies before writing; decrypted ZIP bytes are never stored in a temporary ZIP. */
    fun restore(backup: File, key: ByteArray, profileDir: File): VerifyResult {
        val plain = decrypt(backup, key)
        var staging: File? = null
        try {
            val result = verifyZip(plain)
            val stage = File(profileDir.parentFile, ".${profileDir.name}.restore-${System.currentTimeMillis()}")
            staging = stage
            stage.deleteRecursively()
            if (!stage.mkdirs()) throw BackupError("Could not create restore staging directory.")
            ZipInputStream(ByteArrayInputStream(plain)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name != MANIFEST_NAME && !entry.isDirectory) {
                        val safe = safeMember(entry.name) ?: throw BackupError("The backup contains an unsafe path.")
                        val target = File(stage, safe)
                        target.parentFile?.mkdirs()
                        target.outputStream().use { output -> zip.copyTo(output) }
                    }
                    zip.closeEntry()
                }
            }
            val rollback = File(profileDir.parentFile, ".${profileDir.name}.rollback-${System.currentTimeMillis()}")
            rollback.deleteRecursively()
            try {
                if (profileDir.exists() && !profileDir.renameTo(rollback)) throw BackupError("Could not stage existing profile.")
                if (!stage.renameTo(profileDir)) throw BackupError("Could not activate restored profile.")
                rollback.deleteRecursively()
            } catch (error: Exception) {
                if (!profileDir.exists() && rollback.exists()) rollback.renameTo(profileDir)
                throw BackupError("Restore failed; the previous profile was retained where possible.")
            }
            return result
        } finally {
            staging?.deleteRecursively()
            plain.fill(0)
        }
    }

    private fun decrypt(backup: File, key: ByteArray): ByteArray {
        if (key.size != 32) throw BackupError("A 32-byte backup key is required.")
        val raw = backup.readBytes()
        if (raw.size < MAGIC.size + NONCE_SIZE + 16) throw BackupError("The backup is too short or has an invalid format.")
        for (index in MAGIC.indices) {
            if (raw[index] != MAGIC[index]) throw BackupError("The backup format is not recognized.")
        }
        val nonce = raw.copyOfRange(MAGIC.size, MAGIC.size + NONCE_SIZE)
        val ciphertext = raw.copyOfRange(MAGIC.size + NONCE_SIZE, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(MAGIC)
        return try {
            cipher.doFinal(ciphertext)
        } catch (error: Exception) {
            throw BackupError("Backup authentication failed; the key or data is invalid.")
        }
    }

    private fun verifyZip(plain: ByteArray): VerifyResult {
        val entries = LinkedHashMap<String, ByteArray>()
        try {
            var total = 0L
            ZipInputStream(ByteArrayInputStream(plain)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entries.size >= 10_000 || entries.containsKey(entry.name) || safeMember(entry.name) == null || entry.isDirectory) {
                        throw BackupError("The backup contains an unsafe or duplicated member.")
                    }
                    val data = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > 512L * 1024 * 1024) throw BackupError("The backup expands beyond the safety limit.")
                        data.write(buffer, 0, read)
                    }
                    entries[entry.name] = data.toByteArray()
                    zip.closeEntry()
                }
            }
            val manifestBytes = entries[MANIFEST_NAME] ?: throw BackupError("The backup manifest is missing.")
            val manifest = Json.parse(manifestBytes.toString(Charsets.UTF_8))
            if (Json.int(manifest, "version", -1) != 1) throw BackupError("The backup manifest has an unsupported format.")
            val files = manifest.optJSONObject("files") ?: throw BackupError("The backup manifest has no file list.")
            val expected = files.keys().asSequence().toSet()
            if (expected != entries.keys.filter { it != MANIFEST_NAME }.toSet()) throw BackupError("The backup file list does not match its manifest.")
            for (name in expected) {
                val meta = files.getJSONObject(name)
                val bytes = entries[name] ?: throw BackupError("A backup member is missing.")
                if (bytes.size.toLong() != meta.optLong("size", -1L) || sha256Hex(bytes) != meta.optString("sha256")) {
                    throw BackupError("Backup integrity verification failed.")
                }
            }
            return VerifyResult(expected.size, Json.str(manifest, "created_at"), Json.str(manifest, "source_name"))
        } catch (error: BackupError) {
            throw error
        } catch (_: Exception) {
            throw BackupError("The backup archive is damaged or invalid.")
        } finally {
            entries.values.forEach { it.fill(0) }
        }
    }

    private fun safeMember(name: String): String? {
        if (name.contains("\\")) return null
        val parts = name.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (parts[0].endsWith(":")) return null
        return parts.joinToString("/")
    }

    fun decodeKey(encoded: String): ByteArray {
        val trimmed = encoded.trim()
        if (Regex("^[0-9a-fA-F]{64}$").matches(trimmed)) {
            return trimmed.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
        val normalized = trimmed.replace('-', '+').replace('_', '/')
        val padded = normalized.padEnd(((normalized.length + 3) / 4) * 4, '=')
        val decoded = java.util.Base64.getDecoder().decode(padded)
        if (decoded.size != 32) throw BackupError("The backup key must decode to exactly 32 bytes.")
        return decoded
    }

    fun generateKey(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun copyFile(source: File, destination: File) {
        FileInputStream(source).use { input -> FileOutputStream(destination).use { output -> input.copyTo(output) } }
    }
}

package com.gfbrowser.core

import java.io.File

/**
 * New activity writes go only to an authenticated, encrypted preference store.
 * The pre-1.2.1 JSON file is read as a migration source when no encrypted copy
 * exists, but is deliberately never changed or deleted automatically.
 *
 * SecretStore is injected for deterministic failure/migration tests. Production
 * must supply the Keystore-backed EncryptedSharedPreferences adapter.
 */
class ActivityJournalStore(private val legacyFile: File, private val encrypted: SecretStore) {
    @Volatile var storageWarning: Boolean = false
        private set
    private var protectedReadFailed = false
    private var loadAttempted = false

    @Synchronized fun load(): String? {
        loadAttempted = true
        val stored = try {
            encrypted.read(KEY)
        } catch (_: Exception) {
            // Do not replace a possibly recoverable encrypted journal with an
            // empty one if the keystore or encrypted preferences cannot be read.
            protectedReadFailed = true
            storageWarning = true
            return null
        }
        if (stored != null) return stored
        if (!legacyFile.isFile) return null
        return try {
            legacyFile.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            storageWarning = true
            null
        }
    }

    @Synchronized fun save(serialized: String): Boolean {
        if (!loadAttempted || protectedReadFailed) {
            storageWarning = true
            return false
        }
        val saved = try {
            encrypted.write(KEY, serialized)
        } catch (_: Exception) {
            false
        }
        storageWarning = !saved
        return saved
    }

    @Synchronized fun preserveUnreadableData() {
        protectedReadFailed = true
        storageWarning = true
    }

    fun hasLegacyFile(): Boolean = legacyFile.isFile

    private companion object { const val KEY = "activity_journal_v1" }
}

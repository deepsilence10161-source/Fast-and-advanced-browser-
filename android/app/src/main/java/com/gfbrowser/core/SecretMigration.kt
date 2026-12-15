package com.gfbrowser.core

/** Minimal adapter so migration and its failure paths can be tested without Android. */
interface SecretStore {
    fun read(key: String): String?
    fun write(key: String, value: String): Boolean
    fun removeAll(keys: Set<String>): Boolean
}

class SecretMigrationException : IllegalStateException("Secure preference migration failed; no secret values are included in this error.")

/**
 * Copy-verify-delete: existing encrypted values are never overwritten, and the
 * legacy store is not touched until every pending value has been verified.
 * A partial encrypted write is safe to retry after a process interruption.
 */
object SecretMigration {
    fun migrate(legacy: SecretStore, encrypted: SecretStore, keys: Set<String>) {
        try {
            val pending = keys.mapNotNull { key -> legacy.read(key)?.let { key to it } }
            if (pending.isEmpty()) return
            for ((key, source) in pending) {
                val target = encrypted.read(key)
                if (target != null && target != source) throw SecretMigrationException()
                if (target == null && !encrypted.write(key, source)) throw SecretMigrationException()
                if (encrypted.read(key) != source) throw SecretMigrationException()
            }
            if (!legacy.removeAll(pending.map { it.first }.toSet())) throw SecretMigrationException()
        } catch (_: Exception) {
            throw SecretMigrationException()
        }
    }
}

package com.gfbrowser

import com.gfbrowser.core.ActivityEvent
import com.gfbrowser.core.ActivityJournalStore
import com.gfbrowser.core.ActivityKinds
import com.gfbrowser.core.ActivityNotificationPolicy
import com.gfbrowser.core.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** Tests migration/failure policy with a fake store; Android encryption is tested separately. */
class ActivityJournalStoreTest {
    private class FakeStore : SecretStore {
        val values = mutableMapOf<String, String>()
        var failRead = false
        var failWrite = false
        var writes = 0
        override fun read(key: String): String? {
            if (failRead) error("unavailable")
            return values[key]
        }
        override fun write(key: String, value: String): Boolean {
            writes++
            if (failWrite) return false
            values[key] = value
            return true
        }
        override fun removeAll(keys: Set<String>): Boolean { keys.forEach { values.remove(it) }; return true }
    }

    @Test fun legacyRemainsUntouchedAndProtectedCopyWinsOnNextLoad() {
        val dir = Files.createTempDirectory("gf-activity-test").toFile()
        try {
            val legacy = dir.resolve("activity.json")
            val old = "[{\"label\":\"old fixture\"}]"
            val fresh = "[{\"label\":\"new fixture\"}]"
            legacy.writeText(old)
            val secretStore = FakeStore()
            val initial = ActivityJournalStore(legacy, secretStore)
            assertEquals(old, initial.load())
            assertTrue(initial.hasLegacyFile())
            assertTrue(initial.save(fresh))
            assertEquals(old, legacy.readText())
            assertFalse(legacy.readText().contains("new fixture"))
            val afterRestart = ActivityJournalStore(legacy, secretStore)
            assertEquals(fresh, afterRestart.load())
            assertTrue(afterRestart.save("[]"))
            assertEquals("[]", ActivityJournalStore(legacy, secretStore).load())
            assertEquals(old, legacy.readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun aWriteCannotSkipTheProtectedRead() {
        val dir = Files.createTempDirectory("gf-activity-read-first").toFile()
        try {
            val secretStore = FakeStore()
            val store = ActivityJournalStore(dir.resolve("legacy.json"), secretStore)
            assertFalse(store.save("must-not-overwrite"))
            assertTrue(store.storageWarning)
            assertEquals(0, secretStore.writes)
        } finally { dir.deleteRecursively() }
    }

    @Test fun unreadableProtectedDataIsNeverOverwrittenByFallback() {
        val dir = Files.createTempDirectory("gf-activity-failure").toFile()
        try {
            val legacy = dir.resolve("activity.json").apply { writeText("old") }
            val secretStore = FakeStore().apply { failRead = true }
            val store = ActivityJournalStore(legacy, secretStore)
            assertNull(store.load())
            assertTrue(store.storageWarning)
            assertFalse(store.save("new"))
            assertEquals(0, secretStore.writes)
            assertEquals("old", legacy.readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun failureWarningCanClearOnSuccessfulWriteButCorruptionBlocksWrites() {
        val dir = Files.createTempDirectory("gf-activity-writes").toFile()
        try {
            val secretStore = FakeStore().apply { failWrite = true }
            val store = ActivityJournalStore(dir.resolve("missing.json"), secretStore)
            assertNull(store.load())
            assertFalse(store.save("a"))
            assertTrue(store.storageWarning)
            secretStore.failWrite = false
            assertTrue(store.save("b"))
            assertFalse(store.storageWarning)
            store.preserveUnreadableData()
            assertFalse(store.save("c"))
            assertTrue(store.storageWarning)
            assertEquals("b", ActivityJournalStore(dir.resolve("missing.json"), secretStore).load())
        } finally { dir.deleteRecursively() }
    }

    @Test fun arbitraryNoteTextIsNotCopiedIntoNotificationLabel() {
        val event = ActivityEvent(1, 2, ActivityKinds.NOTE, "sensitive-fixture-do-not-display")
        assertFalse(ActivityNotificationPolicy.label(event).contains(event.label))
        val normal = event.copy(kind = ActivityKinds.SYSTEM, label = "GF Mode ON")
        assertEquals(normal.label, ActivityNotificationPolicy.label(normal))
    }
}

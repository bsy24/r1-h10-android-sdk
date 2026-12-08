package com.ringfitness.capture.demo

import android.content.Context
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SessionDeletionTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun session(id: String, time: Long): File {
        val dir = SessionArchive.directory(context, id)
        assertTrue(dir.mkdirs())
        File(dir, "ring").mkdir()
        File(dir, "ring/imu.csv").writeText("sample")
        SessionArchive.save(context, SessionArchive.blank().put("session", id).put("time", time)
            .put("phase", "complete"), true)
        return dir
    }

    @Test fun deletingHistoryUpdatesLastAndPreservesOtherSessionsAndExports() {
        val first = session("first", 1)
        val middle = session("middle", 2)
        val last = session("last", 3)
        val exported = File(context.cacheDir, "example-export.zip").apply { writeText("exported data") }
        assertTrue(SessionArchive.delete(context, "middle"))
        assertFalse(middle.exists())
        assertEquals("last", SessionArchive.last(context).getString("session"))
        assertTrue(SessionArchive.delete(context, "last"))
        assertFalse(last.exists())
        assertTrue(File(first, "ring/imu.csv").isFile)
        assertEquals("first", SessionArchive.last(context).getString("session"))
        assertEquals(1, SessionArchive.history(context, null).length())
        assertTrue(SessionArchive.delete(context, "first"))
        assertEquals(0, SessionArchive.history(context, null).length())
        assertEquals("", SessionArchive.last(context).getString("session"))
        assertEquals("exported data", exported.readText())
    }

    @Test fun pendingCleanupResumesAndForeignPathsAreRejected() {
        val keep = session("keep", 1)
        val orphan = SessionArchive.directory(context, "interruptedDelete")
        assertTrue(orphan.mkdirs())
        File(orphan, "sample.csv").writeText("x")
        val prefs = context.getSharedPreferences("capture-archive-v1", Context.MODE_PRIVATE)
        prefs.edit().putStringSet("pendingDeletes", setOf(orphan.name)).commit()
        assertTrue(SessionArchive.finishPendingDeletes(context).isEmpty())
        assertFalse(orphan.exists())
        assertTrue(SessionArchive.finishPendingDeletes(context).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { SessionArchive.delete(context, "../keep") }
        assertThrows(IllegalStateException::class.java) { SessionArchive.delete(context, "unknown") }
        assertTrue(keep.exists())
    }

    @Test fun cleanupOnlyRemovesTransfersOwnedByDeletedSession() {
        val address = "02:00:00:00:00:01"
        fun owned(id: String, time: Long, start: Long, end: Long) {
            val dir = session(id, time)
            SessionArchive.atomicWrite(File(dir, "ring-owner.json"),
                JSONObject().put("address", address).put("sessionId", 2)
                    .put("earliestUtc", start).put("latestUtc", end).toString())
        }
        val staging = File(context.filesDir, "ring-transfers").apply { mkdirs() }
        val complete = File(staging, "020000000001_2_12000_500.rfc4").apply { writeText("a") }
        val partial = File(staging, "020000000001_2_12000_900.partial").apply { writeText("b") }
        val foreign = File(staging, "020000000001_2_13000_500.rfc4").apply { writeText("c") }
        owned("shared", 20, 12000, 12000)
        owned("sharedWindow", 30, 11990, 12010)
        assertTrue(SessionArchive.delete(context, "shared"))
        assertTrue(complete.exists() && partial.exists())
        owned("lastOwner", 40, 12000, 12000)
        assertTrue(SessionArchive.delete(context, "sharedWindow"))
        assertTrue(SessionArchive.delete(context, "lastOwner"))
        assertFalse(complete.exists() || partial.exists())
        assertTrue(foreign.exists())
    }
}

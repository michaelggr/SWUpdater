package com.swupdater.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureBufferTest {

    @Test
    fun evictsOldestNonCriticalCommandsUnderBudget() {
        val buffer = CaptureBuffer(maxBytes = 100)
        val payload = "x".repeat(30)

        assertTrue(buffer.put("OldEvent", mapOf("data" to payload)))
        assertTrue(buffer.put("AnotherEvent", mapOf("data" to payload)))
        assertTrue(buffer.put("HubUserLogin", mapOf("data" to payload)))
        assertTrue(buffer.put("NewEvent", mapOf("data" to payload)))

        val snapshot = buffer.snapshot()
        assertTrue(snapshot.containsKey("HubUserLogin"))
        assertTrue(snapshot.containsKey("NewEvent"))
        assertEquals(2, snapshot.size)
        assertFalse(snapshot.containsKey("OldEvent"))
        assertFalse(snapshot.containsKey("AnotherEvent"))
    }

    @Test
    fun neverEvictsCriticalCommandsEvenWhenOverBudget() {
        val buffer = CaptureBuffer(maxBytes = 50)
        val payload = "x".repeat(30)

        assertTrue(buffer.put("HubUserLogin", mapOf("data" to payload)))
        assertTrue(buffer.put("HubUnitList", mapOf("data" to payload)))
        assertTrue(buffer.put("HubUserRunes", mapOf("data" to payload)))

        assertEquals(3, buffer.snapshot().size)
    }

    @Test
    fun replacingCommandUpdatesVersionAndSize() {
        val buffer = CaptureBuffer(maxBytes = 1000)
        assertTrue(buffer.put("SomeEvent", mapOf("v" to 1)))
        val v1 = buffer.version()
        assertTrue(buffer.put("SomeEvent", mapOf("v" to 2)))
        assertTrue(buffer.version() > v1)
        assertEquals(2, (buffer.snapshot()["SomeEvent"] as Map<*, *>)["v"])
    }
}

package com.example.csicollector

import org.junit.Assert.*
import org.junit.Test

class SdPathsTest {
    @Test fun folderNamesRespectFatAndCanonicalPaths() {
        listOf("", ".", "..", "a/b", "a\\b", "a:b", "a?b", "a*b", "a|b", "a\"b", "trailing.", "trailing ", "control\u0000")
            .forEach { assertNotNull("Accepted invalid name: $it", SdPaths.nameError(it)) }
        assertNull(SdPaths.nameError("walking session_2026-10-06"))
        assertEquals("/sessions/walking session", SdPaths.child("/sessions", "walking session"))
        assertEquals("/", SdPaths.parent("/sessions"))
        assertEquals("/sessions", SdPaths.parent("/sessions/walking"))
    }

    @Test fun limitsCountUtf8BytesRatherThanCharacters() {
        assertNull(SdPaths.nameError("a".repeat(255)))
        assertNotNull(SdPaths.nameError("a".repeat(256)))
        assertNull(SdPaths.nameError("é".repeat(127)))
        assertNotNull(SdPaths.nameError("é".repeat(128)))
        assertEquals(512, SdPaths.child("/" + "a".repeat(255), "b".repeat(255)).length)
        assertTrue(runCatching { SdPaths.child("/" + "a".repeat(255) + "/x", "b".repeat(255)) }.isFailure)
    }

    @Test fun browserRejectsUnexpectedChildrenAndTraversal() {
        assertTrue(SdPaths.isDirectChild("/sessions", "/sessions/data.csv"))
        assertFalse(SdPaths.isDirectChild("/sessions", "/sessions/child/data.csv"))
        assertFalse(SdPaths.isDirectChild("/sessions", "/elsewhere/data.csv"))
        assertFalse(SdPaths.isDirectChild("/", "/"))
        listOf("relative.csv", "/sessions/../data.csv", "/sessions//data.csv", "/sessions/./data.csv", "/sessions/")
            .forEach { assertTrue("Accepted invalid path: $it", runCatching { SdPaths.canonical(it) }.isFailure) }
    }

    @Test fun zipEntriesStayRelativeAndInsideSelectedFolder() {
        assertEquals("sessions/data.csv", SdPaths.archivePath("/sessions", "/sessions/data.csv"))
        assertEquals("sessions/walking/data.csv", SdPaths.archivePath("/", "/sessions/walking/data.csv"))
        assertEquals("sessions", SdPaths.archivePath("/sessions", "/sessions"))
        assertTrue(runCatching { SdPaths.archivePath("/sessions", "/sessions-other/data.csv") }.isFailure)
        assertTrue(runCatching { SdPaths.archivePath("/sessions", "/data.csv") }.isFailure)
        assertTrue(runCatching { SdPaths.archivePath("/sessions", "/sessions/../data.csv") }.isFailure)
        assertTrue(runCatching { SdPaths.archivePath("/", "/") }.isFailure)
    }
}

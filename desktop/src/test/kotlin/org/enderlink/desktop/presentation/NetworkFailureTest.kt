package org.enderlink.desktop.presentation

import java.io.EOFException
import java.io.IOException
import java.nio.file.AccessDeniedException
import kotlin.test.*

class NetworkFailureTest {
    @Test
    fun `agent failure preserves archive and filesystem causes with recovery instructions`() {
        val archive = agentFailureMessage(IOException("ZipFile invalid LOC header (bad signature)"))
        assertContains(archive, "ZipFile invalid LOC header")
        assertContains(archive, "cli network shutdown")
        val permissions = agentFailureMessage(AccessDeniedException("/private/agent.lock"))
        assertContains(permissions, "/private/agent.lock")
        assertContains(agentFailureMessage(EOFException()), "EOFException")
    }
}

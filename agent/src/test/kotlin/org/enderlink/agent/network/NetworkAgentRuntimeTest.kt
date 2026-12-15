package org.enderlink.agent.network

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.*

class NetworkAgentRuntimeTest {
    @TempDir lateinit var root: Path

    @Test
    fun `agent resources remain readable after original installation is overwritten`() {
        val source = root.resolve("installation with spaces/app.jar")
        Files.createDirectories(source.parent)
        jar(source, "before update")
        val state = root.resolve("agent")
        val snapshot = Path.of(NetworkAgentRuntime.prepare(state, source.toString()))
        URLClassLoader(arrayOf(snapshot.toUri().toURL()), null).use { loader ->
            assertEquals("before update", loader.getResourceAsStream("deployment.properties")?.bufferedReader()?.use { it.readText() })
            jar(source, "a different build with different ZIP offsets")
            assertEquals("before update", loader.getResourceAsStream("deployment.properties")?.bufferedReader()?.use { it.readText() })
        }
        val next = Path.of(NetworkAgentRuntime.prepare(state, source.toString()))
        URLClassLoader(arrayOf(next.toUri().toURL()), null).use { loader ->
            assertEquals("a different build with different ZIP offsets",
                loader.getResourceAsStream("deployment.properties")?.bufferedReader()?.use { it.readText() })
        }
        assertFalse(Files.exists(snapshot)) // No agent owns the previous snapshot at preparation time.
    }

    @Test
    fun `development class directories and JAR wildcards keep independent copies and unrelated files`() {
        val classes = Files.createDirectories(root.resolve("classes/pkg"))
        Files.writeString(classes.resolve("data.txt"), "old resource")
        val library = Files.createDirectory(root.resolve("lib"))
        jar(library.resolve("dependency.jar"), "dependency")
        val unrelated = Files.createDirectories(root.resolve("agent/runtime/unrelated"))
        Files.writeString(unrelated.resolve("keep"), "keep")
        val classpath = listOf(classes.parent.toString(), library.resolve("*").toString(), root.resolve("missing-output").toString())
            .joinToString(File.pathSeparator)
        val snapshot = NetworkAgentRuntime.prepare(root.resolve("agent"), classpath).split(File.pathSeparator)
        Files.writeString(classes.resolve("data.txt"), "new resource")
        assertEquals(2, snapshot.size)
        assertEquals("old resource", Files.readString(Path.of(snapshot.first()).resolve("pkg/data.txt")))
        assertEquals("keep", Files.readString(unrelated.resolve("keep")))
        if (Files.getFileStore(root).supportsFileAttributeView("posix"))
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(Path.of(snapshot[1]))))
    }

    @Test
    fun `classpath containing the agent directory is rejected without recursive copying`() {
        val source = Files.createDirectory(root.resolve("application"))
        Files.writeString(source.resolve("resource.txt"), "keep")
        val state = source.resolve("agent")
        assertFailsWith<IOException> { NetworkAgentRuntime.prepare(state, source.toString()) }
        assertEquals("keep", Files.readString(source.resolve("resource.txt")))
        Files.list(state.resolve("runtime")).use { assertEquals(0L, it.count()) }
    }

    @Test
    fun `unreadable class directory reports IOException and removes the incomplete snapshot`() {
        if (!Files.getFileStore(root).supportsFileAttributeView("posix")) return
        val source = Files.createDirectory(root.resolve("classes"))
        val locked = Files.createDirectory(source.resolve("locked"))
        val permissions = Files.getPosixFilePermissions(locked)
        try {
            Files.setPosixFilePermissions(locked, emptySet())
            if (Files.isReadable(locked)) return // This check needs an ordinary user, not root.
            val state = root.resolve("agent")
            assertFailsWith<IOException> { NetworkAgentRuntime.prepare(state, source.toString()) }
            Files.list(state.resolve("runtime")).use { assertEquals(0L, it.count()) }
        } finally { Files.setPosixFilePermissions(locked, permissions) }
    }

    private fun jar(path: Path, value: String) {
        JarOutputStream(Files.newOutputStream(path)).use { output ->
            output.putNextEntry(JarEntry("deployment.properties"))
            output.write(value.toByteArray())
            output.closeEntry()
        }
    }
}

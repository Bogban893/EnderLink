package org.enderlink.agent.network

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** A private immutable classpath for one agent process; installDist may overwrite the source JARs. */
internal object NetworkAgentRuntime {
    private const val MARKER = ".enderlink-agent-runtime"

    /** Caller holds start.lock and has confirmed agent.lock is free. Never called for a running agent. */
    fun prepare(directory: Path, classpath: String): String {
        val runtime = privateDirectory(directory.resolve("runtime"))
        removeUnused(runtime)
        val snapshot = privateDirectory(Files.createTempDirectory(runtime, "jvm-"))
        try {
            Files.createFile(snapshot.resolve(MARKER)).also(::restrictAccess)
            val sources = classpath.split(File.pathSeparator).filter(String::isNotBlank).flatMap { entry ->
                val path = Path.of(entry).toAbsolutePath().normalize()
                if (path.fileName?.toString() == "*") {
                    Files.list(path.parent).use { paths ->
                        paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }.sorted().toList()
                    }
                } else listOf(path)
            }.filter { Files.exists(it) }
            if (sources.isEmpty()) throw IOException("Не найдены файлы приложения для запуска агента")
            val copied = mutableListOf<Pair<Path, BasicFileAttributes>>()
            val entries = sources.mapIndexed { index, source ->
                val target = snapshot.resolve("$index-${source.fileName}")
                if (Files.isDirectory(source)) {
                    if (snapshot.toRealPath().startsWith(source.toRealPath()))
                        throw IOException("Каталог агента находится внутри classpath. Укажите отдельный каталог состояния или classpath приложения")
                    privateDirectory(target)
                    Files.walk(source).use { paths -> paths.forEach { path ->
                        val destination = target.resolve(source.relativize(path))
                        if (Files.isSymbolicLink(path)) throw IOException("Ссылка в файлах приложения: $path")
                        if (Files.isDirectory(path)) privateDirectory(destination)
                        else copyFile(path, destination, copied)
                    } }
                } else copyFile(source, target, copied)
                target.toString()
            }
            for ((source, before) in copied) {
                val after = Files.readAttributes(source, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime() ||
                    before.fileKey() != after.fileKey())
                    throw IOException("Файлы приложения изменились во время запуска агента. Дождитесь окончания сборки и повторите действие")
            }
            return entries.joinToString(File.pathSeparator)
        } catch (error: Exception) {
            val failure = if (error is java.io.UncheckedIOException)
                error.cause ?: IOException("Не удалось скопировать файлы приложения", error) else error
            try { remove(snapshot) } catch (cleanup: IOException) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun copyFile(source: Path, destination: Path, copied: MutableList<Pair<Path, BasicFileAttributes>>) {
        val attributes = Files.readAttributes(source, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attributes.isRegularFile) throw IOException("Ожидается обычный файл приложения: $source")
        copied += source to attributes
        // Create with owner-only permissions before writing; never copy profile/state files into the runtime.
        Files.createFile(destination).also(::restrictAccess)
        Files.newInputStream(source).use { input -> Files.newOutputStream(destination).use { output -> input.copyTo(output) } }
    }

    private fun removeUnused(runtime: Path) {
        Files.list(runtime).use { paths -> paths.filter { path ->
            path.fileName.toString().startsWith("jvm-") && Files.isDirectory(path, NOFOLLOW_LINKS) &&
                Files.isRegularFile(path.resolve(MARKER), NOFOLLOW_LINKS)
        }.forEach { path ->
            // A Windows JVM can still be releasing a JAR just after agent.lock was released.
            try { remove(path) } catch (_: IOException) { /* Leave it for the next confirmed idle startup. */ }
        } }
    }

    private fun remove(directory: Path) {
        Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

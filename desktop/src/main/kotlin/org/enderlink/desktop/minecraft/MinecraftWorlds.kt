package org.enderlink.desktop.minecraft

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Lists immediate, ordinary world folders in the selected Minecraft saves directory. Blocking I/O. */
internal object MinecraftWorlds {
    fun list(savesDirectory: Path): List<Path> {
        val saves = savesDirectory.toAbsolutePath().normalize()
        if (!Files.isDirectory(saves, NOFOLLOW_LINKS)) return emptyList()
        return Files.list(saves).use { entries ->
            entries.filter { Files.isDirectory(it, NOFOLLOW_LINKS) &&
                !it.fileName.toString().startsWith(".enderlink") &&
                Files.isRegularFile(it.resolve("level.dat"), NOFOLLOW_LINKS) }
                .toList().sortedWith(compareBy({ it.fileName.toString().lowercase() }, { it.toString() }))
        }
    }
}

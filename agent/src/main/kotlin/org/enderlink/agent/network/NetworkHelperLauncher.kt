package org.enderlink.agent.network

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

data class NetworkLaunch(val executable: Path, val config: Path, val controlDirectory: Path)

/** Elevates only the native helper. The agent and Swing stay under the current user. */
class NetworkHelperLauncher {
    fun start(launch: NetworkLaunch): Process {
        val arguments = listOf(launch.executable.toString(), "run", "--config", launch.config.toString(),
            "--control-dir", launch.controlDirectory.toString())
        val os = System.getProperty("os.name").lowercase()
        val command = when {
            os.contains("windows") -> windowsCommand(launch)
            os.contains("linux") && System.getProperty("user.name") == "root" -> arguments
            os.contains("linux") -> listOf("pkexec") + arguments
            else -> throw IOException("Сетевой помощник поддерживает Windows и Linux")
        }
        return ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.PIPE)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
            .start().also { it.outputStream.close() }
    }

    internal fun windowsCommand(launch: NetworkLaunch): List<String> {
        val shell = Path.of(System.getenv("SystemRoot") ?: "C:\\Windows", "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
        val script = launch.controlDirectory.resolve("launch.ps1")
        fun literal(value: String) = "'" + value.replace("'", "''") + "'"
        // All dynamic values are PowerShell single-quoted literals, never code.
        // Paths end in filenames, so quoting for CommandLineToArgvW has no
        // trailing-backslash ambiguity. Config and control paths are absolute.
        val quotedArgs = listOf("run", "--config", launch.config.toString(), "--control-dir", launch.controlDirectory.toString())
            .joinToString(" ") { "\"$it\"" }
        // Windows PowerShell 5.1 needs a BOM to read Cyrillic user paths as UTF-8.
        Files.writeString(script, "\uFEFF" + """
            ${'$'}ErrorActionPreference = 'Stop'
            try {
                ${'$'}p = Start-Process -FilePath ${literal(launch.executable.toString())} -ArgumentList ${literal(quotedArgs)} -Verb RunAs -WindowStyle Hidden -PassThru -Wait
                exit ${'$'}p.ExitCode
            } catch { exit 1 }
        """.trimIndent())
        restrictAccess(script)
        return listOf(shell.toString(), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", script.toString())
    }
}

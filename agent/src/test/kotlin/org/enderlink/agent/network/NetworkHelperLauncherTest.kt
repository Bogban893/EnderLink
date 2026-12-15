package org.enderlink.agent.network

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.*

class NetworkHelperLauncherTest {
    @TempDir lateinit var root: Path

    @Test
    fun `Windows launcher preserves Cyrillic and quoted paths without executing their contents`() {
        val directory = privateDirectory(root.resolve("Дима's folder \$()"))
        val launch = NetworkLaunch(directory.resolve("enderlink-network.exe"), directory.resolve("config.json"), directory)
        val command = NetworkHelperLauncher().windowsCommand(launch)
        val bytes = Files.readAllBytes(directory.resolve("launch.ps1"))
        assertTrue(bytes.take(3) == listOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()), "Windows PowerShell 5.1 requires UTF-8 BOM")
        if (!System.getProperty("os.name").lowercase().contains("windows")) return
        val output = directory.resolve("captured.json")
        fun literal(value: String) = "'" + value.replace("'", "''") + "'"
        val harness = directory.resolve("test-launch.ps1")
        Files.writeString(harness, "\uFEFF" + """
            function Start-Process {
                param([string]${'$'}FilePath, [string]${'$'}ArgumentList, [string]${'$'}Verb, [string]${'$'}WindowStyle, [switch]${'$'}PassThru, [switch]${'$'}Wait)
                @{exe=${'$'}FilePath; arguments=${'$'}ArgumentList; verb=${'$'}Verb} | ConvertTo-Json -Compress | Set-Content -Encoding UTF8 -LiteralPath ${literal(output.toString())}
                [PSCustomObject]@{ExitCode=0}
            }
            . ${literal(directory.resolve("launch.ps1").toString())}
        """.trimIndent())
        val process = ProcessBuilder(command.dropLast(1) + harness.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        val captured = readPrivateJson(output)
        assertEquals(launch.executable.toString(), captured.string("exe"))
        assertTrue(captured.string("arguments").contains(launch.config.toString()))
        assertTrue(captured.string("arguments").contains(launch.controlDirectory.toString()))
        assertEquals("RunAs", captured.string("verb"))
    }
}

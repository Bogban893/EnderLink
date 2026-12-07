package org.enderlink.agent.network

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class NetworkProbeSnapshot(val peer: String, val state: String, val message: String = "")

internal object NetworkProbe {
    fun validate(peer: String, prefix: String) {
        val parts = peer.split(':')
        if (parts.size != 2 || parts[1].toIntOrNull()?.let { it in 1..65535 } != true)
            throw IOException("Укажите виртуальный IPv4 и порт участника, например 100.120.0.2:25571")
        val octets = parts[0].split('.').map { it.toIntOrNull() ?: -1 }
        val network = prefix.substringBefore('/').split('.').map { it.toIntOrNull() ?: -1 }
        val bits = prefix.substringAfter('/').toIntOrNull() ?: -1
        if (octets.size != 4 || network.size != 4 || bits !in 1..32 ||
            octets.any { it !in 0..255 } || network.any { it !in 0..255 } ||
            parts[0] != octets.joinToString(".") || parts[1] != parts[1].toInt().toString())
            throw IOException("Некорректный виртуальный IPv4 или порт участника")
        val mask = -1L shl (32 - bits) and 0xffffffffL
        fun numeric(ip: List<Int>) = ip.fold(0L) { value, octet -> (value shl 8) or octet.toLong() }
        if ((numeric(octets) and mask) != (numeric(network) and mask))
            throw IOException("Адрес участника вне подсети выбранного сервера")
    }

    fun start(executable: Path, peer: String): Process = ProcessBuilder(executable.toString(), "probe", "--peer", peer)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start().also { it.outputStream.close() }

    fun await(process: Process, peer: String): NetworkProbeSnapshot {
        try {
            if (!process.waitFor(11, TimeUnit.SECONDS)) throw IOException("Истекло время проверки участника")
            val output = process.inputStream.use { it.readNBytes(8193) }
            if (output.size > 8192) throw IOException("Сетевой помощник вернул слишком длинный ответ")
            val result = readProbeEvent(output.toString(Charsets.UTF_8), peer, process.exitValue())
            return result
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Проверка участника прервана", e)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun readProbeEvent(output: String, peer: String, exit: Int): NetworkProbeSnapshot {
        val event = jsonObject(output.trim())
        if (event.number("version") != 1L) throw IOException("Несовместимый протокол проверки участника")
        if (exit == 0 && event.string("event") == "probe_ok" && event.string("peer") == peer &&
            event.bool("tcp") && event.bool("udp")) return NetworkProbeSnapshot(peer, "REACHABLE")
        val reason = if (event.string("event") == "error") event.string("message").take(500) else "Проверка TCP/UDP не подтвердилась"
        return NetworkProbeSnapshot(peer, "UNREACHABLE", reason)
    }
}

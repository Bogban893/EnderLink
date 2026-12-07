package org.enderlink.agent.network

import java.io.IOException
import java.nio.file.Path

/** Shared console entry for agent and CLI; both address the same background process. */
object NetworkCommand {
    private const val HELP = """EnderLink network — общий сетевой агент
  network status | connect | disconnect | watch | shutdown
  network probe --peer <виртуальный IPv4:порт> — проверить TCP и UDP до участника
  network server --address <IP/домен[:порт] или https://адрес>
  network default
  network import --config <config.json> — сохранить существующую регистрацию
  network configure [--helper <файл>] [--hostname <имя>] [--key-file <файл>]
                    [--ca-file <PEM/DER>] [--prefix <100.x.x.x/24>] [--auto-connect <true|false>]
  Для другого каталога агента: --state <каталог> в конце любой команды.
Сервер выбирается до регистрации; сначала отключите текущую сеть.
shutdown останавливает общий агент и сеть для всех локальных клиентов.
"""

    fun execute(args: Array<String>) {
        if (args.isEmpty() || args.contentEquals(arrayOf("--help"))) { println(HELP); return }
        require(args.size % 2 == 1) { "Параметры задаются парами\n$HELP" }
        val options = linkedMapOf<String, String>()
        for (index in 1 until args.size step 2) {
            require(options.put(args[index], args[index + 1]) == null) { "Параметр повторён" }
        }
        val allowed = when (args[0]) {
            "server" -> setOf("--address")
            "import" -> setOf("--config")
            "probe" -> setOf("--peer")
            "configure" -> setOf("--helper", "--hostname", "--key-file", "--ca-file", "--prefix", "--auto-connect")
            "status", "connect", "disconnect", "watch", "shutdown", "default" -> emptySet()
            else -> throw IllegalArgumentException(HELP)
        } + "--state"
        require(options.keys.all { it in allowed }) { "Неизвестный параметр\n$HELP" }
        val directory = options["--state"]?.let(Path::of)?.toAbsolutePath()?.normalize() ?: NetworkDefaults.directory()
        NetworkAgentClient(directory).use { client ->
            val initial = client.ensureRunning()
            val snapshot = when (args[0]) {
                "status" -> initial
                "server" -> client.selectServer(false, requireNotNull(options["--address"]) { "Укажите --address" })
                "default" -> client.selectServer(true)
                "import" -> client.importConfig(Path.of(requireNotNull(options["--config"]) { "Укажите --config" }))
                "connect" -> client.connect()
                "disconnect" -> client.disconnect()
                "probe" -> client.probe(requireNotNull(options["--peer"]) { "Укажите --peer" })
                "shutdown" -> client.shutdown()
                "configure" -> {
                    val settings = initial.settings
                    val auto = options["--auto-connect"]?.let { it.toBooleanStrictOrNull() ?: throw IOException("--auto-connect: true или false") }
                    client.configure(settings.copy(helperExecutable = options["--helper"] ?: settings.helperExecutable,
                        hostname = options["--hostname"] ?: settings.hostname, authKeyFile = options["--key-file"] ?: settings.authKeyFile,
                        tlsCaFile = options["--ca-file"] ?: settings.tlsCaFile, ipv4Prefix = options["--prefix"] ?: settings.ipv4Prefix,
                        autoConnect = auto ?: settings.autoConnect))
                }
                else -> {
                    var state = initial
                    while (!Thread.currentThread().isInterrupted) {
                        println(networkJson.toJson(state))
                        state = client.watch(state.sequence)
                    }
                    return
                }
            }
            println(networkJson.toJson(snapshot))
        }
    }
}

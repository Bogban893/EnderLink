package org.enderlink.cli

import org.enderlink.cli.tui.TuiApplication
import org.enderlink.cli.tui.TuiCommands
import org.enderlink.cli.command.ConnectCommand
import org.enderlink.cli.command.ListenCommand
import org.enderlink.cli.command.SendCommand
import org.enderlink.cli.command.ReceiveCommand
import org.enderlink.cli.command.ProfileCommand
import org.enderlink.cli.command.WorldCommand
import org.enderlink.network.iroh.validateRelay
import java.io.IOException
import kotlin.system.exitProcess

private val networkCommands = setOf("listen", "connect", "send", "receive", "world-send", "world-receive")
private val profileCommands = setOf("id", "add", "friends", "remove")
private val localWorldCommands = setOf("world-publish", "world-status", "world-versions", "world-checkout", "world-import-owner")
private val commands = networkCommands + profileCommands + localWorldCommands
private const val HELP = """EnderLink — чат, файлы и версии мира по TCP или через интернет (iroh)
Встроенная сеть:
  network --help — подключение, выбор сервера и состояние общего сетевого агента
Интерактивный интерфейс:
  tui — панели, команды, версии и передача миров
TCP:
  listen [--host <адрес>] [--port <порт>]
  connect --host <адрес> [--port <порт>]
  receive --output <каталог> [--host <адрес>] [--port <порт>] [--retries <0..5>]
  send --host <адрес> (--file <путь> | --directory <каталог>) [--port <порт>] [--retries <0..5>]
  world-publish --source <закрытый мир> --repository <каталог>
  world-import-owner --repository <каталог> --owner-uuid <UUID>
  world-status --repository <каталог>
  world-versions --repository <каталог>
  world-checkout --repository <каталог> --version <ID>
  world-receive --repository <каталог> [--host <адрес>] [--port <порт>]
  world-send --repository <каталог> [--source <закрытый мир>] --host <адрес> [--port <порт>]
Встроенная сеть с проверкой ID и подтверждением приёма:
  world-receive --repository <каталог> --network [--port <порт>]
  world-send --repository <каталог> [--source <закрытый мир>] --network-id <ID> [--port <порт>]
Интернет:
  id | friends
  add <имя> <ID> | remove <имя>
  listen --iroh [--peer <имя>]
  connect --peer <имя> [--relay <https://адрес>]
  receive --iroh --output <каталог> [--peer <имя>] [--retries <0..5>]
  send --peer <имя> (--file <путь> | --directory <каталог>) [--relay <https://адрес>] [--retries <0..5>]
  world-receive --repository <каталог> --iroh [--peer <имя>]
  world-send --repository <каталог> [--source <закрытый мир>] --peer <имя> [--relay <https://адрес>]

Для iroh: --profile <каталог>, --debug (сеть). Профиль по умолчанию: ~/.enderlink/iroh-test.
Оба участника один раз добавляют ID друг друга. Relay после успеха запоминается.
TCP-порт по умолчанию: 25570. Передача возобновляется после разрыва, по умолчанию 2 повтора.
Для выхода из чата: /quit или конец стандартного ввода.
"""

data class CliOptions(
    val command: String, val host: String?, val port: Int,
    val file: String? = null, val output: String? = null, val directory: String? = null,
    val iroh: Boolean = false, val peer: String? = null, val profile: String? = null,
    val relay: String? = null, val debug: Boolean = false,
    val friendName: String? = null, val friendId: String? = null,
    val repository: String? = null, val source: String? = null,
    val version: String? = null,
    val ownerUuid: String? = null,
    val retries: Int = 2,
    val networkId: String? = null,
    val networkReceive: Boolean = false,
)

fun parseArguments(args: Array<String>): CliOptions {
    require(args.isNotEmpty() && args[0] in commands) { "Неизвестная команда" }
    val command = args[0]
    val positionalCount = when (command) { "add" -> 2; "remove" -> 1; else -> 0 }
    require(args.size > positionalCount) { "Недостаточно аргументов $command" }
    val positional = args.drop(1).take(positionalCount)
    require(positional.all { it.isNotBlank() && !it.startsWith("--") }) { "Укажите имя и ID друга для add, имя для remove" }
    val allowed = if (command in profileCommands) setOf("--profile") else if (command in localWorldCommands) {
        when (command) {
            "world-publish" -> setOf("--repository", "--source")
            "world-checkout" -> setOf("--repository", "--version")
            "world-import-owner" -> setOf("--repository", "--owner-uuid")
            else -> setOf("--repository")
        }
    } else {
        val base = setOf("--host", "--port", "--iroh", "--peer", "--profile", "--debug")
        when (command) {
            "send" -> base + setOf("--file", "--directory", "--relay", "--retries")
            "receive" -> base + setOf("--output", "--retries")
            "connect" -> base + "--relay"
            "world-send" -> base + setOf("--repository", "--source", "--relay", "--network-id")
            "world-receive" -> base + setOf("--repository", "--network")
            else -> base
        }
    }
    val options = mutableMapOf<String, String>()
    var index = positionalCount + 1
    while (index < args.size) {
        val key = args[index]
        require(key in allowed) { "Неизвестный параметр: $key" }
        require(key !in options) { "Параметр указан повторно: $key" }
        if (key in setOf("--iroh", "--debug", "--network")) { options[key] = "true"; index++; continue }
        require(index + 1 < args.size && !args[index + 1].startsWith("--")) { "Не указано значение $key" }
        options[key] = args[index + 1]
        index += 2
    }
    val host = options["--host"]
    val peer = options["--peer"]
    val profile = options["--profile"]
    require(host == null || host.isNotBlank()) { "Адрес не должен быть пустым" }
    require(peer == null || peer.isNotBlank()) { "Имя друга не должно быть пустым" }
    require(profile == null || profile.isNotBlank()) { "Путь профиля не должен быть пустым" }
    val iroh = "--iroh" in options || peer != null
    val builtIn = "--network" in options || "--network-id" in options
    require(!builtIn || !iroh) { "Встроенная сеть и iroh не используются одновременно" }
    require("--network" !in options || command == "world-receive" && host == null) { "--network доступен только для world-receive без --host" }
    require("--network-id" !in options || command == "world-send") { "--network-id доступен только для world-send" }
    if (iroh) {
        require(host == null && "--port" !in options) { "Для iroh используйте --peer, без --host и --port" }
        require(command !in setOf("connect", "send", "world-send") || peer != null) { "Для iroh необходим --peer <имя>" }
    } else if (command in networkCommands) {
        require(command !in setOf("connect", "send", "world-send") || host != null || command == "world-send" && "--network-id" in options) { "Для $command необходим --host, --network-id или --peer" }
        require(profile == null && "--relay" !in options && "--debug" !in options) { "--profile, --relay и --debug используются с iroh" }
    }
    options["--relay"]?.let(::validateRelay)
    if (command == "send") {
        require(("--file" in options) xor ("--directory" in options)) { "Укажите ровно один параметр: --file или --directory" }
        require(!(options["--file"] ?: options["--directory"]).isNullOrBlank()) { "Путь не должен быть пустым" }
    }
    if (command == "receive") require(!options["--output"].isNullOrBlank()) { "Необходим --output" }
    if (command.startsWith("world-")) require(!options["--repository"].isNullOrBlank()) { "Необходим --repository" }
    if (command == "world-publish") require(!options["--source"].isNullOrBlank()) { "Необходим --source" }
    if (command == "world-checkout") require(!options["--version"].isNullOrBlank()) { "Необходим --version" }
    if (command == "world-import-owner") {
        val owner = options["--owner-uuid"]
        require(!owner.isNullOrBlank()) { "Необходим --owner-uuid" }
        val parsed = runCatching { java.util.UUID.fromString(owner) }.getOrNull()
        require(parsed != null && parsed.toString().equals(owner, ignoreCase = true)) { "Нужен полный UUID аккаунта Minecraft" }
    }
    val port = options["--port"]?.let { requireNotNull(it.toIntOrNull()) { "Порт должен быть целым числом" } } ?: 25570
    require(port in 1..65535) { "Порт должен быть в диапазоне 1..65535" }
    val retries = options["--retries"]?.toIntOrNull() ?: if ("--retries" in options) throw IllegalArgumentException("Число повторов должно быть целым") else 2
    require(retries in 0..5) { "Число повторов должно быть от 0 до 5" }
    return CliOptions(command, host, port, options["--file"], options["--output"], options["--directory"],
        iroh, peer, profile, options["--relay"], "--debug" in options, positional.getOrNull(0), positional.getOrNull(1),
        options["--repository"], options["--source"], options["--version"], options["--owner-uuid"], retries,
        options["--network-id"], "--network" in options)
}

fun main(args: Array<String>) {
    if (args.isEmpty() || args.contentEquals(arrayOf("--help")) || args.contentEquals(arrayOf("-h")) ||
        (args.size == 2 && args[0] in commands && args[1] == "--help")) {
        println(HELP); return
    }
    try {
        if (args.firstOrNull() == "network") {
            org.enderlink.agent.network.NetworkCommand.execute(args.drop(1).toTypedArray())
            return
        }
        if (args.firstOrNull() == "tui") {
            if (args.contentEquals(arrayOf("tui", "--help"))) {
                println("cli tui — интерактивные панели и командная строка\n" +
                    TuiCommands.all.joinToString("\n") { "${it.usage} — ${it.description}" })
                return
            }
            require(args.size == 1) { "Использование: cli tui" }
            TuiApplication.run()
            return
        }
        val options = parseArguments(args)
        when (options.command) {
            "listen" -> ListenCommand().run(options)
            "connect" -> ConnectCommand().run(options)
            "send" -> SendCommand().run(options)
            "receive" -> ReceiveCommand().run(options)
            "world-publish", "world-status", "world-versions", "world-checkout", "world-import-owner", "world-send", "world-receive" -> WorldCommand().run(options)
            else -> ProfileCommand().run(options)
        }
    } catch (e: java.nio.file.InvalidPathException) {
        System.err.println("Некорректный путь: ${e.message}"); exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("Ошибка аргументов: ${e.message}\nИспользуйте --help для справки."); exitProcess(2)
    } catch (e: IOException) {
        System.err.println("Ошибка ввода-вывода (${e.javaClass.simpleName}): ${e.message}"); exitProcess(1)
    } catch (e: LinkageError) {
        System.err.println("Не удалось загрузить iroh: ${e.message}"); exitProcess(1)
    }
}

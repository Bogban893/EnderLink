package org.enderlink.desktop.presentation

import org.enderlink.agent.network.NetworkAgentClient
import org.enderlink.agent.network.NetworkSnapshot
import org.enderlink.agent.network.normalizeNetworkServer
import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.screens.NetworkScreen
import java.awt.Component
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executors
import javax.swing.JFileChooser
import javax.swing.JTextField
import javax.swing.SwingUtilities

internal class NetworkController(private val view: NetworkScreen, private val parent: Component) : Closeable {
    private val client = NetworkAgentClient()
    private val commands = Executors.newSingleThreadExecutor { task -> Thread(task, "enderlink-network-action").apply { isDaemon = true } }
    @Volatile private var closed = false
    private var latest: NetworkSnapshot? = null // EDT only
    private var watchThread: Thread? = null

    fun start() {
        watchThread = Thread({
            var sequence = -1L
            try {
                val initial = client.ensureRunning()
                sequence = initial.sequence
                SwingUtilities.invokeLater { if (!closed) { accept(initial); view.setBusy(false) } }
                while (!closed) {
                    try {
                        val snapshot = client.watch(sequence)
                        sequence = snapshot.sequence
                        SwingUtilities.invokeLater { if (!closed) accept(snapshot) }
                    } catch (e: IOException) {
                        if (!closed) {
                            SwingUtilities.invokeLater { if (!closed) view.showError(messages.text("vpn.agentUnavailable")) }
                            Thread.sleep(1000)
                        }
                    }
                }
            } catch (e: Exception) {
                SwingUtilities.invokeLater { if (!closed) { view.setBusy(false); view.showError(e.message ?: messages.text("vpn.agentUnavailable")) } }
            }
        }, "enderlink-network-observer").apply { isDaemon = true; start() }
    }

    fun selectServer() {
        val default = view.useDefault.isSelected
        val address = view.address.text
        submit { client.selectServer(default, address) }
    }

    fun resetServer() = submit { client.selectServer(true) }

    fun save(connect: Boolean = false) {
        val current = latest ?: run { view.showError(messages.text("vpn.agentUnavailable")); return }
        val settings = view.editedSettings(current.settings)
        val useDefault = view.useDefault.isSelected
        val address = view.address.text
        submit {
            val selected = if (useDefault) settings.defaultServer else normalizeNetworkServer(address)
            if (selected != settings.selectedServer || useDefault != settings.useDefaultServer) throw IOException(messages.text("vpn.applyServerFirst"))
            client.configure(settings)
            if (connect) client.connect() else client.status()
        }
    }

    fun disconnect() = submit { client.disconnect() }

    fun probe() = submit { client.probe(view.probePeer.text.trim()) }

    fun importConfig() {
        val chooser = JFileChooser().apply { dialogTitle = messages.text("vpn.importConfig"); fileSelectionMode = JFileChooser.FILES_ONLY }
        if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) {
            val path = chooser.selectedFile.toPath().toAbsolutePath().normalize()
            submit { client.importConfig(path) }
        }
    }

    fun chooseFile(field: JTextField) {
        val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.FILES_ONLY }
        if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) field.text = chooser.selectedFile.absolutePath
    }

    private fun submit(action: () -> NetworkSnapshot) {
        view.setBusy(true)
        commands.execute {
            val result = runCatching { client.ensureRunning(); action() }
            SwingUtilities.invokeLater {
                if (!closed) {
                    view.setBusy(false)
                    result.onSuccess { accept(it, reload = true) }
                        .onFailure { view.showError(it.message ?: messages.text("vpn.agentUnavailable")) }
                }
            }
        }
    }

    private fun accept(snapshot: NetworkSnapshot, reload: Boolean = false) {
        val previous = latest
        if (previous != null && previous.instanceId == snapshot.instanceId && snapshot.sequence < previous.sequence) return
        if (reload || previous?.settings != snapshot.settings) view.showSettings(snapshot.settings)
        latest = snapshot
        view.render(snapshot)
    }

    override fun close() {
        closed = true; client.close(); watchThread?.interrupt(); commands.shutdownNow()
    }
}

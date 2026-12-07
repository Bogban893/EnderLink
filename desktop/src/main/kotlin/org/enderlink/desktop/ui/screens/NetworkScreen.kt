package org.enderlink.desktop.ui.screens

import org.enderlink.agent.network.NetworkSettings
import org.enderlink.agent.network.NetworkSnapshot
import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.components.*
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JPanel
import javax.swing.JTextField

internal class NetworkScreen(
    onSelectServer: () -> Unit,
    onResetServer: () -> Unit,
    onSave: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onProbe: () -> Unit,
    onImport: () -> Unit,
    onChooseFile: (JTextField) -> Unit,
) {
    val useDefault = JCheckBox(messages.text("vpn.defaultServer"), true).apply { isOpaque = false; foreground = C.text }
    val address = field()
    val helper = field()
    val hostname = field()
    val keyFile = field()
    val caFile = field()
    val prefix = field("100.120.0.0/24")
    val autoConnect = JCheckBox(messages.text("vpn.autoConnect")).apply { isOpaque = false; foreground = C.text }
    val stateLabel = label(messages.text("vpn.startingAgent"), 15, C.muted)
    val details = label(" ", 13, C.muted)
    val routeResults = javax.swing.JTextArea().apply {
        isEditable = false; isOpaque = false; foreground = C.muted; lineWrap = true; wrapStyleWord = true
        font = font(12); alignmentX = 0f
    }
    val errorLabel = javax.swing.JTextArea().apply {
        isEditable = false; isOpaque = false; foreground = C.red; lineWrap = true; wrapStyleWord = true
        font = font(13); alignmentX = 0f
    }
    private val settingButtons = mutableListOf<JButton>()
    val connectButton = BlockButton(messages.text("vpn.connect"), true).apply { addActionListener { onConnect() } }
    val disconnectButton = BlockButton(messages.text("vpn.disconnect")).apply { addActionListener { onDisconnect() } }
    val probePeer = field()
    val probeButton = BlockButton(messages.text("vpn.probe")).apply { addActionListener { onProbe() } }
    val probeResult = javax.swing.JTextArea().apply {
        isEditable = false; isOpaque = false; foreground = C.muted; lineWrap = true; wrapStyleWord = true
        font = font(13); alignmentX = 0f
    }
    private var latest: NetworkSnapshot? = null
    private var busy = true

    val panel: JPanel = page(messages.text("vpn.title"), messages.text("vpn.description")).apply {
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(stateLabel); add(gap(10)); add(details); add(gap(8)); add(routeResults); add(gap(10)); add(errorLabel)
            add(gap(12)); add(horizontal(connectButton, disconnectButton))
            add(gap(10)); add(label(messages.text("vpn.backgroundHint"), 12, C.muted))
            add(gap(14)); add(label(messages.text("vpn.probePeer"), 13, C.text, true))
            add(gap(6)); add(horizontal(probePeer, probeButton)); add(gap(6)); add(probeResult)
        }); add(gap(18))
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(label(messages.text("vpn.serverSection"), 11, C.green, true)); add(gap(10))
            add(useDefault); add(gap(8)); add(address); add(gap(10))
            add(horizontal(button("vpn.applyServer", onSelectServer), button("vpn.resetServer", onResetServer)))
            add(gap(10)); add(label(messages.text("vpn.sameServerHint"), 12, C.muted))
        }); add(gap(18))
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(label(messages.text("vpn.setupSection"), 11, C.green, true)); add(gap(10))
            add(button("vpn.importConfig", onImport)); add(gap(12))
            for ((key, input) in listOf("vpn.helper" to helper, "vpn.hostname" to hostname,
                "vpn.keyFile" to keyFile, "vpn.caFile" to caFile, "vpn.prefix" to prefix)) {
                add(label(messages.text(key), 13, C.text, true)); add(gap(6))
                if (input in listOf(helper, keyFile, caFile)) add(horizontal(input, button("action.select") { onChooseFile(input) }))
                else add(input)
                add(gap(12))
            }
            add(autoConnect); add(gap(10)); add(button("vpn.save", onSave))
            add(gap(10)); add(label(messages.text("vpn.setupHint"), 12, C.muted))
        })
        useDefault.addActionListener { refreshEnabled() }
    }

    init { refreshEnabled() }

    private fun button(key: String, action: () -> Unit) = BlockButton(messages.text(key)).apply {
        settingButtons += this; addActionListener { action() }
    }

    fun showSettings(settings: NetworkSettings) {
        useDefault.isSelected = settings.useDefaultServer
        address.text = settings.customServer
        helper.text = settings.helperExecutable
        hostname.text = settings.hostname
        keyFile.text = settings.authKeyFile
        caFile.text = settings.tlsCaFile
        prefix.text = settings.ipv4Prefix
        autoConnect.isSelected = settings.autoConnect
        refreshEnabled()
    }

    fun editedSettings(current: NetworkSettings): NetworkSettings = current.copy(helperExecutable = helper.text.trim(),
        hostname = hostname.text.trim(), authKeyFile = keyFile.text.trim(), tlsCaFile = caFile.text.trim(),
        ipv4Prefix = prefix.text.trim(), autoConnect = autoConnect.isSelected)

    fun render(snapshot: NetworkSnapshot) {
        latest = snapshot
        stateLabel.text = messages.text("vpn.state.${snapshot.state.lowercase()}")
        stateLabel.foreground = if (snapshot.state == "READY") C.green else C.muted
        details.text = when {
            snapshot.ipv4.isNotBlank() -> messages.text("vpn.addressAndPeers", snapshot.ipv4, snapshot.peerCount.toString())
            snapshot.settings.selectedServer.isNotBlank() -> snapshot.settings.selectedServer
            else -> messages.text("vpn.defaultUnavailable")
        }
        errorLabel.text = snapshot.error
        routeResults.text = if (snapshot.state == "READY") {
            if (snapshot.routes.isEmpty()) messages.text("vpn.noObservedRoutes") else {
                val shown = snapshot.routes.take(8).joinToString("\n") { route ->
                    messages.text("vpn.routeLine", route.ipv4, messages.text("vpn.route.${route.route.lowercase()}"))
                }
                val more = snapshot.routes.size - 8
                messages.text("vpn.routesTitle") + "\n" + shown +
                    if (more > 0) "\n" + messages.text("vpn.moreRoutes", more.toString()) else ""
            }
        } else " "
        probeResult.text = snapshot.lastProbe?.let { result ->
            when (result.state) {
                "CHECKING" -> messages.text("vpn.probeChecking", result.peer)
                "REACHABLE" -> messages.text("vpn.probeReachable", result.peer)
                else -> messages.text("vpn.probeFailed", result.peer, result.message)
            }
        } ?: " "
        refreshEnabled()
    }

    fun showError(message: String) { errorLabel.text = message }
    fun setBusy(value: Boolean) { busy = value; refreshEnabled() }

    private fun refreshEnabled() {
        val idle = !busy && latest?.active != true
        settingButtons.forEach { it.isEnabled = idle }
        listOf(helper, hostname, keyFile, caFile, prefix).forEach { it.isEnabled = idle }
        useDefault.isEnabled = idle; autoConnect.isEnabled = idle
        address.isEnabled = idle && !useDefault.isSelected
        connectButton.isEnabled = idle && latest?.settings?.selectedServer?.isNotBlank() == true
        disconnectButton.isEnabled = !busy && latest?.active == true && latest?.state != "DISCONNECTING"
        probePeer.isEnabled = !busy && latest?.state == "READY"
        probeButton.isEnabled = probePeer.isEnabled
    }
}

package org.enderlink.desktop.ui.screens

import org.enderlink.agent.network.NetworkPeerIdentity
import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.components.BlockButton
import org.enderlink.desktop.ui.components.C
import org.enderlink.desktop.ui.components.Surface
import org.enderlink.desktop.ui.components.TransferBar
import org.enderlink.desktop.ui.components.combo
import org.enderlink.desktop.ui.components.field
import org.enderlink.desktop.ui.components.gap
import org.enderlink.desktop.ui.components.horizontal
import org.enderlink.desktop.ui.components.label
import org.enderlink.desktop.ui.components.page
import org.enderlink.desktop.ui.components.playerProfileActions
import org.enderlink.desktop.ui.components.connectionPanel
import org.enderlink.desktop.ui.components.transferProgress
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JTextField

internal class SendScreen(
    onChooseDirectory: (JTextField) -> Unit,
    onSend: () -> Unit,
    onCancel: () -> Unit,
    onSelectInstalled: () -> Unit = {},
    onDetectPlayer: () -> Unit = {},
    onImportPlayerJson: () -> Unit = {},
    onRefreshMinecraftWorlds: () -> Unit = {},
    onSelectMinecraftWorld: (Int) -> Unit = {},
) {
    val sourceField = field()
    val minecraftWorlds = combo(arrayOf<String>()).apply { alignmentX = 0f }
    val ownerField = field()
    val lanNameField = field()
    val sendHost = field("127.0.0.1")
    val virtualNetwork = JRadioButton(messages.text("send.virtualNetwork")).apply { isOpaque = false; foreground = C.text }
    val directTcp = JRadioButton(messages.text("transfer.directTcp")).apply { isOpaque = false; foreground = C.text }
    private val modeHint = label(" ", 12, C.muted)
    private var networkReady = false
    private var modeManuallyChosen = false
    private var preferredNetworkApplied = false
    private var tcpHost = sendHost.text
    val peerSelector = JComboBox<String>()
    private var peerAddresses = emptyList<NetworkPeerIdentity>()
    private var updatingPeers = false
    val sendPort = field("25570")
    val sendProgress = TransferBar()
    val sendProgressText = label("", 12, C.muted)
    val actionButtons = mutableListOf<JButton>()
    val cancelButtons = mutableListOf<BlockButton>()

    val panel: JPanel = page(messages.text("send.title"), messages.text("send.description")).apply {
        val world = Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(label(messages.text("send.sourceSection"), 11, C.green, true)); add(gap(15))
            add(label(messages.text("minecraft.worldsSection"), 13, C.text, true)); add(gap(7))
            add(minecraftWorlds)
            add(gap(10)); add(horizontal(BlockButton(messages.text("action.selectMinecraftWorld")).also { actionButtons += it }.apply {
                addActionListener { onSelectMinecraftWorld(minecraftWorlds.selectedIndex) }
            }, BlockButton(messages.text("action.refreshMinecraftWorlds")).also { actionButtons += it }.apply {
                addActionListener { onRefreshMinecraftWorlds() }
            }))
            add(gap(10)); add(label(messages.text("minecraft.worldsHint"), 12, C.muted)); add(gap(15))
            add(label(messages.text("send.sourceLabel"), 13, C.text, true)); add(gap(7))
            add(horizontal(sourceField, BlockButton(messages.text("action.select")).apply { addActionListener { onChooseDirectory(sourceField) } }))
            add(gap(10)); add(label(messages.text("send.existingHint"), 12, C.muted))
            add(gap(10)); add(BlockButton(messages.text("action.selectInstalled")).also { actionButtons += it }.apply {
                addActionListener { onSelectInstalled() }
            })
            add(gap(8)); add(label(messages.text("send.installedHint"), 12, C.muted))
            add(gap(12)); add(label(messages.text("send.closedHint"), 12, C.gold))
            add(gap(12)); add(label(messages.text("player.ownerUuidLabel"), 13, C.text, true)); add(gap(7)); add(ownerField)
            add(gap(8)); add(playerProfileActions(actionButtons, onDetectPlayer, onImportPlayerJson))
            add(gap(12)); add(label(messages.text("player.lanNameLabel"), 13, C.text, true)); add(gap(7)); add(lanNameField)
            add(gap(7)); add(label(messages.text("player.lanNameHint"), 12, C.muted))
        }
        add(world); add(gap(20))
        add(label(messages.text("transfer.mode"), 13, C.text, true)); add(gap(6))
        add(virtualNetwork); add(gap(4)); add(directTcp); add(gap(6)); add(modeHint); add(gap(12))
        add(connectionPanel(sendHost, sendPort)); add(gap(8))
        add(label(messages.text("send.peerSelect"), 13, C.text, true)); add(gap(6)); add(peerSelector)
        add(gap(20))
        add(transferProgress(sendProgress, sendProgressText))
        add(gap(20))
        add(horizontal(BlockButton(messages.text("action.sendWorld"), true).also { actionButtons += it }.apply {
            addActionListener { onSend() }
        }, BlockButton(messages.text("action.cancel")).also { cancelButtons += it }.apply { addActionListener { onCancel() } }))
    }

    init {
        ButtonGroup().apply { add(virtualNetwork); add(directTcp) }
        directTcp.isSelected = true
        virtualNetwork.addActionListener {
            modeManuallyChosen = true
            tcpHost = sendHost.text
            refreshMode()
        }
        directTcp.addActionListener {
            modeManuallyChosen = true
            peerSelector.selectedIndex = 0
            sendHost.text = tcpHost
            refreshMode()
        }
        peerSelector.addActionListener {
            if (!updatingPeers && virtualNetwork.isSelected)
                peerAddresses.getOrNull(peerSelector.selectedIndex - 1)?.let { sendHost.text = it.ipv4 }
        }
        showPeers(emptyList())
        refreshMode()
    }

    fun showNetworkReady(ready: Boolean) {
        networkReady = ready
        if (ready && !modeManuallyChosen && !preferredNetworkApplied) {
            preferredNetworkApplied = true
            tcpHost = sendHost.text
            virtualNetwork.isSelected = true
        }
        refreshMode()
    }

    fun isNetworkReady(): Boolean = networkReady

    private fun refreshMode() {
        val throughNetwork = virtualNetwork.isSelected
        sendHost.isEnabled = !throughNetwork
        peerSelector.isEnabled = throughNetwork && networkReady
        modeHint.text = messages.text(when {
            throughNetwork && !networkReady -> "transfer.networkUnavailable"
            throughNetwork -> "send.networkHint"
            else -> "send.tcpHint"
        })
    }

    fun showPeers(peers: List<NetworkPeerIdentity>) {
        if (peerAddresses == peers && peerSelector.itemCount > 0) return
        updatingPeers = true
        try {
            peerAddresses = peers
            peerSelector.removeAllItems()
            peerSelector.addItem(messages.text("send.peerNone"))
            peers.forEach { peer -> peerSelector.addItem("${peer.id.take(12)}… — ${peer.ipv4}" +
                if (peer.online == false) " (${messages.text("vpn.peerOffline")})" else "") }
            peerSelector.selectedIndex = peers.indexOfFirst { it.ipv4 == sendHost.text.trim() }.let { if (it < 0) 0 else it + 1 }
        } finally { updatingPeers = false }
    }

    fun selectedPeerId(): String? = peerAddresses.takeIf { virtualNetwork.isSelected }
        ?.getOrNull(peerSelector.selectedIndex - 1)
        ?.takeIf { it.ipv4 == sendHost.text.trim() }?.id
}

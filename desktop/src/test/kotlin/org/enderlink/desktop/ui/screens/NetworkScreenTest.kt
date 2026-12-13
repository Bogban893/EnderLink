package org.enderlink.desktop.ui.screens

import org.enderlink.agent.network.NetworkSettings
import org.enderlink.agent.network.NetworkSnapshot
import org.enderlink.agent.network.NetworkPeerRoute
import org.enderlink.agent.network.NetworkPeerIdentity
import org.enderlink.agent.network.NetworkGroupsSnapshot
import org.enderlink.agent.network.NetworkChatSnapshot
import org.enderlink.agent.network.WorldOperationSnapshot
import org.enderlink.agent.network.IncomingWorld
import org.enderlink.network.groups.GroupChatMessage
import org.enderlink.network.groups.GroupResult
import org.enderlink.network.groups.GroupView
import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.components.scroll
import java.awt.Component
import java.awt.Container
import java.awt.Point
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.SwingUtilities
import kotlin.test.*

class NetworkScreenTest {
    @Test
    fun `background updates keep the network page scroll position and text selection`() = SwingUtilities.invokeAndWait {
        val screen = NetworkScreen({}, {}, {}, {}, {}, {}, {}, {})
        val page = scroll(screen.panel)
        page.setSize(800, 500)
        page.doLayout()
        page.viewport.viewPosition = Point(0, 650)
        val before = page.viewport.viewPosition.y
        assertTrue(before > 0)
        val settings = NetworkSettings(selectedServer = "https://server.example", hostname = "pc",
            coordinatorUrl = "https://coordinator.example")
        screen.showSettings(settings)
        val network = NetworkSnapshot(1, "READY", "100.120.0.10", 0, "", settings, true, "instance")
        screen.render(network)
        val groups = NetworkGroupsSnapshot(settings.coordinatorUrl, "own-id", GroupResult(emptyList(), emptySet()))
        screen.showGroups(groups)
        screen.showChat(NetworkChatSnapshot(2, settings.coordinatorUrl, emptyList(), ""))
        screen.showWorldOperation(WorldOperationSnapshot(3, "", "IDLE", "", "", 0, 0))
        screen.chatHistory.select(0, 5)
        screen.routeResults.select(0, 5)
        screen.groupId.text = "draft-id"
        screen.render(network.copy(sequence = 2))
        screen.showGroups(groups)
        screen.showChat(NetworkChatSnapshot(3, settings.coordinatorUrl, emptyList(), ""))
        screen.showWorldOperation(WorldOperationSnapshot(4, "", "IDLE", "", "", 0, 0))
        assertEquals(before, page.viewport.viewPosition.y)
        assertEquals("draft-id", screen.groupId.text)
        assertEquals(0, screen.chatHistory.selectionStart)
        assertEquals(5, screen.chatHistory.selectionEnd)
        assertEquals(5, screen.routeResults.selectionEnd)
    }

    @Test
    fun `shared world operation can be reviewed and cancelled after opening network screen`() = SwingUtilities.invokeAndWait {
        val actions = mutableListOf<String>()
        val screen = NetworkScreen({}, {}, {}, {}, {}, {}, {}, {}, onWorldAction = { action, id ->
            actions += "$action:$id"
        })
        val pending = WorldOperationSnapshot(5, "operation-1", "WAITING_APPROVAL", "RECEIVE", "READINESS", 0, 100,
            incoming = IncomingWorld("world-1", "sha256:version", 2, 100), peerId = "sender-id")
        screen.showWorldOperation(pending)
        screen.panel.click("vpn.worldApprove")
        screen.panel.click("vpn.worldReject")
        screen.panel.click("vpn.worldCancel")
        assertEquals(listOf("approve:operation-1", "reject:operation-1", "cancel:operation-1"), actions)
        screen.showWorldOperation(pending.copy(state = "RUNNING", phase = "ACTIVATION"))
        assertFalse(screen.panel.descendants().filterIsInstance<JButton>().single { it.text == messages.text("vpn.worldCancel") }.isEnabled)
    }

    @Test
    fun `group selection fills the ID and actions stay available while connected`() = SwingUtilities.invokeAndWait {
        val actions = mutableListOf<String>()
        val screen = NetworkScreen({}, {}, {}, {}, {}, {}, {}, {}, { actions += it }, { actions += "chat" })
        val settings = NetworkSettings(selectedServer = "https://server.example", hostname = "pc",
            coordinatorUrl = "https://coordinator.example")
        screen.showSettings(settings)
        screen.render(NetworkSnapshot(1, "READY", "100.120.0.10", 1, "", settings, true, "instance"))
        screen.setBusy(false)
        val groupId = "00000000-0000-0000-0000-000000000001"
        val otherId = "00000000-0000-0000-0000-000000000002"
        screen.showGroups(NetworkGroupsSnapshot(settings.coordinatorUrl, "own-id",
            GroupResult(listOf(GroupView(groupId, "Friends", "own-id", true, setOf("own-id"), emptySet()),
                GroupView(otherId, "Other", "friend-id", true, setOf("friend-id", "own-id"), emptySet())), emptySet())))
        assertEquals(groupId, screen.groupId.text)
        screen.showChat(NetworkChatSnapshot(2, settings.coordinatorUrl,
            listOf(GroupChatMessage("00000000-0000-0000-0000-000000000003", groupId, "own-id", "first", 1),
                GroupChatMessage("00000000-0000-0000-0000-000000000004", otherId, "friend-id", "second", 2)), ""))
        assertContains(screen.chatHistory.text, "first")
        assertFalse(screen.chatHistory.text.contains("second"))
        screen.panel.descendants().filterIsInstance<JComboBox<*>>().single().selectedIndex = 1
        assertEquals(otherId, screen.groupId.text)
        assertContains(screen.chatHistory.text, "second")
        assertFalse(screen.chatHistory.text.contains("first"))
        screen.chatInput.text = "reply"
        screen.panel.click("vpn.chatSend")
        assertContains(actions, "chat")
        screen.panel.click("vpn.groupsInvite")
        assertContains(actions, "invite")
        screen.clearGroups()
        assertEquals("", screen.groupId.text)
        assertFalse(screen.chatHistory.text.contains("second"))
        assertFalse(screen.chatInput.isEnabled)
        screen.setBusy(true)
        screen.panel.click("vpn.groupsRefresh")
        assertEquals(listOf("chat", "invite"), actions)
    }

    @Test
    fun `server choice is editable while disconnected and connection actions reflect the shared state`() = SwingUtilities.invokeAndWait {
        val calls = mutableListOf<String>()
        val screen = NetworkScreen({ calls += "server" }, { calls += "reset" }, { calls += "save" },
            { calls += "connect" }, { calls += "disconnect" }, { calls += "probe" }, { calls += "import" }, {})
        assertTrue(calls.isEmpty())
        assertFalse(screen.connectButton.isEnabled)
        val settings = NetworkSettings(selectedServer = "https://server.example", hostname = "pc")
        val idle = NetworkSnapshot(1, "DISCONNECTED", "", 0, "", settings, false, "instance")
        screen.showSettings(settings); screen.render(idle); screen.setBusy(false)
        assertTrue(screen.connectButton.isEnabled)
        assertFalse(screen.address.isEnabled)
        screen.useDefault.doClick(0)
        assertTrue(screen.address.isEnabled)
        screen.panel.click("vpn.applyServer"); screen.panel.click("vpn.resetServer")
        screen.panel.click("vpn.save"); screen.panel.click("vpn.importConfig")
        screen.connectButton.doClick(0)
        screen.render(idle.copy(sequence = 2, state = "CONNECTING", active = true))
        assertFalse(screen.connectButton.isEnabled)
        assertFalse(screen.address.isEnabled)
        assertFalse(screen.helper.isEnabled)
        assertTrue(screen.disconnectButton.isEnabled)
        screen.disconnectButton.doClick(0)
        screen.render(idle.copy(sequence = 3, state = "READY", ipv4 = "100.120.0.10", peerCount = 0, active = true))
        assertEquals(messages.text("vpn.state.ready"), screen.stateLabel.text)
        assertTrue(screen.details.text.contains("100.120.0.10"))
        assertTrue(screen.probeButton.isEnabled)
        screen.probePeer.text = "100.120.0.2:25571"
        screen.probeButton.doClick(0)
        screen.render(idle.copy(sequence = 4, state = "READY", active = true,
            lastProbe = org.enderlink.agent.network.NetworkProbeSnapshot("100.120.0.2:25571", "REACHABLE"),
            routes = listOf(NetworkPeerRoute("100.120.0.2", "DERP")),
            peerIdentities = listOf(NetworkPeerIdentity("friend-id", "100.120.0.2"))))
        assertTrue(screen.probeResult.text.contains("TCP"))
        assertTrue(screen.routeResults.text.contains("100.120.0.2"))
        assertTrue(screen.routeResults.text.contains("friend-id"))
        assertEquals(listOf("server", "reset", "save", "import", "connect", "disconnect", "probe"), calls)
    }

    private fun Container.click(key: String) = descendants().filterIsInstance<JButton>().single { it.text == messages.text(key) }.doClick(0)
    private fun Container.descendants(): Sequence<Component> = components.asSequence().flatMap {
        sequenceOf(it) + if (it is Container) it.descendants() else emptySequence()
    }
}

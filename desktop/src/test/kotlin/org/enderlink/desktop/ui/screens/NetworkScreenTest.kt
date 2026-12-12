package org.enderlink.desktop.ui.screens

import org.enderlink.agent.network.NetworkSettings
import org.enderlink.agent.network.NetworkSnapshot
import org.enderlink.agent.network.NetworkPeerRoute
import org.enderlink.desktop.i18n.messages
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.SwingUtilities
import kotlin.test.*

class NetworkScreenTest {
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
            routes = listOf(NetworkPeerRoute("100.120.0.2", "DERP"))))
        assertTrue(screen.probeResult.text.contains("TCP"))
        assertTrue(screen.routeResults.text.contains("100.120.0.2"))
        assertEquals(listOf("server", "reset", "save", "import", "connect", "disconnect", "probe"), calls)
    }

    private fun Container.click(key: String) = descendants().filterIsInstance<JButton>().single { it.text == messages.text(key) }.doClick(0)
    private fun Container.descendants(): Sequence<Component> = components.asSequence().flatMap {
        sequenceOf(it) + if (it is Container) it.descendants() else emptySequence()
    }
}

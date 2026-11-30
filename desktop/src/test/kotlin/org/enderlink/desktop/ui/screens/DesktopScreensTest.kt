package org.enderlink.desktop.ui.screens

import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.components.scroll
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DesktopScreensTest {
    @Test
    fun `Minecraft world dropdowns forward selection and keep manual folder selection`() = onEdt {
        val calls = mutableListOf<String>()
        val home = HomeScreen({}, {}, {}, { }, onImportWorld = { calls += "manual-import" },
            onRefreshMinecraftWorlds = { calls += "home-refresh" }, onImportMinecraftWorld = { calls += "home-$it" })
        var chosen: JTextField? = null
        val send = SendScreen({ chosen = it }, {}, {}, onRefreshMinecraftWorlds = { calls += "send-refresh" },
            onSelectMinecraftWorld = { calls += "send-$it" })
        for (combo in listOf(home.minecraftWorlds, send.minecraftWorlds)) {
            combo.addItem("First World")
            combo.addItem("Second World")
            combo.selectedIndex = 1
        }
        assertTrue(calls.isEmpty())
        home.panel.click(messages.text("action.refreshMinecraftWorlds"))
        home.panel.click(messages.text("action.importMinecraftWorld"))
        home.panel.click(messages.text("action.importWorld"))
        send.panel.click(messages.text("action.refreshMinecraftWorlds"))
        send.panel.click(messages.text("action.selectMinecraftWorld"))
        send.panel.click(messages.text("action.select"))
        assertEquals(listOf("home-refresh", "home-1", "manual-import", "send-refresh", "send-1"), calls)
        assertSame(send.sourceField, chosen)
    }

    @Test
    fun `narrow pages can scroll to their rightmost buttons and hide the scrollbar when widened`() = onEdt {
        val pages = listOf(
            HomeScreen({}, {}, {}, {}).panel,
            SendScreen({}, {}, {}).panel,
            ReceiveScreen({}, {}, {}, {}).panel,
            ServerScreen({}, {}, {}, {}).panel,
            FriendsScreen({}, {}, {}, {}).panel,
        )
        for (page in pages) {
            val pane = scroll(page)
            pane.setSize(450, 350)
            pane.layoutTree()
            assertTrue(pane.horizontalScrollBar.isVisible, "A narrow page must offer horizontal scrolling")
            val rightmost = page.descendants().filterIsInstance<JButton>().filter { it.isVisible }
                .map { SwingUtilities.convertRectangle(it.parent, it.bounds, page) }
                .maxBy { it.x + it.width }
            assertTrue(rightmost.x + rightmost.width > pane.viewport.extentSize.width)
            pane.horizontalScrollBar.value = pane.horizontalScrollBar.maximum - pane.horizontalScrollBar.visibleAmount
            pane.verticalScrollBar.value = rightmost.y
            assertTrue(pane.viewport.viewRect.contains(rightmost), "Rightmost button must be reachable: $rightmost")

            pane.setSize(page.preferredSize.width + 40, 350)
            pane.layoutTree()
            assertFalse(pane.horizontalScrollBar.isVisible, "A wide page must not show unnecessary scrolling")
        }
    }

    @Test
    fun `player discovery and JSON import are available on all world screens`() = onEdt {
        var searches = 0
        var imports = 0
        val detect = { searches++; Unit }
        val import = { imports++; Unit }
        val home = HomeScreen({}, {}, {}, {}, onDetectPlayer = detect, onImportPlayerJson = import)
        val send = SendScreen({}, {}, {}, onDetectPlayer = detect, onImportPlayerJson = import)
        val receive = ReceiveScreen({}, {}, {}, {}, onDetectPlayer = detect, onImportPlayerJson = import)
        for ((panel, buttons) in listOf(home.panel to home.actionButtons, send.panel to send.actionButtons,
            receive.panel to receive.actionButtons)) {
            panel.click(messages.text("player.detect"))
            panel.click(messages.text("player.fromJson"))
            assertTrue(buttons.any { it.text == messages.text("player.detect") })
            assertTrue(buttons.any { it.text == messages.text("player.fromJson") })
        }
        assertEquals(3, searches)
        assertEquals(3, imports)
    }

    @Test
    fun `screens forward actions without starting operations during construction`() = onEdt {
        val calls = mutableListOf<String>()
        var chosenField: JTextField? = null
        val choose: (JTextField) -> Unit = { chosenField = it }
        val home = HomeScreen({ calls += it }, { calls += "refresh" }, { calls += "open" }, { calls += "owner" },
            { calls += "send-current" }, { calls += "library-$it" }, { calls += "new-world" },
            { calls += "import-world" }, { calls += "change-library" })
        val send = SendScreen(choose, { calls += "send" }, { calls += "cancel-send" }, { calls += "select-installed" })
        val receive = ReceiveScreen(choose, { calls += "receive" }, { calls += "cancel-receive" }, { calls += "install" })
        val server = ServerScreen(choose, choose, { calls += "start" }, { calls += "stop" })
        val friends = FriendsScreen({ calls += "add" }, { calls += "friends" },
            { calls += "coordinator" }, { calls += it })
        assertTrue(calls.isEmpty())
        assertFalse(friends.ownId.isEditable)

        home.panel.click(messages.text("action.send"))
        home.panel.click(messages.text("action.receive"))
        home.panel.click(messages.text("action.refresh"))
        home.panel.click(messages.text("action.openWorld"))
        home.panel.click(messages.text("action.importOwner"))
        home.sendCurrentButton.doClick(0)
        home.libraryWorlds.addItem("World")
        home.panel.click(messages.text("action.openLibraryWorld"))
        home.panel.click(messages.text("action.newWorld"))
        home.panel.click(messages.text("action.importWorld"))
        home.panel.click(messages.text("action.changeLibraryRoot"))
        send.panel.click(messages.text("action.select"))
        assertSame(send.sourceField, chosenField)
        send.panel.click(messages.text("action.selectInstalled"))
        send.panel.click(messages.text("action.sendWorld"))
        send.cancelButtons.single().doClick(0)
        receive.panel.click(messages.text("action.select"))
        assertSame(receive.savesField, chosenField)
        receive.panel.click(messages.text("action.waitWorld"))
        receive.cancelButtons.single().doClick(0)
        receive.panel.click(messages.text("action.install"))
        server.panel.click(messages.text("action.startServer"))
        server.stopButton.doClick(0)
        friends.panel.click(messages.text("action.addFriend"))
        friends.panel.click(messages.text("action.refreshFriends"))

        assertEquals(listOf("send", "receive", "refresh", "open", "owner", "send-current", "library-0", "new-world", "import-world", "change-library", "select-installed", "send", "cancel-send",
            "receive", "cancel-receive", "install", "start", "stop", "add", "friends"), calls)
    }

    @Test
    fun `switching transfer route enables only inputs for that route and keeps entered values`() = onEdt {
        val send = SendScreen({}, {}, {})
        val receive = ReceiveScreen({}, {}, {}, {})
        send.sendHost.text = "192.168.1.10"
        send.sendPort.text = "25571"
        send.friendSend.addItem("Alex")
        send.friendSend.selectedItem = "Alex"
        assertTrue(send.friendSend.isEnabled)
        assertFalse(send.sendHost.isEnabled)
        assertFalse(send.sendPort.isEnabled)
        assertTrue(receive.friendReceive.isEnabled)
        assertFalse(receive.receivePort.isEnabled)

        send.sendRoute.second.doClick(0)
        receive.receiveRoute.second.doClick(0)
        assertFalse(send.friendSend.isEnabled)
        assertTrue(send.sendHost.isEnabled)
        assertTrue(send.sendPort.isEnabled)
        assertFalse(receive.friendReceive.isEnabled)
        assertTrue(receive.receivePort.isEnabled)

        send.sendRoute.first.doClick(0)
        receive.receiveRoute.first.doClick(0)
        assertTrue(send.friendSend.isEnabled)
        assertFalse(send.sendHost.isEnabled)
        assertFalse(send.sendPort.isEnabled)
        assertTrue(receive.friendReceive.isEnabled)
        assertFalse(receive.receivePort.isEnabled)
        assertEquals("Alex", send.friendSend.selectedItem)
        assertEquals("192.168.1.10", send.sendHost.text)
        assertEquals("25571", send.sendPort.text)
    }

    private fun Container.click(text: String) {
        descendants().filterIsInstance<JButton>().single { it.text == text }.doClick(0)
    }

    private fun Container.descendants(): Sequence<Component> = components.asSequence().flatMap {
        sequenceOf(it) + if (it is Container) it.descendants() else emptySequence()
    }

    private fun Container.layoutTree() {
        doLayout()
        components.filterIsInstance<Container>().forEach { it.layoutTree() }
    }

    private fun onEdt(action: () -> Unit) = SwingUtilities.invokeAndWait(action)
}

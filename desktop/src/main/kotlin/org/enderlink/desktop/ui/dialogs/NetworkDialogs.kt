package org.enderlink.desktop.ui.dialogs

import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.components.*
import java.awt.Component
import java.awt.Dimension
import java.util.UUID
import javax.swing.JOptionPane
import javax.swing.JPasswordField

internal data class NetworkGroupCredentials(val groupId: String = "", val name: String = "", val password: String) {
    override fun toString() = "NetworkGroupCredentials(groupId=$groupId, name=$name)"
}

internal class NetworkGroupForm(private val joining: Boolean) {
    val nameOrId = field()
    val password = passwordField()
    val confirmation = passwordField()
    val error = label(" ", 12, C.red)
    val panel = stack().apply {
        preferredSize = Dimension(430, if (joining) 205 else 290)
        add(label(messages.text(if (joining) "vpn.groupId" else "vpn.groupName"), 13, C.text, true))
        add(gap(6)); add(nameOrId); add(gap(12))
        add(label(messages.text("vpn.networkPassword"), 13, C.text, true)); add(gap(6)); add(password); add(gap(12))
        if (!joining) {
            add(label(messages.text("vpn.confirmPassword"), 13, C.text, true)); add(gap(6)); add(confirmation); add(gap(12))
        }
        add(error)
    }

    fun credentials(): NetworkGroupCredentials {
        val name = nameOrId.text.trim()
        if (joining) {
            val id = try { UUID.fromString(name).toString() } catch (_: IllegalArgumentException) { "" }
            require(id == name && id.isNotEmpty()) { messages.text("vpn.invalidNetworkId") }
        } else require(name.length in 1..80 && name.none(Char::isISOControl)) { messages.text("vpn.invalidNetworkName") }
        val chars = password.password
        val repeated = confirmation.password
        try {
            require(chars.size in 1..128 && chars.none(Char::isISOControl)) { messages.text("vpn.invalidNetworkPassword") }
            require(joining || chars.contentEquals(repeated)) { messages.text("vpn.passwordMismatch") }
            return NetworkGroupCredentials(groupId = if (joining) name else "", name = if (joining) "" else name, password = String(chars))
        } finally { chars.fill('\u0000'); repeated.fill('\u0000') }
    }

    fun clearPassword() { password.text = ""; confirmation.text = "" }

    private fun passwordField() = JPasswordField().apply {
        font = font(14); foreground = C.text; background = C.input; caretColor = C.green
        preferredSize = Dimension(350, 42); maximumSize = Dimension(Int.MAX_VALUE, 42)
    }
}

internal class NetworkDialogs(private val parent: Component) {
    fun group(action: String): NetworkGroupCredentials? {
        val form = NetworkGroupForm(action == "join")
        val title = messages.text(if (action == "join") "vpn.groupsJoin" else "vpn.groupsCreate")
        try {
            while (JOptionPane.showConfirmDialog(parent, form.panel, title, JOptionPane.OK_CANCEL_OPTION,
                    JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
                try { return form.credentials() }
                catch (error: IllegalArgumentException) { form.error.text = error.message }
            }
            return null
        } finally { form.clearPassword() }
    }
}

package org.enderlink.desktop.ui.components

import org.enderlink.desktop.i18n.messages
import javax.swing.BoxLayout
import javax.swing.JLabel
import javax.swing.JButton
import javax.swing.JPanel

internal fun playerProfileActions(buttons: MutableList<JButton>, onDetect: () -> Unit, onImport: () -> Unit): JPanel =
    horizontal(BlockButton(messages.text("player.detect")).also { buttons += it }.apply {
        addActionListener { onDetect() }
    }, BlockButton(messages.text("player.fromJson")).also { buttons += it }.apply {
        addActionListener { onImport() }
    })

internal fun connectionPanel(host: javax.swing.JTextField?, port: javax.swing.JTextField): JPanel = Surface().apply {
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
    add(label(messages.text("connection.section"), 11, C.green, true)); add(gap(12))
    add(label(messages.text("connection.hint"), 12, C.muted)); add(gap(13))
    if (host != null) { add(label(messages.text("connection.address"), 13, C.text, true)); add(gap(7)); add(host); add(gap(13)) }
    add(label(messages.text("connection.port"), 13, C.text, true)); add(gap(7)); add(port)
}

internal fun transferProgress(bar: TransferBar, text: JLabel): JPanel = Surface(C.panelLight).apply {
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
    add(label(messages.text("transfer.progressSection"), 11, C.green, true)); add(gap(12))
    add(bar); add(gap(8)); add(text)
}

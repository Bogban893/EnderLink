package org.enderlink.agent.minecraft

import java.text.MessageFormat
import java.util.Locale
import java.util.ResourceBundle

internal object messages {
    private val locale = if (System.getProperty("enderlink.language", "ru").startsWith("en")) Locale.ENGLISH else Locale.forLanguageTag("ru")
    private val bundle = ResourceBundle.getBundle("minecraft-messages", locale,
        ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES))
    fun text(key: String, vararg arguments: Any?): String = MessageFormat(bundle.getString(key), locale).format(arguments)
}

package org.enderlink.desktop.transfer

import java.io.IOException

data class TransferTarget(val host: String = "", val port: Int = 25570)
class WorldPublicationException(cause: IOException) : IOException(cause.message, cause)

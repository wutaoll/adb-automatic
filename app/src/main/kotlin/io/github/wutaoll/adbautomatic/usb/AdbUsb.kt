package io.github.wutaoll.adbautomatic.usb

object AdbUsb {
    const val INTERFACE_CLASS = 255
    const val INTERFACE_SUBCLASS = 66
    const val INTERFACE_PROTOCOL = 1

    fun isAdbInterface(interfaceClass: Int, interfaceSubclass: Int, interfaceProtocol: Int): Boolean =
        interfaceClass == INTERFACE_CLASS &&
            interfaceSubclass == INTERFACE_SUBCLASS &&
            interfaceProtocol == INTERFACE_PROTOCOL
}

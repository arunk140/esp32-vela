package app.vela.device.watch

/** The SDK's running slot and INFO(SHELL_SLOT) probe. Never infer firmware from a Bluetooth name. */
enum class WatchOS(val label: String) {
    FIGOS("figOS"), STOCK("Stock OS + App Loader");

    companion object {
        const val SHELL = 0xfc

        fun running(slot: Int): WatchOS? = when (slot) {
            SHELL -> FIGOS
            in 0..23 -> STOCK
            else -> null
        }

        fun shellInfo(reply: ByteArray?): WatchOS? = when {
            reply == null -> null
            // A stock App Loader stub rejects INFO on the reserved shell slot.
            reply.contentEquals(byteArrayOf(1)) -> STOCK
            // Status, 64-byte WP2A header. Kind 2 is the figOS shell.
            reply.size == 65 && reply[0].toInt() == 0 && reply[7].toInt() == 2 &&
                reply.copyOfRange(1, 5).contentEquals("WP2A".toByteArray()) -> FIGOS
            else -> null
        }
    }
}

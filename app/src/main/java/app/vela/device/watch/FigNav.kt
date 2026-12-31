package app.vela.device.watch

/** Private Vela service over figOS's foreground RPC channel. Each record carries one sequenced n1 packet. */
internal class FigNav {
    private var identified = false

    // On resume the watch can show the face again after accepting "open" and
    // even after the app's first poll. Verify the settled screen separately.
    class Launch {
        private var drive: Long? = null
        private var automatic = false
        private var started = 0L
        private var next = 0L
        private var sentAt = 0L
        private var probeAt = Long.MAX_VALUE
        private var probes = 0
        private var firstPoll: Long? = null
        private var visible = false
        private var onFace = false
        var attempts = 0
            private set
        var pending = false
            private set

        fun navigation(id: Long?): Boolean {
            if (drive == id) return false
            drive = id
            if (id != null) begin(auto = true) else if (automatic) pending = false
            return id != null
        }

        fun begin(auto: Boolean = false) {
            automatic = auto
            attempts = 0
            next = 0
            pending = true
            resetScreen()
        }

        private fun resetScreen() {
            probeAt = Long.MAX_VALUE
            probes = 0
            firstPoll = null
            visible = false
            onFace = false
        }

        fun confirm() {
            pending = false
        }

        // Loading an evicted WASM module from flash can take several seconds.
        // Avoid restarting it while figOS is still loading the first instance.
        fun accepted(now: Long) {
            if (pending && attempts > 0 && !onFace) next = maxOf(next, now + 6000L)
        }

        fun probeDue(now: Long): Boolean {
            if (!pending || now < probeAt || probes >= 3 || now - started >= 30000L) return false
            probes++
            probeAt = now + 950L
            return true
        }

        // WP2 truncates console answers at 128 bytes, so read only the leading
        // screen field. Ignore delayed replies from before this attempt.
        fun screen(line: String, now: Long) {
            if (!pending || probes == 0 || !line.startsWith("@OK info ")) return
            when (screenField.find(line)?.groupValues?.get(1)) {
                "face" -> {
                    visible = false
                    onFace = true
                    firstPoll = null
                    next = now
                }
                "vela" -> {
                    visible = true
                    onFace = false
                    next = maxOf(next, sentAt + 6000L)
                }
            }
        }

        fun ready(now: Long, requested: Boolean): Boolean {
            if (!pending || attempts == 0 || onFace) return false
            if (requested && firstPoll == null) firstPoll = now
            val first = firstPoll ?: return false
            // Older firmware may omit info. Require sustained foreground polling
            // across the wake transition instead of trusting one queued request.
            if (!visible && !(requested && probes >= 2 && now - first >= 1500L)) return false
            confirm()
            return true
        }

        fun due(now: Long): Boolean {
            if (!pending) return false
            if (attempts == 0) started = now
            if (now - started >= 30000L || (attempts >= MAX_TRIES && now >= next)) {
                pending = false
                return false
            }
            if (now < next) return false
            attempts++
            resetScreen()
            sentAt = now
            probeAt = now + 1000L
            next = now + minOf(6000L, 3000L * attempts)
            return true
        }

        companion object {
            const val MAX_TRIES = 6
            private val screenField = Regex(""""screen"\s*:\s*"([^"]+)"""")
        }
    }

    // figOS sends the caller's id immediately before every request. Ignore other installed apps.
    fun request(event: ByteArray): ByteArray? {
        val ours = identified
        identified = event.contentEquals("R1Ivela".toByteArray())
        if (!ours || event.size !in 8..9 || !event.copyOf(5).contentEquals(header)) return null
        val body = event.copyOfRange(5, event.size)
        return body.takeIf { it.contentEquals(WatchNav.ASK) || it.contentEquals(update) || WatchNav.action(it) != null }
    }

    companion object {
        val open get() = "open vela".toByteArray()
        val info get() = "info".toByteArray()
        private val header = "R1QV".toByteArray() + 0xf6.toByte()
        private val update = "n1U".toByteArray()
        fun reply(packet: ByteArray): ByteArray {
            require(packet.size <= 121)
            return "R1AV".toByteArray() + byteArrayOf(0, 0, 1) + packet
        }
    }
}

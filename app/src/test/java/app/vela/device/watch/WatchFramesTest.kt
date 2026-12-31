package app.vela.device.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Vectors from the cmf-watch-sdk Python host (`wp2apps.link.frame`), key 00 01 … 0f. */
class WatchFramesTest {
    private val k = ByteArray(16) { it.toByte() }
    private fun hex(s: String) = WatchFrames.hex(s)

    @Test
    fun wakeReturningToFaceRetriesEvenAfterTheFirstPoll() {
        val launch = FigNav.Launch()
        launch.navigation(1)
        assertEquals(true, launch.due(0))
        launch.accepted(150)
        assertEquals(false, launch.ready(300, true))
        assertEquals(false, launch.probeDue(999))
        assertEquals(true, launch.probeDue(1000))
        // The watch cuts off the end of the JSON console response.
        launch.screen("""@OK info {"screen": "face", "page": 0, "notifications":""", 1200)
        assertEquals(false, launch.ready(1200, true))
        assertEquals(true, launch.due(1200))
        assertEquals(true, launch.probeDue(2200))
        launch.screen("""@OK info {"screen": "vela", "page": 0""", 2300)
        assertEquals(false, launch.ready(2300, false))
        assertEquals(true, launch.ready(2600, true))
        assertEquals(false, launch.due(15000))
    }

    @Test
    fun firstPollThenVerifiedScreenFinishesWithoutReopening() {
        val launch = FigNav.Launch()
        launch.begin()
        launch.due(0)
        assertEquals(false, launch.ready(200, true))
        launch.probeDue(1000)
        launch.screen("""@OK info {"screen":"vela"}""", 1100)
        assertEquals(true, launch.ready(1100, false))
        assertEquals(false, launch.pending)
    }

    @Test
    fun noConsoleReplyNeedsMoreThanOnePoll() {
        val launch = FigNav.Launch()
        launch.begin()
        launch.due(0)
        assertEquals(false, launch.ready(100, true))
        launch.probeDue(1000)
        assertEquals(false, launch.ready(1100, true))
        launch.probeDue(2000)
        assertEquals(false, launch.ready(2050, false))
        assertEquals(true, launch.ready(2100, true))
    }

    @Test
    fun figOsLaunchesOncePerDrive() {
        val launch = FigNav.Launch()
        assertEquals(false, launch.due(0))
        launch.navigation(1)
        assertEquals(true, launch.due(100))
        launch.confirm()
        launch.navigation(1)
        assertEquals(false, launch.due(4000))
        // A direct replacement never emitted an idle state.
        assertEquals(true, launch.navigation(2))
        assertEquals(true, launch.due(4100))
        launch.confirm()
        assertEquals(false, launch.due(5000))
        launch.navigation(null)
        launch.navigation(3)
        assertEquals(true, launch.due(6000))
        assertEquals("open vela", FigNav.open.decodeToString())
    }

    @Test
    fun figOsRetriesOnlyUntilTheAppRespondsOrTheBudgetExpires() {
        val launch = FigNav.Launch()
        launch.navigation(1)
        assertEquals(true, launch.due(0))
        launch.accepted(100)
        assertEquals(false, launch.due(6000))
        assertEquals(true, launch.due(6100))
        assertEquals(false, launch.due(30000))
        assertEquals(false, launch.pending)
        launch.begin()
        assertEquals(true, launch.due(31000))
        launch.confirm()
        assertEquals(false, launch.due(35000))
        launch.navigation(2)
        assertEquals(true, launch.due(36000))
        launch.navigation(null)
        assertEquals(false, launch.due(39000))
    }

    @Test
    fun manualOpenSurvivesIdleAndRetriesAreBounded() {
        val launch = FigNav.Launch()
        launch.begin()
        launch.navigation(null)
        for (t in 0L..40000L step 100L) launch.due(t)
        assertEquals(6, launch.attempts)
        assertEquals(false, launch.pending)
    }

    @Test
    fun detectShellWithoutMistakingTimeoutOrBadHeaderForStock() {
        assertEquals(WatchOS.FIGOS, WatchOS.running(0xfc))
        assertEquals(WatchOS.STOCK, WatchOS.running(0))
        assertEquals(WatchOS.STOCK, WatchOS.running(23))
        assertNull(WatchOS.running(0xff))
        assertNull(WatchOS.shellInfo(null))
        assertNull(WatchOS.shellInfo(byteArrayOf(0)))
        assertNull(WatchOS.shellInfo(byteArrayOf(2)))
        assertEquals(WatchOS.STOCK, WatchOS.shellInfo(byteArrayOf(1)))
        val header = hex("005750324101000200") + ByteArray(56)
        assertEquals(WatchOS.FIGOS, WatchOS.shellInfo(header))
        header[7] = 0
        assertNull(WatchOS.shellInfo(header))
    }

    @Test
    fun figOsOnlyAnswersVelaAndFitsTheChannel() {
        val link = FigNav()
        val ask = hex("52315156f66e3151")
        assertNull(link.request(ask))
        assertNull(link.request("R1Iother".toByteArray()))
        assertNull(link.request(ask))
        assertNull(link.request("R1Ivela".toByteArray()))
        assertArrayEquals(WatchNav.ASK, link.request(ask))
        assertNull(link.request(ask))
        assertArrayEquals(hex("523141560000016e3150000300"), FigNav.reply(WatchNav.places(0, 3, 0)))
        WatchNav.route(0, 1, List(512) { intArrayOf(it, it) }).forEach {
            org.junit.Assert.assertTrue(FigNav.reply(it).size <= 128)
        }
    }

    @Test
    fun framesMatchThePythonHost() {
        assertArrayEquals(
            hex("f50010ffff0001000190a7d7a03ccf08ff2d1d1569f9684f3d6223"),
            WatchFrames.frame(WatchFrames.PING, byteArrayOf(0), k),
        )
        assertArrayEquals(
            hex("f50010ffff0001000190a56bc6b3689c06b5210bd489537178127f"),
            WatchFrames.frame(WatchFrames.MSG, byteArrayOf(0xFF.toByte()) + WatchNav.ASK, k),
        )
    }

    @Test
    fun repliesAreParsedAcrossNotificationsAndOpened() {
        val pong = hex("f50010ffff00010001b0a799fa4e06d749eef057c9681ca82f52fc")
        val event = hex("f50010ffff00010001b0a63128c5675a82848f4fa1cd7b1568493d")
        val p = WatchFrames.Parser()
        val stream = byteArrayOf(0x00) + pong + event
        val got = (0 until stream.size step 20).flatMap { p.feed(stream.copyOfRange(it, minOf(it + 20, stream.size))) }
        assertEquals(listOf(0xB0A7, 0xB0A6), got.map { it.c2 })
        assertArrayEquals(byteArrayOf(0, 2, 1), WatchFrames.decrypt(k, got[0].body))
        assertArrayEquals(byteArrayOf(7, 2) + WatchNav.ASK, WatchFrames.decrypt(k, got[1].body))
        // another host's frame (another key) does not open
        assertNull(WatchFrames.decrypt(ByteArray(16), got[0].body))
    }

    @Test
    fun navMessagesFitAndCarryTheFields() {
        val s = WatchNav.state(
            7,
            WatchNav.State(
                flags = WatchNav.F_ACTIVE, maneuver = 3, distM = 350, remainingM = 8200, remainingS = 840,
                limit = 50, x = -12, y = 40000, course = 16384, progress = 7,
            ),
        )
        assertEquals(28, s.size)
        assertArrayEquals(hex("6e3153070103" + "5e01" + "00" + "0000" + "3403" + "4803" + "32" + "f4ffffff" + "409c0000" + "0040" + "0700"), s)
        val pts = (0 until 100).map { intArrayOf(it * 37 - 2000, it * it * 9) }
        val r = WatchNav.route(0, 3, pts)
        assertEquals(1 + 4 + 1, r.size)
        r.forEach { assert(it.size <= 128) }
        // "Straße" cut on a character boundary
        val t = WatchNav.text(0, "a".repeat(99) + "ß")
        assertEquals(4 + 99, t.size)
    }
}

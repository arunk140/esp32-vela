package app.vela.device.watch

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.vela.MainActivity
import app.vela.R
import app.vela.core.data.MapDataSource
import app.vela.core.data.PlaceShortcutStore
import app.vela.core.data.naming.RoadNameTiles
import app.vela.core.location.LocationProvider
import app.vela.core.model.Route
import app.vela.core.model.ShortcutKind
import app.vela.core.model.TravelMode
import app.vela.core.model.distanceTo
import app.vela.core.nav.NavSession
import app.vela.core.nav.RouteProjection
import app.vela.device.DeviceBridge
import app.vela.device.DeviceNavFrame
import app.vela.device.DeviceService
import app.vela.service.NavigationService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * Shows the drive on a CMF Watch Pro 2 running the Vela Nav watch app. It holds a second GATT
 * client on the link Nothing X already has ([WatchSession]), and while the watch app is open it
 * sends the drive once a second: the turn, the road, what is left, and the route line with the
 * car on it (protocol `n1`, the watch app's `src/proto.rs`). The watch asks for everything again
 * (`n1Q`) when it opens or loses a message; the answer ends with a state flagged as a snapshot.
 *
 * Like [DeviceService] it only reads [NavSession.state] and [LocationProvider.updates].
 */
@AndroidEntryPoint
class WatchService : Service() {
    /** Text here follows the app's own language, and a change of it (SPEC 9.4). */
    override fun getResources(): android.content.res.Resources = app.vela.ui.AppLocale.appResources ?: super.getResources()


    @Inject lateinit var navSession: NavSession
    @Inject lateinit var locationProvider: LocationProvider
    @Inject lateinit var shortcuts: PlaceShortcutStore
    @Inject lateinit var mapDataSource: MapDataSource

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loop: Job? = null
    private var driveObserver: Job? = null
    private var locationJob: Job? = null
    private var foreground = false
    private var locationForeground = false
    private var linkedAddress: String? = null

    private var lastFix: Location? = null
    private var course = 0f
    private var cumFor: Route? = null
    private var cum = DoubleArray(0)

    // what the open watch app holds
    private var seq = 0
    private val figLaunch = FigNav.Launch()
    private var routeId = 0
    private var sentRoute: Route? = null
    private var geometry: WatchDrive.Geometry? = null
    private var sentText: String? = null
    private var wantSnapshot = true

    // the streets around the car ([WatchRoads]): the last set, and what of it is still to go
    private var roadsId = 0
    private var roadsJob: Job? = null
    private var roads: Pair<app.vela.core.model.LatLng, List<Pair<Char, ByteArray>>>? = null // route origin, parts
    private var roadsCenter: app.vela.core.model.LatLng? = null
    private val roadsQueue = ArrayDeque<Pair<Char, ByteArray>>()
    private var roadsRetryAt = 0L

    // the Home / Work buttons on the watch
    private var sentPlaces = -1
    private var startJob: Job? = null
    private var startFailedAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        WatchPrefs.load(this)
        if (!WatchPrefs.enabled.value || WatchPrefs.address.value == null ||
            !DeviceService.hasBluetooth(this)
        ) {
            shutDown()
            return START_NOT_STICKY
        }
        if (!foreground || (!locationForeground && app.vela.ui.AppVisibility.foreground.value)) {
            try {
                startForegroundTyped(notification(state.value))
                foreground = true
            } catch (t: Throwable) {
                Log.w(TAG, "foreground start refused: ${t.javaClass.simpleName}")
                if (!foreground) {
                    shutDown()
                    publish(State.BLOCKED)
                    return START_NOT_STICKY
                }
            }
        }
        if (linkedAddress != WatchPrefs.address.value) {
            loop?.cancel()
            loop = null
            linkedAddress = WatchPrefs.address.value
            WatchPrefs.detected.value = null
            if (navSession.state.value.navigating) figLaunch.begin(auto = true)
        }
        if (driveObserver?.isActive != true) driveObserver = scope.launch {
            navSession.state.collect { observeDrive(it) }
        }
        observeDrive(navSession.state.value)
        if (loop?.isActive != true) loop = scope.launch { run() }
        return START_STICKY
    }

    private fun observeDrive(s: NavSession.State) {
        if (s.navigating && !s.arrived && !s.paused) {
            startLocation()
        } else if (locationJob != null) {
            locationJob?.cancel()
            locationJob = null
            lastFix = null
            course = 0f
        }
        val drive = s.driveId.takeIf { s.navigating && !s.arrived }
        if (figLaunch.navigation(drive)) {
            launchStatus.value = "Drive started. Waiting for the watch…"
            wakeLink.trySend(Unit)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        openRequested = false
        launchStatus.value = null
        if (state.value != State.BLOCKED) publish(State.OFF)
        super.onDestroy()
    }

    private fun startLocation() {
        if (locationJob?.isActive == true) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        locationJob = scope.launch {
            try {
                locationProvider.updates().collect { loc ->
                    if (loc.latitude == 0.0 && loc.longitude == 0.0) return@collect
                    lastFix = loc
                    course = courseFor(loc)
                }
            } catch (_: SecurityException) {
                lastFix = null
            }
        }
    }

    /** Connect, feed, and on any loss connect again, backing off to half a minute. */
    private suspend fun run() {
        var backoff = 2_000L
        while (currentCoroutineContext().isActive) {
            val device = try {
                linkedAddress?.let { a ->
                    getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }
                        ?.bondedDevices?.firstOrNull { it.address == a }
                }
            } catch (_: SecurityException) {
                shutDown()
                publish(State.BLOCKED)
                return
            }
            if (device == null) {
                publish(State.CONNECTING)
                reconnectDelay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
                continue
            }
            publish(State.CONNECTING)
            val session = WatchSession(this)
            try {
                session.open(device)
                session.detect()
                backoff = 2_000L
                feed(session)
            } catch (t: Throwable) {
                // A single GATT operation's timeout is recoverable. Only stop on parent cancellation.
                if (!currentCoroutineContext().isActive) throw t
                Log.w(TAG, "watch link: ${t.javaClass.simpleName}")
            } finally {
                session.close()
                WatchPrefs.detected.value = null
            }
            publish(State.CONNECTING)
            reconnectDelay(backoff)
            backoff = (backoff * 2).coerceAtMost(30_000L)
        }
    }

    private suspend fun reconnectDelay(backoff: Long) {
        val urgent = openRequested || navSession.state.value.navigating
        withTimeoutOrNull(if (urgent) minOf(backoff, 1500L) else backoff) { wakeLink.receive() }
    }

    /** Runs while the link is up. Returns when it is lost. */
    private suspend fun feed(session: WatchSession) {
        if (session.os == WatchOS.FIGOS) return feedFigOS(session)
        openRequested = false
        launchStatus.value = null
        var appOpen = false
        var silent = 0
        forgetWatch()
        while (session.isOpen) {
            if (!appOpen) {
                val pong = session.ping() ?: if (++silent >= 3) return else null
                if (pong != null) silent = 0
                appOpen = pong?.appOpen == true
                publish(if (appOpen) State.SHOWING else State.CONNECTED)
                if (!appOpen) {
                    forgetWatch()
                    delay(IDLE_PING_MS)
                    continue
                }
            }
            while (true) {
                val e = session.events.tryReceive().getOrNull() ?: break
                if (e.contentEquals(WatchNav.ASK)) wantSnapshot = true
                WatchNav.action(e)?.let { startShortcut(if (it == WatchNav.P_HOME) ShortcutKind.HOME else ShortcutKind.WORK) }
            }
            when (val r = push(session)) {
                WatchSession.OK -> silent = 0
                WatchSession.NO_APP -> appOpen = false
                WatchSession.NO_REPLY -> if (++silent >= 3) return
                else -> Log.w(TAG, "watch refused a message: $r")
            }
            delay(TICK_MS)
        }
    }

    // The running slot belongs to figOS itself. Only send a tick when Vela Nav asks for it.
    private suspend fun feedFigOS(session: WatchSession) {
        val link = FigNav()
        forgetWatch()
        publish(State.FIG_READY)
        var last = 0L
        var pingAt = 0L
        var silent = 0
        while (session.isOpen) {
            // Reconcile on connection and each tick, including a drive already active at service start.
            observeDrive(navSession.state.value)
            if (openRequested) {
                openRequested = false
                figLaunch.begin()
            }
            var requested = false
            while (true) {
                val event = session.events.tryReceive().getOrNull() ?: break
                if (figLaunch.pending && event.firstOrNull() == '@'.code.toByte()) {
                    val reply = event.decodeToString()
                    figLaunch.screen(reply, android.os.SystemClock.elapsedRealtime())
                    if (reply.startsWith("@OK open vela")) {
                        figLaunch.accepted(android.os.SystemClock.elapsedRealtime())
                        launchStatus.value = "figOS accepted open. Waiting for Vela Nav…"
                    }
                    if (reply.startsWith("@ERR open")) {
                        figLaunch.confirm()
                        launchStatus.value = "figOS refused to open Vela Nav. Check the watch installation."
                    }
                }
                val body = link.request(event) ?: continue
                requested = true
                if (body.contentEquals(WatchNav.ASK)) wantSnapshot = true
                WatchNav.action(body)?.let { startShortcut(if (it == WatchNav.P_HOME) ShortcutKind.HOME else ShortcutKind.WORK) }
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (figLaunch.pending) {
                if (figLaunch.ready(now, requested)) {
                    launchStatus.value = "Vela Nav is open on the watch."
                } else if (figLaunch.due(now)) {
                    val attempt = "${figLaunch.attempts}/${FigNav.Launch.MAX_TRIES}"
                    launchStatus.value = "Opening Vela Nav ($attempt)…"
                    val result = session.send(FigNav.open)
                    if (figLaunch.pending && result != WatchSession.OK) {
                        launchStatus.value = "Watch did not accept open (status $result, attempt $attempt)."
                    }
                    wantSnapshot = true
                    pingAt = 0
                    continue
                } else if (figLaunch.probeDue(now)) {
                    launchStatus.value = "Checking the watch screen…"
                    session.send(FigNav.info)
                    pingAt = 0
                } else if (!figLaunch.pending) {
                    launchStatus.value = "No response from Vela Nav. Wake the watch and tap Open on watch."
                }
            }
            if (requested) {
                last = now
                publish(State.SHOWING)
                if (push(session) == WatchSession.OK) silent = 0 else {
                    wantSnapshot = true
                    if (++silent >= 3) return
                }
            } else if (now >= pingAt) {
                // Older firmware flushes queued EVENTs only in response to host traffic.
                val recent = last != 0L && now - last <= 4000
                if (!recent) {
                    publish(if (navSession.state.value.navigating) State.CONNECTED else State.FIG_READY)
                    forgetWatch()
                }
                if (session.ping(1500) != null) silent = 0 else if (++silent >= 3) return
                pingAt = now + when {
                    figLaunch.pending -> 180L
                    recent || navSession.state.value.navigating -> 400L
                    else -> 1000L
                }
            }
            delay(80)
        }
    }

    /** The watch app closed (or never opened): it holds nothing, so the next open starts over. */
    private fun forgetWatch() {
        sentRoute = null
        sentText = null
        wantSnapshot = true
        roadsQueue.clear()
        sentPlaces = -1
    }

    private suspend fun send(session: WatchSession, build: (Int) -> ByteArray): Int {
        val packet = build(seq and 0xFF)
        val r = session.send(if (session.os == WatchOS.FIGOS) FigNav.reply(packet) else packet)
        if (r == WatchSession.OK) seq++ // the watch counts only what reached it
        return r
    }

    /** One tick: a snapshot when asked, else what changed and the state. */
    private suspend fun push(session: WatchSession): Int {
        val s = navSession.state.value
        val frame = DeviceNavFrame.of(s)
        val snapshot = wantSnapshot
        val text = WatchDrive.line(frame, s.destinationLabel)
        if (snapshot || text != sentText) {
            val r = send(session) { WatchNav.text(it, text) }
            if (r != WatchSession.OK) return r
            sentText = text
        }
        val places = placesWord()
        if (snapshot || places != sentPlaces) {
            val r = send(session) { WatchNav.places(it, places and 0xFF, places shr 8) }
            if (r != WatchSession.OK) return r
            sentPlaces = places
        }
        val route = s.route?.takeIf { frame.active }
        if (snapshot || route !== sentRoute) {
            val g = route?.let { WatchDrive.geometry(it.polyline) }
            geometry = g
            if (g != null) {
                // Show the maneuver before transferring up to 512 points and the nearby streets.
                if (session.os == WatchOS.FIGOS && snapshot) {
                    val first = send(session) { WatchNav.state(it, stateFor(s, frame, false)) }
                    if (first != WatchSession.OK) return first
                }
                routeId = (routeId + 1) and 0xFF
                for ((kind, body) in WatchNav.routeParts(routeId, g.points, WatchDrive.frame(g.origin))) {
                    val r = send(session) { WatchNav.msg(kind, it, body) }
                    if (r != WatchSession.OK) return r
                }
            }
            sentRoute = route
            // the watch dropped its streets with the new line: the same set again if it is in this frame
            roadsQueue.clear()
            val last = roads
            if (g != null && last != null && last.first == g.origin) roadsQueue.addAll(last.second) else roadsCenter = null
        }
        maybeFindRoads()
        repeat(ROADS_PER_TICK) {
            val part = roadsQueue.firstOrNull() ?: return@repeat
            val r = send(session) { WatchNav.msg(part.first, it, part.second) }
            if (r != WatchSession.OK) return r
            roadsQueue.removeFirst()
        }
        val r = send(session) { WatchNav.state(it, stateFor(s, frame, snapshot)) }
        if (r == WatchSession.OK && snapshot) wantSnapshot = false
        return r
    }

    /**
     * A new set of streets once the car is [WatchRoads.REFRESH_M] from the last one's centre, read
     * off the main thread from the map's tiles (a downloaded region's, else the tile host's; with
     * neither the watch shows the route alone).
     */
    private fun maybeFindRoads() {
        val g = geometry ?: return
        val fix = lastFix ?: return
        if (roadsJob?.isActive == true) return
        val here = app.vela.core.model.LatLng(fix.latitude, fix.longitude)
        val center = roadsCenter
        if (center != null && roads?.first == g.origin && center.distanceTo(here) < WatchRoads.REFRESH_M) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < roadsRetryAt) return
        roadsJob = scope.launch {
            val set = withContext(Dispatchers.Default) {
                RoadNameTiles.linesAlong(WatchRoads.probe(here))?.let { WatchRoads.set(g.origin, here, it) }
            }
            if (set == null) {
                roadsRetryAt = android.os.SystemClock.elapsedRealtime() + ROADS_RETRY_MS
                return@launch
            }
            if (geometry?.origin != g.origin) return@launch // a new route meanwhile
            roadsId = (roadsId + 1) and 0xFF
            val parts = WatchRoads.parts(roadsId, set)
            roads = g.origin to parts
            roadsCenter = here
            roadsQueue.clear()
            roadsQueue.addAll(parts)
        }
    }

    private fun stateFor(s: NavSession.State, frame: DeviceNavFrame, snapshot: Boolean): WatchNav.State {
        val g = geometry
        val fix = lastFix
        val imperial = app.vela.ui.Units.imperial.value
        val kmh = DeviceBridge.speedLimitKmh.value
        val limit = if (kmh == null) 0 else (if (imperial) kmh / 1.609344 else kmh).roundToInt()
        val total = s.route?.distanceMeters ?: 0.0
        val fraction = if (total > 0) (total - s.remainingDistance) / total else 0.0
        return WatchDrive.state(
            frame = frame,
            arrived = s.arrived,
            imperial = imperial,
            clock24 = app.vela.ui.Clock24.on.value,
            fix = fix != null && fix.hasAccuracy() && fix.accuracy < FIX_ACCURACY_M,
            limit = limit,
            position = if (g != null && fix != null) {
                // on the route, the car sits on its line: a raw fix wobbles a few metres to the side
                WatchDrive.metres(g.origin, onRoute(s) ?: app.vela.core.model.LatLng(fix.latitude, fix.longitude))
            } else null,
            courseDeg = course,
            progress = if (g != null) WatchDrive.progress(g, fraction) else 0,
            snapshot = snapshot,
        )
    }

    /** The `P` flags (low byte) and status (high byte), as one value to compare with the last sent. */
    private fun placesWord(): Int {
        var flags = 0
        if (shortcuts.get(ShortcutKind.HOME) != null) flags = flags or WatchNav.P_HOME
        if (shortcuts.get(ShortcutKind.WORK) != null) flags = flags or WatchNav.P_WORK
        val now = android.os.SystemClock.elapsedRealtime()
        val status = when {
            startJob?.isActive == true -> WatchNav.START_BUSY
            startFailedAt != 0L && now - startFailedAt < START_FAILED_SHOW_MS -> WatchNav.START_FAILED
            else -> WatchNav.START_IDLE
        }
        return flags or (status shl 8)
    }

    /**
     * The watch's Home / Work button: a drive there from where the phone is, as Android Auto
     * starts one ([app.vela.car.screen.RoutePreviewCarScreen]): the first route offered, with the
     * avoid settings, named by the open routers, in the chosen voice. Nothing while a drive is on.
     */
    private fun startShortcut(kind: ShortcutKind) {
        if (startJob?.isActive == true || navSession.state.value.navigating) return
        val place = shortcuts.get(kind) ?: return
        startFailedAt = 0L
        startJob = scope.launch {
            val from = lastFix?.let { app.vela.core.model.LatLng(it.latitude, it.longitude) } ?: locationProvider.lastKnown()
            val dest = app.vela.core.model.LatLng(place.lat, place.lng)
            val picked = from?.let {
                runCatching {
                    mapDataSource.directions(
                        it, dest, TravelMode.DRIVE,
                        avoidTolls = app.vela.core.data.RoutingPrefs.avoidTolls,
                        avoidHighways = app.vela.core.data.RoutingPrefs.avoidHighways,
                        avoidFerries = app.vela.core.data.RoutingPrefs.avoidFerries,
                    )
                }.getOrNull()?.firstOrNull()
            }
            if (from == null || picked == null) {
                startFailedAt = android.os.SystemClock.elapsedRealtime()
                return@launch
            }
            val named = if (picked.provisional) {
                runCatching { mapDataSource.nameRoute(picked, from, dest, TravelMode.DRIVE) }.getOrDefault(picked)
            } else picked
            navSession.start(named, dest, place.name.ifBlank { kind.label }, voiceEngine(), emptyList(), TravelMode.DRIVE)
            NavigationService.start(applicationContext)
        }
    }

    /** The voice a drive started here speaks in: the user's pick, mapped as the phone and the car do. */
    private fun voiceEngine(): String? {
        val saved = getSharedPreferences("vela_settings", Context.MODE_PRIVATE).getString("voice_engine", null)
        return if (saved == null || saved.startsWith("vela.")) {
            if (app.vela.core.voice.VelaPiper.isReady(applicationContext)) app.vela.core.voice.VelaPiper.ENGINE_ID else null
        } else saved
    }

    /** Where the car is along the route while it follows it, else null. */
    private fun onRoute(s: NavSession.State): app.vela.core.model.LatLng? {
        val route = s.route ?: return null
        if (!s.navigating || s.paused || s.nav.offRoute || route.polyline.size < 2) return null
        if (cumFor !== route) {
            cumFor = route
            cum = RouteProjection.cumulative(route.polyline)
        }
        val along = (cum.last() - s.remainingDistance).coerceIn(0.0, cum.last())
        return RouteProjection.pointAt(route.polyline, cum, along)
    }

    /** As [DeviceService]: the road's own direction on a drive, else the GPS course while moving. */
    private fun courseFor(loc: Location): Float {
        val s = navSession.state.value
        val route = s.route
        if (route != null && s.navigating && !s.paused && !s.nav.offRoute && route.polyline.size >= 2) {
            if (cumFor !== route) {
                cumFor = route
                cum = RouteProjection.cumulative(route.polyline)
            }
            val along = (cum.last() - s.remainingDistance).coerceIn(0.0, cum.last())
            return RouteProjection.bearingAt(route.polyline, cum, along).toFloat()
        }
        return if (loc.hasBearing() && loc.hasSpeed() && loc.speed > MOVING_MPS) loc.bearing else course
    }

    // ---- state shown to the user ----

    private fun publish(s: State) {
        if (state.value == s) return
        state.value = s
        if (foreground) {
            runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(s)) }
        }
    }

    private fun shutDown() {
        driveObserver?.cancel()
        loop?.cancel()
        locationJob?.cancel()
        locationJob = null
        publish(State.OFF)
        if (foreground) runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        foreground = false
        stopSelf()
    }

    private fun startForegroundTyped(n: Notification) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n)
            locationForeground = true
            return
        }
        val located = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (located) {
            try {
                startForeground(
                    NOTIF_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
                )
                locationForeground = true
                return
            } catch (t: Throwable) {
                Log.w(TAG, "location type refused: ${t.javaClass.simpleName}")
            }
        }
        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    private fun notification(s: State): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.watch_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav)
            .setContentTitle(getString(R.string.watch_channel_name))
            .setContentText(getString(s.label))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    enum class State(val label: Int) {
        OFF(R.string.watch_state_off),
        BLOCKED(R.string.watch_state_blocked),
        CONNECTING(R.string.watch_state_connecting),
        CONNECTED(R.string.watch_state_connected),
        FIG_READY(R.string.watch_fig_ready),
        SHOWING(R.string.watch_state_showing),
    }

    companion object {
        private const val TAG = "VelaWatch"
        private const val CHANNEL_ID = "vela_watch"
        private const val NOTIF_ID = 45
        private const val TICK_MS = 1_000L
        /** Street messages sent beside each state, so a new set never holds the turn countdown up. */
        private const val ROADS_PER_TICK = 8
        private const val ROADS_RETRY_MS = 30_000L
        /** How long the watch shows that a drive could not be planned. */
        private const val START_FAILED_SHOW_MS = 15_000L
        /** How often to look for the watch app while it is closed. */
        private const val IDLE_PING_MS = 3_000L
        private const val FIX_ACCURACY_M = 50f
        private const val MOVING_MPS = 1.5f

        val state = mutableStateOf(State.OFF)
        val launchStatus = mutableStateOf<String?>(null)
        private var openRequested = false
        private val wakeLink = Channel<Unit>(Channel.CONFLATED)

        fun openOnWatch(context: Context) {
            openRequested = true
            launchStatus.value = "Waiting for watch connection…"
            wakeLink.trySend(Unit)
            start(context)
        }

        fun start(context: Context) {
            WatchPrefs.load(context)
            if (!WatchPrefs.enabled.value || WatchPrefs.address.value == null) return
            if (!DeviceService.hasBluetooth(context)) {
                state.value = State.BLOCKED
                return
            }
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, WatchService::class.java))
            }.onFailure {
                if (state.value == State.OFF) state.value = State.BLOCKED
                Log.w(TAG, "could not start the watch service: ${it.javaClass.simpleName}")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WatchService::class.java))
            state.value = State.OFF
        }
    }
}

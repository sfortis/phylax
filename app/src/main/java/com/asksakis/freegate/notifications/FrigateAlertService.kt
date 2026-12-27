package com.asksakis.freegate.notifications

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.preference.PreferenceManager
import com.asksakis.freegate.auth.FrigateAuthManager
import com.asksakis.freegate.ha.HaIngress
import com.asksakis.freegate.utils.ClientCertManager
import com.asksakis.freegate.utils.NetworkUtils
import com.asksakis.freegate.widget.HomeWidgets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Foreground service that keeps a Frigate WebSocket open and posts Android notifications
 * when matching alerts or detections arrive. Lifetime is bound to the
 * `notifications_enabled` preference via [updateForContext].
 */
class FrigateAlertService : Service() {

    private lateinit var prefs: SharedPreferences
    private lateinit var notifier: FrigateNotifier
    private lateinit var wsClient: FrigateWsClient
    private lateinit var snapshotDownloader: SnapshotDownloader

    /**
     * Ties a posted notification to the tracked objects behind it, so a face, a plate or a
     * generated description that Frigate publishes later can be folded into the notification
     * the user already has rather than arriving as a second one.
     */
    private val enrichments = TrackedObjectEnrichments()
    private lateinit var networkUtils: NetworkUtils
    private val cooldown by lazy { CooldownTracker(this) }
    // Motion notifications get their own cooldown tracker so their per-camera throttle is
    // independent of the review/event cooldown clocks (a review must not consume a motion
    // camera's window, and vice versa).
    private val motionCooldown by lazy { CooldownTracker(this) }
    private val reviewCatchupFetcher by lazy { ReviewCatchupFetcher(this) }
    private val lastCatchupMs = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var lastBaseUrl: String? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastStatusText: String = "Starting..."
    // Latest WS connection state, used by the periodic revive alarm to detect a socket
    // that died silently during Doze (now that no permanent wake lock keeps the ping loop
    // alive) and reconnect it. Starts DISCONNECTED so the first health check may act.
    @Volatile private var wsState: FrigateWsClient.State = FrigateWsClient.State.DISCONNECTED

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkPresence = NetworkPresence<Network> { connectivityManager?.carriesTraffic(it) == true }
    private var offlineJob: Job? = null
    /** True while the socket is stopped because the phone has no network. */
    @Volatile private var pausedOffline = false
    @Volatile private var lastReconnectKickMs: Long = 0L
    @Volatile private var networkCallbackRegisteredMs: Long = 0L

    /**
     * Restart the WebSocket whenever the base URL changes. Path matters — Frigate is
     * routinely served behind a subpath reverse proxy (`https://host/frigate`), so we
     * compare the full trimmed URL instead of cherry-picking scheme+authority.
     * Trailing-slash only differences are already normalised by the [trimEnd] above.
     */
    private val urlObserver = Observer<String?> { newUrl ->
        val trimmed = newUrl?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return@Observer
        val previous = lastBaseUrl
        if (trimmed == previous) return@Observer

        lastBaseUrl = trimmed
        Log.d(TAG, "Base URL changed ($previous -> $trimmed); restarting WS")
        wsClient.stop()
        wsClient.start(scope, trimmed)
    }

    override fun onCreate() {
        super.onCreate()
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        // First start after install / upgrade has no cutoff stored — seed it now so
        // existing long-running trackers from before this install don't notify.
        if (prefs.getLong(PREF_LISTENING_SINCE_MS, 0L) == 0L) {
            markListeningSince(this)
        }
        notifier = FrigateNotifier(this)
        snapshotDownloader = SnapshotDownloader(this)
        networkUtils = NetworkUtils.getInstance(this)
        wsClient = FrigateWsClient(
            authManager = FrigateAuthManager.getInstance(this),
            clientCertManager = ClientCertManager.getInstance(this),
            listener = WsListener(),
        )

        wsClient.motionEnabled = motionCamerasConfigured()
        wsClient.enrichmentsEnabled = enrichmentsWanted()

        acquireLocks()
        startForegroundCompat("Listening for Frigate alerts")
        // Track URL changes so the WS reconnects when the user switches between
        // internal/external, or the phone changes WiFi network.
        networkUtils.currentUrl.observeForever(urlObserver)
        registerNetworkCallback()
        ServiceLifecycleLog.recordStart(this)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.d(TAG, "onTaskRemoved — scheduling immediate revive")
        // When the user swipes the app from Recents, Samsung/MIUI/OEM skins frequently
        // kill the whole process as collateral. START_STICKY eventually restarts us,
        // but not reliably and not fast. Fire an explicit alarm that lands ~0.5s later
        // on a fresh process.
        if (prefs.getBoolean("notifications_enabled", false)) {
            ServiceReviveReceiver.scheduleImmediate(applicationContext)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (com.asksakis.freegate.BuildConfig.DEBUG && intent?.action == ACTION_DEBUG_NOTIFY) {
            // Honour the FGS contract in case the service was started fresh by this intent.
            startForegroundCompat(lastStatusText)
            val enrich = intent.getStringExtra(EXTRA_DEBUG_ENRICH)
            if (enrich != null) {
                postDebugEnrichment(
                    enrich,
                    intent.getStringExtra(EXTRA_DEBUG_VALUE),
                    second = intent.getStringExtra(EXTRA_DEBUG_OBJECT) == "2",
                )
            } else {
                postDebugNotification(
                    intent.getStringExtra(EXTRA_DEBUG_SEVERITY) ?: "detection",
                    intent.getStringExtra(EXTRA_DEBUG_CAMERA) ?: "front_door",
                )
            }
            return START_NOT_STICKY
        }

        val baseUrl = resolveBaseUrl()
        if (baseUrl == null) {
            Log.w(TAG, "No Frigate URL configured; stopping")
            stopSelf()
            return START_NOT_STICKY
        }
        // Always (re)post the persistent notification on every start. Critical on
        // Android 14+ where the user can swipe the FGS notification away — the
        // StatusNotificationReviveReceiver triggers another startForegroundService()
        // which lands here, and without this call we'd silently skip re-surfacing
        // the notification because the URL hasn't changed.
        startForegroundCompat(lastStatusText)

        // Refresh the motion gate on every start (settings changes route through
        // updateForContext -> startForegroundService -> here), even when the URL is
        // unchanged and the WS restart below is skipped.
        wsClient.motionEnabled = motionCamerasConfigured()
        wsClient.enrichmentsEnabled = enrichmentsWanted()

        if (lastBaseUrl == baseUrl) {
            // Same URL, so the WS isn't restarted below. This path is also hit by the
            // ~5-min revive alarm (ServiceReviveReceiver), so use it as a periodic health
            // check: if the socket died silently in Doze, reconnect it. This replaces the
            // dead-socket detection the permanent wake lock used to give via the 60s ping.
            if (isSocketIdle()) kickReconnect("periodic health check")
            return START_STICKY
        }
        lastBaseUrl = baseUrl
        Log.d(TAG, "Starting WS listener for $baseUrl")
        wsClient.start(scope, baseUrl)
        return START_STICKY
    }

    override fun onDestroy() {
        ServiceLifecycleLog.recordDestroy(this)
        networkUtils.currentUrl.removeObserver(urlObserver)
        unregisterNetworkCallback()
        wsClient.stop()
        scope.cancel()
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(text: String) {
        lastStatusText = text
        val notification = notifier.buildStatusNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // SPECIAL_USE has no 6h cap, unlike DATA_SYNC which killed this listener
            // after a few hours on Android 14+. The use-case subtype is declared via
            // <property> on the <service> element in the manifest.
            startForeground(
                STATUS_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(STATUS_NOTIFICATION_ID, notification)
        }
    }

    private fun updateStatusNotification(text: String) {
        if (text == lastStatusText) return
        lastStatusText = text

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        val notification = notifier.buildStatusNotification(text)
        runCatching {
            NotificationManagerCompat.from(this).notify(STATUS_NOTIFICATION_ID, notification)
        }
    }

    private fun acquireLocks() {
        // Create a bounded partial wake lock but do NOT hold it permanently. A 24/7 hold
        // prevented CPU suspend and was the single biggest screen-off battery cost (~200
        // mAh overnight) for no real-time benefit: an incoming socket packet wakes the app
        // on its own (verified sub-second alert delivery in forced deep Doze even with the
        // lock ineffective). Instead we take it briefly, with a timeout, only around actual
        // work (see [acquireBrief]) so processing completes before the CPU suspends again.
        // No WIFI_MODE_FULL_HIGH_PERF lock either. Dead-connection recovery: the network-
        // regain callback kick, the periodic revive-alarm health check ([onStartCommand]),
        // and the WorkManager watchdog.
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "FrigateViewer:AlertListener",
        )?.apply { setReferenceCounted(false) }
    }

    /**
     * Hold the wake lock briefly (self-releasing after [timeoutMs]) so an incoming frame
     * is fully processed (parse, snapshot fetch, notify) before the CPU can suspend again.
     * The timeout guarantees it can never leak back into a permanent hold.
     */
    private fun acquireBrief(timeoutMs: Long = WAKE_BRIEF_MS) {
        runCatching { wakeLock?.acquire(timeoutMs) }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    /**
     * Forces an immediate WS reconnect when a usable network becomes available again,
     * instead of waiting for the exponential-backoff timer (which can be up to 60s).
     * Throttled so rapid multi-transport callbacks (WiFi + cellular both going up) don't
     * cause a reconnect storm.
     */
    private fun registerNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        // Drop the INTERNET + VALIDATED capability filters. LAN-only Frigate deployments
        // (home router with no upstream, guest Wi-Fi, captive portals not yet passed) still
        // have a reachable Frigate host but the network would be unvalidated. Listen on any
        // transition and kick a reconnect — the WS handshake itself will filter truly dead
        // paths via its own backoff.
        val request = NetworkRequest.Builder().build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(networkPresence) { networkPresence.available(network) }
                offlineJob?.cancel()
                // Registering replays every network that is already up. That burst lands
                // milliseconds after onCreate, while the service is opening its very first
                // socket, so treating it as a transition would tear down the handshake and
                // start another one. Only later callbacks are real changes.
                if (System.currentTimeMillis() - networkCallbackRegisteredMs < REGISTRATION_SETTLE_MS) return
                kickReconnect("network available")
            }

            // The request matches only networks below a VPN, never the VPN itself.
            override fun onLost(network: Network) {
                if (networkPresence.lost(network)) pauseWhenStillOffline()
            }

            /**
             * Stop the socket and say so when the phone stays without a network. The short wait
             * skips the gap of a Wi-Fi to mobile handover. [kickReconnect] starts it again.
             */
            private fun pauseWhenStillOffline() {
                acquireBrief()
                offlineJob?.cancel()
                offlineJob = scope.launch {
                    delay(OFFLINE_SETTLE_MS)
                    // Under the lock, a network that returns now is either seen here or
                    // finds the pause complete, so its reconnect is never stopped again.
                    synchronized(networkPresence) {
                        if (networkPresence.isOffline()) pauseSocket()
                    }
                }
            }

            private fun pauseSocket() {
                Log.d(TAG, "No network left; pausing the WS")
                pausedOffline = true
                wsClient.stop()
                wsState = FrigateWsClient.State.DISCONNECTED
                ServiceLifecycleLog.recordWsDisconnected(this@FrigateAlertService)
                updateStatusNotification("No network connection")
            }
        }
        networkCallbackRegisteredMs = System.currentTimeMillis()
        runCatching { cm.registerNetworkCallback(request, callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { Log.w(TAG, "Failed to register network callback: ${it.message}") }
    }

    private fun unregisterNetworkCallback() {
        val cm = connectivityManager
        val cb = networkCallback
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        connectivityManager = null
        networkCallback = null
    }

    /**
     * True when no connection attempt is in flight, so a reconnect kick would help rather
     * than interrupt. CONNECTING and RECONNECTING mean a handshake is running right now:
     * the revive alarm fires every five minutes and used to tear those down mid-TLS,
     * which cost a whole extra attempt on every service start.
     */
    private fun isSocketIdle(): Boolean = when (wsState) {
        FrigateWsClient.State.DISCONNECTED,
        FrigateWsClient.State.AUTH_REQUIRED,
        FrigateWsClient.State.CLOUDFLARE_SIGN_IN_REQUIRED,
        FrigateWsClient.State.NOT_FRIGATE_API,
        -> true
        FrigateWsClient.State.CONNECTED,
        FrigateWsClient.State.CONNECTING,
        FrigateWsClient.State.RECONNECTING,
        -> false
    }

    private fun kickReconnect(reason: String) {
        val now = System.currentTimeMillis()
        // A paused socket has no retry loop of its own, so its restart is never throttled.
        if (!pausedOffline && now - lastReconnectKickMs < RECONNECT_KICK_THROTTLE_MS) return
        pausedOffline = false
        lastReconnectKickMs = now
        val url = lastBaseUrl ?: return
        // Reconnect (TLS handshake + WS upgrade) needs the CPU up to completion.
        acquireBrief()
        Log.d(TAG, "Kick WS reconnect ($reason) -> $url")
        wsClient.stop()
        wsClient.start(scope, url)
    }

    /**
     * The listener regularly starts before [NetworkUtils] has resolved an endpoint (boot,
     * OEM revive, app update), so it relies on that class's remembered choice rather than
     * assuming the LAN URL. A phone that is usually away would otherwise open a socket to
     * an unreachable host and get restarted by [urlObserver] moments later, costing an
     * extra connection attempt and a login against the wrong server on every start.
     */
    private fun resolveBaseUrl(): String? = networkUtils.bestKnownBaseUrl()

    private fun tapAction(): FrigateNotifier.TapAction =
        if (prefs.getString("notify_tap_action", "review") == "home")
            FrigateNotifier.TapAction.HOME
        else FrigateNotifier.TapAction.REVIEW

    /**
     * Debug-only: build a synthetic [AlertFilter.Alert] and push it through the live
     * [FrigateNotifier] so we can verify channel sound, vibration, BigText layout and
     * tap-through deep-link without waiting for a real Frigate event. Gated by
     * [BuildConfig.DEBUG]; the call site is unreachable in release builds.
     */
    private fun postDebugNotification(severityArg: String, camera: String) {
        if (severityArg.startsWith("motion", ignoreCase = true)) {
            postDebugMotion(camera, urgent = severityArg.endsWith("urgent", ignoreCase = true))
            return
        }
        val isAlert = severityArg.equals("alert", ignoreCase = true)
        val alert = AlertFilter.Alert(
            id = "debug-${System.currentTimeMillis()}",
            camera = camera,
            severity = if (isAlert) AlertFilter.Severity.ALERT else AlertFilter.Severity.DETECTION,
            labels = listOf("person"),
            zones = listOf("driveway"),
            attributes = if (isAlert) listOf("package") else emptyList(),
            startTimeSec = System.currentTimeMillis() / 1000.0,
            estimatedSpeedKph = if (isAlert) 6.0 else null,
            thumbnailPath = null,
            // Two fixed ids, so the companion enrichment intent can play both the object
            // that claims the notification and a second one that has to be ignored.
            detectionIds = listOf(DEBUG_OBJECT_ID, DEBUG_OBJECT_ID_2),
        )
        Log.d(TAG, "Debug notify: severity=${alert.severity} id=${alert.id}")
        playSoundForSeverity(alert.severity)
        // Pull the camera's current frame so the debug notification looks like a real one,
        // picture included. There is no review behind a synthetic alert, so the live frame
        // stands in for the thumbnail the server would have given us.
        val baseUrl = lastBaseUrl ?: resolveBaseUrl()
        if (baseUrl == null) {
            enrichments.register(alert, alert.id.hashCode())
            notifier.notify(alert, tapAction())
            return
        }
        val entry = enrichments.register(alert, alert.id.hashCode())
        scope.launch {
            val bitmap = snapshotDownloader.download(baseUrl, "/api/$camera/latest.jpg")
            entry?.snapshot = bitmap
            notifier.notify(entry?.alert ?: alert, tapAction(), bitmap, entry?.description)
        }
    }

    /**
     * Debug-only motion notification. Motion has no review envelope to fake, so it goes
     * straight through [FrigateNotifier.notifyMotion] the way [processMotion] would. The
     * notification id is derived from the camera name, so pass a different camera to see
     * more than one at a time.
     */
    private fun postDebugMotion(camera: String, urgent: Boolean) {
        Log.d(TAG, "Debug notify: motion camera=$camera urgent=$urgent")
        if (NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            MotionSoundPlayer.play(this)
        }
        val nowSec = System.currentTimeMillis() / 1000L
        val baseUrl = lastBaseUrl ?: resolveBaseUrl()
        if (baseUrl == null) {
            notifier.notifyMotion(camera, nowSec, urgent = urgent)
            return
        }
        scope.launch {
            val bitmap = snapshotDownloader.download(baseUrl, "/api/$camera/latest.jpg")
            notifier.notifyMotion(camera, nowSec, bitmap, urgent)
        }
    }

    /**
     * Routes sound playback through the right player based on severity.
     * Alerts go through [AlarmSoundPlayer] (STREAM_ALARM at the alarm volume).
     * Detections go through [DetectionSoundPlayer] (STREAM_NOTIFICATION,
     * honours DND / notification-volume). Both honour the per-kind sound-picker
     * pref and skip when the user picked Silent; alerts also skip in vibrate or
     * silent ringer mode when the user opted into that.
     */
    private fun playSoundForSeverity(severity: AlertFilter.Severity) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        when (severity) {
            AlertFilter.Severity.ALERT -> AlarmSoundPlayer.play(this)
            AlertFilter.Severity.DETECTION -> DetectionSoundPlayer.play(this)
        }
    }

    private fun currentFilter(): AlertFilter {
        val listeningSinceMs = prefs.getLong(PREF_LISTENING_SINCE_MS, 0L)
        return AlertFilter.fromPreferences(
            prefs,
            listeningSinceSec = if (listeningSinceMs > 0L) listeningSinceMs / 1000.0 else 0.0,
        )
    }

    /**
     * Evaluate one reviews frame and post a notification if it clears the filter,
     * cooldown/dedupe and mute gates. Shared by the live WS path ([WsListener.onMessage])
     * and the reconnect catch-up ([runReviewCatchup]) so both honour the *same*
     * per-event dedupe — a review can never be posted twice, no matter how it arrived.
     * Advances the last-seen watermark for every review that clears the filter (whether
     * or not it ends up notifying) so catch-up never re-fetches it. Returns true iff a
     * notification was actually posted.
     */
    private fun processReview(topic: String, json: JSONObject, fromCatchup: Boolean): Boolean {
        val alert = currentFilter().evaluate(topic, json)
        if (alert == null) {
            if (!fromCatchup) Log.d(TAG, "  -> filtered out")
            return false
        }
        // Watermark advances on any review that passes the filter, even if cooldown/mute
        // drops it below: it is still "seen", so catch-up shouldn't re-fetch it.
        alert.startTimeSec?.let { advanceReviewWatermark(it) }

        /**
         * Drop this review without telling the user, and remember having done so.
         *
         * Every reason for suppressing a review has to record it. The reconnect catch-up
         * refetches anything above the watermark, so a review that was merely dropped comes
         * back the moment the reason for dropping it goes away: that is how a muted alert
         * from 16:13 was delivered at 20:01. Recording it here rather than at each call
         * site means a new suppression rule cannot forget to do it.
         */
        fun suppress(reason: String): Boolean {
            Log.d(TAG, "  -> skipped ($reason)")
            alert.id.takeIf { it.isNotEmpty() }?.let { cooldown.markHandled(it) }
            return false
        }

        if (prefs.getBoolean("notifications_external_only", false) && networkUtils.isInternal.value == true) {
            return suppress("external only mode")
        }

        // Camera-group mute first: a muted camera is dropped independently of dedupe, and
        // checking before the claim means a muted review doesn't consume the cooldown /
        // dedupe slot. Cheap prefs lookup, no network.
        val muteStore = CameraMuteStore.getInstance(this@FrigateAlertService)
        if (muteStore.isCameraMuted(alert.camera, muteStore.loadGroupCameras())) {
            // Muting is the user saying they do not want to hear about this camera, so the
            // review must not resurface when the mute expires.
            return suppress("mute camera=${alert.camera}")
        }

        val globalSec = prefs.getString("notify_cooldown_global", "0")?.toIntOrNull() ?: 0
        val perCamSec = prefs.getString("notify_cooldown_camera", "0")?.toIntOrNull() ?: 0
        // Atomic dedupe + cooldown claim. ONE locked call (not shouldSkip-then-record) so
        // the live WS thread and the catch-up coroutine can never both pass for the same
        // review id and double-notify. Dedupes across the new → update → end lifecycle AND
        // across the live/catch-up boundary: exactly one notification per id.
        val dedupeId = alert.id.takeIf { it.isNotEmpty() }
        if (!cooldown.tryClaim(alert.camera, globalSec, perCamSec, dedupeId)) {
            Log.d(TAG, "  -> skipped (cooldown/dedupe) camera=${alert.camera}")
            return false
        }

        Log.d(TAG, "  -> notifying${if (fromCatchup) " (catch-up)" else ""}: id=${alert.id} labels=${alert.labels}")
        // Surface "last alert received" in the Reliability section — the single most useful
        // signal that background restrictions didn't kill the service.
        prefs.edit().putLong(PREF_LAST_ALERT_MS, System.currentTimeMillis()).apply()

        playSoundForSeverity(alert.severity)

        val path = alert.thumbnailPath
        val baseUrl = lastBaseUrl
        if (path != null && baseUrl != null) {
            // Async: fetch the snapshot then post the rich notification. If it fails we
            // still post the plain notification, so a transient snapshot error never eats
            // an alert.
            // Registered before the download, not after: an update that lands while the
            // image is still in flight would otherwise find nothing to attach to.
            val entry = enrichments.register(alert, alert.id.hashCode())
            scope.launch {
                val bitmap = snapshotDownloader.download(baseUrl, path)
                entry?.snapshot = bitmap
                // Post what the entry knows now, not the alert as it was before the
                // download. An update that arrives while the image is in flight is written
                // into the entry and cannot be posted yet, because the notification it
                // belongs to does not exist; posting the original here would discard it.
                notifier.notify(
                    entry?.alert ?: alert,
                    tapAction(),
                    bitmap,
                    entry?.description,
                )
                val shown = entry?.alert ?: alert
                HomeWidgets.onAlert(this@FrigateAlertService, shown, notifier.describeSubject(shown), bitmap)
            }
        } else {
            enrichments.register(alert, alert.id.hashCode())
            notifier.notify(alert, tapAction())
            HomeWidgets.onAlert(this, alert, notifier.describeSubject(alert), null)
        }
        return true
    }

    /**
     * Debug-only: inject a synthetic `tracked_object_update` for the object that the debug
     * alert registers, so the update path can be exercised without waiting for someone to
     * walk past a camera and for Frigate to finish recognising or describing them. The
     * payload is stringified exactly as Frigate sends it, so the double parse is tested too.
     */
    private fun postDebugEnrichment(type: String, value: String?, second: Boolean = false) {
        val payload = JSONObject()
            .put("type", type)
            .put("id", if (second) DEBUG_OBJECT_ID_2 else DEBUG_OBJECT_ID)
            .put("camera", "doorbell")
        when (type) {
            "face" -> payload.put("name", value ?: "Sakis").put("score", 0.93)
            "lpr" -> payload.put("plate", value ?: "ABC-1234")
            "classification" -> payload.put("model", "pets").put("sub_label", value ?: "Sandy").put("score", 0.91)
            else -> payload.put(
                "description",
                value ?: "A person leans close to the camera, likely inspecting the doorbell.",
            )
        }
        Log.d(TAG, "Debug enrichment: $payload")
        processEnrichment(
            JSONObject()
                .put("topic", TOPIC_TRACKED_OBJECT_UPDATE)
                .put("payload", payload.toString()),
        )
    }

    /**
     * Fold a `tracked_object_update` into the notification that reported the same object.
     *
     * Frigate publishes these seconds to minutes after the review, because they follow the
     * end of the tracked object rather than its start, so by the time one arrives the
     * notification may be gone: tapped, swiped away, or never posted because the review was
     * muted or filtered. Reposting then would resurrect something the user has dealt with,
     * so the shade is checked before the update is applied.
     */
    private fun processEnrichment(json: JSONObject) {
        val update = TrackedObjectEnrichments.parseFrame(json) ?: return
        val applied = enrichments.apply(update) ?: return
        val entry = applied.entry
        if (!isNotificationShowing(entry.notificationId)) {
            Log.d(TAG, "Enrichment for ${update.eventId} dropped: notification no longer shown")
            return
        }
        Log.d(TAG, "Enriching notification ${entry.notificationId}: $update")
        // No sound on a repost: the user was alerted when the notification was first
        // posted, and Frigate learning a name afterwards is not a second event.
        fun post() {
            notifier.notify(entry.alert, tapAction(), entry.snapshot, entry.description)
            // The last event widget follows the notification: a recognised name or plate.
            HomeWidgets.onAlert(this, entry.alert, notifier.describeSubject(entry.alert), entry.snapshot)
        }
        val baseUrl = lastBaseUrl ?: resolveBaseUrl()
        if (applied.claimed && baseUrl != null) {
            // The picture so far is of the first object the review named, which is not
            // necessarily the one this text is about. Swap in the thumbnail of the object
            // that actually spoke, so the two cannot describe different subjects.
            scope.launch {
                val bitmap = snapshotDownloader
                    .download(baseUrl, "/api/events/${update.eventId}/thumbnail.jpg")
                if (bitmap != null) entry.snapshot = bitmap
                post()
            }
            return
        }
        post()
    }

    /** True while [id] is still in the shade. */
    private fun isNotificationShowing(id: Int): Boolean {
        val manager = getSystemService(android.app.NotificationManager::class.java) ?: return false
        return runCatching { manager.activeNotifications.any { it.id == id } }.getOrDefault(false)
    }

    /** True when the user has left notification enrichments on. */
    private fun enrichmentsWanted(): Boolean = prefs.getBoolean(PREF_ENRICH_NOTIFICATIONS, true)

    /** True if the user has opted at least one camera into motion notifications. */
    private fun motionCamerasConfigured(): Boolean =
        prefs.getStringSet(PREF_MOTION_CAMERAS, emptySet()).orEmpty().isNotEmpty()

    /**
     * Handle a per-camera `<camera>/motion` frame. Motion is Frigate's own pixel-motion
     * detector (requires `detect` enabled server-side); the payload is a bare `ON`/`OFF`
     * string, not a review envelope. Gates, in order: per-camera opt-in, ON-only,
     * external-only mode, camera mute, and a dedicated per-camera cooldown. A snapshot is
     * fetched from the camera's `latest.jpg` for the notification image.
     */
    @Suppress("ReturnCount") // guard-clause style, mirrors AlertFilter.passesGate
    private fun processMotion(topic: String, json: JSONObject) {
        val camera = topic.removeSuffix("/motion")
        if (camera.isEmpty()) return

        val allowed = prefs.getStringSet(PREF_MOTION_CAMERAS, emptySet()).orEmpty()
        if (camera !in allowed) return

        // ON only: OFF is the end of the debounced motion window, not an event to notify.
        if (!json.optString("payload").equals("ON", ignoreCase = true)) return

        // Honour the same "only on external URL" gate as reviews.
        if (prefs.getBoolean("notifications_external_only", false) &&
            networkUtils.isInternal.value == true
        ) {
            return
        }

        val muteStore = CameraMuteStore.getInstance(this)
        if (muteStore.isCameraMuted(camera, muteStore.loadGroupCameras())) return

        val cooldownSec = prefs.getString(PREF_MOTION_COOLDOWN, "60")?.toIntOrNull() ?: 60
        if (!motionCooldown.tryClaim(camera, globalSec = 0, perCameraSec = cooldownSec)) return

        Log.d(TAG, "  -> notifying (motion): camera=$camera")
        prefs.edit().putLong(PREF_LAST_ALERT_MS, System.currentTimeMillis()).apply()

        if (NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            MotionSoundPlayer.play(this)
        }

        val urgent = prefs.getBoolean(PREF_MOTION_URGENT, false)
        val nowSec = System.currentTimeMillis() / 1000L
        val baseUrl = lastBaseUrl
        if (baseUrl != null) {
            // Async snapshot fetch; a failure still posts the text-only notification so a
            // transient image error never eats the alert.
            scope.launch {
                val bitmap = snapshotDownloader.download(baseUrl, "/api/$camera/latest.jpg")
                notifier.notifyMotion(camera, nowSec, bitmap, urgent)
            }
        } else {
            notifier.notifyMotion(camera, nowSec, urgent = urgent)
        }
    }

    /**
     * Fetch and replay reviews that landed while the WS was down (boot, network switch,
     * doze drop) — Frigate's `/ws` is live-only and never replays. Runs on every WS
     * (re)connect but is heavily guarded against spam:
     *   - throttled to once per [CATCHUP_THROTTLE_MS] (reconnect storms don't re-fetch);
     *   - only reviews after the persisted watermark, clamped to [CATCHUP_MAX_LOOKBACK_SEC];
     *   - each review runs through [processReview], so the per-event dedupe drops anything
     *     already notified live or in a prior catch-up;
     *   - at most [CATCHUP_MAX_NOTIFICATIONS] posted (newest), the rest only advance the
     *     watermark and are logged — no flood after a long offline stretch.
     */
    private fun runReviewCatchup() {
        val now = System.currentTimeMillis()
        val prev = lastCatchupMs.get()
        if (now - prev < CATCHUP_THROTTLE_MS) return
        val baseUrl = lastBaseUrl ?: return
        // Atomic throttle: onState(CONNECTED) fires on the OkHttp callback thread, and
        // overlapping sockets (URL-change restart) can land two connects at once. CAS so
        // only one wins the window — avoids a duplicate /api/review fetch (tryClaim would
        // still dedupe the notifications, but this skips the redundant network call).
        if (!lastCatchupMs.compareAndSet(prev, now)) return
        scope.launch {
            try {
                val nowSec = System.currentTimeMillis() / 1000.0
                val storedSec = prefs.getLong(PREF_LAST_SEEN_REVIEW_TS, 0L) / 1000.0
                // First connect ever: anchor the watermark at "now" and skip — we don't
                // replay history the user has presumably already seen elsewhere.
                if (storedSec <= 0.0) {
                    advanceReviewWatermark(nowSec)
                    return@launch
                }
                val sinceSec = maxOf(storedSec, nowSec - CATCHUP_MAX_LOOKBACK_SEC)
                val missed = reviewCatchupFetcher.fetchSince(baseUrl, sinceSec)
                if (missed.isEmpty()) return@launch
                // Advance the watermark across ALL fetched reviews (even capped-out ones)
                // so the next connect doesn't re-fetch them.
                missed.maxOf { it.optDouble("start_time", 0.0) }
                    .takeIf { it > 0.0 }?.let { advanceReviewWatermark(it) }
                val toPost = if (missed.size > CATCHUP_MAX_NOTIFICATIONS) {
                    Log.w(TAG, "Catch-up: ${missed.size} missed reviews; posting newest " +
                        "$CATCHUP_MAX_NOTIFICATIONS, dropping ${missed.size - CATCHUP_MAX_NOTIFICATIONS}")
                    missed.takeLast(CATCHUP_MAX_NOTIFICATIONS)
                } else {
                    missed
                }
                var posted = 0
                for (review in toPost) {
                    val envelope = JSONObject()
                        .put("topic", "reviews")
                        .put("payload", JSONObject().put("type", "end").put("after", review))
                    if (processReview("reviews", envelope, fromCatchup = true)) posted++
                }
                if (posted > 0) Log.d(TAG, "Catch-up: posted $posted missed review(s)")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // never swallow cancellation (service teardown)
            } catch (e: Exception) {
                Log.e(TAG, "Catch-up failed: ${e.message}")
            }
        }
    }

    /** Bump the persisted "last seen review" watermark forward (epoch millis). */
    @Synchronized
    private fun advanceReviewWatermark(startTimeSec: Double) {
        // Rounded up, not truncated. Frigate's start_time carries microseconds, so a
        // watermark cut to the millisecond lands just *before* the review it was taken
        // from, and /api/review?after=<watermark> then returns that same review on every
        // single reconnect until it ages out of the six hour lookback.
        val ms = kotlin.math.ceil(startTimeSec * 1000).toLong()
        if (ms <= prefs.getLong(PREF_LAST_SEEN_REVIEW_TS, 0L)) return
        prefs.edit().putLong(PREF_LAST_SEEN_REVIEW_TS, ms).apply()
    }

    private inner class WsListener : FrigateWsClient.Listener {
        override fun onMessage(topic: String, json: JSONObject) {
            // Keep the CPU up just long enough to finish handling this frame (the packet
            // that woke us) before it can suspend again.
            acquireBrief()
            // Reviews-only by design. The `events` stream is per-tracker raw lifecycle
            // (every motion update, including false positives that Frigate later
            // reclassifies); Frigate's own UI never surfaces those as notifications.
            // Reviews are Frigate's curated, severity-tagged notification feed —
            // server-side filtered by zones, labels, score, and false-positive logic.
            // Targets Frigate >= 0.13 where reviews exist.
            if (topic.endsWith("/motion")) {
                processMotion(topic, json)
                return
            }
            if (topic == TOPIC_TRACKED_OBJECT_UPDATE) {
                processEnrichment(json)
                return
            }
            if (topic != "reviews" && topic != "review") return
            Log.d(TAG, "Candidate topic=$topic raw=${json.toString().take(400)}")
            processReview(topic, json, fromCatchup = false)
        }

        override fun onState(state: FrigateWsClient.State) {
            Log.d(TAG, "WS state: $state")
            wsState = state
            val text = when (state) {
                FrigateWsClient.State.CONNECTED -> "Listening for Frigate alerts"
                FrigateWsClient.State.CONNECTING -> "Connecting..."
                FrigateWsClient.State.RECONNECTING -> "Reconnecting..."
                FrigateWsClient.State.DISCONNECTED -> "Disconnected — retrying"
                FrigateWsClient.State.AUTH_REQUIRED ->
                    "Sign-in needed — update credentials in Settings"
                FrigateWsClient.State.CLOUDFLARE_SIGN_IN_REQUIRED ->
                    "Cloudflare Access sign-in needed. Open Phylax to sign in"
                FrigateWsClient.State.NOT_FRIGATE_API ->
                    HaIngress.unreachableApiHint(this@FrigateAlertService, lastBaseUrl)
                        ?: "Server URL does not reach the Frigate API. Check Settings"
            }
            updateStatusNotification(text)
            when (state) {
                FrigateWsClient.State.CONNECTED -> {
                    ServiceLifecycleLog.recordWsConnected(this@FrigateAlertService)
                    // Replay anything missed while the socket was down (boot, network
                    // switch, doze). Throttled + deduped internally — safe to call on
                    // every connect.
                    runReviewCatchup()
                }
                FrigateWsClient.State.DISCONNECTED -> ServiceLifecycleLog.recordWsDisconnected(this@FrigateAlertService)
                FrigateWsClient.State.AUTH_REQUIRED,
                FrigateWsClient.State.CLOUDFLARE_SIGN_IN_REQUIRED,
                FrigateWsClient.State.NOT_FRIGATE_API,
                -> ServiceLifecycleLog.recordWsDisconnected(this@FrigateAlertService)
                else -> Unit
            }
        }
    }

    companion object {
        private const val TAG = "FrigateAlertService"
        private const val STATUS_NOTIFICATION_ID = 9_001
        /**
         * Debug-only intent action that posts a synthetic alert/detection through the
         * real [FrigateNotifier]. Honoured only when [BuildConfig.DEBUG] is true.
         * Trigger via:
         *   adb shell am startservice \
         *     -n com.asksakis.freegate/.notifications.FrigateAlertService \
         *     -a com.asksakis.freegate.action.DEBUG_NOTIFY \
         *     --es severity alert        # alert, detection, motion, motion-urgent
         *     --es camera front_door     # optional; motion ids are per camera
         *
         * The same action injects a synthetic tracked-object update instead, which updates
         * the notification the debug alert posted:
         *     --es enrich description    # description, face, lpr, classification
         *     --es value "some text"     # optional; a sensible default is used
         *     --es object 2              # optional; speaks as a second tracked object,
         *                                # which the notification should ignore
         */
        const val ACTION_DEBUG_NOTIFY = "com.asksakis.freegate.action.DEBUG_NOTIFY"
        const val EXTRA_DEBUG_SEVERITY = "severity"
        const val EXTRA_DEBUG_CAMERA = "camera"
        const val EXTRA_DEBUG_ENRICH = "enrich"
        const val EXTRA_DEBUG_VALUE = "value"

        const val EXTRA_DEBUG_OBJECT = "object"

        /** Tracked object ids the debug alert registers, so a debug enrichment can find them. */
        private const val DEBUG_OBJECT_ID = "debug-object"
        private const val DEBUG_OBJECT_ID_2 = "debug-object-2"
        const val PREF_LAST_ALERT_MS = "last_alert_received_ms"
        /**
         * Wall-clock millis of the most recent config change (enable, severities,
         * cameras, zones). Used by [AlertFilter] to drop trackers that started
         * before this point — those would notify retroactively otherwise.
         */
        const val PREF_LISTENING_SINCE_MS = "notify_listening_since_ms"
        // Min interval between network-kick-driven WS restarts. Suppresses reconnect
        // storms when multiple transports flip up together (WiFi + cellular).
        private const val RECONNECT_KICK_THROTTLE_MS = 3_000L
        // How long after registering the network callback its onAvailable calls are
        // treated as the replay of already-connected networks rather than a transition.
        private const val REGISTRATION_SETTLE_MS = 2_000L

        /** How long the phone must be without a network before the socket is paused. */
        private const val OFFLINE_SETTLE_MS = 3_000L

        /** Epoch millis of the newest review we've seen — the reconnect catch-up watermark. */
        const val PREF_LAST_SEEN_REVIEW_TS = "notify_last_seen_review_ts"
        // How long the bounded wake lock is held around message processing / reconnect,
        // long enough to finish a snapshot fetch + notification post before CPU suspend.
        private const val WAKE_BRIEF_MS = 20_000L
        // Per-camera motion notifications: opt-in camera set + per-camera cooldown (sec).
        const val PREF_MOTION_CAMERAS = "motion_notify_cameras"

        /**
         * Frigate's topic for anything it learns about an object it has already reported:
         * a recognised face, a licence plate, or a generated description. Published
         * unprefixed on `/ws`, like every other topic on that socket.
         */
        const val TOPIC_TRACKED_OBJECT_UPDATE = "tracked_object_update"

        /** Whether a late recognition or description may update a posted notification. */
        const val PREF_ENRICH_NOTIFICATIONS = "notify_enrich_updates"
        const val PREF_MOTION_COOLDOWN = "motion_notify_cooldown"
        const val PREF_MOTION_URGENT = "motion_notify_urgent"
        // Reconnect catch-up guards (see runReviewCatchup). Throttle stops reconnect
        // storms from re-fetching; the notification cap prevents a flood after a long
        // offline stretch; the lookback bounds how far back a stale watermark reaches.
        private const val CATCHUP_THROTTLE_MS = 30_000L
        private const val CATCHUP_MAX_NOTIFICATIONS = 5
        private const val CATCHUP_MAX_LOOKBACK_SEC = 6 * 60 * 60.0 // 6 hours

        /**
         * Start or stop the service based on the current `notifications_enabled` setting.
         * Safe to call at any time (app launch, preference toggle, settings resume).
         *
         * Pass `forceRestart = true` when the active server profile has changed:
         * a plain re-start lets [onStartCommand]'s `lastBaseUrl == baseUrl`
         * guard short-circuit and skip the WebSocket reconnect even though the
         * credentials / mTLS / WS endpoint may have just changed underneath us.
         */
        fun updateForContext(context: Context, forceRestart: Boolean = false) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val enabled = prefs.getBoolean("notifications_enabled", false)
            val intent = Intent(context, FrigateAlertService::class.java)
            if (enabled) {
                if (forceRestart) {
                    // Tear down so onCreate runs again on the new profile's state.
                    context.stopService(intent)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // Android 12 and later refuse a foreground service started from the
                    // background unless the app is exempt at that moment, and the refusal
                    // arrives as an exception. Four background entry points reach this line
                    // (the revive alarm, boot, the watchdog worker, the status-notification
                    // receiver) and an uncaught refusal takes the whole process down from
                    // inside a broadcast receiver. It also skipped the re-arm below, so a
                    // single refusal ended the five-minute revive chain until something
                    // else rescheduled it. A refused start is survivable on its own: the
                    // watchdog, the next alarm and the next app launch all try again.
                    runCatching { context.startForegroundService(intent) }
                        .onFailure { Log.w(TAG, "Foreground start refused: ${it.message}") }
                } else {
                    context.startService(intent)
                }
                // Two-layer revive: WorkManager (15min, survives reboots and app updates)
                // + AlarmManager (5min, bypasses Doze, faster recovery from OEM kills).
                AlertServiceWatchdogWorker.schedule(context)
                ServiceReviveReceiver.scheduleNext(context)
            } else {
                context.stopService(intent)
                AlertServiceWatchdogWorker.cancel(context)
                ServiceReviveReceiver.cancel(context)
            }
        }

        /**
         * Reset the start-time cutoff so any tracker that began before *now* gets
         * dropped. Call when the user enables notifications, changes filters, or
         * adds a zone — those are the points where the user's intent shifts and
         * older tracker updates are no longer relevant.
         */
        fun markListeningSince(context: Context) {
            PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putLong(PREF_LISTENING_SINCE_MS, System.currentTimeMillis())
                .apply()
        }
    }
}

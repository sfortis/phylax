package com.asksakis.freegate.ui.home

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.preference.PreferenceManager
import androidx.navigation.fragment.findNavController
import com.asksakis.freegate.MainActivity
import com.asksakis.freegate.R
import com.asksakis.freegate.databinding.FragmentHomeBinding
import com.asksakis.freegate.download.DownloadHandler
import com.asksakis.freegate.ha.HaTokenCapture
import com.asksakis.freegate.ha.HaWebViewSupport
import com.asksakis.freegate.utils.ClientCertManager
import com.asksakis.freegate.utils.NetworkUtils
import com.asksakis.freegate.utils.UrlUtils
import com.asksakis.freegate.webview.WebViewConfigurator

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    
    private lateinit var homeViewModel: HomeViewModel
    private lateinit var networkUtils: NetworkUtils
    private lateinit var fileChooserLauncher: ActivityResultLauncher<Intent>

    /** Lazy RECORD_AUDIO request, fired the first time the page asks for the mic. */
    private lateinit var micPermissionLauncher: ActivityResultLauncher<String>

    /**
     * The reliability walkthrough that follows the one-time "enable alerts" offer. Do Not
     * Disturb access is left out here: alerts arrive without it, and the first run is not
     * the moment to ask for a permission the user has no reason for yet. The dedicated row
     * in Settings, Notifications offers it.
     */
    private val notificationOnboarding by lazy {
        com.asksakis.freegate.ui.NotificationOnboarding(this, includeDnd = false)
    }

    /** POST_NOTIFICATIONS request for the one-time post-setup "enable alerts" offer. */
    private lateinit var notifPermissionLauncher: ActivityResultLauncher<String>

    /**
     * The WebView audio-capture request we deferred while asking the user for
     * RECORD_AUDIO. Granted or denied once [micPermissionLauncher] returns.
     */
    private var pendingAudioRequest: PermissionRequest? = null

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var currentLoadedUrl: String? = null
    /**
     * Last-seen active server profile id at `onResume`. Tracked so a swap that
     * happens while the user is deep in Settings is detected the moment they
     * back-gesture home — the URL observer alone is not enough because two
     * profiles can share a host (different creds / paths) and the URL string
     * compare would skip the reload.
     */
    private var lastSeenActiveProfileId: String? = null

    /**
     * Set when a profile swap has triggered a fresh load. The WebViewClient's
     * `onPageFinished` will then call `clearHistory()` so the user can't back-
     * navigate into the previous server's pages.
     */
    private var clearHistoryAfterNextLoad: Boolean = false

    /**
     * In-flight pre-login coroutine. Cancelled before launching a new one on a
     * profile swap so a slow login against the outgoing server can't land its
     * `loadUrl(target)` after the new server's page has already rendered.
     */
    private var primeJob: kotlinx.coroutines.Job? = null
    /**
     * Consecutive SSL handshake failures on the main frame. We don't want to clear the
     * saved client cert on a single transient failure (server config hiccup, expired
     * server cert) because that forces the user to re-pick their cert on every flake.
     */
    private var consecutiveSslHandshakeFailures = 0
    private var urlLoadInProgress = false
    
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    /**
     * Camera aspect (width to height) captured from a PiP request that arrived before
     * the fullscreen overlay was ready. Entering Android PiP must wait for the video-only
     * decor overlay to attach (onShowCustomView), so whichever of {the JS bridge call,
     * onShowCustomView} lands second consumes this and triggers PiP. See [requestCameraPip].
     */
    private var pendingPipAspect: Pair<Int, Int>? = null

    /**
     * Window display-cutout mode saved when entering fullscreen, restored on exit.
     * During fullscreen we use SHORT_EDGES and pad the fullscreen view by the live
     * displayCutout insets, so the video and Frigate's own controls stay clear of the
     * punch-hole/notch. Outside fullscreen we keep the window's original mode.
     */
    private var savedCutoutMode: Int? = null

    private lateinit var clientCertManager: ClientCertManager
    private lateinit var downloadHandler: DownloadHandler

    /** True once primeFrigateSessionAsync has completed the cold-start login+load path. */
    @Volatile
    private var preLoginDone = false

    /**
     * Set when onReceivedError surfaced a main-frame error and the error overlay
     * is currently shown. WebView fires onPageFinished with the *original* URL
     * (not chrome-error://...) right after the error page renders, so the
     * url-filter in onPageFinished doesn't catch it and would otherwise immediately
     * hide the error overlay. This flag holds the overlay up until the next
     * explicit load begins (onPageStarted clears it).
     */
    private var mainFrameInErrorState = false

    /**
     * Host we expect onPageFinished to report once the in-flight profile swap
     * lands. Used as a precondition for clearing the WebView back-stack: a bare
     * `clearHistoryAfterNextLoad = true` would trip on any onPageFinished that
     * arrives first (e.g. a still-loading page from the outgoing server, or a
     * sub-resource finish that fires before the new server's main page), which
     * leaves the new server's entry behind the old one — back gesture then
     * walks the user back into the outgoing profile. Null = no swap pending.
     */
    private var expectedHostAfterSwap: String? = null

    /**
     * True until the cold-start login has either finished (and issued the initial
     * loadUrl itself) or failed / been skipped. While this is true the URL observer
     * suppresses its own initial loadUrl so the WebView doesn't perform a first,
     * unauthenticated load that the server immediately redirects to the login page.
     */
    @Volatile
    private var suppressInitialLoad = false

    private val downloadCallbacks = object : DownloadHandler.Callbacks {
        override fun onDownloadStarted(fileName: String) {
            _binding ?: return
            Toast.makeText(context, "Downloading $fileName...", Toast.LENGTH_SHORT).show()
        }

        override fun onDownloadCompleted(fileName: String, file: java.io.File) {
            val root = _binding?.root ?: return
            com.google.android.material.snackbar.Snackbar
                .make(root, "Downloaded: $fileName", com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                .setAction("Open") {
                    context?.let { DownloadHandler.openFile(it, file) }
                }
                .show()
        }

        override fun onDownloadFailed(fileName: String, error: String) {
            Toast.makeText(context, "Download failed: $error", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val TAG = "HomeFragment"

        /** Cadence of the foreground signal-bar latency probe (see [signalProbeRunnable]). */
        private const val SIGNAL_PROBE_INTERVAL_MS = 5_000L

        private val DISABLE_ZOOM_JS = """
            (function() {
                var v = document.querySelector('meta[name=viewport]');
                if (!v) { v = document.createElement('meta'); v.name = 'viewport'; document.head.appendChild(v); }
                v.content = 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no';
            })();
        """.trimIndent()

        /**
         * Grace period after a PiP request before we give up waiting for the HTML5
         * fullscreen overlay to attach and fall back to whole-window PiP. See
         * [requestCameraPip].
         */
        private const val PIP_FULLSCREEN_GRACE_MS = 700L

        /**
         * Make Frigate's PiP button work inside the WebView. Android WebView has no HTML
         * Picture-in-Picture API, so `video.requestPictureInPicture()` rejects silently
         * and the button does nothing. We override it to instead chain the playing video
         * into HTML5 fullscreen (which our onShowCustomView puts on the window decor, i.e.
         * video only) and signal the Android side to enter system PiP. We also spoof
         * `document.pictureInPictureElement` + the enter/leave events so Frigate's own
         * button toggle state stays in sync. Re-injected per page load, guarded so it
         * patches each document only once.
         */
        private val PIP_INTERCEPT_JS = """
            (function() {
                if (window.__phylaxPipPatched) return;
                window.__phylaxPipPatched = true;
                try {
                    Object.defineProperty(document, 'pictureInPictureEnabled', {
                        configurable: true, get: function() { return true; }
                    });
                } catch (e) {}
                var proto = window.HTMLVideoElement && HTMLVideoElement.prototype;
                if (!proto) return;
                proto.requestPictureInPicture = function() {
                    var video = this;
                    var w = video.videoWidth || 16;
                    var h = video.videoHeight || 9;
                    try {
                        var reqFs = video.requestFullscreen || video.webkitRequestFullscreen;
                        if (reqFs) reqFs.call(video);
                    } catch (e) {}
                    try {
                        if (window.AndroidPip && AndroidPip.enter) AndroidPip.enter(w, h);
                    } catch (e) {}
                    try {
                        Object.defineProperty(document, 'pictureInPictureElement', {
                            configurable: true, get: function() { return video; }
                        });
                        video.dispatchEvent(new Event('enterpictureinpicture'));
                    } catch (e) {}
                    return Promise.resolve();
                };
            })();
        """.trimIndent()

        /**
         * Undo the [PIP_INTERCEPT_JS] spoof when Android leaves PiP, so Frigate's button
         * flips back to the inactive state. Evaluated from [onExitPictureInPicture].
         */
        private val PIP_EXIT_JS = """
            (function() {
                try {
                    var el = document.pictureInPictureElement;
                    Object.defineProperty(document, 'pictureInPictureElement', {
                        configurable: true, get: function() { return null; }
                    });
                    if (el) el.dispatchEvent(new Event('leavepictureinpicture'));
                } catch (e) {}
            })();
        """.trimIndent()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        homeViewModel = ViewModelProvider(this)[HomeViewModel::class.java]
        networkUtils = NetworkUtils.getInstance(requireContext())
        clientCertManager = ClientCertManager.getInstance(requireContext())
        downloadHandler = DownloadHandler(
            context = requireContext().applicationContext,
            // Process-scoped on purpose: a large export must survive this screen.
            // See DownloadScope.
            scope = com.asksakis.freegate.download.DownloadScope.io,
            clientCertManager = clientCertManager,
            callbacks = downloadCallbacks
        )

        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        val root: View = binding.root

        // Seed lastSeenActiveProfileId from the current store value. Without
        // this, the first onResume runs with previous=null and the early-return
        // path in reloadIfActiveServerChanged() swallows the very first swap
        // detection — the user would back-gesture home from Servers, the
        // WebView would still be holding the outgoing profile's about:blank /
        // empty state, and they'd just see a blank screen until the next swap.
        val profileStore = com.asksakis.freegate.auth.ServerProfileStore.getInstance(requireContext())
        lastSeenActiveProfileId = profileStore.getActiveId()

        // First frame: if no server is configured yet, show the setup empty state
        // (this is the first-run signpost). Otherwise show the Connecting overlay so
        // the user never sees the raw empty WebView while we resolve the URL, run
        // network validation, log in, and render the first page. onPageFinished
        // hides the overlay once a real page (not about:blank / chrome-error) lands.
        if (profileStore.hasUsableServer()) {
            showConnectingOverlay(profileStore.getActive()?.name)
        } else {
            showSetupEmptyState()
        }

        setupWebView()
        setupFileChooserLauncher()
        setupBackButtonHandler()

        // Decide up front: if we have credentials, suppress the URL observer's initial
        // load. primeFrigateSessionAsync will perform the single authenticated load
        // itself, so we skip the "load without cookie → 302 to /login → login form flash
        // → reload with cookie" dance that was making cold start slow.
        val credentials = com.asksakis.freegate.auth.CredentialsStore.getInstance(requireContext())
        suppressInitialLoad = credentials.hasCredentials()

        setupUrlObserver()

        primeFrigateSessionAsync()

        return root
    }

    private fun primeFrigateSessionAsync() {
        if (!suppressInitialLoad) return  // no credentials — observer will handle it
        val authManager = com.asksakis.freegate.auth.FrigateAuthManager.getInstance(requireContext())
        // Cancel an in-flight prime from the previous profile — otherwise its
        // delayed `loadUrl(target)` would land on the WebView after the new
        // profile's page is already showing, snapping the user back to the
        // outgoing server.
        primeJob?.cancel()

        primeJob = viewLifecycleOwner.lifecycleScope.launch {
            val baseUrl = resolveBaseUrlForLogin()
            if (baseUrl == null) {
                suppressInitialLoad = false
                hideConnectingOverlay()
                triggerDeferredInitialLoad()
                return@launch
            }
            val ok = authManager.ensureLoggedIn(baseUrl)
            if (!ok) {
                Log.w(TAG, "Pre-login failed; loading the current address instead")
                suppressInitialLoad = false
                triggerDeferredInitialLoad()
                return@launch
            }
            val web = _binding?.webView
            if (web == null) {
                suppressInitialLoad = false
                hideConnectingOverlay()
                return@launch
            }

            // If a notification tap has staged a deep-link, load that URL instead of the
            // base — otherwise the base load would overwrite the deep-link target.
            val target = resolveDeepLinkTarget(baseUrl, takeDeepLink())
            Log.d(TAG, "Pre-login succeeded, loading $target with session cookie")
            web.loadUrl(target)
            currentLoadedUrl = target
            preLoginDone = true
            suppressInitialLoad = false
            reloadOnValidationSuccess = false
            // overlay stays up until onPageFinished sees the real page; that's
            // intentionally a few hundred ms more than "login ok", so users see
            // the spinner until the UI is actually painted.
        }
    }

    /**
     * Show the centered "Connecting" card over the WebView. Used both at cold
     * start (so the user never stares at the empty WebView while we resolve
     * the URL and prime the session) and after a profile swap (to mask the
     * about:blank flash between the outgoing server's teardown and the new
     * server's first paint).
     */
    private fun showConnectingOverlay(profileName: String?) {
        val binding = _binding ?: return
        binding.connectingSpinner.visibility = View.VISIBLE
        binding.connectingErrorIcon.visibility = View.GONE
        binding.connectingRetry.visibility = View.GONE
        binding.connectingTitle.text = getString(R.string.connecting_title)
        binding.connectingSubtitle.text = profileName ?: ""
        binding.connectingSubtitle.visibility =
            if (profileName.isNullOrBlank()) View.GONE else View.VISIBLE
        binding.connectingOverlay.visibility = View.VISIBLE
    }

    /**
     * Replace the connecting spinner with an error state. Used when the
     * WebView surfaces a main-frame load error (server down, DNS failure,
     * SSL handshake failure) so the user sees a styled "Can't reach server"
     * card instead of the system's default "Webpage not available" page.
     *
     * [detail] is rendered as the subtitle (e.g. "Network unreachable").
     * [onRetry], when non-null, surfaces a Retry button under the card.
     */
    private fun showConnectingError(detail: String?, onRetry: (() -> Unit)?) {
        val binding = _binding ?: run {
            Log.w(TAG, "showConnectingError skipped — _binding is null")
            return
        }
        Log.d(TAG, "showConnectingError detail=$detail")
        binding.connectingSpinner.visibility = View.GONE
        binding.connectingErrorIcon.visibility = View.VISIBLE
        binding.connectingTitle.text = getString(R.string.connecting_error_title)
        binding.connectingSubtitle.text = detail.orEmpty()
        binding.connectingSubtitle.visibility =
            if (detail.isNullOrBlank()) View.GONE else View.VISIBLE
        if (onRetry != null) {
            binding.connectingRetry.visibility = View.VISIBLE
            binding.connectingRetry.setOnClickListener { onRetry() }
        } else {
            binding.connectingRetry.visibility = View.GONE
            binding.connectingRetry.setOnClickListener(null)
        }
        binding.connectingOverlay.visibility = View.VISIBLE
        // Force the overlay to the top of the z-order. ConstraintLayout's
        // by-declaration stacking should already put it on top, but a separate
        // elevation makes it survive view-tree reorders that have caused the
        // overlay to render behind the WebView's Chromium error page in the
        // wild.
        binding.connectingOverlay.bringToFront()
    }

    private fun hideConnectingOverlay() {
        _binding?.connectingOverlay?.visibility = View.GONE
    }

    /**
     * Show the first-run setup empty state over everything. Also drops the connecting
     * overlay so we never stack a spinner behind the setup card. Buttons are wired
     * here (idempotent): "Add server" opens the setup screen, "Setup help" opens the
     * project docs in the browser.
     */
    private fun showSetupEmptyState() {
        val binding = _binding ?: return
        hideConnectingOverlay()
        binding.setupAddServer.setOnClickListener {
            findNavController().navigate(R.id.action_home_to_setup)
        }
        binding.setupDocs.setOnClickListener {
            runCatching {
                startActivity(
                    android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse(getString(R.string.setup_docs_url)),
                    ),
                )
            }.onFailure { Log.w(TAG, "No browser to open setup docs: ${it.message}") }
        }
        binding.setupEmptyState.visibility = View.VISIBLE
        binding.setupEmptyState.bringToFront()
    }

    private fun hideSetupEmptyState() {
        _binding?.setupEmptyState?.visibility = View.GONE
    }

    /**
     * One-time, opt-in notification offer shown after the first successful connection
     * to a just-added server (armed by [SetupFragment]). Consumed exactly once and
     * only when notifications are still off, so it never nags existing users or repeats.
     */
    private fun maybeOfferNotifications() {
        if (!isAdded) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        if (!prefs.getBoolean(com.asksakis.freegate.ui.setup.SetupFragment.PREF_PENDING_NOTIF_OFFER, false)) return
        // Consume the flag up front so a second SUCCESS (revalidation) can't re-show it.
        prefs.edit().remove(com.asksakis.freegate.ui.setup.SetupFragment.PREF_PENDING_NOTIF_OFFER).apply()
        if (prefs.getBoolean("notifications_enabled", false)) return

        com.asksakis.freegate.ui.FreegateDialogs.builder(requireContext())
            .setTitle("Enable notifications?")
            .setMessage(
                "Get a notification when this server reports an Alert (higher-confidence " +
                    "events like a person or car). You can fine-tune Alerts vs Detections, " +
                    "cameras and zones later in Settings > Notifications."
            )
            .setPositiveButton("Enable") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        requireContext(), Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    // Ask for the permission first; enableAlertNotifications runs on grant.
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    enableAlertNotifications()
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    /**
     * Turn on Alert notifications and bring the listener service up. Alerts default on
     * and Detections stay off (the user opts into the noisier stream in Settings).
     * The battery-optimisation exemption is offered right after, because the listener
     * does not survive without it. Do Not Disturb access is left to the Settings screen,
     * so enabling from here stays a short sequence.
     */
    private fun enableAlertNotifications() {
        if (!isAdded) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        prefs.edit()
            .putBoolean("notifications_enabled", true)
            .putBoolean("notify_alerts", true)
            .apply()
        com.asksakis.freegate.notifications.FrigateAlertService.markListeningSince(requireContext())
        com.asksakis.freegate.notifications.FrigateAlertService
            .updateForContext(requireContext(), forceRestart = true)
        Toast.makeText(context, "Alert notifications enabled", Toast.LENGTH_SHORT).show()
        notificationOnboarding.start()
    }

    /**
     * Map WebViewClient error codes to a short user-facing sentence. The raw
     * Chromium codes ("net::ERR_CONNECTION_REFUSED") are useless to a typical
     * user and visually noisy, so we collapse them to a handful of phrases.
     */
    private fun friendlyErrorMessage(errorCode: Int): String = getString(
        when (errorCode) {
            WebViewClient.ERROR_CONNECT -> R.string.connecting_error_refused
            WebViewClient.ERROR_HOST_LOOKUP -> R.string.connecting_error_dns
            WebViewClient.ERROR_TIMEOUT -> R.string.connecting_error_timeout
            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> R.string.connecting_error_ssl
            WebViewClient.ERROR_PROXY_AUTHENTICATION,
            WebViewClient.ERROR_AUTHENTICATION -> R.string.connecting_error_generic
            else -> R.string.connecting_error_generic
        }
    )

    /**
     * Convert a staged deep-link target into the Frigate UI path that actually opens the
     * right item. Alerts land on the review timeline; detections land on Explore with the
     * event pre-selected — the schema Frigate 0.14+ uses for single-event deep links.
     */
    private fun resolveDeepLinkTarget(
        baseUrl: String,
        pending: com.asksakis.freegate.notifications.DeepLinkRouter.Target?,
    ): String = when (pending) {
        is com.asksakis.freegate.notifications.DeepLinkRouter.Target.Review ->
            "$baseUrl/review?id=${Uri.encode(pending.reviewId)}"
        is com.asksakis.freegate.notifications.DeepLinkRouter.Target.Event ->
            "$baseUrl/explore?event_id=${Uri.encode(pending.eventId)}"
        is com.asksakis.freegate.notifications.DeepLinkRouter.Target.MotionRecording ->
            "$baseUrl/review?timestamp=${Uri.encode(pending.camera)}_${pending.timestampSec}"
        is com.asksakis.freegate.notifications.DeepLinkRouter.Target.Camera ->
            "${viewUrl(baseUrl)}#${Uri.encode(pending.camera)}"
        null -> viewUrl(baseUrl)
    }

    /**
     * The address to hand the web view for a plain server URL.
     *
     * A Frigate published under a base path, through `FRIGATE_BASE_PATH`, has to be opened
     * with the trailing slash. Loaded from `https://host/frigate`, the browser resolves the
     * page's relative asset links against `https://host/` and the interface never appears,
     * while the API and the WebSocket keep working because those are built by appending to
     * the trimmed URL (issue #31). The app strips trailing slashes everywhere, so a user
     * cannot supply one themselves.
     *
     * A URL that already carries a query or a fragment is a page address rather than a
     * server address, and is left exactly as it is.
     */
    private fun viewUrl(url: String): String {
        val cut = url.indexOfFirst { it == '?' || it == '#' }
        val path = if (cut < 0) url else url.substring(0, cut)
        val rest = if (cut < 0) "" else url.substring(cut)
        return if (path.endsWith("/")) url else "$path/$rest"
    }

    /**
     * The notification link the next page load must open: a new tap, or the last one when it
     * was followed moments ago and the page now loads again, for example from another address.
     */
    private fun takeDeepLink(): com.asksakis.freegate.notifications.DeepLinkRouter.Target? {
        com.asksakis.freegate.notifications.DeepLinkRouter.consumePending()
            ?.let { followedDeepLink.follow(it, activeProfileId()) }
        return followedDeepLink.recent(activeProfileId())
    }

    /** Nudge the URL observer so a staged URL actually loads after we unblock it. */
    private fun triggerDeferredInitialLoad() {
        val url = networkUtils.currentUrl.value ?: return
        Log.d(TAG, "Fallback initial load: $url")
        loadUrlWithConnectivityCheck(viewUrl(url))
    }

    private fun resolveBaseUrlForLogin(): String? = networkUtils.bestKnownBaseUrl()
    
    private var lastRequestedUrl: String? = null
    private var networkValidationInProgress = false
    /** Latest endpoint the observer emitted while a load was already in flight. */
    private var pendingEndpoint: NetworkUtils.ResolvedEndpoint? = null
    /** Most recently dispatched endpoint — drives readiness checks consistently. */
    private var currentEndpoint: NetworkUtils.ResolvedEndpoint? = null
    /** The endpoint (url + mode) currently rendered in the WebView. */
    private var currentLoadedEndpoint: NetworkUtils.ResolvedEndpoint? = null
    /** Copies Home Assistant tokens out of the WebView when the server is an HA panel URL. */
    private val haTokenCapture = HaTokenCapture(onNewSignIn = { openThroughHaIngress() })
    /**
     * Queue a WebView reload to run when the server validation next reports SUCCESS —
     * avoids heuristic delays after network transitions.
     */
    private var reloadOnValidationSuccess = false
    private val followedDeepLink = FollowedDeepLink()

    private fun setupUrlObserver() {
        // Observe URL changes from NetworkUtils via HomeViewModel.
        // Observe the atomic endpoint (URL + isInternal) so the readiness rule never
        // sees an out-of-order pair. NetworkUtils is the single source of truth for URL
        // policy + debounce; this fragment just loads whatever comes out.
        homeViewModel.endpoint.observe(viewLifecycleOwner) { resolved ->
            val url = resolved.url
            currentEndpoint = resolved
            Log.d(TAG, "Endpoint updated: $url internal=${resolved.isInternal}")

            if (urlLoadInProgress) {
                pendingEndpoint = resolved
                Log.d(TAG, "Load in progress — queued pending endpoint: $resolved")
                return@observe
            }

            // Meaningful = URL differs, OR URL same but mode flipped (same hostname used
            // for both internal and external — page needs a reload for fresh cookies).
            val urlChanged = url != currentLoadedUrl
            val modeChanged = currentLoadedEndpoint != null &&
                currentLoadedEndpoint?.url == url &&
                currentLoadedEndpoint?.isInternal != resolved.isInternal

            if (!urlChanged && !modeChanged) {
                Log.d(TAG, "Endpoint unchanged, skipping: $resolved")
                return@observe
            }

            // Detect a profile-driven host change here (in addition to
            // reloadIfActiveServerChanged's lastSeen check, which can miss the
            // first swap if the fragment is recreated while the user is in
            // Settings). When the host actually changes, mask the transition
            // with the Connecting overlay and arm a history wipe so the back
            // gesture can't walk into the outgoing profile's pages.
            val previousHost = currentLoadedUrl
                ?.let { runCatching { android.net.Uri.parse(it).host }.getOrNull() }
            val newHost = runCatching { android.net.Uri.parse(url).host }.getOrNull()
            val hostChanged = previousHost != null && newHost != null && previousHost != newHost
            if (hostChanged && !url.isNullOrBlank()) {
                Log.d(TAG, "Host change observed ($previousHost -> $newHost); priming overlay + back-stack reset")
                showConnectingOverlay(
                    com.asksakis.freegate.auth.ServerProfileStore
                        .getInstance(requireContext())
                        .getActive()?.name
                )
                expectedHostAfterSwap = newHost
                mainFrameInErrorState = false
            }

            lastRequestedUrl = url

            if (currentLoadedUrl == null && suppressInitialLoad) {
                Log.d(TAG, "Initial load deferred until pre-login finishes: $url")
                return@observe
            }

            if (modeChanged && !urlChanged) {
                // Same URL, different mode: wait for NetworkUtils' next HEAD probe to
                // succeed before reloading — that's the authoritative "server is
                // actually reachable via the new path" signal. No arbitrary delay.
                Log.d(TAG, "Mode switch queued; awaiting VALIDATION_SUCCESS for $url")
                reloadOnValidationSuccess = true
                return@observe
            }

            val currentBase = currentLoadedUrl?.split("#")?.getOrNull(0)
            val newBase = url.split("#")[0]

            if (currentBase != null && currentBase == newBase && currentLoadedUrl != url) {
                // Only the fragment changed — no reload.
                Log.d(TAG, "Fragment-only change, navigating: $url")
                binding.webView.loadUrl(viewUrl(url))
                currentLoadedEndpoint = resolved
                return@observe
            }

            loadUrlWithConnectivityCheck(viewUrl(url))
        }

        // Mode switches (same URL, different isInternal) are detected by the endpoint
        // observer above — it arms `reloadOnValidationSuccess` and the validation
        // status observer below performs the actual reload once the server responds.

        // Also observe the URL validation status
        networkUtils.urlValidationStatus.observe(viewLifecycleOwner) { result ->
            when (result.status) {
                NetworkUtils.ValidationStatus.UNCONFIGURED -> {
                    // No server configured (fresh install or last server deleted).
                    // This is not a failure: show the setup empty state and stop.
                    Log.d(TAG, "URL validation reports unconfigured - showing setup empty state")
                    networkValidationInProgress = false
                    showSetupEmptyState()
                }
                NetworkUtils.ValidationStatus.IN_PROGRESS -> {
                    Log.d(TAG, "URL validation in progress: ${result.url}")
                    networkValidationInProgress = true
                    hideSetupEmptyState()
                }
                NetworkUtils.ValidationStatus.SUCCESS -> {
                    Log.d(TAG, "URL validation succeeded: ${result.url} - ${result.message}")
                    networkValidationInProgress = false
                    hideSetupEmptyState()

                    // If an endpoint-mode switch queued a reload, the server is now
                    // provably reachable via the new path — trigger the WebView reload
                    // authoritatively instead of relying on any timing heuristic.
                    val target = currentEndpoint?.url ?: result.url
                    val canReload = !urlLoadInProgress && !suppressInitialLoad
                    if (reloadOnValidationSuccess && canReload && !target.isNullOrEmpty()) {
                        reloadOnValidationSuccess = false
                        Log.d(TAG, "Validation SUCCESS — triggering queued reload: $target")
                        loadUrlWithConnectivityCheck(viewUrl(target))
                    }
                    // First successful connect right after adding a server: offer alerts.
                    maybeOfferNotifications()
                }
                NetworkUtils.ValidationStatus.FAILED, NetworkUtils.ValidationStatus.TIMEOUT -> {
                    Log.d(TAG, "URL validation failed: ${result.url} - ${result.message}")
                    networkValidationInProgress = false
                    // Mode-switch reload was waiting on validation; the server is not
                    // reachable — drop the pending reload and clear the loader.
                    if (reloadOnValidationSuccess && currentLoadedUrl != null) {
                        reloadOnValidationSuccess = false
                        Log.d(TAG, "Validation failed — cancelling queued reload")
                    }

                    val errorMsg = when {
                        result.message?.contains("resolve host") == true -> "DNS error — cannot resolve host"
                        result.message?.contains("403") == true -> "Access denied (403)"
                        result.message?.contains("timeout", ignoreCase = true) == true -> "Connection timeout"
                        else -> "Connection failed"
                    }
                    // If no page has rendered yet, the WebView is still on about:blank
                    // and the user is looking at our connecting overlay — promote it to
                    // an error state instead of fading it out into an empty screen.
                    if (currentLoadedUrl == null) {
                        // Nothing is on screen, so load as soon as the server answers.
                        reloadOnValidationSuccess = true
                        showConnectingError(
                            detail = errorMsg,
                            onRetry = {
                                showConnectingOverlay(activeProfileName())
                                homeViewModel.refreshStatus()
                            },
                        )
                    } else {
                        Toast.makeText(context, errorMsg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
    
    /**
     * Load URL with connectivity check - enhanced with exponential backoff
     * Used for non-critical URL changes (fragments, same-base URLs)
     *
     * [endpoint] is the one [url] belongs to. A retry passes on the endpoint of the first
     * call, because the current one can change during the backoff.
     */
    private fun loadUrlWithConnectivityCheck(
        url: String,
        retryCount: Int = 0,
        endpoint: NetworkUtils.ResolvedEndpoint? = currentEndpoint,
    ) {
        // Guard against races where the fragment view isn't attached yet (cold-start
        // observer fire, pending-drain recursion after renderer recovery). Without the
        // early exit we log "Binding is null, cannot load URL" and leave urlLoadInProgress
        // in an inconsistent state.
        if (_binding == null || !isAdded) {
            Log.d(TAG, "Skipping load — view not ready for: $url")
            urlLoadInProgress = false
            return
        }

        if (urlLoadInProgress && retryCount == 0) {
            Log.d(TAG, "URL load already in progress, skipping new request for: $url")
            return
        }

        urlLoadInProgress = true

        val connectivityManager =
            requireContext().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNetwork = connectivityManager.activeNetwork
        val caps = activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
        val hasValidatedNetwork = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val hasAnyTransport = caps?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } == true

        // Internal endpoints don't need NET_CAPABILITY_VALIDATED — home WiFi may have no
        // upstream Internet and Frigate still works on the LAN. Use the endpoint captured
        // when we last dispatched the observer so URL and isInternal stay consistent.
        val treatAsInternal = when {
            endpoint != null && viewUrl(endpoint.url) == viewUrl(url) -> endpoint.isInternal
            else -> UrlUtils.isPrivateIpUrl(url)
        }
        val networkReady = if (treatAsInternal) {
            hasAnyTransport
        } else {
            hasValidatedNetwork
        }

        Log.d(
            TAG,
            "Network check: url=$url validated=$hasValidatedNetwork " +
                "anyTransport=$hasAnyTransport ready=$networkReady",
        )

        if (networkReady) {
            viewLifecycleOwner.lifecycleScope.launch { loadWithSession(url, endpoint) }
        } else if (retryCount < 3) {
            val backoffTime = 1000L * (1L shl retryCount) // 1s, 2s, 4s
            Log.d(TAG, "Scheduling retry #${retryCount + 1} in ${backoffTime}ms for $url")
            // Bound to the view, so a retry never loads an old address into a recreated view.
            viewLifecycleOwner.lifecycleScope.launch {
                delay(backoffTime)
                loadUrlWithConnectivityCheck(url, retryCount + 1, endpoint)
            }
        } else {
            Log.d(TAG, "Max retries reached, giving up on URL: $url")
            urlLoadInProgress = false
            if (!loadQueuedEndpoint(endpoint)) onNetworkNotReady(url)
        }
    }

    /**
     * Load the endpoint that arrived while a load for [current] was running. Returns false
     * when there is none, or when it is the same endpoint.
     */
    private fun loadQueuedEndpoint(current: NetworkUtils.ResolvedEndpoint?): Boolean {
        val queued = pendingEndpoint
        pendingEndpoint = null
        if (queued == null || queued == current) return false
        Log.d(TAG, "Loading the queued endpoint: $queued")
        urlLoadInProgress = false
        loadUrlWithConnectivityCheck(viewUrl(queued.url), endpoint = queued)
        return true
    }

    /**
     * The network never became usable for [url]. Load once the server answers a validation,
     * and replace the spinner with the error card, so that the user can also retry.
     */
    private fun onNetworkNotReady(url: String) {
        reloadOnValidationSuccess = true
        val waiting = _binding?.connectingOverlay?.visibility == View.VISIBLE
        if (currentLoadedUrl == null || waiting) {
            showConnectingError(getString(R.string.connecting_error_unreachable)) { retryLoad(url) }
        }
    }

    /**
     * Retry from the error card. It skips the network check, which can drop the request and
     * leave the user on the spinner. When the server address changed since [failedUrl]
     * failed, the current address is loaded instead.
     */
    private fun retryLoad(failedUrl: String) {
        mainFrameInErrorState = false
        showConnectingOverlay(activeProfileName())
        if (urlLoadInProgress) return
        val endpoint = currentEndpoint
        val sameServer = endpoint == null ||
            Uri.parse(endpoint.url).authority == Uri.parse(failedUrl).authority
        val url = if (endpoint == null || sameServer) failedUrl else viewUrl(endpoint.url)
        urlLoadInProgress = true
        viewLifecycleOwner.lifecycleScope.launch { loadWithSession(url, endpoint) }
    }

    private fun activeProfileId(): String? =
        com.asksakis.freegate.auth.ServerProfileStore.getInstance(requireContext()).getActiveId()

    private fun activeProfileName(): String? =
        com.asksakis.freegate.auth.ServerProfileStore.getInstance(requireContext()).getActive()?.name

    /**
     * Load [url] once the app has a Frigate session on that address. The WebView sends the
     * session cookie only to the host that set it, so after a switch between the internal and
     * the external URL Frigate would answer with its login form. A failed login still loads
     * the page: the server may not need one, and if it does the user can sign in there.
     *
     * An endpoint that changes while the login runs waits in [pendingEndpoint], and is then
     * loaded instead of [url].
     */
    private suspend fun loadWithSession(url: String, endpoint: NetworkUtils.ResolvedEndpoint?) {
        if (endpoint != null) {
            com.asksakis.freegate.auth.FrigateAuthManager.getInstance(requireContext())
                .ensureLoggedIn(endpoint.url)
        }
        // Before the deep link is taken, so that it opens on the new address.
        if (loadQueuedEndpoint(endpoint)) return
        val web = _binding?.webView ?: return
        // A notification can be tapped before the first page or while the login ran.
        val target = endpoint?.let {
            takeDeepLink()?.let { link -> resolveDeepLinkTarget(it.url.trimEnd('/'), link) }
        } ?: url
        web.loadUrl(target)
        currentLoadedUrl = target
        currentLoadedEndpoint = endpoint ?: currentLoadedEndpoint
        Log.d(TAG, "Loading URL: $target")
        urlLoadInProgress = false
        // We just fired a load — any pending "reload when validation succeeds"
        // is redundant now. Clearing it prevents a double load when a mode-switch
        // arm collides with the validation SUCCESS callback milliseconds later.
        reloadOnValidationSuccess = false
    }

    private fun setupFileChooserLauncher() {
        fileChooserLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (fileUploadCallback == null) {
                return@registerForActivityResult
            }
            
            val data = result.data
            var results: Array<Uri>? = null
            
            if (result.resultCode == android.app.Activity.RESULT_OK) {
                if (data?.dataString != null) {
                    results = arrayOf(Uri.parse(data.dataString))
                } else if (data?.clipData != null) {
                    val count = data.clipData!!.itemCount
                    results = Array(count) { i ->
                        data.clipData!!.getItemAt(i).uri
                    }
                }
            }
            
            fileUploadCallback?.onReceiveValue(results)
            fileUploadCallback = null
        }

        // Registered here (before the fragment is STARTED) so it's ready by the time
        // the user taps two-way talk. The WebView request is deferred until the user
        // answers the system mic prompt, then granted/denied accordingly.
        micPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            val request = pendingAudioRequest
            pendingAudioRequest = null
            if (request == null) return@registerForActivityResult
            try {
                if (granted) {
                    Log.d(TAG, "Mic granted - granting audio capture to WebView")
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    Log.d(TAG, "Mic denied - two-way talk unavailable")
                    Toast.makeText(
                        context,
                        "Microphone denied - two-way talk is unavailable",
                        Toast.LENGTH_SHORT,
                    ).show()
                    request.deny()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error resolving deferred audio request: ${e.message}")
                runCatching { request.deny() }
            }
        }

        // Post-setup notification offer: on grant, enable alerts + start the service;
        // on denial, leave notifications off (nothing to enable if it can't be shown).
        notifPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                enableAlertNotifications()
            } else {
                Toast.makeText(
                    context,
                    "You can enable notifications later in Settings",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    
    @Suppress("NestedBlockDepth")
    // Legacy WebView glue: ~450 lines of inlined WebViewClient / WebChromeClient / download
    // listener plumbing. Extraction to a WebViewController is tracked for the Compose
    // migration; splitting it piecemeal now just scatters the WebView callbacks.
    private fun setupWebView() {
        // Avoid any setup if binding is null
        if (_binding == null) return

        // Make sure we're not double-initializing
        try {
            // Enable cookie persistence for authentication across network changes
            val cookieManager = android.webkit.CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cookieManager.setAcceptThirdPartyCookies(binding.webView, true)
            }

            // Safer initialization for WebView
            binding.webView.webViewClient = object : WebViewClient() {
                // Home Assistant panel URL: open Frigate through ingress instead of the HA
                // frontend (#25). Runs on a WebView background thread, so it may block.
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: android.webkit.WebResourceRequest,
                ): android.webkit.WebResourceResponse? {
                    val context = view.context.applicationContext
                    return HaWebViewSupport.interceptMainFrame(context, request)
                        ?: super.shouldInterceptRequest(view, request)
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: android.webkit.SslErrorHandler?,
                    error: android.net.http.SslError?
                ) {
                    val primaryError = when (error?.primaryError) {
                        android.net.http.SslError.SSL_NOTYETVALID -> "Certificate not yet valid"
                        android.net.http.SslError.SSL_EXPIRED -> "Certificate expired"
                        android.net.http.SslError.SSL_IDMISMATCH -> "Certificate ID mismatch"
                        android.net.http.SslError.SSL_UNTRUSTED -> "Certificate not trusted"
                        android.net.http.SslError.SSL_DATE_INVALID -> "Certificate date invalid"
                        android.net.http.SslError.SSL_INVALID -> "Certificate invalid"
                        else -> "Unknown SSL error"
                    }
                    val url = error?.url.orEmpty()
                    val strictTls = androidx.preference.PreferenceManager
                        .getDefaultSharedPreferences(requireContext())
                        .getBoolean("strict_tls_external", false)
                    // Private/LAN hosts: always bypass (self-signed is the norm).
                    // Public hosts: bypass only when the user has left strict TLS off.
                    val allowBypass = UrlUtils.isPrivateIpUrl(url) || !strictTls
                    if (allowBypass) {
                        Log.w(TAG, "SSL error: $primaryError at $url — proceeding (strictTls=$strictTls)")
                        handler?.proceed()
                    } else {
                        Log.e(TAG, "SSL error: $primaryError at $url — cancelling (strictTls=$strictTls)")
                        handler?.cancel()
                    }
                }

                override fun onReceivedClientCertRequest(view: WebView?, request: ClientCertRequest?) {
                    Log.i(TAG, "Client certificate requested by ${request?.host}")
                    val savedAlias = clientCertManager.getSavedAlias()
                    if (savedAlias != null) {
                        clientCertManager.provideCertificate(request, savedAlias) { failedRequest ->
                            activity?.runOnUiThread { promptForNewCertificate(failedRequest) }
                        }
                    } else {
                        promptForNewCertificate(request)
                    }
                }

                override fun onReceivedHttpAuthRequest(
                    view: WebView?,
                    handler: android.webkit.HttpAuthHandler?,
                    host: String?,
                    realm: String?,
                ) {
                    // Reverse proxies in front of Frigate often gate access with
                    // HTTP Basic Auth. Reuse the credentials the user has already
                    // entered for Frigate's own login — same user/pass typically
                    // works for both proxy and app login. We only respond to
                    // challenges from hosts the user has configured here; everything
                    // else falls back to the platform default (cancel / system prompt)
                    // so we don't leak credentials to third-party hosts.
                    val creds = com.asksakis.freegate.auth.CredentialsStore.getInstance(requireContext())
                    val user = creds.getUsername()
                    val pass = creds.getPassword()
                    if (handler != null && user != null && pass != null && host != null && isConfiguredHost(host)) {
                        Log.d(TAG, "HTTP auth: replying with stored credentials for $host (realm=$realm)")
                        handler.proceed(user, pass)
                    } else {
                        super.onReceivedHttpAuthRequest(view, handler, host, realm)
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?,
                ): Boolean {
                    val url = request?.url?.toString() ?: return false
                    Log.d(TAG, "shouldOverrideUrlLoading: $url")

                    // Handle intent:// URLs
                    if (url.startsWith("intent://")) {
                        try {
                            val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                            if (intent != null) {
                                val packageManager = view?.context?.packageManager
                                val info = packageManager?.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                                if (info != null) {
                                    view.context?.startActivity(intent)
                                } else {
                                    val fallbackUrl = intent.getStringExtra("browser_fallback_url")
                                    if (fallbackUrl != null) view?.loadUrl(fallbackUrl)
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "intent:// parse failed for $url", e)
                        }
                        return true
                    }

                    return if (url.startsWith("http://") || url.startsWith("https://")) {
                        view?.loadUrl(url)
                        true
                    } else {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            true
                        } catch (e: Exception) {
                            Log.e(TAG, "Error launching intent for URL: $url", e)
                            false
                        }
                    }
                }
                
                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: android.webkit.RenderProcessGoneDetail?
                ): Boolean {
                    val didCrash = detail?.didCrash() ?: false
                    val crashReason = when {
                        detail == null -> "Unknown reason"
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> "No additional information available"
                        else -> "WebView renderer process terminated"
                    }
                    
                    // Enhanced logging for renderer crashes
                    Log.e(TAG, "WebView renderer process gone!")
                    Log.e(TAG, "  - Crashed: $didCrash")
                    Log.e(TAG, "  - Reason: $crashReason")
                    Log.e(TAG, "  - Current URL: ${currentLoadedUrl ?: "none"}")
                    Log.e(TAG, "  - Memory condition: ${getMemoryInfo()}")
                    
                    // Dump WebView debug info
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                        val debugInfo = WebView.getCurrentWebViewPackage()?.toString() ?: "unknown"
                        Log.e(TAG, "  - WebView package: $debugInfo")
                    }
                    
                    // Handle the crash - if binding is null, we might be going away anyway
                    _binding?.let { safeBinding ->
                        try {
                            // The WebView is unusable once its renderer dies. Don't try to
                            // hot-swap a new WebView into the same binding — the binding
                            // field keeps pointing at the destroyed view and setupWebView()
                            // reconfigures the wrong instance. Instead, recreate the fragment
                            // view via detach+attach so the layout inflates a fresh WebView
                            // and the full WebView setup pipeline runs against it.
                            activity?.runOnUiThread {
                                Toast.makeText(
                                    context,
                                    "Recovering from WebView crash...",
                                    Toast.LENGTH_SHORT,
                                ).show()
                                val self = this@HomeFragment
                                parentFragmentManager.beginTransaction()
                                    .detach(self)
                                    .attach(self)
                                    .commitAllowingStateLoss()
                            }

                            // Indicate we handled the crash
                            return true
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to recover from renderer crash: ${e.message}")
                            Log.e(TAG, "Stack trace: ${Log.getStackTraceString(e)}")
                            
                            // Try to stay alive by forcing a URL refresh after a delay
                            activity?.runOnUiThread {
                                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                    homeViewModel.refreshStatus()
                                }, 2000)
                            }
                            return true
                        }
                    }
                    
                    // If binding is null, we're likely being destroyed anyway
                    return true
                }
                
                /**
                 * Get memory info for debugging purposes
                 */
                private fun getMemoryInfo(): String {
                    val runtime = Runtime.getRuntime()
                    val usedMemInMB = (runtime.totalMemory() - runtime.freeMemory()) / 1048576L
                    val maxHeapSizeInMB = runtime.maxMemory() / 1048576L
                    val availHeapSizeInMB = maxHeapSizeInMB - usedMemInMB
                    
                    return "Used: $usedMemInMB MB, Max: $maxHeapSizeInMB MB, Available: $availHeapSizeInMB MB"
                }
                
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    url?.let { applyMixedContentModeFor(it) }
                    // A new load is starting — the previous error (if any) is no longer
                    // the current state, so let onPageFinished's overlay-hide path run.
                    if (url != "about:blank" && url?.startsWith("chrome-error:") != true) {
                        mainFrameInErrorState = false
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val safeBinding = _binding ?: return
                    safeBinding.swipeRefresh.isRefreshing = false

                    // A successful load proves the cert chain is fine — reset the SSL
                    // failure counter so transient flakes don't accumulate across sessions.
                    consecutiveSslHandshakeFailures = 0

                    // Save the URL for restoration if WebView gets cleared. Ignore the
                    // Chromium error page (`chrome-error://…`) — letting it overwrite
                    // currentLoadedUrl breaks the observer's mode-switch detection.
                    // A page that failed also finishes, under its own address.
                    if (!mainFrameInErrorState && url?.startsWith("http") == true) {
                        if (currentLoadedUrl != url) {
                            Log.d(TAG, "Page finished loading and URL saved: $url")
                            currentLoadedUrl = url
                            currentLoadedEndpoint = currentEndpoint
                        }
                        // Persist auth cookies (frigate_token, CF_Authorization) to disk
                        // immediately so a process death before onPause doesn't force a
                        // re-login.
                        android.webkit.CookieManager.getInstance().flush()
                        // The user may just have signed in to Cloudflare Access: hand the new
                        // session to the background listener straight away.
                        if (com.asksakis.freegate.auth.CloudflareAccess.isNewSession(url)) {
                            context?.let {
                                com.asksakis.freegate.notifications.FrigateAlertService
                                    .updateForContext(it.applicationContext)
                            }
                        }
                        // Active-server swap left previous-server entries in the
                        // WebView history; flush them now that the new server's
                        // first page has loaded so the back gesture can't walk
                        // back into the outgoing profile. Two paths:
                        //   - clearHistoryAfterNextLoad: armed by reloadIfActiveServerChanged
                        //     when the user back-gestures out of Settings with a swap pending.
                        //   - expectedHostAfterSwap: armed by the endpoint observer's
                        //     host-change branch. Gate on the URL host matching, so a
                        //     trailing onPageFinished from the outgoing server doesn't
                        //     swallow the wipe before the new server's page lands.
                        val loadedHost = runCatching { android.net.Uri.parse(url).host }.getOrNull()
                        val swapWipeReady = expectedHostAfterSwap != null &&
                            expectedHostAfterSwap == loadedHost
                        if (clearHistoryAfterNextLoad || swapWipeReady) {
                            view?.clearHistory()
                            clearHistoryAfterNextLoad = false
                            if (swapWipeReady) expectedHostAfterSwap = null
                            Log.d(TAG, "Cleared WebView back-stack after profile swap")
                        }
                        // Don't tear down the error overlay just because WebView
                        // fired onPageFinished with the original URL after a
                        // main-frame failure — that "finish" is the error page
                        // settling, not the real page loading. The overlay stays
                        // until the user retries or swaps profiles.
                        if (!mainFrameInErrorState) hideConnectingOverlay()
                    }

                    // Force user-scalable=no. Frigate serves a viewport meta that re-enables
                    // pinch-zoom even when setSupportZoom(false) is set on the WebSettings.
                    view?.evaluateJavascript(DISABLE_ZOOM_JS, null)

                    // Make Frigate's (otherwise no-op) PiP button enter Android system PiP.
                    view?.evaluateJavascript(PIP_INTERCEPT_JS, null)

                    // Home Assistant panel URL: keep a copy of the HA tokens for ingress (#25).
                    if (view != null) haTokenCapture.onPageFinished(view, url, currentEndpoint?.url)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: android.webkit.WebResourceRequest,
                    error: android.webkit.WebResourceError
                ) {
                    super.onReceivedError(view, request, error)
                    val safeBinding = _binding ?: return
                    
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val url = request.url.toString()
                        // Only log non-preview clip errors (preview clips failing is common)
                        if (!url.contains("/clips/previews/")) {
                            Log.e(TAG, "WebView error: ${error.errorCode} - ${error.description} at $url")
                        } else {
                            Log.d(TAG, "Preview clip not available: $url")
                        }

                        // Check if it's a connection error and retry only for critical resources
                        if (error.errorCode == WebViewClient.ERROR_CONNECT ||
                            error.errorCode == WebViewClient.ERROR_HOST_LOOKUP ||
                            error.errorCode == WebViewClient.ERROR_TIMEOUT ||
                            error.errorCode == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE) {
                            
                            // If this is an analytics error, we can safely ignore it
                            if (request.url.toString().contains("cloudflareinsights") || 
                                request.url.toString().contains("analytics")) {
                                Log.d(TAG, "Ignoring analytics error - not critical for page loading")
                                return
                            }
                            
                            // Only the page itself: a single API request that times out after a
                            // short outage must not replace the page the user is looking at.
                            if (request.isForMainFrame) {
                                Log.d(TAG, "Critical page-loading error: ${error.errorCode}")

                                if (error.errorCode == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE) {
                                    consecutiveSslHandshakeFailures++
                                    val savedAlias = clientCertManager.getSavedAlias()
                                    if (savedAlias != null && consecutiveSslHandshakeFailures >= 2) {
                                        Log.w(
                                            TAG,
                                            "SSL handshake failed " +
                                                "$consecutiveSslHandshakeFailures× with " +
                                                "saved cert - clearing alias",
                                        )
                                        clientCertManager.clearAlias()
                                        Toast.makeText(
                                            context,
                                            "Certificate rejected - please select a new one",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        consecutiveSslHandshakeFailures = 0
                                    } else {
                                        Log.w(
                                            TAG,
                                            "SSL handshake failed " +
                                                "(${consecutiveSslHandshakeFailures}× " +
                                                "so far) - will retry",
                                        )
                                    }
                                }

                                // Arm a reload when the server becomes reachable again,
                                // so the user doesn't have to pull-to-refresh through the
                                // Chromium error page after a network transition. Leave
                                // whatever content is on screen alone — reloading the
                                // valid URL will replace it without a white flash.
                                reloadOnValidationSuccess = true
                                homeViewModel.refreshStatus()

                                // Suppress the Chromium "Webpage not available" page
                                // entirely: stop the in-flight load and park the WebView
                                // on about:blank. Without this, the error page paints
                                // behind our overlay; on some hardware-accelerated
                                // surfaces the WebView's own GL surface ignores Android
                                // view z-order and shows through anyway.
                                val failedUrl = request.url.toString()
                                view.stopLoading()
                                view.loadUrl("about:blank")
                                currentLoadedUrl = null
                                mainFrameInErrorState = true
                                // The failed URL sits in WebView's back-stack now; if
                                // the user later back-gestures from a real page, the
                                // WebView replays that URL and we flash "can't reach
                                // server" again before the validation logic recovers.
                                // Arm a history wipe for the next successful load so
                                // the stale entry is gone by the time back is pressed.
                                clearHistoryAfterNextLoad = true
                                showConnectingError(
                                    detail = friendlyErrorMessage(error.errorCode),
                                    onRetry = { retryLoad(failedUrl) },
                                )
                            }
                        }
                    }
                }
            }
            
            
            // Setup WebChromeClient
            binding.webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    Log.d(TAG, "Console: ${consoleMessage?.message()} -- From line " +
                            "${consoleMessage?.lineNumber()} of ${consoleMessage?.sourceId()}")
                    return true
                }
                
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = filePathCallback
                    
                    val intent = fileChooserParams?.createIntent()
                    try {
                        fileChooserLauncher.launch(intent)
                    } catch (e: Exception) {
                        fileUploadCallback = null
                        return false
                    }
                    return true
                }
                
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    // Progress is driven by the Frigate page itself + the SwipeRefresh
                    // pull gesture — no extra progress bar.
                }
                
                override fun onPermissionRequest(request: PermissionRequest?) {
                    request?.resources?.let { resources ->
                        val resourceList = mutableListOf<String>()

                        // Audio capture for two-way talk (Frigate speaker-on-camera).
                        if (resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                            if (ContextCompat.checkSelfPermission(requireContext(),
                                    Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                Log.d(TAG, "Granting RESOURCE_AUDIO_CAPTURE permission to WebView")
                                resourceList.add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                            } else {
                                // Feature boundary: the user just invoked two-way talk and
                                // we don't hold the mic yet. Ask for it now and defer this
                                // WebView request until they answer - the launcher callback
                                // grants or denies it. Bail out of the rest of the handler
                                // so we don't deny the request prematurely.
                                Log.d(TAG, "Two-way talk needs mic - requesting RECORD_AUDIO now")
                                pendingAudioRequest = request
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                return@let
                            }
                        }

                        // Video capture is deliberately not requested — Frigate two-way is
                        // speaker-only, and declaring CAMERA permission adds surface area
                        // for no benefit. Any RESOURCE_VIDEO_CAPTURE request is ignored.

                        // Grant other requested resources by default (MIDI etc.)
                        resources.forEach { resource ->
                            if (resource != PermissionRequest.RESOURCE_VIDEO_CAPTURE &&
                                resource != PermissionRequest.RESOURCE_AUDIO_CAPTURE) {
                                resourceList.add(resource)
                            }
                        }
                        
                        // Grant permissions if we have any to grant
                        if (resourceList.isNotEmpty()) {
                            try {
                                Log.d(TAG, "Granting WebView permissions: ${resourceList.joinToString()}")
                                request.grant(resourceList.toTypedArray())
                            } catch (e: Exception) {
                                Log.e(TAG, "Error granting permissions: ${e.message}")
                                request.deny()
                            }
                        } else {
                            Log.d(TAG, "No permissions to grant, denying request")
                            request.deny()
                        }
                    } ?: run {
                        Log.d(TAG, "Empty permission request, denying")
                        request?.deny()
                    }
                }
                
                override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
                    Log.d(TAG, "Entering fullscreen mode")

                    if (customView != null) {
                        onHideCustomView()
                        return
                    }
                    if (view == null) return

                    customViewCallback = callback

                    // Attach the player's fullscreen view to the window's top-level decor,
                    // NOT to a container nested inside the fragment. That nested container
                    // sits below our toolbar (CoordinatorLayout content area), so the video
                    // would open "fullscreen" with our app bar still on top. Overlaying the
                    // decor covers the toolbar and everything else for a true fullscreen.
                    val decor = activity?.window?.decorView as? android.widget.FrameLayout
                    if (decor == null) {
                        customViewCallback = null
                        callback?.onCustomViewHidden()
                        return
                    }
                    // Wrap the player in a black container we pad by the display-cutout
                    // insets, so the player is laid out inside the wrapper's content box
                    // (the safe area). Padding the player view directly is unreliable - a
                    // Chromium video surface renders to its full bounds ignoring padding -
                    // whereas a child at MATCH_PARENT honours the parent's padding. This
                    // keeps the video and Frigate's own controls clear of the punch-hole,
                    // which the window's NEVER cutout mode failed to do at runtime on Samsung.
                    val wrapper = android.widget.FrameLayout(requireContext()).apply {
                        setBackgroundColor(android.graphics.Color.BLACK)
                        addView(
                            view,
                            android.widget.FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }
                    customView = wrapper
                    decor.addView(
                        wrapper,
                        android.widget.FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    hideSystemBars()
                    applyFullscreenCutoutMode()
                    ViewCompat.setOnApplyWindowInsetsListener(wrapper) { v, insets ->
                        val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                        v.setPadding(cut.left, cut.top, cut.right, cut.bottom)
                        insets
                    }
                    ViewCompat.requestApplyInsets(wrapper)

                    // A PiP request may have arrived before this overlay was ready (see
                    // requestCameraPip). Now that the video-only decor is attached, enter PiP.
                    pendingPipAspect?.let { (w, h) ->
                        pendingPipAspect = null
                        (activity as? MainActivity)?.enterCameraPip(w, h)
                    }
                }

                override fun onHideCustomView() {
                    Log.d(TAG, "Exiting fullscreen mode")

                    val view = customView ?: return
                    (activity?.window?.decorView as? android.widget.FrameLayout)?.removeView(view)
                    customView = null

                    showSystemBars()
                    restoreCutoutMode()

                    customViewCallback?.onCustomViewHidden()
                    customViewCallback = null
                }
            }
            
            // Minimal PiP bridge for the intercept injected in onPageFinished. Only
            // exposes enter(); the WebView only ever loads the trusted Frigate server.
            binding.webView.addJavascriptInterface(pipBridge, "AndroidPip")

            // Route WebView-initiated downloads through the extracted handler.
            binding.webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                downloadHandler.handleWebViewDownload(
                    url = url,
                    userAgent = userAgent,
                    contentDisposition = contentDisposition,
                    mimetype = mimetype,
                    currentPageUrl = binding.webView.url
                )
            }
            
            try {
                setupMediaPermissions()
                WebViewConfigurator.apply(
                    binding.webView,
                    PreferenceManager.getDefaultSharedPreferences(requireContext())
                )
                binding.swipeRefresh.setOnRefreshListener {
                    homeViewModel.refreshStatus()
                    binding.webView.reload()
                    binding.swipeRefresh.isRefreshing = false
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during WebView setup: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing WebView: ${e.message}")
        }
    }
    
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Only save WebView state if binding is not null
        _binding?.let { safeBinding ->
            safeBinding.webView.saveState(outState)
        }
    }
    
    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        val web = _binding?.webView ?: return
        val stateToRestore = savedInstanceState ?: homeViewModel.savedWebViewState
        if (stateToRestore != null) {
            web.restoreState(stateToRestore)
            // Re-apply Phylax's canonical WebSettings. Without this, restoreState
            // re-hydrates the WebView with the page's own settings (including viewport
            // meta that re-enables pinch-zoom) and wins over setupWebView's earlier call.
            WebViewConfigurator.apply(
                web,
                PreferenceManager.getDefaultSharedPreferences(requireContext())
            )
        }
        // Consume the ViewModel copy so a subsequent fresh load doesn't resurrect it.
        homeViewModel.savedWebViewState = null
    }
    
    override fun onDestroyView() {
        haTokenCapture.cancel()
        // A load that was waiting for its login ends with the view. The next view gets the
        // latest endpoint from the observer, so a queued one would only be stale.
        urlLoadInProgress = false
        pendingEndpoint = null
        // Clean up fullscreen mode if active (the player view is attached to the
        // window decor, so remove it from there).
        if (customView != null) {
            Log.d(TAG, "Cleaning up fullscreen mode during destroy")
            (activity?.window?.decorView as? android.widget.FrameLayout)?.removeView(customView)
            customView = null
            customViewCallback?.onCustomViewHidden()
            customViewCallback = null
            // Restore system UI visibility using modern API
            showSystemBars()
            restoreCutoutMode()
        }
        
        // Handle file upload callback first
        fileUploadCallback?.onReceiveValue(null)
        fileUploadCallback = null

        // Deny and drop any two-way-talk mic request still waiting on the system
        // prompt, so the launcher callback can't act on a request tied to this
        // (now torn-down) WebView after the view is destroyed.
        pendingAudioRequest?.let { runCatching { it.deny() } }
        pendingAudioRequest = null

        try {
            // Use safe binding access to prevent crashes during cleanup
            _binding?.let { safeBinding ->
                // Stash WebView state into the ViewModel so Settings<->Home navigation
                // preserves the current page, scroll position, and form state.
                homeViewModel.savedWebViewState = Bundle().also { safeBinding.webView.saveState(it) }

                // Safer WebView cleanup sequence - prevent calls that might crash renderer
                safeBinding.webView.run {
                    // Stop any loading operations first
                    stopLoading()

                    // Remove WebView callbacks to prevent memory leaks
                    setWebViewClient(WebViewClient())
                    setWebChromeClient(null)

                    // Clear WebView content with minimal operations
                    loadUrl("about:blank")

                    // Safe destroy that complies with renderer lifecycle
                    onPause()

                    // Use a delayed destroy for WebView to avoid race conditions
                    // with renderer process cleanup
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        try {
                            destroy()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error destroying WebView: ${e.message}")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error during WebView cleanup: ${e.message}")
        } finally {
            // Always null out the binding reference
            _binding = null
        }
        
        // Let parent handle the remainder of cleanup
        super.onDestroyView()
    }
    
    /**
     * Basic refresh of the network status through the ViewModel
     */
    fun refreshNetworkStatus() {
        // Only proceed if fragment is still active
        if (!isAdded) {
            Log.d(TAG, "Fragment not attached, skipping network refresh")
            return
        }
        
        activity?.runOnUiThread {
            try {
                // Simply refresh the network status
                // This will trigger the URL observer which will handle any URL changes
                homeViewModel.refreshStatus()
                Log.d(TAG, "Network status refresh requested")
            } catch (e: Exception) {
                Log.e(TAG, "Error refreshing network status", e)
            }
        }
    }
    
    /**
     * Force refresh requested by user action (from settings or button)
     * Performs a complete WebView reset and reload with fresh network status
     */
    fun forceNetworkRefresh() {
        // Only proceed if fragment is still active
        if (!isAdded) {
            Log.d(TAG, "Fragment not attached, skipping force refresh")
            return
        }
        
        activity?.runOnUiThread {
            try {
                Log.d(TAG, "Force network refresh requested")
                
                // Only proceed if binding is valid
                _binding?.let { safeBinding ->
                    
                    // More aggressive WebView cleanup for force refresh
                    safeBinding.webView.run {
                        // Clear everything possible
                        clearHistory()
                        clearFormData()
                        clearSslPreferences()
                    }

                    // Get current URL and reload directly (bypass debouncing)
                    val currentUrl = networkUtils.currentUrl.value
                    if (currentUrl != null) {
                        safeBinding.webView.loadUrl(viewUrl(currentUrl))
                        currentLoadedUrl = currentUrl
                    } else {
                        // Fallback to refreshing network status
                        homeViewModel.refreshStatus()
                    }

                    // Determine network mode (internal vs external)
                    val isHomeNetwork = networkUtils.isHome()
                    
                    // Notify user of the refresh
                    Toast.makeText(
                        context,
                        "Refreshing ${if (isHomeNetwork) "internal" else "external"} content",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during force network refresh", e)
            }
        }
    }
    
    /**
     * Inject JavaScript code (for custom fullscreen buttons)
     */
    fun injectFullscreenButton(jsCode: String) {
        activity?.runOnUiThread {
            try {
                _binding?.let { safeBinding ->
                    safeBinding.webView.evaluateJavascript(jsCode) { result ->
                        if (result != null) {
                            Log.d(TAG, "Fullscreen button injection result: $result")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error injecting fullscreen button", e)
            }
        }
    }
    
    /**
     * Minimal JS bridge for the PiP intercept. Only [enter] is exposed to keep the
     * attack surface tiny; the WebView only ever loads the trusted Frigate server. The
     * intercept ([PIP_INTERCEPT_JS]) calls this after chaining the video into fullscreen.
     */
    private inner class PipBridge {
        @android.webkit.JavascriptInterface
        fun enter(aspW: Int, aspH: Int) {
            // Invoked on a WebView/binder thread, so hop to the main thread.
            _binding?.webView?.post { requestCameraPip(aspW, aspH) }
        }
    }

    private val pipBridge by lazy { PipBridge() }

    /**
     * Rendezvous between the JS PiP request and the fullscreen overlay. Android PiP must
     * capture the video-only decor overlay attached in onShowCustomView, so we only enter
     * PiP once that overlay is up. If it is already attached, enter now; otherwise stash
     * the aspect and let onShowCustomView drive it. A grace-period fallback enters
     * whole-window PiP if fullscreen never attaches (e.g. requestFullscreen was rejected)
     * so a tap is never a dead no-op.
     */
    private fun requestCameraPip(aspW: Int, aspH: Int) {
        if (customView != null) {
            (activity as? MainActivity)?.enterCameraPip(aspW, aspH)
            return
        }
        pendingPipAspect = aspW to aspH
        _binding?.webView?.postDelayed({
            val pending = pendingPipAspect ?: return@postDelayed
            pendingPipAspect = null
            (activity as? MainActivity)?.enterCameraPip(pending.first, pending.second)
        }, PIP_FULLSCREEN_GRACE_MS)
    }

    /**
     * Called by [MainActivity] when the activity leaves PiP (expand-back or dismiss).
     * Exits the HTML5-fullscreen overlay so the normal live view returns, and resets the
     * spoofed PiP state so Frigate's button flips back to inactive.
     */
    fun onExitPictureInPicture() {
        pendingPipAspect = null
        _binding?.webView?.let { web ->
            if (customView != null) web.webChromeClient?.onHideCustomView()
            web.evaluateJavascript(PIP_EXIT_JS, null)
        }
    }

    /**
     * Handles app navigation when there's no more WebView history
     */
    private fun handleBackNavigation() {
        // Just finish the activity normally instead of force-killing the process
        activity?.finish()
    }
    
    private fun setupBackButtonHandler() {
        val callback = object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // First check if we're in fullscreen mode
                if (customView != null) {
                    Log.d(TAG, "Back pressed in fullscreen mode - exiting fullscreen")
                    binding.webView.webChromeClient?.onHideCustomView()
                    return
                }

                // Always check binding before accessing WebView
                _binding?.let { safeBinding ->
                    if (!safeBinding.webView.canGoBack()) {
                        handleBackNavigation()
                        return
                    }
                    // Skip over Frigate /login entries in the back stack — back
                    // gesture should never land on a sign-in page from the user's
                    // perspective. If the only thing behind is /login (or all
                    // remaining entries are /login), exit the app instead.
                    val stepsBack = stepsBackSkippingLogin(safeBinding.webView)
                    if (stepsBack == 0) {
                        handleBackNavigation()
                    } else {
                        safeBinding.webView.goBackOrForward(stepsBack)
                    }
                } ?: run {
                    handleBackNavigation()
                }
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, callback)
    }

    /**
     * Returns a negative offset for [WebView.goBackOrForward] that lands on the
     * nearest "real" entry behind the current one. Skips:
     *   - Frigate `/login` redirects — back gesture should never surface the
     *     sign-in form from the user's perspective.
     *   - `about:blank` placeholders left by profile swaps before
     *     [clearHistoryAfterNextLoad] gets a chance to fire on the next
     *     onPageFinished.
     *   - Chromium error pages (`chrome-error://…`) — back into a "couldn't
     *     load" page is never useful.
     *   - Entries from a **different host** than the currently active profile.
     *     A series of profile swaps (A → B → C) leaves leftover entries from
     *     A and B that `clearHistory()` doesn't always wipe cleanly when the
     *     WebView fires onPageFinished mid-navigation; without this skip,
     *     back-gesture from C walks into B then A, surprising the user with
     *     a server they thought they'd left.
     *
     * Returns 0 when no real entry exists behind — caller treats that as
     * "exit the app".
     */
    private fun stepsBackSkippingLogin(webView: android.webkit.WebView): Int {
        val history = webView.copyBackForwardList()
        val currentHost = runCatching {
            android.net.Uri.parse(history.currentItem?.url.orEmpty()).host
        }.getOrNull()
        var idx = history.currentIndex - 1
        while (idx >= 0) {
            val url = history.getItemAtIndex(idx).url.orEmpty()
            val entryHost = runCatching { android.net.Uri.parse(url).host }.getOrNull()
            val differentServer = currentHost != null &&
                entryHost != null &&
                entryHost != currentHost
            val skip = url == "about:blank" ||
                url.startsWith("chrome-error:") ||
                url.endsWith("/login") ||
                url.contains("/login?") ||
                differentServer ||
                // The Home Assistant panel URL only redirects to ingress (#25). Going back to
                // it would bounce straight forward again.
                HaWebViewSupport.isPanelPage(webView.context, url)
            if (!skip) break
            idx--
        }
        return if (idx < 0) 0 else idx - history.currentIndex
    }
    
    /**
     * Set up media permissions for WebView
     */
    private fun setupMediaPermissions() {
        try {
            // Do NOT request RECORD_AUDIO up front - that was one of the launch-time
            // prompts new users saw before they knew why. The mic is a two-way-talk
            // feature, so we ask for it lazily in onPermissionRequest the first time
            // the Frigate page actually requests audio capture (user taps talk).
            // MODIFY_AUDIO_SETTINGS is a normal install-time permission, so no runtime
            // request is needed here. Configure media playback either way.
            binding.webView.settings.mediaPlaybackRequiresUserGesture = false
            applyAudioMode()
        } catch (e: Exception) {
            Log.e(TAG, "Error setting up WebRTC media permissions: ${e.message}")
        }
    }

    /**
     * Apply the user's voice-processing preference. When enabled, switch the AudioManager
     * to MODE_IN_COMMUNICATION — many devices apply hardware noise suppression and AEC
     * on that path, which can make speech clearer. Force the speakerphone so audio
     * doesn't get routed to the earpiece.
     */
    private fun applyAudioMode() {
        val ctx = context ?: return
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val voiceMode = PreferenceManager.getDefaultSharedPreferences(ctx)
            .getBoolean("voice_audio_mode", false)

        if (voiceMode) {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
            Log.d(TAG, "Audio mode: IN_COMMUNICATION (voice processing)")
        } else {
            audioManager.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
            Log.d(TAG, "Audio mode: NORMAL")
        }
    }


    /**
     * Periodic latency probe driving the toolbar signal-bar badge. Runs only
     * while the Home fragment is foreground so we don't pile background work
     * on top of the alert listener service. 5 s is short enough to feel live
     * without flooding the Frigate API — the existing `probeCurrentUrlNow()`
     * is the same call the manual "refresh" button makes.
     */
    private val signalProbeHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val signalProbeRunnable = object : Runnable {
        override fun run() {
            runCatching { networkUtils.probeCurrentUrlNow() }
            signalProbeHandler.postDelayed(this, SIGNAL_PROBE_INTERVAL_MS)
        }
    }

    override fun onPause() {
        super.onPause()
        signalProbeHandler.removeCallbacks(signalProbeRunnable)

        try {
            // Flush cookies to persist authentication across network changes
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                android.webkit.CookieManager.getInstance().flush()
            }

            // Use a safer approach to pausing WebView. Skip it while in PiP: the activity
            // is paused-but-visible there, and webView.onPause() would freeze rendering,
            // stopping the camera stream inside the floating window.
            _binding?.let { safeBinding ->
                if (activity?.isInPictureInPictureMode == true) {
                    Log.d(TAG, "In PiP, keeping WebView active so the stream keeps playing")
                } else {
                    safeBinding.webView.onPause()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error pausing WebView: ${e.message}")
        }

        // Don't clear cache or force GC in onPause as this can cause renderer crashes
        // during fragment transitions
    }

    /**
     * After the first Home Assistant sign-in, reopen the server URL so that the request
     * interceptor sends the WebView to Frigate through ingress (#25).
     */
    private fun openThroughHaIngress() {
        val url = currentEndpoint?.url ?: return
        val web = _binding?.webView ?: return
        Log.d(TAG, "Home Assistant sign-in stored; reopening through ingress")
        web.loadUrl(resolveDeepLinkTarget(url.trimEnd('/'), takeDeepLink()))
        // The notification socket paused on the HA frontend page; reconnect it now
        // instead of at the next five-minute health check.
        com.asksakis.freegate.notifications.FrigateAlertService.updateForContext(requireContext())
    }

    /**
     * The Supervisor drops an ingress session after 15 minutes without requests, which a
     * paused WebView easily exceeds. Hand the WebView a valid cookie again on return.
     */
    private fun refreshHaIngressCookie() {
        val url = currentEndpoint?.url ?: return
        val context = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { HaWebViewSupport.refreshCookie(context, url) }
        }
    }

    override fun onResume() {
        super.onResume()

        // Always refresh status when returning to the fragment
        // This ensures any URL changes made in settings are applied
        homeViewModel.refreshStatus()
        applyAudioMode()
        // Continue the reliability walkthrough if the user is back from a system screen.
        notificationOnboarding.onResume()
        Log.d(TAG, "HomeFragment resumed - refreshing network status to get latest URL")
        reloadIfActiveServerChanged()
        refreshHaIngressCookie()
        // The tablet layout setting changes the user agent; Frigate reads it at page load (#37).
        _binding?.webView?.let { web ->
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(requireContext())
            if (WebViewConfigurator.refreshUserAgent(web, prefs) && web.url != null) {
                Log.d(TAG, "User agent changed; reloading for the new Frigate layout")
                web.reload()
            }
        }

        // Kick off the periodic latency probe — first tick at the next 5s
        // boundary so the resume itself doesn't trigger an immediate duplicate
        // validation (reloadIfActiveServerChanged already does that path).
        signalProbeHandler.removeCallbacks(signalProbeRunnable)
        signalProbeHandler.postDelayed(signalProbeRunnable, SIGNAL_PROBE_INTERVAL_MS)

        // Deep-link handling for notification taps on a *warm* app (onNewIntent path).
        // The cold-start paths (primeFrigateSessionAsync for credentialed users, the URL
        // observer for no-auth Frigate) consume the pending target on first load; once a
        // page is already showing we must consume it here instead. Guard on "a page is
        // loaded" (currentLoadedUrl) — NOT preLoginDone, which is only set on the
        // credentialed pre-login path and so left no-auth users' warm taps stranded on
        // the home page. Resolve the base URL *before* consuming so a transient null
        // currentUrl can't swallow the pending target without navigating.
        // A load that is still logging in consumes the target itself once it is done.
        if (currentLoadedUrl != null && !urlLoadInProgress) {
            val web = _binding?.webView
            val base = networkUtils.currentUrl.value?.takeIf { it.isNotBlank() }?.trimEnd('/')
            if (web != null && base != null) {
                com.asksakis.freegate.notifications.DeepLinkRouter.consumePending()?.let { pending ->
                    followedDeepLink.follow(pending, activeProfileId())
                    val target = resolveDeepLinkTarget(base, pending)
                    Log.d(TAG, "Following notification deep-link (warm) to $target")
                    web.loadUrl(target)
                    currentLoadedUrl = target
                }
            }
        }
        
        // Use safe binding access to prevent crashes during resume
        _binding?.let { safeBinding ->
            try {
                // Resume WebView first so it's ready for any loading
                safeBinding.webView.onResume()
                
                // Only restore WebView if it's completely blank, not if it has a valid URL
                val webViewUrl = safeBinding.webView.url
                if ((webViewUrl == null || webViewUrl == "about:blank") && currentLoadedUrl != null) {
                    Log.d(TAG, "WebView URL is empty, reloading: $currentLoadedUrl")
                    
                    // Add a slight delay to let WebView fully initialize before loading
                    // This helps prevent renderer crashes
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        // Check binding again after delay
                        if (_binding != null && isAdded) {
                            // Reload the page that was showing, verbatim. This is a browsed
                            // address such as /review, not a server entry, and a slash appended
                            // here would change which document the browser asks for.
                            safeBinding.webView.loadUrl(currentLoadedUrl!!)
                        }
                    }, 100) // 100ms delay
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during WebView resume: ${e.message}")
            }
        }
    }
    
    /**
     * Detects an active server profile swap that happened while the user was in
     * the Settings stack and forces the WebView to discard the previous server's
     * content. Without this, back-gesturing home leaves the previous server's
     * page on screen because the WebView keeps showing whatever it had loaded
     * before the profile change.
     */
    private fun reloadIfActiveServerChanged() {
        val store = com.asksakis.freegate.auth.ServerProfileStore.getInstance(requireContext())
        val activeId = store.getActiveId()
        val previous = lastSeenActiveProfileId
        lastSeenActiveProfileId = activeId
        if (previous == null || activeId == null || previous == activeId) return

        Log.d(TAG, "Active server changed ($previous -> $activeId); reloading WebView")
        // Wipe in-flight state so we don't dedupe against the previous URL.
        currentLoadedUrl = null
        currentLoadedEndpoint = null
        urlLoadInProgress = false
        preLoginDone = false
        // Arm the back-stack reset — onPageFinished for the next load clears
        // the WebView's history so the user can't back-gesture into the
        // previous server's pages.
        clearHistoryAfterNextLoad = true

        val webView = _binding?.webView ?: return
        val hasCreds = com.asksakis.freegate.auth.CredentialsStore
            .getInstance(requireContext()).hasCredentials()
        val newUrl = networkUtils.getUrl().trimEnd('/').takeIf { it.isNotBlank() }

        suppressInitialLoad = hasCreds && newUrl != null
        if (newUrl == null) {
            // New profile has no URL configured yet — just clear the page.
            Log.d(TAG, "New profile has no URL; loading about:blank")
            hideConnectingOverlay()
            webView.loadUrl("about:blank")
            return
        }

        // Hide the about:blank intermediate state with a "Connecting" overlay so
        // the user isn't staring at a blank WebView while validation + login run.
        showConnectingOverlay(store.getActive()?.name)

        if (hasCreds) {
            // Has credentials → run the cold-start prime path so the new
            // profile's session cookie / mTLS pick is established before the
            // first authenticated load. Load `about:blank` first to stop the
            // outgoing page from making any further authenticated requests
            // (which would now lack a cookie and redirect to /login, flashing
            // the login form on the user). primeFrigateSessionAsync's eventual
            // loadUrl(target) replaces about:blank when the pre-login lands.
            webView.stopLoading()
            webView.loadUrl("about:blank")

            // Explicitly wait for the WebView CookieManager to finish wiping the
            // outgoing profile's cookies *before* primeFrigateSessionAsync sets
            // the new frigate_token. ServerProfileStore.setActive also calls
            // removeAllCookies(null) on swap, but that variant is fire-and-forget
            // and can race: its completion would land *after* installCookie() in
            // FrigateAuthManager and wipe the freshly installed session, leaving
            // the WebView to hit `/` without a cookie and bounce to `/login`.
            val cookieManager = android.webkit.CookieManager.getInstance()
            cookieManager.removeAllCookies { _ ->
                cookieManager.flush()
                if (_binding != null && isAdded) primeFrigateSessionAsync()
            }
        } else {
            // No credentials → no pre-login dance; just load the new server
            // directly. If it requires auth, Frigate will redirect to /login
            // and the user can sign in from there.
            Log.d(TAG, "Loading new server (no creds path): $newUrl")
            webView.loadUrl(viewUrl(newUrl))
            currentLoadedUrl = newUrl
        }
    }

    /**
     * Handle low memory conditions
     */
    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "onLowMemory called - trying to free resources")
        
        // Only clear cache, avoid more aggressive cleanup
        _binding?.webView?.clearCache(true)
    }
    
    /**
     * Hide system bars for fullscreen immersive experience
     */
    private fun hideSystemBars() {
        activity?.window?.let { window ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Modern API for Android 11+ (API 30+)
                WindowCompat.setDecorFitsSystemWindows(window, false)
                window.insetsController?.apply {
                    hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                // Fallback to deprecated API for older versions
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
            }
        }
    }
    
    /**
     * Show system bars when exiting fullscreen.
     *
     * The window is put back into the edge-to-edge layout the Activity established with
     * enableEdgeToEdge(), which is what the rest of the UI is built for: the AppBarLayout
     * carries fitsSystemWindows so it grows under the status bar, and MainActivity pads
     * the WebView container by the bottom system-bar inset itself. Passing true here
     * instead would leave the window in a mode the Activity never asked for, for the rest
     * of its life, since nothing else sets this flag.
     */
    private fun showSystemBars() {
        activity?.window?.let { window ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Modern API for Android 11+ (API 30+)
                WindowCompat.setDecorFitsSystemWindows(window, false)
                window.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            } else {
                // Fallback to deprecated API for older versions
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
    }

    /**
     * While fullscreen, keep the window clear of the display cutout (punch-hole/notch)
     * so the page's video and Frigate's own player controls are never obscured by it.
     * The system letterboxes the cutout edge. No-op below API 28; safe on devices
     * without a cutout.
     */
    private fun applyFullscreenCutoutMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val window = activity?.window ?: return
        if (savedCutoutMode == null) savedCutoutMode = window.attributes.layoutInDisplayCutoutMode
        // SHORT_EDGES so the window extends into the cutout and the displayCutout inset
        // is reported to our fullscreen view; the inset listener there pads the content
        // back into the safe area (reliable across OEMs, unlike relying on NEVER).
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    /** Restore the window's original display-cutout mode after leaving fullscreen. */
    private fun restoreCutoutMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val window = activity?.window ?: return
        val prev = savedCutoutMode ?: return
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = prev }
        savedCutoutMode = null
    }

    /**
     * Switch the WebView's mixed-content policy based on whether the current page is
     * internal (LAN/private IP) or external (public HTTPS). Internal pages may embed
     * plain-HTTP stream endpoints; external pages must stay strict to prevent MITM.
     */
    private fun applyMixedContentModeFor(url: String) {
        val webView = _binding?.webView ?: return
        webView.settings.mixedContentMode = if (UrlUtils.isPrivateIpUrl(url)) {
            WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        } else {
            WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
    }

    /**
     * Whether [host] (the bare host in an HTTP-auth challenge) corresponds to
     * one of the user's configured Frigate URLs. Used to decide whether to
     * auto-reply with stored credentials — challenges from any other host get
     * the default behaviour so we don't leak credentials.
     */
    private fun isConfiguredHost(host: String): Boolean {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(requireContext())
        val configured = listOfNotNull(
            prefs.getString("internal_url", null),
            prefs.getString("external_url", null),
        ).mapNotNull { runCatching { java.net.URI(it).host?.lowercase() }.getOrNull() }
        return host.lowercase() in configured
    }

    /**
     * Prompt user to pick a new client cert, then provide it to the request.
     *
     * Every path that fails to produce a certificate calls [ClientCertRequest.ignore]
     * rather than `cancel`. Cancelling makes the WebView remember the refusal for that
     * host and port and never raise the request again, which outlives the app process:
     * one dismissed picker would permanently stop the certificate from being presented,
     * however many times the user picks a valid one afterwards. Ignoring fails only the
     * load in front of us and leaves the next attempt free to ask again.
     */
    private fun promptForNewCertificate(request: ClientCertRequest?) {
        val act = activity
        if (act == null) {
            Log.e(TAG, "Activity not available for certificate selection")
            request?.ignore()
            return
        }
        clientCertManager.promptForCertificate(act, request) { alias ->
            if (alias != null) {
                clientCertManager.provideCertificate(request, alias) { failedRequest ->
                    act.runOnUiThread { failedRequest?.ignore() }
                }
            } else {
                Log.w(TAG, "No certificate selected")
                request?.ignore()
            }
        }
    }
}

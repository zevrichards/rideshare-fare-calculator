package com.ridesharefarecalc.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.ridesharefarecalc.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Opt-in detector for driver actions:
 * - Confirms pickup & tracks active trip lifecycle.
 * - Auto-accepts or auto-rejects incoming trip requests by pickup distance thresholds (when Snipe Mode is enabled).
 * - Manages cross-app online/offline toggling upon trip start and after payment dismissal.
 *
 * Scoped via res/xml/accessibility_service_config.xml:
 * - TTRS Driver: production.ttrides.driver
 * - AllRiDi Driver: product.allridi.driver
 */
class RideTriggerAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "RideTrigger"

        // View IDs for UI node matching
        private const val START_RIDE_BTN_ID = "driverStartRideBtn"
        private const val DROP_ADDRESS_ID = "textViewCustomerDropAddress"
        private const val TTRS_MENU_BTN_ID = "menuBtn"

        // Screen text markers indicating an active ride is underway
        private val RIDE_ACTIVE_MARKERS = listOf("Distance Covered", "Distance Driven")

        // Screen text markers indicating a completed trip payment summary
        private val RIDE_ENDED_MARKERS_BY_PACKAGE = mapOf(
            "production.ttrides.driver" to listOf("Ride Complete"),
            "product.allridi.driver" to listOf("Form of payment", "Trip fare"),
        )

        // Text labels on buttons that dismiss the payment/summary screen
        private val PAYMENT_DISMISS_BUTTON_TEXTS = listOf(
            "Done", "Close", "OK", "Submit", "Collect Payment", "Complete"
        )

        // Text markers indicating driver has returned to main home/map screen
        private val HOME_MAP_MARKERS = listOf(
            "Online", "OFFLINE", "Go Offline", "Go Online", "Searching for rides"
        )

        // Internal rate card mapping
        private val RATE_CARD_ID_BY_PACKAGE = mapOf(
            "production.ttrides.driver" to "ttrs",
            "product.allridi.driver" to "allridi",
        )

        // TTRS's splash screen alone can take ~4s after launchApp, so budget by time, not attempts.
        private const val TOGGLE_TIMEOUT_MS = 15_000L
        private const val NAV_BUTTON_TIMEOUT_MS = 8_000L
        private const val POST_CLOSE_WATCH_MS = 120_000L

        // The icon-only navigation arrow on each app's ride-active screen (ids taken from
        // the clickable-node dump logged at ride start).
        private val NAV_BUTTON_ID_BY_PACKAGE = mapOf(
            "production.ttrides.driver" to "buttonDriverNavigation",
            "product.allridi.driver" to "buttonDriverNavigationEndRide",
        )

        private val surgeTextPattern = Regex("""^[xX×]\s*(\d+(\.\d+)?)$""")

        // Allridi's incoming-request screen shows the surge as a standalone "x1.1" text.
        fun parseSurgeMultiplier(texts: List<String>): Double? =
            texts.firstNotNullOfOrNull { surgeTextPattern.find(it.trim())?.groupValues?.get(1)?.toDoubleOrNull() }

        const val WAZE_PACKAGE = "com.waze"
        private const val WAZE_WATCH_MS = 30_000L
        private const val WAZE_MAX_TEXTS = 80
        private const val WAZE_ESTIMATE_INTERVAL_MS = 60_000L
        private const val WAZE_LOOP_TICK_MS = 5_000L
        private const val WAZE_LOOP_GRACE_MS = 15_000L

        data class WazeMetrics(val minutes: Double, val distanceKm: Double)

        // Waze's navigation panel shows the time left and the distance left as neighbouring
        // texts: "13 min", "57 min" for short routes, "1:12 h" for long ones (e.g.
        // "7:29 PM | 1:12 h | 31 km | Via ..."), followed by "5.5 km".
        private val wazeMetricsPattern = Regex(
            """(?:(\d+):(\d{2})\s*h(?:ours?|rs?)?|(?:(\d+)\s*h(?:ours?|rs?)?\s*)?(\d+)\s*min)""" +
                """\s*[·•|\-]?\s*(\d+(?:\.\d+)?)\s*(km|mi)\b""",
            RegexOption.IGNORE_CASE,
        )

        fun parseWazeMetrics(texts: List<String>): WazeMetrics? {
            // Individual nodes first, then the whole screen joined, since the time and the
            // distance are normally separate text nodes.
            val candidates = texts + texts.joinToString(" · ") + texts.joinToString(" ")
            for (candidate in candidates) {
                val match = wazeMetricsPattern.find(candidate) ?: continue
                val groups = match.groupValues
                val minutes = if (groups[2].isNotEmpty()) {
                    groups[1].toInt() * 60.0 + groups[2].toInt()
                } else {
                    (groups[3].toIntOrNull() ?: 0) * 60.0 + groups[4].toInt()
                }
                val distance = groups[5].toDouble()
                val km = if (groups[6].equals("mi", ignoreCase = true)) distance * 1.609344 else distance
                return WazeMetrics(minutes, km)
            }
            return null
        }

        // The screen shown once a ride has been accepted and the driver is heading to the
        // rider (before the trip itself starts). Texts taken from real logs of both apps.
        fun isPickupPhaseScreen(packageName: String, texts: List<String>): Boolean = when (packageName) {
            "production.ttrides.driver" ->
                texts.any { it == "Pickup" } && texts.any { it.equals("CANCEL REQUEST", ignoreCase = true) }
            "product.allridi.driver" ->
                texts.any { it == "Drop off at" } &&
                    texts.any { it == "Arrived" || it == "Start Trip" || it == "Cancel" } &&
                    texts.none { text -> RIDE_ACTIVE_MARKERS.any { text.contains(it) } }
            else -> false
        }

        private val rideFarePattern = Regex("""^TT\$\s*(\d+(?:\.\d+)?)$""")
        private val rideIdPattern = Regex("""\(ID::\s*#?(\d+)\)""")

        // What the rider paid, from each app's end-of-ride screen (before commission).
        // TTRS: "... | 10 min | TT$39 | Please rate your experience ..."
        // Allridi: "Trip fare | TT$77 | Promotion | -TT$0 | Extra fee | Trip fare | TT$77"
        // (the last "Trip fare" is the final one).
        fun parseRideFare(packageName: String, texts: List<String>): Double? = when (packageName) {
            "production.ttrides.driver" ->
                texts.firstNotNullOfOrNull { rideFarePattern.find(it.trim())?.groupValues?.get(1)?.toDoubleOrNull() }
            "product.allridi.driver" -> {
                val labelIndex = texts.indexOfLast { it == "Trip fare" }
                if (labelIndex < 0) {
                    null
                } else {
                    texts.getOrNull(labelIndex + 1)
                        ?.let { rideFarePattern.find(it.trim()) }
                        ?.groupValues?.get(1)?.toDoubleOrNull()
                }
            }
            else -> null
        }

        // TTRS shows a unique ride id on its end-of-ride screen, which makes de-duping exact.
        fun parseRideId(texts: List<String>): String? =
            texts.firstNotNullOfOrNull { rideIdPattern.find(it)?.groupValues?.get(1) }

        private const val RIDE_FARE_DEDUPE_MS = 3 * 60_000L

        // Lets the app's UI ask the running accessibility service to flip both apps at once.
        @Volatile
        private var instance: RideTriggerAccessibilityService? = null

        // false when the accessibility service isn't running.
        fun requestSetAllAppsOnline(online: Boolean): Boolean {
            val service = instance ?: return false
            Handler(Looper.getMainLooper()).post { service.setAllAppsOnline(online) }
            return true
        }
    }

    /**
     * Tracks pending app toggling state.
     */
    private data class PendingToggle(
        val targetPackage: String,
        val searchText: String,
        val returnToPackage: String?,
        var attempts: Int = 0,
        var openedDrawer: Boolean = false,
        val pressNavOnReturn: Boolean = false,
        val startedAt: Long = SystemClock.elapsedRealtime(),
        var retryScheduled: Boolean = false,
        // Master toggles flip both apps on request and don't touch trip bookkeeping.
        val master: Boolean = false,
        val onDone: (() -> Unit)? = null,
    )

    private var pendingToggle: PendingToggle? = null
    private var offlinedPackage: String? = null
    private var lastAlertedRequestKey: String? = null
    private var requestActionInFlightKey: String? = null

    // Set once we've returned to the ride-active app after toggling the other app offline;
    // triggers a one-shot attempt to tap the "start navigation" icon button.
    private var pendingNavButtonPackage: String? = null
    private var navButtonAttempts = 0
    private var navButtonStartedAt = 0L
    private var navRetryScheduled = false

    // Surge from the most recent Allridi request screen, applied when that trip starts
    // (the surge text isn't shown on the ride-active screen).
    private var lastSeenAllridiSurge: Double? = null

    // Allridi shows a payment summary (Close) and then a rate-the-rider screen (Close again).
    private var allridiCloseClicks = 0
    private var postCloseWatchRunning = false

    // The app a ride was accepted on, from the pickup screen until the trip starts or is cancelled.
    private var acceptedPackage: String? = null
    private var pickupPackage: String? = null

    // Waze's remaining time/distance at the start of navigation, used as the trip estimate
    // when no route estimate exists.
    private var wazeWatchRunning = false
    private var wazeMetricsApplied = false
    private var wazeEstimateLoopRunning = false
    private var wazeLastEstimateAt = 0L

    private var lastLoggedWindowKey: String? = null

    // Flag to wait for payment screen dismissal before restoring the other app online
    private var pendingPaymentDismissalPackage: String? = null

    // Runnable to automatically clear the accept lock if the offer expires before loading pickup UI
    private var resetAcceptedPackageRunnable: Runnable? = null

    private fun logBoth(message: String) {
        Log.d(TAG, message)
        DiagnosticLog.log(this, message)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        logBoth("onServiceConnected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: return
        if (packageName == WAZE_PACKAGE) {
            // With the Waze-estimate setting on, the periodic loop already reads Waze.
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                !RateCardPreference.getUseWazeEstimate(this)
            ) {
                maybeStartWazeWatch()
            }
            return
        }
        if (RATE_CARD_ID_BY_PACKAGE[packageName] == null) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> handleWindowStateChanged(event, packageName)
            AccessibilityEvent.TYPE_VIEW_CLICKED -> handleClick(event, packageName)
        }
    }

    private fun handleClick(event: AccessibilityEvent, packageName: String) {
        val source = event.source
        val viewId = source?.viewIdResourceName
        val text = source?.text?.toString()?.trim()
        val contentDesc = source?.contentDescription?.toString()?.trim()
        logBoth("click pkg=$packageName viewId=$viewId text=$text desc=$contentDesc class=${event.className}")

        val isStartRideClick = viewId == "$packageName:id/$START_RIDE_BTN_ID"
        source?.recycle()

        if (isStartRideClick) {
            logBoth("Start Ride click matched (legacy id path), package=$packageName")
            startTripIfNeeded(packageName)
            return
        }

        // Check if the user clicked a Done/Close button on the payment screen.
        // Allridi has a second "rate the rider" screen (with its own Close button) after
        // the payment summary's Close, so only the second dismiss click counts there.
        if (pendingPaymentDismissalPackage == packageName) {
            val clickedText = text ?: contentDesc ?: ""
            val isAllridi = packageName == "product.allridi.driver"
            val isDismissClick = PAYMENT_DISMISS_BUTTON_TEXTS.any { it.equals(clickedText, ignoreCase = true) } ||
                (isAllridi && contentDesc?.contains("close", ignoreCase = true) == true)
            if (isDismissClick) {
                if (isAllridi) {
                    allridiCloseClicks++
                    logBoth("Allridi dismiss click #$allridiCloseClicks ('$clickedText')")
                    if (allridiCloseClicks >= 2) {
                        triggerPendingPostPaymentOnlineToggle(packageName)
                    } else {
                        startPostCloseWatch(packageName)
                    }
                } else {
                    logBoth("Driver clicked '$clickedText' to dismiss payment screen on $packageName")
                    triggerPendingPostPaymentOnlineToggle(packageName)
                }
            }
        }
    }

    private fun handleWindowStateChanged(event: AccessibilityEvent, packageName: String) {
        val eventText = event.text?.joinToString(" | ")
        val texts = collectScreenTexts(packageName)
        val windowKey = "$packageName|${event.className}|$eventText|${describeScreen(texts)}"
        if (windowKey != lastLoggedWindowKey) {
            lastLoggedWindowKey = windowKey
            logBoth("window changed pkg=$packageName class=${event.className} text=$eventText")
            logBoth("  screen context: ${describeScreen(texts)}")
        }

        if (packageName == pendingToggle?.targetPackage) {
            performPendingToggle(packageName)
        }

        if (packageName == pendingNavButtonPackage) {
            attemptPressNavigationButton(packageName)
        }

        if (texts.any { text -> RIDE_ACTIVE_MARKERS.any { marker -> text.contains(marker) } }) {
            logBoth("Ride-active screen detected, package=$packageName")
            startTripIfNeeded(packageName, extractDropAddress(texts))
        }

        if (isRideEndedScreen(packageName, texts)) {
            logBoth("Ride-ended screen detected, package=$packageName")
            recordRideFare(packageName, texts)
            stopTripIfNeeded(packageName)
        }

        handlePickupPhase(packageName, texts)

        // If waiting for payment dismissal, check if driver has returned to the main map screen
        if (pendingPaymentDismissalPackage == packageName && isBackAtMap(packageName, texts)) {
            logBoth("Main map screen detected after payment on $packageName. Restoring other app online.")
            triggerPendingPostPaymentOnlineToggle(packageName)
        }

        // After closing Allridi's payment screen, the driver is already in the other app:
        // they want it back online, so don't wait for an Allridi screen that may never come.
        val dismissPending = pendingPaymentDismissalPackage
        if (dismissPending == "product.allridi.driver" &&
            allridiCloseClicks >= 1 &&
            packageName == otherPackage(dismissPending) &&
            texts.isNotEmpty()
        ) {
            logBoth("Driver moved to $packageName after closing the payment screen. Restoring it online.")
            triggerPendingPostPaymentOnlineToggle(dismissPending)
        }

        extractDailyEarnings(packageName, texts)?.let { amount ->
            logBoth("Daily earnings detected pkg=$packageName amount=$amount")
            DailyEarnings.record(this, packageName, amount)
        }

        // Allridi's surge is read off its request screen for the fare estimate, whether or not
        // anything acts on the request (handleIncomingRequest is gated by the snipe-mode switch).
        if (packageName == "product.allridi.driver" && detectIncomingRequestDistanceKm(packageName, texts) != null) {
            lastSeenAllridiSurge = parseSurgeMultiplier(texts) ?: 1.0
        }

        handleIncomingRequest(packageName, texts)
    }

    private var lastRecordedRideKey: String? = null
    private var lastRecordedRideAt = 0L

    // Adds the finished ride's fare (after commission) to today's earnings for that app, once.
    // The apps' own Earnings screens correct it whenever the driver opens them.
    private fun recordRideFare(packageName: String, texts: List<String>) {
        var fare = parseRideFare(packageName, texts) ?: return

        // The unique ride id (TTRS) makes de-duping exact; otherwise the fare within a few minutes.
        val rideId = parseRideId(texts)
        val key = if (rideId != null) "$packageName|$rideId" else "$packageName|$fare"
        val now = SystemClock.elapsedRealtime()
        if (key == lastRecordedRideKey && (rideId != null || now - lastRecordedRideAt < RIDE_FARE_DEDUPE_MS)) return

        // The trip's own figure from our tracking, if it was running.
        val snapshot = FareTrackingService.activeSnapshot
        val ours = snapshot?.let {
            val card = RateCardPreference.getRateCard(this, it.rateCardId)
            FareMath.calculateFare(card, it.distanceKm, it.elapsedMinutes, it.surgeMultiplier)
        }

        if (fare <= 0.0) {
            // TTRS shows TT$0 on its ride-complete screen for card rides (nothing is collected in
            // cash) and no other fare, so use our own computed figure for the ride. The driver's
            // Earnings screen corrects the day's total whenever it's opened.
            if (packageName != "production.ttrides.driver" || ours == null) return
            logBoth("Ride-complete screen shows TT$0 (card ride); using the app's own fare of ${"%.2f".format(Locale.US, ours)}")
            fare = ours
        } else if (snapshot != null && ours != null) {
            // How close our own running figure was, so long-ride accuracy can be checked from the log.
            logBoth(
                "Fare check $packageName: app=${"%.2f".format(Locale.US, ours)} actual=${"%.2f".format(Locale.US, fare)} " +
                    "(km=${"%.2f".format(Locale.US, snapshot.distanceKm)}, " +
                    "min=${"%.1f".format(Locale.US, snapshot.elapsedMinutes)}, surge=x${snapshot.surgeMultiplier})",
            )
        }

        lastRecordedRideKey = key
        lastRecordedRideAt = now
        val total = DailyEarnings.addRide(this, packageName, fare)
        logBoth("Ride fare ${"%.2f".format(Locale.US, fare)} added to $packageName's day total (after commission): ${"%.2f".format(Locale.US, total)}")
    }

    // Allridi's online home screen shows just "ON" (offline: "OFF"), none of the markers.
    private fun isBackAtMap(packageName: String, texts: List<String>): Boolean {
        val atMap = texts.any { text -> HOME_MAP_MARKERS.any { marker -> text.contains(marker, ignoreCase = true) } } ||
            (packageName == "product.allridi.driver" && texts.any { it == "ON" || it == "OFF" })
        return atMap && !isRideEndedScreen(packageName, texts)
    }

    // The close taps and the home screen don't always produce events (a ride's log went
    // quiet for 13s after the first Close), so also poll the screen after that Close.
    private fun startPostCloseWatch(packageName: String) {
        if (postCloseWatchRunning) return
        postCloseWatchRunning = true
        val deadline = SystemClock.elapsedRealtime() + POST_CLOSE_WATCH_MS
        var lastContext: String? = null
        var dumpedClickables = false
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (pendingPaymentDismissalPackage != packageName || SystemClock.elapsedRealtime() > deadline) {
                    postCloseWatchRunning = false
                    return
                }
                val texts = collectScreenTexts(packageName)
                val context = describeScreen(texts)
                if (texts.isNotEmpty() && context != lastContext) {
                    lastContext = context
                    logBoth("post-close screen: $context")
                    if (!dumpedClickables) {
                        dumpedClickables = true
                        logClickableNodes("post-close $packageName")
                    }
                }
                if (isBackAtMap(packageName, texts)) {
                    postCloseWatchRunning = false
                    logBoth("Post-close watch: back at the map on $packageName. Restoring other app online.")
                    triggerPendingPostPaymentOnlineToggle(packageName)
                    return
                }
                handler.postDelayed(this, 1000)
            }
        }
        handler.postDelayed(tick, 1000)
    }

    private fun isRideEndedScreen(packageName: String, texts: List<String>): Boolean {
        val required = RIDE_ENDED_MARKERS_BY_PACKAGE[packageName] ?: return false
        return required.all { marker -> texts.any { it.contains(marker) } }
    }

    /**
     * Temporarily locks acceptedPackage to prevent double-accept race conditions,
     * but automatically clears the lock after 5 seconds if a pickup screen fails to render
     * (e.g., request expired or snagged by another driver).
     */
    private fun setAcceptedPackageWithTimeout(packageName: String) {
        acceptedPackage = packageName

        // Cancel any previous pending timeout
        resetAcceptedPackageRunnable?.let { Handler(Looper.getMainLooper()).removeCallbacks(it) }

        val runnable = Runnable {
            if (acceptedPackage == packageName && FareTrackingService.activeSnapshot == null) {
                logBoth("Accept lock timed out for $packageName (request expired or failed to open pickup screen). Clearing lock.")
                acceptedPackage = null
            }
        }
        resetAcceptedPackageRunnable = runnable
        Handler(Looper.getMainLooper()).postDelayed(runnable, 5000)
    }

    /**
     * Evaluates incoming request distance against user-configured thresholds and triggers auto-action
     * when Snipe Mode is enabled.
     *
     * - Distance < Near Threshold: Triggers "Accept"
     * - Distance > Far Threshold: Triggers "Cancel" / "Decline" / "Reject" (TTRS) or "REJECT" (AllRiDi)
     *
     * Only locks `lastAlertedRequestKey` after a click actually succeeds so animating popups
     * are retried cleanly rather than ignored.
     */
    private fun handleIncomingRequest(packageName: String, texts: List<String>) {
        // Gate auto-accept/reject behind the Snipe Mode toggle (defaults to OFF on boot/reinstall)
        if (!RateCardPreference.isSnipeModeEnabled(this)) return

        // Guard 1: Never attempt auto-accept/reject if a ride is already accepted/locked or active
        if (acceptedPackage != null || FareTrackingService.activeSnapshot != null) return

        val distanceKm = detectIncomingRequestDistanceKm(packageName, texts) ?: run {
            lastAlertedRequestKey = null
            requestActionInFlightKey = null
            return
        }

        if (packageName == "product.allridi.driver") {
            lastSeenAllridiSurge = parseSurgeMultiplier(texts) ?: 1.0
        }

        val key = "$packageName:$distanceKm"
        if (key == lastAlertedRequestKey || key == requestActionInFlightKey) return

        val farThresholdKm = RateCardPreference.getFarRequestThresholdKm(this)
        val nearThresholdKm = RateCardPreference.getNearRequestThresholdKm(this)

        val candidateLabels = when {
            distanceKm < nearThresholdKm -> listOf("Accept")
            distanceKm > farThresholdKm -> if (packageName == "production.ttrides.driver") {
                listOf("Cancel", "Decline", "Reject")
            } else {
                listOf("REJECT", "Decline", "Cancel")
            }
            else -> null
        } ?: run {
            lastAlertedRequestKey = key
            return
        }

        requestActionInFlightKey = key
        attemptRequestActionWithRetry(
            packageName = packageName,
            key = key,
            distanceKm = distanceKm,
            candidateLabels = candidateLabels,
            isAccept = distanceKm < nearThresholdKm,
            attempt = 1,
            maxAttempts = 6,
        )
    }

    private fun attemptRequestActionWithRetry(
        packageName: String,
        key: String,
        distanceKm: Double,
        candidateLabels: List<String>,
        isAccept: Boolean,
        attempt: Int,
        maxAttempts: Int,
    ) {

//////////////////////////////////////////////////////////////////////////////////////////////////////////////////
        // if (!RateCardPreference.isSnipeModeEnabled(this) ||
        //     acceptedPackage != null ||
        //     FareTrackingService.activeSnapshot != null
        // ) {
        //     requestActionInFlightKey = null
        //     return
        // }

        // val root = rootInActiveWindow
        // if (root != null && root.packageName?.toString() == packageName) {
        //     var clickedLabel: String? = null
        //     for (label in candidateLabels) {
        //         val actionBtn = findClickableActionButton(root, label)
        //         if (actionBtn != null) {
        //             val result = actionBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        //             actionBtn.recycle()
        //             if (result) {
        //                 clickedLabel = label 
        //                 break
        //             }
        //         }
        //     }

        //     if (clickedLabel != null) {
        //         root.recycle()
        //         lastAlertedRequestKey = key
        //         requestActionInFlightKey = null
        //         logBoth("Tapped '$clickedLabel' for $packageName (dist: ${distanceKm}km, attempt=$attempt)")
        //         if (isAccept) {
        //             setAcceptedPackageWithTimeout(packageName)
        //         }
        //         return
        //     }

        //     if (attempt >= maxAttempts) {
        //         val descriptors = mutableListOf<String>()
        //         collectClickableDescriptors(root, descriptors)
        //         logBoth(
        //             "Failed to tap ${candidateLabels.joinToString("/")} on $packageName after $attempt attempts " +
        //                 "(dist=${distanceKm}km). Clickables: ${descriptors.joinToString(" | ")}",
        //         )
        //     }
        // }
        // root?.recycle()

        // if (attempt < maxAttempts) {
        //     Handler(Looper.getMainLooper()).postDelayed({
        //         attemptRequestActionWithRetry(
        //             packageName = packageName,
        //             key = key,
        //             distanceKm = distanceKm,
        //             candidateLabels = candidateLabels,
        //             isAccept = isAccept,
        //             attempt = attempt + 1,
        //             maxAttempts = maxAttempts,
        //         )
        //     }, 300)
        // } else {
        //     // Allow subsequent window events for this request to try again rather than locking out permanently
        //     requestActionInFlightKey = null
        // }
//////////////////////////////////////////////////////////////////////////////////////////////////////////////////
    }

    private fun detectIncomingRequestDistanceKm(packageName: String, texts: List<String>): Double? =
        when (packageName) {
            "production.ttrides.driver" -> {
                val hasAccept = texts.any { it.equals("Accept", ignoreCase = true) }
                val awayText = texts.firstOrNull { kmAwayPattern.containsMatchIn(it) }
                if (hasAccept && awayText != null) {
                    kmAwayPattern.find(awayText)?.groupValues?.get(1)?.toDoubleOrNull()
                } else {
                    null
                }
            }
            "product.allridi.driver" -> {
                val hasAccept = texts.any { it.equals("Accept", ignoreCase = true) }
                val hasReject = texts.any { it.equals("REJECT", ignoreCase = true) }
                val kmText = texts.firstOrNull { kmEntryPattern.matches(it.trim()) }
                if (hasAccept && hasReject && kmText != null) {
                    parseCurrency(kmText)
                } else {
                    null
                }
            }
            else -> null
        }

    private fun startTripIfNeeded(packageName: String, screenDropAddress: String? = null) {
        if (FareTrackingService.activeSnapshot != null) {
            logBoth("Ignoring: a trip is already active")
            return
        }

        val dropAddress = screenDropAddress ?: findDropAddress(packageName)
        logBoth("dropAddress=$dropAddress")
        logClickableNodes("ride start $packageName")

        RateCardPreference.setSelectedRateCardId(this, RATE_CARD_ID_BY_PACKAGE.getValue(packageName))

        if (packageName == "product.allridi.driver") {
            lastSeenAllridiSurge?.let { surge ->
                RateCardPreference.setSurgeMultiplier(this, surge)
                logBoth("Applied Allridi surge x$surge from the request screen")
            }
            lastSeenAllridiSurge = null
        }

        ContextCompat.startForegroundService(this, Intent(this, FareTrackingService::class.java))

        val useWazeEstimate = RateCardPreference.getUseWazeEstimate(this)
        if (useWazeEstimate) {
            logBoth("Using Waze for the trip estimate (skipping the Places/Routes lookup)")
            wazeLastEstimateAt = 0L
            startWazeEstimateLoop()
        } else if (!dropAddress.isNullOrBlank()) {
            geocodeAndAttach(dropAddress)
        }

        acceptedPackage = null
        pickupPackage = null
        wazeMetricsApplied = false

        val otherPkg = otherPackage(packageName)
        if (otherPkg != null) {
            if (offlinedPackage == otherPkg) {
                // Already taken offline when the ride was accepted; just press the arrow.
                armNavButton(packageName)
            } else {
                triggerToggle(target = otherPkg, searchText = "ON", returnTo = packageName, pressNavOnReturn = true)
            }
        }
    }

    // Takes the other app offline as soon as a ride is accepted (the pickup screen appears),
    // and brings it back if the ride goes away before the trip starts.
    private fun handlePickupPhase(packageName: String, texts: List<String>) {
        if (FareTrackingService.activeSnapshot != null) return

        if (isPickupPhaseScreen(packageName, texts)) {
            if (pickupPackage == packageName) return
            val otherPkg = otherPackage(packageName) ?: return
            pickupPackage = packageName
            acceptedPackage = packageName
            logBoth("Ride accepted on $packageName (pickup screen). Taking $otherPkg offline.")
            triggerToggle(target = otherPkg, searchText = "ON", returnTo = packageName)
            return
        }

        if (pickupPackage == packageName && isBackAtMap(packageName, texts)) {
            pickupPackage = null
            acceptedPackage = null
            val toBringOnline = offlinedPackage ?: otherPackage(packageName) ?: return
            logBoth("Ride on $packageName ended before it started. Restoring $toBringOnline online.")
            triggerToggle(target = toBringOnline, searchText = "OFF", returnTo = packageName)
        }
    }

    /**
     * Stops active trip fare recording immediately, but defers toggling the competing app 
     * back online until the driver taps 'Done/Close' or returns to the main map screen.
     */
    private fun stopTripIfNeeded(justEndedPackage: String) {
        if (FareTrackingService.activeSnapshot == null) {
            return
        }

        logBoth("Stopping trip calculation (payment summary detected on $justEndedPackage)")
        val stopIntent = Intent(this, FareTrackingService::class.java).apply {
            action = FareTrackingService.ACTION_STOP
        }
        startService(stopIntent)

        // Set pending dismissal flag so we wait for driver to close the summary screen
        pendingPaymentDismissalPackage = justEndedPackage
        allridiCloseClicks = 0
        acceptedPackage = null
        pickupPackage = null
        wazeMetricsApplied = false
    }

    /**
     * Restores the secondary app online once payment screen dismissal is confirmed.
     */
    private fun triggerPendingPostPaymentOnlineToggle(justEndedPackage: String) {
        pendingPaymentDismissalPackage = null
        val toBringOnline = offlinedPackage ?: otherPackage(justEndedPackage)
        if (toBringOnline != null) {
            logBoth("Restoring $toBringOnline online post-payment dismissal")
            triggerToggle(target = toBringOnline, searchText = "OFF", returnTo = justEndedPackage)
        }
    }

    private fun triggerToggle(
        target: String,
        searchText: String,
        returnTo: String?,
        pressNavOnReturn: Boolean = false,
        master: Boolean = false,
        onDone: (() -> Unit)? = null,
    ) {
        logBoth("Foregrounding $target to tap its '$searchText' toggle")
        pendingToggle = PendingToggle(
            targetPackage = target,
            searchText = searchText,
            returnToPackage = returnTo,
            pressNavOnReturn = pressNavOnReturn,
            master = master,
            onDone = onDone,
        )
        launchApp(target)
    }

    private fun otherPackage(packageName: String): String? = when (packageName) {
        "production.ttrides.driver" -> "product.allridi.driver"
        "product.allridi.driver" -> "production.ttrides.driver"
        else -> null
    }

    private fun launchApp(packageName: String) {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null) {
            logBoth("launchApp: no launch intent for $packageName")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        logBoth("launchApp: launched $packageName")
    }

    /**
     * Executes online/offline toggles with robust delays for navigation drawer animations.
     */
    private fun performPendingToggle(packageName: String) {
        val pending = pendingToggle ?: return
        pending.attempts++

        val root = rootInActiveWindow
        if (root == null) {
            logBoth("toggle: no root for $packageName (attempt ${pending.attempts})")
            retryOrGiveUp(pending)
            return
        }

        // Look for the toggle on the current screen before touching the menu button: TTRS's
        // drawer is often still open from last time, and tapping the menu button then would
        // close it instead of opening it.
        val toggleNode = findToggleNode(root, pending.searchText, packageName)
        // The label shows the app's current state, so the opposite label means it's already
        // where we want it (e.g. the driver took it offline by hand first).
        val oppositeText = if (pending.searchText == "ON") "OFF" else "ON"
        val alreadyThereNode = if (toggleNode == null) findToggleNode(root, oppositeText, packageName) else null

        // TTRS's home screen has a big GO ONLINE button while it's offline. The button can still
        // be in the tree behind an open drawer, where clicking it fails (result=false) -- that
        // once left TTRS offline while the app believed it was done. So it's only used when the
        // drawer toggle isn't on screen, and only counts if the click actually lands.
        if (toggleNode == null && alreadyThereNode == null && packageName == "production.ttrides.driver") {
            val goOnlineBtn = findClickableActionButton(root, "GO ONLINE")
            if (goOnlineBtn != null) {
                if (pending.searchText == "OFF") {
                    val result = goOnlineBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    logBoth("toggle: tapped 'GO ONLINE' for $packageName (attempt ${pending.attempts}), result=$result")
                    goOnlineBtn.recycle()
                    if (result) {
                        root.recycle()
                        finishToggle(pending, packageName)
                        return
                    }
                    logBoth("toggle: GO ONLINE click didn't land, falling back to the drawer toggle")
                } else {
                    goOnlineBtn.recycle()
                    logBoth("toggle: $packageName already offline (GO ONLINE showing), nothing to tap (attempt ${pending.attempts})")
                    root.recycle()
                    finishToggle(pending, packageName)
                    return
                }
            }
        }

        // Handle opening TTRS side navigation drawer
        if (toggleNode == null && alreadyThereNode == null &&
            packageName == "production.ttrides.driver" && !pending.openedDrawer
        ) {
            val menuBtn = root.findAccessibilityNodeInfosByViewId("$packageName:id/$TTRS_MENU_BTN_ID")?.firstOrNull()
            if (menuBtn != null) {
                menuBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                menuBtn.recycle()
                pending.openedDrawer = true
                logBoth("toggle: opened TTRS drawer (attempt ${pending.attempts}), awaiting menu animation...")
                root.recycle()

                // Allow 400ms for drawer animation before scanning for toggle
                Handler(Looper.getMainLooper()).postDelayed({
                    performPendingToggle(packageName)
                }, 400)
                return
            } else {
                logBoth("toggle: TTRS menuBtn not found yet (attempt ${pending.attempts})")
            }
        }
        root.recycle()

        if (toggleNode != null) {
            val result = toggleNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            toggleNode.recycle()
            logBoth(
                "toggle: tapped '${pending.searchText}' for $packageName (attempt ${pending.attempts}), result=$result",
            )
            finishToggle(pending, packageName)
            return
        }

        if (alreadyThereNode != null) {
            alreadyThereNode.recycle()
            logBoth("toggle: $packageName already shows '$oppositeText', nothing to tap (attempt ${pending.attempts})")
            finishToggle(pending, packageName)
            return
        }

        logBoth("toggle: '${pending.searchText}' not found for $packageName (attempt ${pending.attempts})")
        if (pending.attempts == 3 || pending.attempts % 8 == 0) {
            logBoth("toggle: screen while waiting: ${describeScreen(collectScreenTexts(packageName))}")
        }
        retryOrGiveUp(pending)
    }

    private fun finishToggle(pending: PendingToggle, packageName: String) {
        pendingToggle = null
        if (!pending.master) {
            offlinedPackage = if (pending.searchText == "ON") packageName else null
        }
        returnToOriginalApp(pending)
    }

    private fun returnToOriginalApp(pending: PendingToggle) {
        val onDone = pending.onDone
        if (onDone != null) {
            Handler(Looper.getMainLooper()).postDelayed({ onDone() }, 1500)
            return
        }
        val returnTo = pending.returnToPackage ?: return
        val pressNavOnReturn = pending.pressNavOnReturn
        Handler(Looper.getMainLooper()).postDelayed({
            launchApp(returnTo)
            if (pressNavOnReturn) armNavButton(returnTo)
        }, 1500)
    }

    private fun armNavButton(packageName: String) {
        pendingNavButtonPackage = packageName
        navButtonAttempts = 0
        navButtonStartedAt = SystemClock.elapsedRealtime()
        // Window events aren't guaranteed to arrive (none did when the other app was
        // already offline), so kick off the first attempt ourselves.
        navRetryScheduled = true
        Handler(Looper.getMainLooper()).postDelayed({
            navRetryScheduled = false
            if (pendingNavButtonPackage == packageName) attemptPressNavigationButton(packageName)
        }, 700)
    }

    // Flips both apps to the same state in turn (Allridi, then TTRS), then returns here.
    private fun setAllAppsOnline(online: Boolean) {
        if (pendingToggle != null) {
            logBoth("Master toggle ignored: another toggle is still in progress")
            return
        }
        // The labels show each app's current state: tap "OFF" to go online, "ON" to go offline.
        val text = if (online) "OFF" else "ON"
        logBoth("Master toggle: taking both apps ${if (online) "online" else "offline"}")
        triggerToggle(
            target = "product.allridi.driver",
            searchText = text,
            returnTo = null,
            master = true,
            onDone = {
                triggerToggle(
                    target = "production.ttrides.driver",
                    searchText = text,
                    returnTo = null,
                    master = true,
                    onDone = { launchApp(applicationContext.packageName) },
                )
            },
        )
    }

    private fun retryOrGiveUp(pending: PendingToggle) {
        if (SystemClock.elapsedRealtime() - pending.startedAt >= TOGGLE_TIMEOUT_MS) {
            logBoth("toggle: giving up for ${pending.targetPackage} after ${pending.attempts} attempts")
            pendingToggle = null
            returnToOriginalApp(pending)
            return
        }
        if (pending.retryScheduled) return
        pending.retryScheduled = true
        Handler(Looper.getMainLooper()).postDelayed({
            pending.retryScheduled = false
            if (pendingToggle === pending) {
                performPendingToggle(pending.targetPackage)
            }
        }, 500)
    }

    /**
     * One-shot (with retries) attempt to tap the icon-only "start navigation" button on the
     * ride-active screen, after we've returned from toggling the other app offline.
     */
    private fun attemptPressNavigationButton(packageName: String) {
        navButtonAttempts++
        val root = rootInActiveWindow
        val buttonId = NAV_BUTTON_ID_BY_PACKAGE[packageName]

        if (root != null && buttonId != null && root.packageName?.toString() == packageName) {
            val matches = root.findAccessibilityNodeInfosByViewId("$packageName:id/$buttonId")
            val navBtn = matches?.firstOrNull { it.isClickable }
            matches?.filter { it !== navBtn }?.forEach { it.recycle() }
            if (navBtn != null) {
                val result = navBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                navBtn.recycle()
                root.recycle()
                logBoth("navBtn: tapped navigation button for $packageName (attempt $navButtonAttempts), result=$result")
                pendingNavButtonPackage = null
                return
            }
        }

        if (SystemClock.elapsedRealtime() - navButtonStartedAt >= NAV_BUTTON_TIMEOUT_MS) {
            val descriptors = mutableListOf<String>()
            if (root != null) collectClickableDescriptors(root, descriptors)
            logBoth("navBtn: giving up for $packageName after $navButtonAttempts attempts. Clickables: ${descriptors.joinToString(" | ")}")
            root?.recycle()
            pendingNavButtonPackage = null
            return
        }

        root?.recycle()
        if (navRetryScheduled) return
        navRetryScheduled = true
        Handler(Looper.getMainLooper()).postDelayed({
            navRetryScheduled = false
            if (pendingNavButtonPackage == packageName) {
                attemptPressNavigationButton(packageName)
            }
        }, 500)
    }

    private fun logClickableNodes(tag: String) {
        val root = rootInActiveWindow ?: return
        val descriptors = mutableListOf<String>()
        collectClickableDescriptors(root, descriptors)
        root.recycle()
        logBoth("clickables ($tag): ${descriptors.joinToString(" | ")}")
    }

    private fun collectClickableDescriptors(node: AccessibilityNodeInfo, out: MutableList<String>) {
        if (out.size >= 30) return
        if (node.isClickable) {
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            val cls = node.className?.toString()?.substringAfterLast('.')
            out.add(
                "class=$cls id=${node.viewIdResourceName} desc=${node.contentDescription} " +
                    "text=${node.text} bounds=${bounds.flattenToString()} children=${node.childCount}",
            )
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectClickableDescriptors(child, out)
            child.recycle()
        }
    }

    private fun findClickableActionButton(root: AccessibilityNodeInfo, buttonText: String): AccessibilityNodeInfo? {
        val matches = root.findAccessibilityNodeInfosByText(buttonText) ?: return null
        for (match in matches) {
            val ownText = match.text?.toString()?.trim()
            val descText = match.contentDescription?.toString()?.trim()
            if (ownText.equals(buttonText, ignoreCase = true) || descText.equals(buttonText, ignoreCase = true)) {
                var current: AccessibilityNodeInfo? = match
                var depth = 0
                while (current != null && depth < 6) {
                    if (current.isClickable) {
                        return current
                    }
                    val parent = current.parent
                    if (current !== match) current.recycle()
                    current = parent
                    depth++
                }
                match.recycle()
            } else {
                match.recycle()
            }
        }
        return null
    }

    private fun findToggleNode(root: AccessibilityNodeInfo, text: String, packageName: String): AccessibilityNodeInfo? {
        val matches = root.findAccessibilityNodeInfosByText(text) ?: return null
        for (match in matches) {
            val ownText = match.text?.toString()?.trim()
            val isMatch = if (packageName == "production.ttrides.driver") {
                ownText?.endsWith(" $text", ignoreCase = true) == true || ownText.equals(text, ignoreCase = true)
            } else {
                ownText.equals(text, ignoreCase = true)
            }
            if (!isMatch) {
                match.recycle()
                continue
            }

            var current: AccessibilityNodeInfo? = match
            var depth = 0
            while (current != null && depth < 6) {
                if (current.isClickable) {
                    return current
                }
                val parent = current.parent
                if (current !== match) current.recycle()
                current = parent
                depth++
            }
            match.recycle()
        }
        return null
    }

    // Events from a background app (TTRS fires constantly) arrive while the other app is on
    // screen; reading the active window then would attribute that screen to the wrong app.
    private fun collectScreenTexts(packageName: String, limit: Int = 12): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val texts = mutableListOf<String>()
        try {
            if (root.packageName?.toString() != packageName) return emptyList()
            collectText(root, texts, limit)
        } finally {
            root.recycle()
        }
        return texts
    }

    private fun describeScreen(texts: List<String>): String =
        if (texts.isEmpty()) "(no visible text found)" else texts.take(12).joinToString(" | ")

    private val kmEntryPattern = Regex("""^\d+(\.\d+)?\s*km$""")
    private val kmAwayPattern = Regex("""(\d+(\.\d+)?)\s*km\s*away""", RegexOption.IGNORE_CASE)

    private fun extractDropAddress(texts: List<String>): String? {
        val dropOffLabelIndex = texts.indexOfFirst { it.equals("Drop off at", ignoreCase = true) }
        if (dropOffLabelIndex >= 0 && dropOffLabelIndex + 1 < texts.size) {
            return texts[dropOffLabelIndex + 1]
        }

        val kmIndex = texts.indexOfFirst { kmEntryPattern.matches(it.trim()) }
        if (kmIndex <= 0) return null
        // With no destination set the preceding text is a label, not an address.
        val candidate = texts[kmIndex - 1]
        if (RIDE_ACTIVE_MARKERS.any { candidate.contains(it) } || candidate.equals("Enter Destination", ignoreCase = true)) {
            return null
        }
        return candidate
    }

    private fun extractDailyEarnings(packageName: String, texts: List<String>): Double? =
        when (packageName) {
            "product.allridi.driver" -> extractAllridiDailyEarnings(texts)
            "production.ttrides.driver" -> extractTtrsDailyEarnings(texts)
            else -> null
        }

    private fun extractAllridiDailyEarnings(texts: List<String>): Double? {
        val todayLabel = SimpleDateFormat("EEE, dd/MM", Locale.US).format(Date())
        val labelIndex = texts.indexOfFirst { it.equals(todayLabel, ignoreCase = true) }
        if (labelIndex < 0 || labelIndex + 1 >= texts.size) return null
        return parseCurrency(texts[labelIndex + 1])
    }

    private fun extractTtrsDailyEarnings(texts: List<String>): Double? {
        val headingIndex = texts.indexOfFirst {
            it.contains("today", ignoreCase = true) && it.contains("earning", ignoreCase = true)
        }
        if (headingIndex <= 0) return null
        return parseCurrency(texts[headingIndex - 1])
    }

    private fun parseCurrency(text: String): Double? =
        Regex("""[\d,]+(\.\d+)?""").find(text)?.value?.replace(",", "")?.toDoubleOrNull()

    private fun collectText(node: AccessibilityNodeInfo, out: MutableList<String>, limit: Int = 12) {
        if (out.size >= limit) return
        val text = node.text?.toString()?.trim()
        if (!text.isNullOrEmpty()) out.add(text)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectText(child, out, limit)
            child.recycle()
        }
    }

    // When Waze comes to the foreground mid-trip and no route estimate exists, read its
    // remaining time/distance (right after navigation starts that's the whole trip) and hand
    // it to the fare service. Polls because Waze's panel can fill in after its window opens.
    private fun maybeStartWazeWatch() {
        // Reads Waze once per trip even when an estimate already exists (logged, not applied),
        // so what Waze actually shows can be verified from the diagnostic log.
        if (FareTrackingService.activeSnapshot == null || wazeMetricsApplied || wazeWatchRunning) return
        wazeWatchRunning = true
        val deadline = SystemClock.elapsedRealtime() + WAZE_WATCH_MS
        var screensLogged = 0
        var lastContext: String? = null
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (FareTrackingService.activeSnapshot == null || wazeMetricsApplied ||
                    SystemClock.elapsedRealtime() > deadline
                ) {
                    wazeWatchRunning = false
                    return
                }
                val texts = collectScreenTexts(WAZE_PACKAGE, WAZE_MAX_TEXTS)
                val metrics = parseWazeMetrics(texts)
                if (metrics != null) {
                    wazeWatchRunning = false
                    wazeMetricsApplied = true
                    val hasEstimate = FareTrackingService.activeSnapshot?.estimatedDistanceKm != null
                    logBoth(
                        "Waze metrics detected: time=${metrics.minutes} min, dist=${metrics.distanceKm} km " +
                            if (hasEstimate) "(trip already has an estimate, not applying)" else "(applying as the estimate)",
                    )
                    if (!hasEstimate) sendWazeMetrics(metrics, override = false)
                    return
                }
                val context = describeScreen(texts)
                if (texts.isNotEmpty() && context != lastContext && screensLogged < 3) {
                    lastContext = context
                    screensLogged++
                    logBoth("waze screen (no metrics yet): $context")
                }
                handler.postDelayed(this, 1000)
            }
        }
        handler.postDelayed(tick, 1000)
    }

    private fun sendWazeMetrics(metrics: WazeMetrics, override: Boolean) {
        startService(
            Intent(this, FareTrackingService::class.java).apply {
                action = FareTrackingService.ACTION_UPDATE_WAZE_METRICS
                putExtra(FareTrackingService.EXTRA_WAZE_KM, metrics.distanceKm)
                putExtra(FareTrackingService.EXTRA_WAZE_MINUTES, metrics.minutes)
                putExtra(FareTrackingService.EXTRA_WAZE_OVERRIDE, override)
            },
        )
    }

    // "Use Waze for the estimate": for the whole trip, whenever Waze is the screen showing,
    // read its remaining time/distance and refresh the estimate -- straight away at first,
    // then at most once a minute. (Reading is only possible while Waze is on screen.)
    private fun startWazeEstimateLoop() {
        if (wazeEstimateLoopRunning) return
        wazeEstimateLoopRunning = true
        val startedAt = SystemClock.elapsedRealtime()
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                // The trip's snapshot appears a moment after the service starts, so don't
                // treat "no trip yet" as "trip over" right away.
                val tripOver = FareTrackingService.activeSnapshot == null && now - startedAt > WAZE_LOOP_GRACE_MS
                if (tripOver || !RateCardPreference.getUseWazeEstimate(this@RideTriggerAccessibilityService)) {
                    wazeEstimateLoopRunning = false
                    return
                }
                if (wazeLastEstimateAt == 0L || now - wazeLastEstimateAt >= WAZE_ESTIMATE_INTERVAL_MS) {
                    val metrics = parseWazeMetrics(collectScreenTexts(WAZE_PACKAGE, WAZE_MAX_TEXTS))
                    if (metrics != null) {
                        wazeLastEstimateAt = now
                        logBoth("Waze estimate updated: remaining ${metrics.minutes} min, ${metrics.distanceKm} km")
                        sendWazeMetrics(metrics, override = true)
                    }
                }
                handler.postDelayed(this, WAZE_LOOP_TICK_MS)
            }
        }
        handler.postDelayed(tick, WAZE_LOOP_TICK_MS)
    }

    private fun findDropAddress(packageName: String): String? {
        val root = rootInActiveWindow ?: return null
        try {
            val nodes = root.findAccessibilityNodeInfosByViewId("$packageName:id/$DROP_ADDRESS_ID")
            val text = nodes?.firstOrNull()?.text?.toString()
            nodes?.forEach { it.recycle() }
            return text
        } finally {
            root.recycle()
        }
    }

    private fun geocodeAndAttach(address: String) {
        val apiKey = BuildConfig.GOOGLE_ROUTES_API_KEY
        if (apiKey.isEmpty()) {
            logBoth("geocodeAndAttach: no API key configured, skipping")
            return
        }

        Thread {
            val location = PlacesApiClient.searchText(address, apiKey)
            logBoth("geocodeAndAttach: resolved=$location")
            if (location != null) {
                val intent = Intent(this, FareTrackingService::class.java).apply {
                    action = FareTrackingService.ACTION_SET_DESTINATION
                    putExtra(FareTrackingService.EXTRA_DEST_LAT, location.latitude)
                    putExtra(FareTrackingService.EXTRA_DEST_LNG, location.longitude)
                }
                startService(intent)
            }
        }.start()
    }

    override fun onInterrupt() {}
}
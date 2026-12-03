package com.asksakis.freegate.notifications

import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Decides whether an incoming Frigate WebSocket message should surface as a
 * user-visible notification. Pure data logic so it can be unit-tested without a device.
 */
class AlertFilter(
    private val allowAlerts: Boolean,
    private val allowDetections: Boolean,
    /**
     * Cameras the user wants notifications from. Interpretation depends on
     * [cameraPickerOpened]:
     *   - empty + picker never opened → legacy "no filter" semantics; everything passes.
     *   - empty + picker opened → user explicitly deselected all; mute everything.
     *   - non-empty → only listed cameras pass.
     */
    private val cameraAllowlist: Set<String>,
    private val cameraPickerOpened: Boolean = false,
    /**
     * Allowed zones stored as `"camera:zone"` pairs. Same opened-or-not split as
     * cameras. When non-empty, a camera with **no** entries in the list is
     * pass-through (zones aren't filtered for it — keeps mixed setups working).
     * Per-camera entries require at least one match against the review's zones.
     */
    private val zoneAllowlist: Set<String> = emptySet(),
    private val zonePickerOpened: Boolean = false,
    /**
     * Unix epoch seconds when the user last changed enable / cameras / zones / severities.
     * Drop events whose `start_time` predates this — they belong to trackers that were
     * already running before the user opted into the current configuration. 0 disables
     * the gate.
     */
    private val listeningSinceSec: Double = 0.0,
) {

    /**
     * Returns an [Alert] if the message is a new review/event the user wants to see,
     * or null if it should be dropped. Guards are split into helpers so the main
     * function stays readable and detekt's return-count rule is satisfied.
     */
    fun evaluate(topic: String, envelope: JSONObject): Alert? {
        val after = passesGate(topic, envelope) ?: return null
        val camera = after.optString("camera", "")
        val severity = severityFor(topic, after)
        val isAlert = severity == "alert"
        val id = after.optString("id", "")
        val zones = extractReviewZones(after)

        return Alert(
            id = id,
            camera = camera,
            severity = if (isAlert) Severity.ALERT else Severity.DETECTION,
            labels = extractLabels(after),
            subLabel = extractSubLabel(after),
            plate = after.optString("recognized_license_plate")
                .takeIf { it.isNotEmpty() && it != "null" },
            zones = zones,
            attributes = readAttributes(after),
            startTimeSec = after.optDouble("start_time", 0.0).takeIf { it > 0.0 },
            // Frigate sets this to 0 unless the camera has `frigate.calibration` set up;
            // treat anything below 1 as "not meaningful" and skip in the notification.
            estimatedSpeedKph = after.optDouble("current_estimated_speed", 0.0)
                .takeIf { it >= MIN_SIGNIFICANT_SPEED_KPH },
            thumbnailPath = resolveThumbnailPath(after.optJSONObject("data")),
            detectionIds = extractDetectionIds(after.optJSONObject("data")),
        )
    }

    companion object {
        private const val MIN_SIGNIFICANT_SPEED_KPH = 1.0

        /**
         * The filter for the notification settings in [prefs]. [listeningSinceSec] drops
         * reviews that started before it; 0 keeps them all.
         */
        fun fromPreferences(prefs: SharedPreferences, listeningSinceSec: Double = 0.0): AlertFilter {
            // `notify_*_total` is written by the camera/zone picker the first time it loads
            // the Frigate config. Presence (> 0) tells the filter the empty allowlist means
            // "explicit deselect all" rather than legacy "never touched", so upgraded users
            // are not silently muted.
            return AlertFilter(
                allowAlerts = prefs.getBoolean("notify_alerts", true),
                allowDetections = prefs.getBoolean("notify_detections", false),
                cameraAllowlist = prefs.getStringSet("notify_cameras", emptySet()).orEmpty(),
                cameraPickerOpened = prefs.getInt("notify_cameras_total", 0) > 0,
                zoneAllowlist = prefs.getStringSet("notify_zones", emptySet()).orEmpty(),
                zonePickerOpened = prefs.getInt("notify_zones_total", 0) > 0,
                listeningSinceSec = listeningSinceSec,
            )
        }
    }

    /**
     * Runs every reject-rule that would make us drop the message. Returns the `after`
     * payload if the alert should be delivered, or null on any miss. The many early
     * returns are intentional guard clauses; joining them would make the filter
     * harder to read, not easier.
     */
    @Suppress("ReturnCount")
    private fun passesGate(topic: String, envelope: JSONObject): JSONObject? {
        val payload = parsePayload(envelope) ?: run { reject("no-payload", topic); return null }
        val type = payload.optString("type", "")
        // Reviews lifecycle: `new` → repeated `update`s → `end`. `new` fires before
        // zones are populated, so restricting to `new` would always drop when the
        // user has a zone filter on. Accept the whole lifecycle; the per-id cooldown
        // guarantees exactly one notification per review segment.
        val accept = when (topic) {
            "reviews", "review" -> type == "new" || type == "update" || type == "end"
            else -> false
        }
        if (!accept) { reject("type=$type", topic); return null }

        // `end` events sometimes carry only `before` (the post-close snapshot). Fall back
        // to `before` so we can still read zones and deliver a notification.
        val after = payload.optJSONObject("after")
            ?: payload.optJSONObject("before")
            ?: run { reject("no-after-or-before", topic); return null }
        val camera = after.optString("camera", "")
        if (camera.isEmpty()) { reject("no-camera", topic); return null }
        if (cameraAllowlist.isEmpty()) {
            // Empty AFTER explicit deselection means "mute everything"; empty
            // because the user has never opened the picker is legacy "no filter".
            if (cameraPickerOpened) { reject("cameras-muted (empty allowlist)", topic); return null }
        } else if (camera !in cameraAllowlist) {
            reject("camera-not-allowlisted ($camera)", topic); return null
        }
        if (after.optBoolean("false_positive", false)) { reject("false-positive", topic); return null }

        val severity = severityFor(topic, after) ?: run { reject("unknown-topic-severity", topic); return null }
        val isAlert = severity == "alert"
        if (isAlert && !allowAlerts) { reject("alerts-disabled", topic); return null }
        if (!isAlert && !allowDetections) { reject("detections-disabled", topic); return null }

        if (after.optString("id", "").isEmpty()) { reject("no-id", topic); return null }

        // Frigate keeps tracking long-stationary objects (a parked car, a person sitting
        // in view) for hours. When the user enables a new zone / camera filter, those
        // long-running tracker updates would otherwise notify retroactively — drop any
        // event that started before the user's current config went live.
        val startTime = after.optDouble("start_time", 0.0)
        if (listeningSinceSec > 0.0 && startTime > 0.0 && startTime < listeningSinceSec) {
            reject("predates-config start=$startTime since=$listeningSinceSec", topic)
            return null
        }

        val zones = extractReviewZones(after)
        if (!zonesMatchAllowlist(camera, zones)) {
            reject("zones-miss camera=$camera zones=$zones", topic); return null
        }

        return after
    }

    private fun reject(reason: String, topic: String) {
        android.util.Log.d("AlertFilter", "drop topic=$topic reason=$reason")
    }

    private fun severityFor(topic: String, after: JSONObject): String? = when (topic) {
        "reviews", "review" -> after.optString("severity", "detection").lowercase()
        else -> null
    }

    private fun extractLabels(after: JSONObject): List<String> {
        val arr = after.optJSONObject("data")?.optJSONArray("objects")
            ?: after.optJSONArray("data")
        if (arr != null) {
            return List(arr.length()) { arr.optString(it) }.filter { it.isNotEmpty() }
        }
        return after.optString("label").takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty()
    }

    /**
     * The names Frigate has recognised for the objects in this review: a face, a pet named
     * by a classification model, or a sub label set through the API. Reviews list them in
     * `data.sub_labels`; there is no top-level `sub_label` on a review.
     */
    private fun extractSubLabel(after: JSONObject): String? =
        readStringArray(after.optJSONObject("data")?.optJSONArray("sub_labels"))
            .filter { it.isNotBlank() && it != "null" }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")

    /**
     * Reviews carry zone matches in `data.zones` (the zone names that elevated this
     * to a review). Events used `entered_zones` / `current_zones` — different schema.
     * Since we listen to reviews only now, `data.zones` is the only field that
     * matters.
     */
    private fun extractReviewZones(after: JSONObject): List<String> =
        readStringArray(after.optJSONObject("data")?.optJSONArray("zones"))

    /**
     * Frigate exposes thumbnails per-event only, so for a review we pick the first
     * associated detection event id from `data.detections` and fetch its thumbnail.
     */
    private fun extractDetectionIds(data: JSONObject?): List<String> {
        val array = data?.optJSONArray("detections") ?: return emptyList()
        return (0 until array.length())
            .mapNotNull { array.optString(it).takeIf { id -> id.isNotEmpty() } }
    }

    private fun resolveThumbnailPath(data: JSONObject?): String? {
        val eventId = data?.optJSONArray("detections")?.let {
            if (it.length() > 0) it.optString(0).takeIf { s -> s.isNotEmpty() } else null
        }
        return eventId?.let { "/api/events/$it/thumbnail.jpg" }
    }

    private fun zonesMatchAllowlist(camera: String, zones: List<String>): Boolean {
        if (zoneAllowlist.isEmpty()) {
            // Empty AFTER explicit deselection means "mute every zone-capable
            // review"; empty because the user has never touched the picker is
            // legacy "no filter".
            return !zonePickerOpened
        }
        val prefix = "$camera:"
        val cameraZones = zoneAllowlist.filter { it.startsWith(prefix) }
        if (cameraZones.isEmpty()) return true // no zone filter configured for this camera
        return zones.any { z -> "$camera:$z" in cameraZones }
    }

    private fun readStringArray(arr: org.json.JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return List(arr.length()) { arr.optString(it) }.filter { it.isNotEmpty() }
    }

    /**
     * Frigate's attributes field can be either a JSON object (label → confidence) or an
     * array of strings. Return the attribute *names* in either case.
     */
    private fun readAttributes(after: JSONObject): List<String> {
        after.optJSONArray("attributes")?.let { return readStringArray(it) }
        val obj = after.optJSONObject("attributes") ?: return emptyList()
        return obj.keys().asSequence().toList()
    }

    private fun parsePayload(envelope: JSONObject): JSONObject? {
        envelope.optJSONObject("payload")?.let { return it }
        val raw = envelope.optString("payload", "").takeIf { it.isNotEmpty() } ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    enum class Severity { ALERT, DETECTION }

    data class Alert(
        val id: String,
        val camera: String,
        val severity: Severity,
        val labels: List<String>,
        /** Recognised names (a face, a pet from a classification model), shown in the title. */
        val subLabel: String? = null,
        /** Recognised licence plate text, if any. */
        val plate: String? = null,
        /** Zone names the object entered or is currently in. */
        val zones: List<String> = emptyList(),
        /** Visual attributes Frigate tagged on the object (e.g. "package"). */
        val attributes: List<String> = emptyList(),
        val startTimeSec: Double?,
        /** Frigate's path-based speed estimate in km/h. Null when camera isn't calibrated. */
        val estimatedSpeedKph: Double? = null,
        /** Path component (e.g. `/api/events/<id>/thumbnail.jpg`); joined with base URL at send time. */
        val thumbnailPath: String?,
        /**
         * Ids of the tracked objects this review covers. Frigate keys its later updates
         * (recognised face, licence plate, generated description) on these rather than on
         * the review id, so they are what ties an update back to a posted notification.
         */
        val detectionIds: List<String> = emptyList(),
    )
}

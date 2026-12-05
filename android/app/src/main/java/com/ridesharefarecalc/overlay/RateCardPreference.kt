package com.ridesharefarecalc.overlay

import android.content.Context
import org.json.JSONObject

/**
 * SharedPreferences-backed rate card + surge storage, read/write natively
 * (same pattern as NavPreference). Needed because FareTrackingService and
 * NavigationInterceptActivity never touch ReactHost, so a purely
 * intercepted trip has no way to ask JS which rate card/surge is active --
 * JS writes here (via FareOverlayModule) whenever the user picks/edits a
 * card or moves the surge slider, and this is the only source of truth
 * FareTrackingService reads from.
 */
object RateCardPreference {
    private const val PREFS_NAME = "fare_overlay_prefs"
    private const val KEY_RATE_CARD_PREFIX = "rate_card_"
    private const val KEY_SELECTED_RATE_CARD_ID = "selected_rate_card_id"
    private const val KEY_SURGE_MULTIPLIER = "surge_multiplier"
    private const val KEY_OVERLAY_SCALE = "overlay_scale"
    private const val KEY_USE_WAZE_ESTIMATE = "use_waze_estimate"
    private const val KEY_FAR_REQUEST_THRESHOLD_KM = "far_request_threshold_km"
    private const val KEY_NEAR_REQUEST_THRESHOLD_KM = "near_request_threshold_km"
    private const val KEY_SNIPE_MODE_ENABLED = "snipe_mode_enabled"

    fun getRateCard(context: Context, id: String): RateCard {
        val default = RateCard.DEFAULTS.firstOrNull { it.id == id } ?: RateCard.TTRS
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_RATE_CARD_PREFIX + id, null) ?: return default
        return try {
            RateCard.withCorrections(RateCard.fromJson(JSONObject(json)))
        } catch (_: Exception) {
            default
        }
    }

    fun setRateCard(context: Context, card: RateCard) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RATE_CARD_PREFIX + card.id, card.toJson().toString())
            .apply()
    }

    fun getSelectedRateCardId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SELECTED_RATE_CARD_ID, RateCard.TTRS.id) ?: RateCard.TTRS.id
    }

    fun setSelectedRateCardId(context: Context, id: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SELECTED_RATE_CARD_ID, id)
            .apply()
    }

    fun getSelectedRateCard(context: Context): RateCard =
        getRateCard(context, getSelectedRateCardId(context))

    fun getSurgeMultiplier(context: Context): Double {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getFloat(KEY_SURGE_MULTIPLIER, 1.0f).toDouble()
    }

    fun setSurgeMultiplier(context: Context, value: Double) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_SURGE_MULTIPLIER, value.toFloat())
            .apply()
    }

    // When on, trips take their time/distance estimate from Waze's screen (refreshed about
    // once a minute while Waze is showing) instead of the Places/Routes API lookup.
    fun getUseWazeEstimate(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_USE_WAZE_ESTIMATE, false)

    fun setUseWazeEstimate(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_USE_WAZE_ESTIMATE, value)
            .apply()
    }

    // Multiplier applied to the floating overlay's text size and padding
    // (see FareOverlayView) -- read fresh each trip, same as the rate card
    // and surge multiplier above.
    fun getOverlayScale(context: Context): Double {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getFloat(KEY_OVERLAY_SCALE, 1.0f).toDouble()
    }

    fun setOverlayScale(context: Context, value: Double) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_OVERLAY_SCALE, value.toFloat())
            .apply()
    }

    // User-adjustable distance thresholds for RequestAlertOverlay's
    // incoming-request flash -- read fresh on each request, same as the
    // rate card/surge/overlay scale above.
    fun getFarRequestThresholdKm(context: Context): Double {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getFloat(KEY_FAR_REQUEST_THRESHOLD_KM, 5.0f).toDouble()
    }

    fun setFarRequestThresholdKm(context: Context, value: Double) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_FAR_REQUEST_THRESHOLD_KM, value.toFloat())
            .apply()
    }

    fun getNearRequestThresholdKm(context: Context): Double {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getFloat(KEY_NEAR_REQUEST_THRESHOLD_KM, 1.0f).toDouble()
    }

    fun setNearRequestThresholdKm(context: Context, value: Double) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_NEAR_REQUEST_THRESHOLD_KM, value.toFloat())
            .apply()
    }

    // Software gate for auto-accept/reject actions in RideTriggerAccessibilityService.
    // Defaults to false so closing the app or rebooting never arms auto-actions unexpectedly.
    fun isSnipeModeEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_SNIPE_MODE_ENABLED, false)
    }

    fun setSnipeModeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SNIPE_MODE_ENABLED, enabled)
            .apply()
    }
}
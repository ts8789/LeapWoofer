package de.meepire.leapwoofer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.edit

class AudioBoostService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): AudioBoostService = this@AudioBoostService
    }

    /**
     * What a bound UI hears about. Every callback arrives on the main thread.
     *
     * One listener, set on bind and cleared before unbind: the engine lives as long as the
     * service, and lambdas handed straight to it used to keep a stopped — or destroyed —
     * activity alive and keep drawing into it.
     */
    interface Listener {
        /** Boost, preset or enhancement changed without the UI asking: the tile. */
        fun onSettingsChanged() {}

        /** The effects engine failed or recovered; read `audioController.effectsFailed`. */
        fun onEffectsAvailabilityChanged() {}

    }

    private val binder = LocalBinder()
    lateinit var audioController: AudioController
        private set

    var listener: Listener? = null

    var boostLevel: Float = 0f
        private set

    /** False until this instance has restored the saved settings. */
    private var restored = false

    companion object {
        private const val TAG = "BoostX/Service"

        const val CHANNEL_ID = "boostx_service"
        const val NOTIFICATION_ID = 1
        const val EXTRA_BOOST = "boost_level"
        const val ACTION_STOP = "de.meepire.leapwoofer.STOP"

        @Volatile
        var isActive: Boolean = false
            private set

        const val PREFS = "BoostXPrefs"
        const val KEY_BOOST = "boost_value"
        const val KEY_PRESET = "preset_key"
        const val KEY_ENHANCE = "enhance_enabled"
        const val KEY_CALL_BOOST = "call_boost_enabled"
        const val KEY_GAMING_MODE = "gaming_mode_enabled"
        const val KEY_BOOT_START = "boot_start"
    }

    override fun onCreate() {
        super.onCreate()
        audioController = AudioController(this).apply {
            onEffectsFailed = { listener?.onEffectsAvailabilityChanged() }
            onEffectsRecovered = { listener?.onEffectsAvailabilityChanged() }
        }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundCompat()) {
            // The system refused the foreground start — a sticky restart it no longer allows from
            // the background, say. Leave quietly rather than crash the process.
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!restored) {
            restoreSavedSettings(intent)
        } else if (intent?.hasExtra(EXTRA_BOOST) == true) {
            // The quick tile toggling boost on a service that is already running.
            audioController.applyBoost(intent.getFloatExtra(EXTRA_BOOST, boostLevel))
            boostLevel = audioController.boostLevel
            savePrefs()
            listener?.onSettingsChanged()
        }
        // Any other start — the activity coming to the foreground — changes nothing. The running
        // engine is the source of truth, and the system volume is never touched from here.

        updateNotification()
        isActive = true
        return START_STICKY
    }

    /**
     * First start of this instance: bring the engine up to the saved state. A START_STICKY
     * relaunch hands us a null intent, so the prefs — not hard defaults — are the fallback.
     */
    private fun restoreSavedSettings(intent: Intent?) {
        val savedPrefs = prefs()
        val savedBoost = savedPrefs.getFloat(KEY_BOOST, 0f)
        val requestedBoost = intent?.getFloatExtra(EXTRA_BOOST, savedBoost) ?: savedBoost

        // Voicing before the boost, so the first frames are already shaped.
        audioController.setEnhanceEnabled(savedPrefs.getBoolean(KEY_ENHANCE, false))
        audioController.applyPreset(
            AudioController.Preset.fromKey(savedPrefs.getString(KEY_PRESET, null))
        )
        audioController.setFeatures(Feature.load(savedPrefs))
        audioController.setCallBoostEnabled(savedPrefs.getBoolean(KEY_CALL_BOOST, false))
        audioController.setGamingModeEnabled(savedPrefs.getBoolean(KEY_GAMING_MODE, false))
        audioController.setExperimentalRaiseThreshold(savedPrefs.getBoolean("exp_raise_threshold", false))
        audioController.setExperimentalRaiseCeiling(savedPrefs.getBoolean("exp_raise_ceiling", false))
        audioController.setExperimentalMildLimiter(savedPrefs.getBoolean("exp_mild_limiter", false))
        audioController.applyBoost(requestedBoost)
        // applyBoost() settles any stored value on today's level — read the real one back.
        boostLevel = audioController.boostLevel

        restored = true
        // A boost asked for on this very start — the quick tile — outranks the saved one.
        if (intent?.hasExtra(EXTRA_BOOST) == true && audioController.boostLevel != requestedBoost) {
            audioController.applyBoost(requestedBoost)
            boostLevel = audioController.boostLevel
            savePrefs()
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // ── Settings, driven by the UI ────────────────────────────────────────────

    fun setBoostEnabled(enabled: Boolean) {
        audioController.applyBoost(if (enabled) AudioController.BOOST_ON else 0f)
        // A boost the user just asked for is the one moment a playback kick is wanted.
        audioController.kickPlaybackIfNeeded()
        boostLevel = audioController.boostLevel
        updateNotification()
        savePrefs()
    }

    /** Boost amount from the slider, 0–10 (0 = off). */
    fun setBoostLevel(level: Float) {
        audioController.applyBoost(level)
        audioController.kickPlaybackIfNeeded()
        boostLevel = audioController.boostLevel
        updateNotification()
        savePrefs()
    }

    /** Plays through [preset], or through none when null. Cancelled features stay cancelled. */
    fun chooseMode(preset: AudioController.Preset?) {
        if (preset != null) audioController.applyPreset(preset)
        audioController.setEnhanceEnabled(preset != null)
        savePrefs()
        updateNotification()
    }

    fun setFeatureEnabled(feature: Feature, enabled: Boolean) {
        val features = audioController.features
        audioController.setFeatures(if (enabled) features + feature else features - feature)
        savePrefs()
    }

    /** Hold to compare: mutes the effects without touching any saved parameter. */
    fun setBypassed(enabled: Boolean) {
        audioController.setBypassed(enabled)
    }

    fun setCallBoostEnabled(enabled: Boolean) {
        audioController.setCallBoostEnabled(enabled)
        prefs().edit { putBoolean(KEY_CALL_BOOST, enabled) }
    }

    fun setGamingModeEnabled(enabled: Boolean) {
        audioController.setGamingModeEnabled(enabled)
        prefs().edit { putBoolean(KEY_GAMING_MODE, enabled) }
    }

    var expRaiseThreshold: Boolean
        get() = audioController.experimentalRaiseThreshold
        set(enabled) {
            audioController.setExperimentalRaiseThreshold(enabled)
            prefs().edit { putBoolean("exp_raise_threshold", enabled) }
        }

    var expRaiseCeiling: Boolean
        get() = audioController.experimentalRaiseCeiling
        set(enabled) {
            audioController.setExperimentalRaiseCeiling(enabled)
            prefs().edit { putBoolean("exp_raise_ceiling", enabled) }
        }

    var expMildLimiter: Boolean
        get() = audioController.experimentalMildLimiter
        set(enabled) {
            audioController.setExperimentalMildLimiter(enabled)
            prefs().edit { putBoolean("exp_mild_limiter", enabled) }
        }

    /** Test microphone boost — lives only in the hidden developer box. */
    var micBoostEnabled: Boolean
        get() = audioController.micBoostEnabled
        set(enabled) {
            audioController.setMicBoostEnabled(enabled)
            prefs().edit { putBoolean("mic_boost_enabled", enabled) }
        }

    // ── Plumbing ──────────────────────────────────────────────────────────────

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    /** The sound as the engine now plays it — the activity and the tile read it here. */
    private fun savePrefs() {
        prefs().edit {
            putFloat(KEY_BOOST, boostLevel)
            putBoolean(KEY_ENHANCE, audioController.enhanceEnabled)
            putString(KEY_PRESET, audioController.preset.key)
            for (feature in Feature.entries) putBoolean(feature.key, feature in audioController.features)
        }
    }

    /**
     * The foreground type has to be named at start time as well as in the manifest.
     *
     * From Android 14 it is `specialUse`. Two reasons. Android 15 forbids starting a
     * `mediaPlayback` foreground service from `BOOT_COMPLETED` for apps targeting it — it throws
     * `ForegroundServiceStartNotAllowedException`, which is what start-on-boot was doing on both
     * target devices. And `mediaPlayback` was never an honest description: this service plays
     * nothing, it holds the effect chain that processes what other apps play.
     */
    private fun foregroundType(): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        else -> 0
    }

    private fun startForegroundCompat(): Boolean = try {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), foregroundType())
        true
    } catch (e: Exception) {
        // ForegroundServiceStartNotAllowedException (API 31+) is an IllegalStateException.
        Log.w(TAG, "could not enter the foreground", e)
        false
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AudioBoostService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        val boostText = when {
            boostLevel > 0f && audioController.enhanceEnabled -> getString(
                R.string.service_boost_and_enhance,
                getString(audioController.preset.labelRes)
            )
            boostLevel > 0f -> getString(R.string.service_boost_active)
            audioController.enhanceEnabled -> getString(
                R.string.service_enhance_only,
                getString(audioController.preset.labelRes)
            )
            else -> getString(R.string.service_boost_off)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(boostText)
            .setSmallIcon(R.drawable.ic_logo_notification)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.service_stop), stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun createNotificationChannel() {
        // Channels arrived in Android 8; before it notifications need none.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.service_channel_desc)
            setShowBadge(false)
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    override fun onDestroy() {
        isActive = false
        listener = null
        audioController.release()
        super.onDestroy()
    }
}

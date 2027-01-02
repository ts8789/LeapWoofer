package de.meepire.leapwoofer

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.Handler
import android.util.Log
import android.os.Looper
import android.view.KeyEvent
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

class AudioController(private val context: Context) {

    companion object {
        /** Full scale of a stored boost: a share of *this output's* safe headroom, see [gainCeilingDb]. */
        const val MAX_BOOST_PERCENT = 10f

        /**
         * What the boost button gives. The full headroom would leave a loud master to the
         * limiter for most of its gain, and flattening a song that far costs more than the
         * extra loudness is worth.
         */
        const val BOOST_ON = 6f

        /**
         * Old builds only stored 0 or an arbitrary value and mapped every nonzero value to
         * [BOOST_ON]. The slider now uses the full 0–10 scale, so values inside it are kept as
         * the user set them; values above the scale are legacy and still map to "on".
         */
        fun migrateBoost(level: Float): Float = when {
            level <= 0f -> 0f
            level > MAX_BOOST_PERCENT -> BOOST_ON
            else -> level
        }

        private const val CHANNELS = 2

        private val ENCODING_NAMES = mapOf(
            AudioFormat.ENCODING_PCM_16BIT to "PCM 16-bit",
            AudioFormat.ENCODING_PCM_8BIT to "PCM 8-bit",
            AudioFormat.ENCODING_PCM_FLOAT to "PCM Float",
            AudioFormat.ENCODING_AC3 to "Dolby AC3",
            AudioFormat.ENCODING_E_AC3 to "Dolby Digital+",
            AudioFormat.ENCODING_DTS to "DTS",
            AudioFormat.ENCODING_DTS_HD to "DTS-HD",
            AudioFormat.ENCODING_AAC_ELD to "AAC ELD",
            AudioFormat.ENCODING_AAC_HE_V1 to "AAC HE v1",
            AudioFormat.ENCODING_AAC_HE_V2 to "AAC HE v2"
        )

        private const val CALL_POLL_INTERVAL_MS = 2000L

        /**
         * How long to wait after building the chain before pushing the tone stage again.
         *
         * The AIDL DynamicsProcessing HAL — seen on a Snapdragon 8 Elite running Android 16 —
         * rejects the first pre-EQ parameter push issued immediately after the effect opens:
         *
         *     AHAL_DynamicsProcessingLibEffects: setParameterSpecific:
         *         mContext->setPreEqBand(...) != RetCode::SUCCESS
         *
         * The framework surfaces no error for it, so the band update is simply lost. Every
         * later push succeeds, which is why this only bites the one applyAll() that follows
         * setupEffects() — after a route change that is the *only* push, and the voicing
         * would stay missing until the user happened to move a control.
         */
        private const val SETUP_SETTLE_MS = 150L
    }

    /**
     * The ready-made modes. The amounts are fixed here on purpose: the app offers a choice of
     * sounds, not controls for making one.
     */
    enum class Preset(
        val key: String,
        val labelRes: Int,
        val hintRes: Int,
        /** Shelf below 105 Hz (200 Hz on the phone's speaker), in dB. */
        val bassDb: Float,
        /** Presence, air and a cleaner low-mid, 0–1. */
        val clarity: Float,
        /** Lift where a singer's voice sits, in dB. */
        val voiceDb: Float,
        /** Multiband compression, 0–1 — see [Voicing.mbcBand]. */
        val density: Float,
        /** Stereo width, 0–1. */
        val space: Float
    ) {
        /** The reference: what listening tests prefer, and little else. */
        BALANCED("balanced", R.string.preset_balanced, R.string.preset_balanced_hint, 3.0f, 0.20f, 0f, 0.10f, 0.10f),
        ULTRA("ultra", R.string.preset_ultra, R.string.preset_ultra_hint, 4.5f, 0.55f, 0f, 0.20f, 0.40f),
        BASS("bass", R.string.preset_bass, R.string.preset_bass_hint, 7.5f, 0.30f, 0f, 0.15f, 0.20f),
        VOCAL("vocal", R.string.preset_vocal, R.string.preset_vocal_hint, 1.5f, 0.35f, 2.0f, 0.20f, 0.10f),
        MOVIE("movie", R.string.preset_movie, R.string.preset_movie_hint, 4.0f, 0.40f, 1.0f, 0.40f, 0.60f),
        NIGHT("night", R.string.preset_night, R.string.preset_night_hint, 1.5f, 0.35f, 1.0f, 0.90f, 0.10f);

        companion object {
            fun fromKey(key: String?): Preset =
                entries.firstOrNull { it.key == key } ?: BALANCED
        }
    }

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** Route/volume helper — hardware detection was removed. */
    val hardware = HardwareProfile(context)

    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var dynamicsProcessing: DynamicsProcessing? = null


    // Legacy chain — used on API < 28 where DynamicsProcessing does not exist.
    private var equalizer: Equalizer? = null
    private var virtualizer: Virtualizer? = null

    var audioSessionID: Int = 0
        private set

    private var lastDeviceId: Int? = null
    private var lastActiveDevice: AudioDeviceInfo? = null

    /** Set once the pause/play kick has been sent — it happens at most once per engine. */
    private var hasKickedPlayback = false
    private val handler = Handler(Looper.getMainLooper())

    /**
     * Plugging in headphones or connecting earbuds changes the gain budget outright, and it
     * has to be noticed by the service, not by whoever happens to have the UI open.
     */
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshRoute()
        }
    }

    /** What the open effect was last given, so only the difference has to be sent. */
    private var appliedChain: PlatformChain? = null

    /**
     * Second attempt at the whole voicing, for HALs that drop the first one.
     * Declared ahead of `init`, which already schedules it: below it this was still null then,
     * and the first start of the service never got its second attempt.
     */
    private val resendToneStage = Runnable {
        appliedChain = null
        applyDynamicsProcessing()
    }

    // Tracked per engine — one engine repeatedly succeeding must not reset the
    // other's failure count, or a persistently-failing engine can retry forever
    // without ever tripping effectsFailed (see onSetupSucceeded/scheduleRetryOrFallback).
    private var loudnessRetryAttempt = 0
    private var dpRetryAttempt = 0

    private val callStatePoller = object : Runnable {
        override fun run() {
            checkCallState()
            handler.postDelayed(this, CALL_POLL_INTERVAL_MS)
        }
    }

    // ── Live state ────────────────────────────────────────────────────────────
    var boostLevel: Float = 0f
        private set

    var preset: Preset = Preset.BALANCED
        private set
    var enhanceEnabled: Boolean = false
        private set

    /** The parts of the mode the listener has not cancelled. */
    var features: Set<Feature> = Feature.ALL
        private set

    var callBoostEnabled: Boolean = false
        private set

    // Experimental options, exposed in the hidden developer box. All off by default.
    var experimentalRaiseThreshold: Boolean = false
        private set
    var experimentalRaiseCeiling: Boolean = false
        private set
    var experimentalMildLimiter: Boolean = false
        private set

    /**
     * Gaming chain: tone, gain and the limiter on a short block, with no multiband compression
     * and no stereo widening. Compression's attack softens the transients a game needs to land
     * on time, and the widener's crossfeed smears the image positional audio depends on.
     */
    var gamingModeEnabled: Boolean = false
        private set

    /** True while the A/B "hold to compare" control is pressed — mutes every effect without touching state. */
    var bypassed: Boolean = false
        private set

    /** Effects are silent while the "hold to compare" button is pressed. */
    private val effectsSuppressed: Boolean get() = bypassed

    /** True once automatic retries are exhausted and the effects engine never attached. */
    var effectsFailed: Boolean = false
        private set

    private var wasInCallMode = false

    /** Which transducer the mix is currently going to. Decides the whole gain budget. */
    var route: HardwareProfile.Route = HardwareProfile.Route.SPEAKER
        private set

    /** How far the media volume is below its maximum on this output, in dB. */
    private var attenuationDb = 0f

    // ── Engine capability ─────────────────────────────────────────────────────

    /** The platform DynamicsProcessing engine exists from API 28. */
    val supportsAdvancedEngine: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    /**
     * True only when a limiter sits at the end of the chain. Without it every dB of make-up
     * gain is a dB of potential clipping, and the ceiling collapses accordingly.
     */
    private val limiterAvailable: Boolean
        get() = supportsAdvancedEngine && dynamicsProcessing != null

    /** Fixed make-up gain budget for the current route, in dB. */
    val gainCeilingDb: Float
        get() {
            val base = HardwareProfile.gainCeilingDb(
                route = route,
                limiterAvailable = limiterAvailable
            )
            if (!experimentalRaiseCeiling) return base
            // Experimental: a few dB more on each route. Speaker has the least mechanical margin.
            return base + when (route) {
                HardwareProfile.Route.SPEAKER -> 3f
                HardwareProfile.Route.EARPIECE -> 1.5f
                HardwareProfile.Route.WIRED, HardwareProfile.Route.USB -> 2f
                HardwareProfile.Route.BLUETOOTH, HardwareProfile.Route.BLUETOOTH_LE -> 2f
                HardwareProfile.Route.HDMI, HardwareProfile.Route.LINE -> 2f
                HardwareProfile.Route.OTHER -> 1.5f
            }
        }

    /** Clean gain the boost is currently asking for, in dB. */
    val boostGainDb: Float
        get() = boostLevel / MAX_BOOST_PERCENT * gainCeilingDb

    val isThermallyLimited: Boolean get() = false

    // Engine events, forwarded by AudioBoostService to whichever UI is bound.
    var onEffectsFailed: (() -> Unit)? = null
    var onEffectsRecovered: (() -> Unit)? = null

    init {
        audioSessionID = audioManager.generateAudioSessionId()
        // Pick up whatever is already plugged in before the first sample goes out, then keep
        // following it for as long as the service lives. Finding a route already builds the
        // chain voiced for it, so only build blind when there was nothing to detect.
        if (refreshRoute() != RouteChange.CHANGED) setupEffects()
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
        // The low-volume tone and the compressor thresholds depend on the volume.
        hardware.startVolumeMonitoring { applyAll() }
        // Call-state polling only starts once Call Boost is actually enabled — see setCallBoostEnabled.
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Effect setup
    //
    // The whole chain hangs off session 0 (the global output mix) so it applies
    // to every app. On API 28+ DynamicsProcessing carries the tone shaping,
    // the multiband compressor, the peak limiter *and the make-up gain*; older
    // devices fall back to LoudnessEnhancer + Equalizer. Samsung
    // One UI intercepts LoudnessEnhancer at session 0, which is why
    // DynamicsProcessing is built first there.
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupEffects() {
        releaseEffects()

        setupLoudnessEnhancer()
        if (supportsAdvancedEngine) setupDynamicsProcessing() else setupEqualizer()

        // Virtualizer is the only stereo-depth effect available without root and
        // it exists all the way back to API 9 — keep it on both paths.
        setupVirtualizer()

        // Re-send the tone stage once the freshly-opened effect has settled; the first push
        // can be silently dropped by the HAL. See [SETUP_SETTLE_MS].
        handler.removeCallbacks(resendToneStage)
        handler.postDelayed(resendToneStage, SETUP_SETTLE_MS)
    }

    private fun setupLoudnessEnhancer() {
        try {
            loudnessEnhancer = LoudnessEnhancer(0)
            loudnessRetryAttempt = 0
            onSetupSucceeded()
        } catch (e: Exception) {
            scheduleRetryOrFallback(e, isLoudnessEnhancer = true)
        }
    }

    private fun setupDynamicsProcessing() {
        // Checked against SDK_INT directly rather than through supportsAdvancedEngine so the
        // guard stays visible to lint — DynamicsProcessing is API 28 throughout.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            dynamicsProcessing = DynamicsProcessing(0, 0, configFor(platformChain()))
            dpRetryAttempt = 0
            onSetupSucceeded()
        } catch (e: Exception) {
            scheduleRetryOrFallback(e, isLoudnessEnhancer = false)
        }
    }

    private fun onSetupSucceeded() {
        if (effectsFailed) {
            effectsFailed = false
            onEffectsRecovered?.invoke()
        }
    }

    private fun setupEqualizer() {
        try {
            equalizer = Equalizer(0, 0)
        } catch (_: Exception) {}
    }

    private fun setupVirtualizer() {
        try {
            virtualizer = Virtualizer(0, 0)
        } catch (_: Exception) {}
    }

    private fun scheduleRetryOrFallback(cause: Exception, isLoudnessEnhancer: Boolean) {
        val attempt = if (isLoudnessEnhancer) ++loudnessRetryAttempt else ++dpRetryAttempt
        if (attempt < 3) {
            // Samsung audio daemon may not be ready immediately after boot
            handler.postDelayed({
                setupEffects()
                applyAll()
            }, 600L * attempt)
        } else {
            cause.printStackTrace()
            if (!effectsFailed) {
                effectsFailed = true
                onEffectsFailed?.invoke()
            }
        }
    }

    /** Manual retry entry point for the UI's "Retry" button once [effectsFailed] is true. */
    fun retrySetup() {
        loudnessRetryAttempt = 0
        dpRetryAttempt = 0
        setupEffects()
        applyAll()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Call detection — no READ_PHONE_STATE needed, MODE_IN_CALL / MODE_IN_COMMUNICATION
    // covers both cellular and VoIP calls (WhatsApp, Meet, ...) alike.
    // ──────────────────────────────────────────────────────────────────────────

    private fun checkCallState() {
        val inCall = try {
            audioManager.mode == AudioManager.MODE_IN_CALL ||
                audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
        } catch (_: Exception) { false }

        // Edge-triggered: max the call volume once when a call starts, then leave the user
        // alone — re-forcing it every poll would fight anyone who turns it back down.
        if (inCall && !wasInCallMode && callBoostEnabled) {
            try {
                audioManager.setStreamVolume(
                    AudioManager.STREAM_VOICE_CALL,
                    audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL),
                    0
                )
            } catch (_: Exception) {}
        }
        wasInCallMode = inCall
    }

    private fun releaseEffects() {
        loudnessEnhancer?.release()
        loudnessEnhancer = null
        dynamicsProcessing?.release()
        dynamicsProcessing = null
        appliedChain = null
        equalizer?.release()
        equalizer = null
        virtualizer?.release()
        virtualizer = null
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Public API
    // ──────────────────────────────────────────────────────────────────────────

    fun applyBoost(level: Float) {
        // Every caller (UI, service restore, boot, quick tile) is covered here,
        // whether or not it happened to pass a legacy-scale value straight through.
        boostLevel = migrateBoost(level).coerceIn(0f, MAX_BOOST_PERCENT)
        applyAll()
    }

    /**
     * One pause/play kick, so audio that was already playing before the chain came up re-routes
     * through it — the case that needs it is compressed offload playback, which only picks up a
     * newly enabled effect once its track is rebuilt.
     *
     * Called for a boost the user just asked for, never from a route change or a restore, and
     * only while music is actually playing. A PLAY key with nothing playing is delivered to
     * whichever app last held a media session and *starts* it: that is how unplugging the
     * headphones used to resume playback out of the speaker, and how opening the app used to
     * start the last song.
     */
    fun kickPlaybackIfNeeded() {
        if (hasKickedPlayback || boostLevel <= 0f || effectsSuppressed) return
        if (!audioManager.isMusicActive) return
        hasKickedPlayback = true
        restartAudioPlayback()
    }

    fun applyPreset(newPreset: Preset) {
        preset = newPreset
        applyAll()
    }

    fun setEnhanceEnabled(enabled: Boolean) {
        enhanceEnabled = enabled
        applyAll()
    }

    fun setFeatures(enabled: Set<Feature>) {
        features = enabled
        applyAll()
    }

    fun setGamingModeEnabled(enabled: Boolean) {
        if (gamingModeEnabled != enabled) {
            gamingModeEnabled = enabled
            // The block length is fixed when the effect opens, so the short one needs a new effect.
            setupEffects()
        }
        applyAll()
    }

    fun setExperimentalRaiseThreshold(enabled: Boolean) {
        if (experimentalRaiseThreshold == enabled) return
        experimentalRaiseThreshold = enabled
        applyAll()
    }

    fun setExperimentalRaiseCeiling(enabled: Boolean) {
        if (experimentalRaiseCeiling == enabled) return
        experimentalRaiseCeiling = enabled
        applyAll()
    }

    fun setExperimentalMildLimiter(enabled: Boolean) {
        if (experimentalMildLimiter == enabled) return
        experimentalMildLimiter = enabled
        applyAll()
    }

    fun setCallBoostEnabled(enabled: Boolean) {
        callBoostEnabled = enabled
        // Always clear first — onStartCommand calls this on every service (re)start, not just
        // on a real toggle, so posting without removing would stack up duplicate poll chains.
        handler.removeCallbacks(callStatePoller)
        if (enabled) {
            handler.post(callStatePoller)
        }
    }

    /** Press-and-hold "A/B compare" — mutes every effect without disturbing any saved parameter. */
    fun setBypassed(enabled: Boolean) {
        if (bypassed == enabled) return
        bypassed = enabled
        applyAll()
    }

    /** Re-applies boost + enhancement to whatever effects currently exist. */
    fun applyAll() {
        try {
            // Not once the retries have given up: every change would otherwise rebuild the
            // whole chain against an audio daemon that has already refused it three times. The
            // banner's Retry button (retrySetup) is the way back from there.
            if (loudnessEnhancer == null && dynamicsProcessing == null && !effectsFailed) {
                setupEffects()
            }

            applyLoudnessEnhancer()
            applyDynamicsProcessing()
            applyEqualizer()
            applyVirtualizer()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Tone engine
    // ──────────────────────────────────────────────────────────────────────────

    /** The mode's tone — shared with the software chain, see [Voicing.tone]. */
    private fun tone(): List<Voicing.Filter> {
        attenuationDb = lastActiveDevice?.let { hardware.mediaAttenuationDb(it.type) } ?: 0f
        return Voicing.tone(enhanceEnabled, preset, features, route, attenuationDb)
    }

    private fun platformChain(): PlatformChain = PlatformChain.of(
        tone(), Voicing.density(enhanceEnabled, gamingModeEnabled, preset), boostGainDb,
        route, attenuationDb, gamingModeEnabled,
        raiseLimiterThreshold = experimentalRaiseThreshold,
        mildLimiter = experimentalMildLimiter
    )

    /**
     * LoudnessEnhancer is a plain gain stage with nothing after it, so it only carries the
     * boost when there is no DynamicsProcessing limiter to catch the peaks. When the limiter
     * *is* present the make-up gain belongs inside it — running both would apply the
     * requested gain twice and hand the limiter a signal already 2× too hot.
     */
    private fun applyLoudnessEnhancer() {
        loudnessEnhancer?.apply {
            try {
                if (limiterAvailable) {
                    setTargetGain(0)
                    enabled = false
                    return@apply
                }
                // Unlimited path: gain is capped hard.
                val totalGainDb = boostGainDb.coerceIn(0f, HardwareProfile.UNLIMITED_PATH_MAX_DB)
                setTargetGain((totalGainDb * 100).roundToInt())  // dB → mB
                enabled = totalGainDb > 0.01f && !effectsSuppressed
            } catch (_: Exception) {}
        }
    }

    /**
     * Gain staging, and why the make-up gain is where it is.
     *
     * `DynamicsProcessing` runs input gain → pre-EQ → MBC → post-EQ → limiter, and the limiter's
     * own `postGain` is applied *after* it limits — the API documents it as "applied to the
     * signal AFTER the limiter", and AOSP's `DPFrequency.cpp` multiplies it into the output
     * after the limiter's gain has been decided. The boost used to live there, so the limiter
     * held −1 dBFS and then up to 14 dB was stacked on top of it: every dB of boost went
     * straight past the ceiling and into the clipping stage.
     *
     * The MBC bands' `postGain`, by contrast, is applied inside the MBC stage — before the
     * limiter measures anything. So the make-up gain rides there now, the limiter really is the
     * last thing the signal meets.
     *
     * Each parameter is a round trip to the audio server, hence the comparison with
     * [appliedChain]. The band edges never change after the effect is opened, so sending single
     * bands cannot break the framework's ascending-cutoff rule.
     */
    private fun applyDynamicsProcessing() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val dp = dynamicsProcessing ?: return
        try {
            val chain = platformChain()
            val old = appliedChain
            if (chain.inputGainDb != old?.inputGainDb) dp.setInputGainAllChannelsTo(chain.inputGainDb)
            chain.eqGainsDb.forEachIndexed { i, gain ->
                if (gain != old?.eqGainsDb?.get(i)) dp.setPreEqBandAllChannelsTo(i, eqBand(i, gain))
            }
            chain.mbc.forEachIndexed { i, band ->
                if (band != old?.mbc?.get(i)) dp.setMbcBandAllChannelsTo(i, mbcBand(i, band))
            }
            if (chain.limiterThresholdDb != old?.limiterThresholdDb) {
                dp.setLimiterAllChannelsTo(limiter(chain.limiterThresholdDb, chain))
            }
            appliedChain = chain

            dp.enabled = (boostLevel > 0f || enhanceEnabled) && !effectsSuppressed
        } catch (_: Exception) {}
    }

    /** The effect opens with its whole voicing, so its very first block is already right. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun configFor(chain: PlatformChain): DynamicsProcessing.Config {
        val eq = DynamicsProcessing.Eq(true, true, chain.eqGainsDb.size)
        chain.eqGainsDb.forEachIndexed { i, gain -> eq.setBand(i, eqBand(i, gain)) }
        val mbc = DynamicsProcessing.Mbc(true, true, chain.mbc.size)
        chain.mbc.forEachIndexed { i, band -> mbc.setBand(i, mbcBand(i, band)) }
        return DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            CHANNELS,
            true, chain.eqGainsDb.size, // pre-EQ  — the mode's tone
            true, chain.mbc.size,       // MBC     — density + the make-up gain
            false, 0,                   // post-EQ — unused
            true                        // limiter — last stage, peak safety
        )
            .setPreferredFrameDuration(chain.frameMs)
            .setInputGainAllChannelsTo(chain.inputGainDb)
            .setPreEqAllChannelsTo(eq)
            .setMbcAllChannelsTo(mbc)
            .setLimiterAllChannelsTo(limiter(chain.limiterThresholdDb, chain))
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun eqBand(index: Int, gainDb: Float) =
        DynamicsProcessing.EqBand(true, PlatformChain.BAND_EDGES[index], gainDb)

    /** Both channels share link group 0, so limiting never pulls the stereo image sideways. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun limiter(thresholdDb: Float, chain: PlatformChain) = DynamicsProcessing.Limiter(
        true, true, 0, chain.limiterAttackMs, chain.limiterReleaseMs,
        chain.limiterRatio, thresholdDb, 0f
    )

    /**
     * Multiband compression is what makes quiet detail audible without turning peaks into
     * clipping — the whole point of the night mode.
     *
     * The stage is switched on whenever the chain is, even with density at zero: it also
     * carries the make-up gain (see [applyDynamicsProcessing]). At ratio 1 the compressor
     * computes no gain change at all, so the band is a plain multiply — gaming mode keeps its
     * compression off without losing its boost.
     */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun mbcBand(index: Int, band: Voicing.MbcBand) = DynamicsProcessing.MbcBand(
        true, Voicing.MBC_CUTOFFS[index], band.attackMs, band.releaseMs, band.ratio,
        band.thresholdDb, band.kneeDb,
        // Held fully open. A threshold expander is the blunt way to chase a noise floor:
        // it cannot tell hiss from a reverb tail or a quiet consonant, so it either does
        // nothing or audibly chews the ends off words — better to leave it out entirely.
        -100f, 1f,
        0f, band.postGainDb
    )

    /** API < 28 path: same intent, coarser tools. */
    private fun applyEqualizer() {
        val eq = equalizer ?: return
        try {
            val tone = tone()
            // There is no limiter on this path, so every lift has to pay for its own headroom.
            val headroomDb = Voicing.headroomDb(tone)
            val range = eq.bandLevelRange           // [min, max] in mB
            val centers = FloatArray(eq.numberOfBands.toInt()) { eq.getCenterFreq(it.toShort()) / 1000f }
            Voicing.responseDb(tone, centers).forEachIndexed { band, gainDb ->
                val gainMb = ((gainDb - headroomDb) * 100).roundToInt()
                eq.setBandLevel(
                    band.toShort(),
                    gainMb.coerceIn(range[0].toInt(), range[1].toInt()).toShort()
                )
            }
            eq.enabled = enhanceEnabled && !effectsSuppressed
        } catch (_: Exception) {}
    }

    /**
     * Stereo depth / soundstage. Binaural mode is the good one and only applies to
     * headphones; on the speaker the transaural fallback stays gentle. How much depth is
     * shared with the software widener — see [Voicing.stereoDepth].
     */
    private fun applyVirtualizer() {
        val v = virtualizer ?: return
        try {
            val depth = Voicing.stereoDepth(
                enhanceEnabled, gamingModeEnabled, preset, features, route,
                spatializerActive = false
            )
            val strength = (depth * 1000).roundToInt().coerceIn(0, 1000)
            if (strength == 0) {
                v.enabled = false
                return
            }
            if (Voicing.isHeadphoneRoute(route)) {
                try {
                    v.forceVirtualizationMode(Virtualizer.VIRTUALIZATION_MODE_BINAURAL)
                } catch (_: Exception) {}
            }
            if (v.strengthSupported) v.setStrength(strength.toShort())
            v.enabled = !effectsSuppressed
        } catch (_: Exception) {}
    }

    private fun restartAudioPlayback() {
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
        handler.postDelayed({
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
        }, 100)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Output device info — called on a timer from MainActivity
    // ──────────────────────────────────────────────────────────────────────────

    private enum class RouteChange { NONE, LOST, CHANGED }

    /**
     * Re-evaluates which transducer we are driving and re-voices the chain if it moved.
     *
     * Called both from the UI's polling loop and from the framework's own device callback,
     * because the route decides the entire gain budget and the service has to track it
     * whether or not anybody is looking at the app — a boot-started service that never
     * noticed the headphones would sit on the speaker's much smaller ceiling all day.
     */
    private fun refreshRoute(): RouteChange {
        val activeDevice = hardware.activeOutputDevice()

        if (activeDevice == null) {
            lastActiveDevice = null
            if (lastDeviceId == null) return RouteChange.NONE
            lastDeviceId = null
            return RouteChange.LOST
        }

        if (activeDevice.id == lastDeviceId) return RouteChange.NONE
        lastDeviceId = activeDevice.id
        lastActiveDevice = activeDevice

        // Re-voice for the new output before the effects are rebuilt. The route decides the
        // entire gain budget and the codec decides the top-band trim, so both have to land
        // before applyAll().
        route = HardwareProfile.routeForDeviceType(activeDevice.type)

        // No playback kick here. A route change is exactly when the platform pauses players
        // (headphones unplugged → "becoming noisy"), and a PLAY key sent now would resume them
        // out of the new output. See kickPlaybackIfNeeded().
        setupEffects()
        applyAll()

        return RouteChange.CHANGED
    }

    /** Description of the output in use right now, without waiting for it to change. */
    fun describeCurrentDevice(): String? = lastActiveDevice?.let { dev ->
        val name = dev.productName?.toString() ?: "—"
        val type = when (dev.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> context.getString(R.string.device_bluetooth)
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> context.getString(R.string.device_ble_audio)
            AudioDeviceInfo.TYPE_HEARING_AID -> context.getString(R.string.device_hearing_aid)
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> context.getString(R.string.device_wired_headphones)
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> context.getString(R.string.device_usb_audio)
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> context.getString(R.string.device_hdmi)
            AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_DOCK -> context.getString(R.string.device_line_out)
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> context.getString(R.string.device_speaker)
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> context.getString(R.string.device_earpiece)
            else -> context.getString(R.string.device_unknown)
        }
        context.getString(R.string.device_name_label) + " " + Format.ltr(name) + "\n" +
            context.getString(R.string.device_type_label) + " " + type
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {}
        hardware.stopVolumeMonitoring()
        releaseEffects()
    }
}

package de.meepire.leapwoofer

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.os.IBinder
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

class MainActivity : AppCompatActivity() {

    private lateinit var bootStartSwitch: MaterialSwitch
    private var callBoostSwitch: MaterialSwitch? = null
    private lateinit var gamingModeSwitch: MaterialSwitch
    private lateinit var gamingModeText: TextView
    private var callBoostText: TextView? = null
    private lateinit var bootStartText: TextView
    private lateinit var secretBox: LinearLayout
    private lateinit var micBoostSwitch: MaterialSwitch
    private lateinit var micBoostText: TextView
    private lateinit var logoIcon: android.widget.ImageView
    private lateinit var expThresholdSwitch: MaterialSwitch
    private lateinit var expCeilingSwitch: MaterialSwitch
    private lateinit var expMildSwitch: MaterialSwitch
    private lateinit var expThresholdText: TextView
    private lateinit var expCeilingText: TextView
    private lateinit var expMildText: TextView
    private lateinit var modeStatus: TextView
    private lateinit var boostButton: TextView
    private lateinit var boostSlider: Slider
    private lateinit var featurePanel: LinearLayout
    private lateinit var serviceStatusView: TextView
    private lateinit var compareButton: MaterialButton
    private lateinit var effectsFailedBanner: LinearLayout
    private lateinit var retryEffectsButton: MaterialButton

    private val modeButtons by lazy {
        mapOf(
            AudioController.Preset.BALANCED to findViewById<MaterialButton>(R.id.modeBalanced),
            AudioController.Preset.ULTRA to findViewById(R.id.modeUltra),
            AudioController.Preset.BASS to findViewById(R.id.modeBass),
            AudioController.Preset.VOCAL to findViewById(R.id.modeVocal),
            AudioController.Preset.MOVIE to findViewById(R.id.modeMovie),
            AudioController.Preset.NIGHT to findViewById(R.id.modeNight)
        )
    }

    private val featureButtons by lazy {
        mapOf(
            Feature.BASS to findViewById<MaterialButton>(R.id.featureBass),
            Feature.CLARITY to findViewById(R.id.featureClarity),
            Feature.SPACE to findViewById(R.id.featureSpace),
            Feature.FULLNESS to findViewById(R.id.featureFullness)
        )
    }

    private var audioService: AudioBoostService? = null

    /**
     * True from bindService() until unbindService() — *requested*, not merely connected. Tied to
     * the connection callback instead, an activity stopped before the service connected never
     * unbound, and the late connection then wired a listener into a stopped activity.
     */
    private var isBound = false

    /**
     * True while the controls are being written from saved or service state. The listeners
     * still restyle, but do not send the value back to the service it just came from.
     */
    private var syncing = false

    // Switch/text on-off styling, resolved once from colors.xml rather than re-parsed from a
    // hex literal at every toggle — one source of truth shared with the XML defaults.
    private val colorAccent by lazy { ContextCompat.getColor(this, R.color.neon_yellow) }
    private val colorAccentDim by lazy { ContextCompat.getColor(this, R.color.accent_dim) }
    private val colorInactiveThumb by lazy { ContextCompat.getColor(this, R.color.text_tertiary) }
    private val colorInactiveTrack by lazy { ContextCompat.getColor(this, R.color.surface_outline) }
    private val colorTextActive by lazy { ContextCompat.getColor(this, R.color.white) }
    private val colorTextInactive by lazy { ContextCompat.getColor(this, R.color.text_secondary) }

    private val serviceListener = object : AudioBoostService.Listener {
        override fun onSettingsChanged() = syncControlsFromService()

        override fun onEffectsAvailabilityChanged() =
            showEffectsFailedBanner(audioService?.audioController?.effectsFailed == true)

    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val boostService = (service as AudioBoostService.LocalBinder).getService()
            audioService = boostService
            serviceStatusView.text = getString(R.string.service_running)
            boostService.listener = serviceListener

            // The service may have changed things while no UI was attached
            // loaded, the tile toggled boost. It is the source of truth; read it back.
            syncControlsFromService()
            showEffectsFailedBanner(boostService.audioController.effectsFailed)
            showEngineHint()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The binding itself stays requested; the system reconnects if the service returns.
            audioService = null
            serviceStatusView.text = getString(R.string.service_stopped)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTheme(R.style.Theme_BoostX)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        applyEdgeToEdgeInsets()

        bindViews()
        setupControls()
        loadSavedState()
    }

    /**
     * From Android 15 (targetSdk 35+) the system draws edge-to-edge by default — content would
     * sit under the status bar and gesture/nav bar with no adjustment. Adds the system bars'
     * insets on top of the layout's own 20dp padding rather than replacing it, and re-applies
     * on every pass (rotation, IME) instead of accumulating.
     */
    private fun applyEdgeToEdgeInsets() {
        val root = findViewById<View>(R.id.rootLayout)
        val basePadding = root.paddingLeft
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                basePadding + bars.left,
                basePadding + bars.top,
                basePadding + bars.right,
                basePadding + bars.bottom
            )
            insets
        }
    }

    // The touch listener returns false, so the button's own onTouchEvent still runs and still
    // performs the click (and its accessibility event) on ACTION_UP — the hold is layered on top.
    @SuppressLint("ClickableViewAccessibility")
    private fun bindViews() {
        bootStartSwitch = findViewById(R.id.bootStartSwitch)
        gamingModeSwitch = findViewById(R.id.gamingModeSwitch)
        gamingModeText = findViewById(R.id.gamingModeText)
        bootStartText = findViewById(R.id.bootStartText)
        modeStatus = findViewById(R.id.modeStatus)
        boostButton = findViewById(R.id.boostButton)
        boostSlider = findViewById(R.id.boostSlider)
        featurePanel = findViewById(R.id.featurePanel)
        serviceStatusView = findViewById(R.id.serviceStatus)
        compareButton = findViewById(R.id.compareButton)
        effectsFailedBanner = findViewById(R.id.effectsFailedBanner)
        retryEffectsButton = findViewById(R.id.retryEffectsButton)
        secretBox = findViewById(R.id.secretBox)
        micBoostSwitch = findViewById(R.id.micBoostSwitch)
        micBoostText = findViewById(R.id.micBoostText)
        logoIcon = findViewById(R.id.logoIcon)
        expThresholdSwitch = findViewById(R.id.expThresholdSwitch)
        expCeilingSwitch = findViewById(R.id.expCeilingSwitch)
        expMildSwitch = findViewById(R.id.expMildSwitch)
        expThresholdText = findViewById(R.id.expThresholdText)
        expCeilingText = findViewById(R.id.expCeilingText)
        expMildText = findViewById(R.id.expMildText)
        effectsFailedBanner.visibility = View.GONE

        var logoClicks = 0
        var lastClick = 0L
        logoIcon.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastClick > 1500) logoClicks = 0
            lastClick = now
            logoClicks++
            if (logoClicks >= 10) {
                logoClicks = 0
                secretBox.visibility = if (secretBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }

        retryEffectsButton.setOnClickListener { audioService?.audioController?.retrySetup() }

        compareButton.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> playOriginal(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> playOriginal(false)
            }
            false
        }
    }

    private fun playOriginal(held: Boolean) {
        audioService?.setBypassed(held)
        compareButton.setText(if (held) R.string.compare_active_label else R.string.compare_button_label)
    }

    private fun setupControls() {
        // A checkable button has already flipped when its click arrives, so its new state is the
        // request. The service answers with what is now true, and that is what gets drawn.
        for ((preset, button) in modeButtons) button.setOnClickListener {
            audioService?.chooseMode(if (button.isChecked) preset else null)
            showSoundChoices()
        }
        for ((feature, button) in featureButtons) button.setOnClickListener {
            audioService?.setFeatureEnabled(feature, button.isChecked)
            showSoundChoices()
        }
        boostSlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            // The slider is the boost amount itself: any value above 0 means Louder is on.
            audioService?.setBoostLevel(value)
            showSoundChoices()
        }

        bootStartSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAccentSwitch(bootStartSwitch, bootStartText, isChecked)
            if (syncing) return@setOnCheckedChangeListener
            saveBoolean(AudioBoostService.KEY_BOOT_START, isChecked)
        }

        callBoostSwitch?.setOnCheckedChangeListener { _, isChecked ->
            callBoostSwitch?.let { callBoostText?.let { t -> handleAccentSwitch(it, t, isChecked) } }
            if (!syncing) audioService?.setCallBoostEnabled(isChecked)
        }

        gamingModeSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAccentSwitch(gamingModeSwitch, gamingModeText, isChecked)
            if (!syncing) audioService?.setGamingModeEnabled(isChecked)
        }

        expThresholdSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAccentSwitch(expThresholdSwitch, expThresholdText, isChecked)
            if (!syncing) audioService?.expRaiseThreshold = isChecked
        }
        expCeilingSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAccentSwitch(expCeilingSwitch, expCeilingText, isChecked)
            if (!syncing) audioService?.expRaiseCeiling = isChecked
        }
        expMildSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAccentSwitch(expMildSwitch, expMildText, isChecked)
            if (!syncing) audioService?.expMildLimiter = isChecked
        }

        micBoostSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAccentSwitch(micBoostSwitch, micBoostText, isChecked)
            if (syncing) return@setOnCheckedChangeListener
            if (isChecked && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 2001)
                micBoostSwitch.isChecked = false
                return@setOnCheckedChangeListener
            }
            audioService?.micBoostEnabled = isChecked
        }
    }

    private fun loadSavedState() {
        val prefs = getSharedPreferences(AudioBoostService.PREFS, Context.MODE_PRIVATE)
        val savedBootStart = prefs.getBoolean(AudioBoostService.KEY_BOOT_START, true)
        val savedCallBoost = prefs.getBoolean(AudioBoostService.KEY_CALL_BOOST, false)
        val savedGaming = prefs.getBoolean(AudioBoostService.KEY_GAMING_MODE, false)

        syncing = true
        try {
            bootStartSwitch.isChecked = savedBootStart
            handleAccentSwitch(bootStartSwitch, bootStartText, savedBootStart)

            callBoostSwitch?.isChecked = savedCallBoost
            callBoostSwitch?.let { callBoostText?.let { t -> handleAccentSwitch(it, t, savedCallBoost) } }

            gamingModeSwitch.isChecked = savedGaming
            handleAccentSwitch(gamingModeSwitch, gamingModeText, savedGaming)
        } finally {
            syncing = false
        }

        showSoundChoices()
    }

    /** Writes the service's live state into the controls without sending any of it back. */
    private fun syncControlsFromService() {
        val ctrl = audioService?.audioController ?: return
        syncing = true
        try {
            callBoostSwitch?.isChecked = ctrl.callBoostEnabled
            callBoostSwitch?.let { callBoostText?.let { t -> handleAccentSwitch(it, t, ctrl.callBoostEnabled) } }

            gamingModeSwitch.isChecked = ctrl.gamingModeEnabled
            handleAccentSwitch(gamingModeSwitch, gamingModeText, ctrl.gamingModeEnabled)

            micBoostSwitch.isChecked = ctrl.micBoostEnabled
            handleAccentSwitch(micBoostSwitch, micBoostText, ctrl.micBoostEnabled)

            expThresholdSwitch.isChecked = ctrl.experimentalRaiseThreshold
            handleAccentSwitch(expThresholdSwitch, expThresholdText, ctrl.experimentalRaiseThreshold)
            expCeilingSwitch.isChecked = ctrl.experimentalRaiseCeiling
            handleAccentSwitch(expCeilingSwitch, expCeilingText, ctrl.experimentalRaiseCeiling)
            expMildSwitch.isChecked = ctrl.experimentalMildLimiter
            handleAccentSwitch(expMildSwitch, expMildText, ctrl.experimentalMildLimiter)
        } finally {
            syncing = false
        }
        showSoundChoices()
    }

    /** Draws the mode, feature and boost buttons from the one place their state is kept. */
    private fun showSoundChoices() {
        val prefs = getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE)
        val mode = AudioController.Preset.fromKey(prefs.getString(AudioBoostService.KEY_PRESET, null))
            .takeIf { prefs.getBoolean(AudioBoostService.KEY_ENHANCE, false) }
        val features = Feature.load(prefs)

        for ((preset, button) in modeButtons) {
            showChoice(button, preset.labelRes, preset.hintRes, preset == mode, checkedText = R.color.black)
        }
        for ((feature, button) in featureButtons) {
            showChoice(button, feature.labelRes, feature.hintRes, feature in features)
        }
        val boost = prefs.getFloat(AudioBoostService.KEY_BOOST, 0f)
        boostSlider.value = boost.coerceIn(boostSlider.valueFrom, boostSlider.valueTo)
        boostSlider.isEnabled = true

        modeStatus.text = if (mode == null) getString(R.string.mode_off_hint)
        else getString(R.string.mode_on_hint, getString(mode.labelRes))

        // The features are parts of a mode. Without one they stay in place, but inert.
        featurePanel.alpha = if (mode != null) 1f else 0.35f
        setPanelEnabled(featurePanel, mode != null)
    }

    private fun showChoice(
        button: MaterialButton,
        label: Int,
        hint: Int,
        checked: Boolean,
        checkedText: Int = R.color.white
    ) {
        button.isChecked = checked
        val text = SpannableStringBuilder(getString(label))
        text.setSpan(StyleSpan(Typeface.BOLD), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val hintStart = text.length
        text.append("\n").append(getString(hint))
        text.setSpan(RelativeSizeSpan(0.8f), hintStart, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (!checked) {
            text.setSpan(
                ForegroundColorSpan(colorTextInactive), hintStart, text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        button.text = text
        button.setTextColor(ContextCompat.getColor(this, if (checked) checkedText else R.color.white))
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, AudioBoostService::class.java)
        // Starting an already-running service changes nothing in it — the engine keeps its
        // state and the system volume is left alone.
        ContextCompat.startForegroundService(this, intent)
        isBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        // The finger may still be down, and its release would arrive after the service is let go.
        playOriginal(false)
        // Detach before unbinding: the service outlives this activity and must not keep it.
        audioService?.listener = null
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        audioService = null
    }


    /** Shared on/off styling for the switches (gaming mode, call boost, start on boot). */
    private fun handleAccentSwitch(switch: MaterialSwitch, label: TextView, isChecked: Boolean) {
        switch.thumbTintList =
            ColorStateList.valueOf(if (isChecked) colorAccent else colorInactiveThumb)
        switch.trackTintList =
            ColorStateList.valueOf(if (isChecked) colorAccentDim else colorInactiveTrack)
        label.setTextColor(if (isChecked) colorTextActive else colorTextInactive)
    }

    /** Shows or hides the "audio effects unavailable" banner without disturbing other UI. */
    private fun showEffectsFailedBanner(show: Boolean) {
        effectsFailedBanner.visibility = if (show) View.VISIBLE else View.GONE
    }

    /**
     * Dolby Atmos (One UI) sits after us in the chain and re-EQs everything we do,
     * so on a Samsung device the hint points at turning it off for a clean result.
     */
    private fun showEngineHint() {
        val ctrl = audioService?.audioController ?: return
        val message = if (!ctrl.supportsAdvancedEngine) R.string.enhance_hint_legacy else null
        val hint = findViewById<TextView>(R.id.enhanceHint)
        hint.visibility = if (message != null) View.VISIBLE else View.GONE
        if (message != null) hint.setText(message)
    }

    private fun setPanelEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) setPanelEnabled(view.getChildAt(i), enabled)
        }
    }

    private fun saveBoolean(key: String, value: Boolean) {
        getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE).edit { putBoolean(key, value) }
    }
}

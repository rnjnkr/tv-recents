package dev.ranjan.tvrecents

import android.accessibilityservice.AccessibilityServiceInfo
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** Shows accessibility setup and manages the optional local ADB connection. */
class SetupActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var remoteGuidance: TextView
    private lateinit var keyFilterWarning: TextView
    private lateinit var adbStatus: TextView
    private lateinit var adbGuidance: TextView
    private lateinit var adbReveal: View
    private lateinit var adbKeyFingerprint: TextView
    private lateinit var adbCheckStatus: TextView
    private lateinit var checkAdb: Button
    private lateinit var disableAdb: Button
    private var revealAnimator: ValueAnimator? = null
    private var revealShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        status = findViewById(R.id.service_status)
        remoteGuidance = findViewById(R.id.service_guidance)
        keyFilterWarning = findViewById(R.id.key_filter_warning)
        findViewById<Button>(R.id.open_settings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        adbStatus = findViewById(R.id.local_adb_status)
        adbGuidance = findViewById(R.id.local_adb_guidance)
        adbReveal = findViewById(R.id.local_adb_reveal)
        adbKeyFingerprint = findViewById(R.id.local_adb_key_fingerprint)
        adbCheckStatus = findViewById(R.id.local_adb_check_status)
        checkAdb = findViewById<Button>(R.id.check_local_adb).apply {
            setOnClickListener { checkLocalAdb(applicationContext) }
        }
        disableAdb = findViewById<Button>(R.id.disable_local_adb).apply {
            setOnClickListener {
                if (!checkingAdb) {
                    LocalAdbAccess.setEnabled(applicationContext, false)
                    adbFingerprint = null
                    adbCheckMessage = null
                    checkAdb.requestFocus()
                    refreshAdbViews()
                }
            }
        }
        findViewById<Button>(R.id.setup_byline).setOnClickListener { showAbout() }
        layOutForScreen()
    }

    private fun showAbout() {
        val about = layoutInflater.inflate(R.layout.setup_about, null)
        about.findViewById<Button>(R.id.recents_source_link).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.recents_source_url))))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, R.string.browser_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.setup_byline)
            .setView(about)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    override fun onStart() {
        super.onStart()
        startedActivities.add(this)
        updateAdbViews(animateReveal = false)
    }

    override fun onStop() {
        revealAnimator?.cancel()
        revealAnimator = null
        startedActivities.remove(this)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val enabled = isServiceEnabled()
        showStatus(status, R.string.setup_remote_title, enabled)
        remoteGuidance.setText(if (enabled) R.string.setup_remote_on else R.string.setup_remote_off)
        val warnings = keyFilterWarnings()
        keyFilterWarning.text = warnings
        keyFilterWarning.visibility = if (warnings.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun layOutForScreen() {
        val config = resources.configuration
        val readableWidth = config.screenWidthDp / config.fontScale.coerceAtLeast(1f)
        if (readableWidth >= 720) {
            findViewById<LinearLayout>(R.id.setup_panels).orientation = LinearLayout.HORIZONTAL
            findViewById<View>(R.id.remote_panel).layoutParams =
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 3f)
            findViewById<View>(R.id.force_stop_panel).layoutParams =
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f)
            findViewById<View>(R.id.open_settings).nextFocusRightId = R.id.check_local_adb
            checkAdb.nextFocusLeftId = R.id.open_settings
        } else {
            findViewById<View>(R.id.setup_hero_art).visibility = View.GONE
            findViewById<View>(R.id.setup_hero_scrim).visibility = View.GONE
            findViewById<View>(R.id.setup_hero_spacer).visibility = View.GONE
            val content = findViewById<View>(R.id.setup_content)
            val inset = (24 * resources.displayMetrics.density).roundToInt()
            content.setPaddingRelative(inset, content.paddingTop, inset, content.paddingBottom)
        }
        if (readableWidth < 420) {
            findViewById<LinearLayout>(R.id.local_adb_actions).orientation = LinearLayout.VERTICAL
        }
    }

    private fun showStatus(view: TextView, heading: Int, enabled: Boolean) {
        view.isActivated = enabled
        val label = getString(if (enabled) R.string.setup_status_on else R.string.setup_status_off)
        view.text = label
        view.contentDescription = getString(R.string.setup_status_description, getString(heading), label)
    }

    private fun updateAdbViews(animateReveal: Boolean = false) {
        val enabled = LocalAdbAccess.isEnabled(applicationContext)
        showStatus(adbStatus, R.string.force_stop, enabled)
        val fingerprint = adbFingerprint
        adbGuidance.setText(if (enabled) R.string.local_adb_on_hint else R.string.local_adb_off_hint)
        if (fingerprint != null) {
            adbKeyFingerprint.text = getString(R.string.local_adb_fingerprint, fingerprint)
            if (animateReveal && !revealShown) {
                animateRevealDown()
            } else if (revealAnimator == null) {
                adbReveal.visibility = View.VISIBLE
                resetRevealLayout()
            }
            revealShown = true
        } else {
            revealShown = false
            revealAnimator?.cancel()
            revealAnimator = null
            adbReveal.visibility = View.GONE
            resetRevealLayout()
        }
        checkAdb.setText(when {
            fingerprint != null -> R.string.local_adb_connect
            enabled -> R.string.local_adb_test
            else -> R.string.local_adb_enable
        })
        disableAdb.visibility = if (enabled) View.VISIBLE else View.GONE
        disableAdb.isEnabled = !checkingAdb

        val message = adbCheckMessage
        adbCheckStatus.visibility = if (message == null) View.GONE else View.VISIBLE
        message?.let { adbCheckStatus.setText(it) }
    }

    private fun animateRevealDown() {
        revealAnimator?.cancel()
        val parent = adbReveal.parent as? View
        val availableWidth = if (parent != null && parent.width > 0) {
            (parent.width - parent.paddingLeft - parent.paddingRight).coerceAtLeast(0)
        } else {
            resources.displayMetrics.widthPixels
        }
        adbReveal.visibility = View.VISIBLE
        adbReveal.measure(
            View.MeasureSpec.makeMeasureSpec(availableWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val targetHeight = adbReveal.measuredHeight
        if (targetHeight <= 0) {
            resetRevealLayout()
            return
        }
        val slideOffset = -12f * resources.displayMetrics.density
        adbReveal.layoutParams = adbReveal.layoutParams.apply { height = 0 }
        adbReveal.alpha = 0f
        adbReveal.translationY = slideOffset
        revealAnimator = ValueAnimator.ofInt(0, targetHeight).apply {
            duration = 240L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val fraction = animator.animatedFraction
                adbReveal.layoutParams = adbReveal.layoutParams.apply {
                    height = animator.animatedValue as Int
                }
                adbReveal.alpha = fraction
                adbReveal.translationY = slideOffset * (1f - fraction)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    revealAnimator = null
                    resetRevealLayout()
                }

                override fun onAnimationCancel(animation: Animator) {
                    revealAnimator = null
                    resetRevealLayout()
                }
            })
            start()
        }
    }

    private fun resetRevealLayout() {
        adbReveal.layoutParams = adbReveal.layoutParams.apply {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        adbReveal.alpha = 1f
        adbReveal.translationY = 0f
    }

    private fun isServiceEnabled(): Boolean {
        val service = ComponentName(this, RecentsService::class.java)
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        return enabled.orEmpty().splitToSequence(':').any { ComponentName.unflattenFromString(it) == service }
    }

    private fun keyFilterWarnings(): String {
        val manager = getSystemService(AccessibilityManager::class.java)
        val ownService = ComponentName(this, RecentsService::class.java)
        val enabled = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabled.filter { info ->
            val service = info.resolveInfo.serviceInfo
            ComponentName(service.packageName, service.name) != ownService &&
                info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS != 0
        }.joinToString("\n") { info ->
            getString(R.string.key_filter_warning, info.resolveInfo.loadLabel(packageManager))
        }
    }

    private companion object {
        // Main-thread state survives recreating or reopening the screen during the system prompt.
        private val startedActivities = mutableSetOf<SetupActivity>()
        private val mainHandler = Handler(Looper.getMainLooper())
        private var checkingAdb = false
        private var adbFingerprint: String? = null
        private var adbCheckMessage: Int? = null

        private fun checkLocalAdb(context: Context) {
            if (checkingAdb) return
            val preparingKey = adbFingerprint == null
            checkingAdb = true
            adbCheckMessage = if (preparingKey) R.string.local_adb_preparing_key else R.string.local_adb_checking
            refreshAdbViews()
            thread(name = "local-adb-setup") {
                var fingerprint: String? = null
                val result = try {
                    val client = LocalAdbAccess.client(context)
                    if (preparingKey) {
                        fingerprint = client.keyFingerprint()
                        null
                    } else {
                        client.verify(allowAuthorization = true)
                        client.verify()
                        R.string.local_adb_verified
                    }
                } catch (_: LocalAdbAuthorizationRequiredException) {
                    R.string.local_adb_authorization_required
                } catch (_: Exception) {
                    R.string.local_adb_check_failed
                }
                mainHandler.post {
                    if (result == R.string.local_adb_verified) {
                        LocalAdbAccess.setEnabled(context, true)
                        adbFingerprint = null
                    } else if (preparingKey) {
                        adbFingerprint = fingerprint
                    }
                    checkingAdb = false
                    adbCheckMessage = result
                    refreshAdbViews(animateReveal = preparingKey && fingerprint != null)
                }
            }
        }

        private fun refreshAdbViews(animateReveal: Boolean = false) {
            startedActivities.forEach { it.updateAdbViews(animateReveal) }
        }
    }
}

package dev.ranjan.tvrecents

import android.accessibilityservice.AccessibilityService
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Display data for a launchable app. */
data class AppEntry(
    val pkg: String,
    val label: CharSequence,
    val banner: Drawable?,
    val icon: Drawable,
    val stopped: Boolean,
    val pinned: Boolean,
)

/** Owns the focusable accessibility window and handles D-pad app selection. */
class SwitcherOverlay(
    service: AccessibilityService,
    private val onPick: (String) -> Unit,
    private val onAppInfo: (String) -> Unit,
    private val onRemove: (String) -> Unit,
    private val onStop: (AppEntry, Boolean) -> Unit,
    private val canForceStop: () -> Boolean,
    private val onTogglePin: (String) -> Unit,
    private val onOpenSetup: () -> Unit,
    private val onBackOut: () -> Unit,
) {

    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val inflater = LayoutInflater.from(service)
    private var root: SwitcherRoot? = null
    private var stopConfirmation: View? = null
    private var focusTarget: View? = null
    private var menuCard: SwitcherCard? = null
    private var menuPress: Pair<Int, Long>? = null
    private var foregroundPkg: () -> String? = { null }
    private val handler = Handler(Looper.getMainLooper())
    private val hideStopConfirmation = Runnable(::dismissStopConfirmation)
    private val okPressTracker = OkPressTracker(::schedule, object : OkActions {
        override fun onShortPress() {
            (root?.findFocus() as? SwitcherCard)?.let { onPick(it.pkg) }
        }

        override fun onLongPress() {
            val content = root ?: return
            val card = content.findFocus() as? SwitcherCard ?: return
            if (card.isAttachedToWindow) showMenu(content, card)
        }
    })
    private val autoDismiss = Runnable {
        Log.d("TvRecents", "Switcher auto-dismissed after idle")
        onBackOut()
    }

    val isShowing: Boolean
        get() = root != null

    private companion object {
        const val IDLE_TIMEOUT_MS = 10_000L
        const val STOP_CONFIRMATION_MS = 2_500L
    }

    /** Focuses the setup shortcut when there are no entries. */
    fun show(entries: List<AppEntry>, focusIndex: Int, foregroundPkg: () -> String?) {
        dismissStopConfirmation()
        resetPresses()
        closeMenu()
        this.foregroundPkg = foregroundPkg
        val existing = root
        val content = existing ?: (inflater.inflate(R.layout.switcher, null) as SwitcherRoot).apply {
            onBack = back@{
                if (root !== this) return@back
                val card = menuCard
                if (card == null) onBackOut() else closeMenu(card)
            }
            onKey = { if (root === this) restartIdleTimer() }
            onOk = { if (root === this) onOkKey(it) }
            onDirection = { root === this && (onMenuDirection(this, it) || onSetupDirection(this, it)) }
            setupButton.setOnClickListener { onOpenSetup() }
            onFocusChanged = focus@{ focused ->
                if (root !== this) return@focus
                resetPresses()
                if (menuCard != null && focused?.parent !== menu) closeMenu()
                if (focused is SwitcherCard) {
                    focusTarget = focused
                    revealFocusedCard(focused)
                }
            }
            menu.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (root === this) menuCard?.let { positionMenu(this, it) }
            }
            // Keep the native arrow scroll from animating back to the unscaled bounds.
            scroll.isSmoothScrollingEnabled = false
            scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (root === this) (findFocus() as? SwitcherCard)?.let { revealFocusedCard(it) }
            }
            scroll.setOnScrollChangeListener { _, _, _, _, _ ->
                if (root === this) menuCard?.let { positionMenu(this, it) }
            }
        }
        val cards = content.findViewById<LinearLayout>(R.id.switcher_cards)
        cards.removeAllViews()
        entries.forEach { cards.addView(createCard(cards, it)) }
        content.setEmpty(entries.isEmpty())

        if (existing == null) {
            // Keep the window bounds stable when the menu extends above the card strip.
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                0,
                PixelFormat.TRANSLUCENT,
            )
            try {
                windowManager.addView(content, params)
            } catch (e: RuntimeException) {
                Log.w("TvRecents", "Could not show switcher", e)
                return
            }
            root = content
        }

        restartIdleTimer()
        val target = cards.getChildAt(focusIndex) ?: content.setupButton
        focusTarget = target
        content.post {
            if (root === content && focusTarget === target) target.requestFocus()
        }
    }

    fun dismiss() {
        dismissStopConfirmation()
        val content = root ?: return
        resetPresses()
        closeMenu()
        (content.findFocus() as? SwitcherCard)?.stopGlow()
        root = null
        focusTarget = null
        foregroundPkg = { null }
        handler.removeCallbacks(autoDismiss)
        try {
            windowManager.removeView(content)
        } catch (e: RuntimeException) {
            Log.w("TvRecents", "Could not remove switcher", e)
        }
    }

    fun showStoppedConfirmation(entry: AppEntry) {
        root?.findViewById<LinearLayout>(R.id.switcher_cards)?.let { cards ->
            for (index in 0 until cards.childCount) {
                val card = cards.getChildAt(index) as SwitcherCard
                if (card.pkg == entry.pkg) card.setStopped(true)
            }
        }
        dismissStopConfirmation()
        val confirmation = inflater.inflate(R.layout.switcher_stop_confirmation, null)
        confirmation.findViewById<ImageView>(R.id.stopped_app_icon).setImageDrawable(entry.icon)
        confirmation.findViewById<TextView>(R.id.stopped_confirmation_text).contentDescription =
            confirmation.resources.getString(R.string.app_stopped_description, entry.label)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = confirmation.dp(44)
        }
        try {
            windowManager.addView(confirmation, params)
            stopConfirmation = confirmation
            handler.postDelayed(hideStopConfirmation, STOP_CONFIRMATION_MS)
        } catch (e: RuntimeException) {
            Log.w("TvRecents", "Could not show stop confirmation", e)
        }
    }

    private fun dismissStopConfirmation() {
        val confirmation = stopConfirmation ?: return
        stopConfirmation = null
        handler.removeCallbacks(hideStopConfirmation)
        try {
            windowManager.removeView(confirmation)
        } catch (e: RuntimeException) {
            Log.w("TvRecents", "Could not remove stop confirmation", e)
        }
    }

    /** Debug hook: runs a press of [holdMs] through the overlay's own key dispatch (adb can't hold keys). */
    fun debugKey(keyCode: Int, holdMs: Long) {
        val content = root ?: return
        val down = SystemClock.uptimeMillis()
        content.dispatchKeyEvent(KeyEvent(down, down, KeyEvent.ACTION_DOWN, keyCode, 0))
        handler.postAtTime({
            root?.dispatchKeyEvent(KeyEvent(down, down + holdMs, KeyEvent.ACTION_UP, keyCode, 0))
        }, down + holdMs)
    }

    private fun restartIdleTimer() {
        handler.removeCallbacks(autoDismiss)
        handler.postDelayed(autoDismiss, IDLE_TIMEOUT_MS)
    }

    private fun schedule(atUptimeMs: Long, block: () -> Unit): () -> Unit {
        val runnable = Runnable(block)
        handler.postAtTime(runnable, atUptimeMs)
        return { handler.removeCallbacks(runnable) }
    }

    private fun resetPresses() {
        okPressTracker.reset()
        menuPress = null
    }

    private fun onOkKey(event: KeyEvent) {
        val content = root ?: return
        val focused = content.findFocus()
        if (focused === content.setupButton) {
            if (menuPressReleased(event)) content.setupButton.performClick()
            return
        }
        if (focused is SwitcherCard) {
            okPressTracker.onKey(
                event.action, event.repeatCount, event.downTime, event.eventTime, event.isCanceled,
            )
        } else {
            val card = menuCard ?: return
            // The release that opened the menu belongs to the card's press.
            if (!menuPressReleased(event)) return
            when (focused) {
                content.appInfoRow -> {
                    dismiss()
                    onAppInfo(card.pkg)
                }
                content.removeRow -> {
                    if (!card.entry.pinned && canRemoveCard(card.pkg, foregroundPkg())) removeCard(content, card)
                    else showMenu(content, card)
                }
                content.pinRow -> onTogglePin(card.pkg)
                content.forceStopRow, content.restartRow -> {
                    if (!card.isStopped && canForceStop()) {
                        closeMenu(card)
                        onStop(card.entry, focused === content.restartRow)
                    } else {
                        refreshForceStopAction()
                    }
                }
            }
        }
    }

    private fun menuPressReleased(event: KeyEvent): Boolean {
        val press = event.keyCode to event.downTime
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            menuPress = press
        } else if (event.action == KeyEvent.ACTION_UP && menuPress == press) {
            menuPress = null
            return !event.isCanceled
        }
        return false
    }

    private fun onMenuDirection(content: SwitcherRoot, event: KeyEvent): Boolean {
        val card = menuCard ?: return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.action == KeyEvent.ACTION_DOWN) moveFromMenu(card, event.keyCode)
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (menuPressReleased(event)) {
                    val menu = content.menu
                    val current = menu.indexOfChild(content.findFocus())
                    val candidates = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        (current - 1) downTo 0
                    } else {
                        (current + 1) until menu.childCount
                    }
                    for (index in candidates) {
                        val row = menu.getChildAt(index)
                        if (row.visibility == View.VISIBLE && row.isEnabled && row.requestFocus()) break
                    }
                }
            }
        }
        return true
    }

    private fun onSetupDirection(content: SwitcherRoot, event: KeyEvent): Boolean {
        val focused = content.findFocus()
        if (focused === content.setupButton) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                (focusTarget as? SwitcherCard)?.requestFocus()
            }
            return true
        }
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_UP || focused !is SwitcherCard) return false
        if (event.action == KeyEvent.ACTION_DOWN) content.setupButton.requestFocus()
        return true
    }

    fun refreshForceStopAction() {
        val card = menuCard ?: return
        val content = root ?: return
        val available = canForceStop()
        val enabled = available && !card.isStopped
        for (row in listOf(content.forceStopRow, content.restartRow)) {
            if (!enabled && row.hasFocus()) content.appInfoRow.requestFocus()
            row.isEnabled = enabled
            row.isFocusableInTouchMode = enabled
            row.isFocusable = enabled
            row.visibility = if (available) View.VISIBLE else View.GONE
        }
    }

    private fun showMenu(content: SwitcherRoot, card: SwitcherCard) {
        menuCard = card
        content.menu.visibility = View.VISIBLE
        card.markSource(true)
        if (content.appInfoRow.requestFocus()) {
            val canRemove = !card.entry.pinned && canRemoveCard(card.pkg, foregroundPkg())
            content.removeRow.visibility = if (canRemove) View.VISIBLE else View.GONE
            content.pinRow.setText(if (card.entry.pinned) R.string.unpin_app else R.string.pin_app)
            refreshForceStopAction()
            positionMenu(content, card)
        } else {
            closeMenu()
        }
    }

    private fun positionMenu(content: SwitcherRoot, card: SwitcherCard) {
        val menu = content.menu
        val margins = menu.layoutParams as FrameLayout.LayoutParams
        val cardPosition = IntArray(2)
        val rootPosition = IntArray(2)
        card.getLocationInWindow(cardPosition)
        content.getLocationInWindow(rootPosition)
        val gap = content.dp(20)
        val cardLeft = cardPosition[0] - rootPosition[0]
        val cardTop = cardPosition[1] - rootPosition[1]
        val right = cardLeft + card.width + gap
        val maxX = (content.width - menu.width).coerceAtLeast(0)
        val minY = margins.topMargin
        val maxY = (content.height - menu.height - margins.bottomMargin).coerceAtLeast(minY)
        val x = if (right <= maxX) right else cardLeft - gap - menu.width
        val y = cardTop + (card.height - menu.height) / 2
        menu.translationX = (x.coerceIn(0, maxX) - menu.left).toFloat()
        menu.translationY = (y.coerceIn(minY, maxY) - menu.top).toFloat()
    }

    private fun closeMenu(target: View? = null) {
        val source = menuCard ?: return
        menuCard = null
        menuPress = null
        target?.requestFocus()
        source.markSource(false)
        root?.let {
            it.menu.visibility = View.INVISIBLE
            it.removeRow.visibility = View.GONE
            it.forceStopRow.visibility = View.GONE
            it.restartRow.visibility = View.GONE
        }
    }

    private fun moveFromMenu(card: SwitcherCard, keyCode: Int) {
        val parent = card.parent as LinearLayout
        val index = parent.indexOfChild(card)
        val step = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
        val target = (index + step + parent.childCount) % parent.childCount
        closeMenu(parent.getChildAt(target))
    }

    private fun removeCard(content: SwitcherRoot, card: SwitcherCard) {
        onRemove(card.pkg)
        val cards = card.parent as LinearLayout
        val index = cards.indexOfChild(card)
        cards.removeViewAt(index)
        val target = cards.getChildAt(focusIndexAfterRemoval(index, cards.childCount)) ?: content.setupButton
        focusTarget = target
        closeMenu(target)
        content.setEmpty(cards.childCount == 0)
    }

    private fun createCard(parent: LinearLayout, app: AppEntry): View =
        (inflater.inflate(R.layout.switcher_card, parent, false) as SwitcherCard).apply {
            entry = app
            findViewById<View>(R.id.card_pinned).visibility = if (app.pinned) View.VISIBLE else View.GONE
            setStopped(app.stopped)
            val banner = findViewById<ImageView>(R.id.card_banner)
            val fallback = findViewById<View>(R.id.card_fallback)
            if (app.banner != null) {
                banner.setImageDrawable(app.banner)
                banner.visibility = View.VISIBLE
                fallback.visibility = View.GONE
            } else {
                findViewById<ImageView>(R.id.card_icon).setImageDrawable(app.icon)
                findViewById<TextView>(R.id.card_label).text = app.label
            }

            setOnKeyListener { card, keyCode, event ->
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        // Wrap around at either end; elsewhere let normal focus search move.
                        val last = parent.childCount - 1
                        val index = parent.indexOfChild(card)
                        val target = when {
                            keyCode == KeyEvent.KEYCODE_DPAD_LEFT && index == 0 -> last
                            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && index == last -> 0
                            else -> return@setOnKeyListener false
                        }
                        if (event.action == KeyEvent.ACTION_DOWN && target != index) {
                            parent.getChildAt(target).requestFocus()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
}

internal fun canRemoveCard(pkg: String, foregroundPkg: String?): Boolean = pkg != foregroundPkg

internal fun focusIndexAfterRemoval(removedIndex: Int, remainingCount: Int): Int =
    minOf(removedIndex, remainingCount - 1)

/** Handles switcher keys before they reach any child. */
internal class SwitcherRoot(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {

    var onBack: (() -> Unit)? = null
    var onKey: (() -> Unit)? = null
    var onOk: ((KeyEvent) -> Unit)? = null
    var onDirection: ((KeyEvent) -> Boolean)? = null
    var onFocusChanged: ((View?) -> Unit)? = null
    private val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, focused ->
        onFocusChanged?.invoke(focused)
    }

    val scroll: HorizontalScrollView
        get() = findViewById(R.id.switcher_scroll)

    val menu: LinearLayout
        get() = findViewById(R.id.switcher_menu)

    val setupButton: View
        get() = findViewById(R.id.switcher_setup)

    val appInfoRow: View
        get() = findViewById(R.id.switcher_app_info)

    val removeRow: View
        get() = findViewById(R.id.switcher_remove)

    val forceStopRow: View
        get() = findViewById(R.id.switcher_force_stop)

    val restartRow: View
        get() = findViewById(R.id.switcher_restart)

    val pinRow: TextView
        get() = findViewById(R.id.switcher_pin)

    fun setEmpty(empty: Boolean) {
        scroll.visibility = if (empty) View.GONE else View.VISIBLE
        findViewById<View>(R.id.switcher_empty).visibility = if (empty) View.VISIBLE else View.GONE
    }

    fun revealFocusedCard(card: SwitcherCard) {
        val viewport = scroll
        if (card.width == 0 || viewport.width == 0) return
        val cards = card.parent as LinearLayout
        val outset = card.focusOutset() + dp(8)
        // Reveal the row padding at the ends so wrapping lands like opening the row fresh.
        val left = if (card === cards.getChildAt(0)) 0 else card.left - outset
        val right = if (card === cards.getChildAt(cards.childCount - 1)) cards.width else card.right + outset
        viewport.requestChildRectangleOnScreen(cards, Rect(left, card.top, right, card.bottom), true)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        onKey?.invoke()
        return when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) onBack?.invoke()
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                onOk?.invoke(event)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN ->
                onDirection?.invoke(event) == true || super.dispatchKeyEvent(event)
            else -> super.dispatchKeyEvent(event)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnGlobalFocusChangeListener(focusListener)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnGlobalFocusChangeListener(focusListener)
        onFocusChanged?.invoke(null)
        super.onDetachedFromWindow()
    }
}

/** Draws the animated focus ring just outside the card bounds. */
internal class SwitcherCard(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {

    lateinit var entry: AppEntry
    val pkg: String get() = entry.pkg
    val isStopped: Boolean get() = stopped
    private lateinit var glow: View
    private lateinit var content: View
    private var glowAnimator: ObjectAnimator? = null
    private var isSource = false
    private var stopped = false

    private companion object {
        const val FOCUS_SCALE = 1.1f
        const val FOCUS_RING_DP = 3
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        glow = findViewById(R.id.card_glow)
        content = findViewById(R.id.card_content)
        // Square cards; the 3dp ring sits flush outside the card edge.
        findViewById<View>(R.id.card_ring).background =
            outline(FOCUS_RING_DP, 0f, context.getColor(R.color.switcher_focus_outline))
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        updateHighlight(focused)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateHighlight(isFocused)
    }

    override fun onDetachedFromWindow() {
        stopGlow()
        super.onDetachedFromWindow()
    }

    fun stopGlow() {
        glowAnimator?.cancel()
        glowAnimator = null
        glow.alpha = 1f
        glow.visibility = View.INVISIBLE
    }

    /** Keeps the card lit, with a steady ring, while its menu has the focus. */
    fun markSource(on: Boolean) {
        isSource = on
        updateHighlight(isFocused)
    }

    fun setStopped(stopped: Boolean) {
        this.stopped = stopped
        findViewById<View>(R.id.card_stopped).visibility = if (stopped) View.VISIBLE else View.GONE
        val fallback = findViewById<View>(R.id.card_fallback)
        fallback.setPaddingRelative(
            fallback.paddingStart, fallback.paddingTop, fallback.paddingEnd, if (stopped) dp(22) else 0,
        )
        contentDescription = when {
            stopped && entry.pinned -> resources.getString(R.string.stopped_pinned_card_description, entry.label)
            stopped -> resources.getString(R.string.stopped_card_description, entry.label)
            entry.pinned -> resources.getString(R.string.pinned_card_description, entry.label)
            else -> entry.label
        }
        updateHighlight(isFocused)
    }

    fun focusOutset(): Int = ceil(width * (FOCUS_SCALE - 1f) / 2f + dp(FOCUS_RING_DP) * FOCUS_SCALE).toInt()

    private fun updateHighlight(focused: Boolean) {
        val raised = focused || isSource
        val scale = if (raised) FOCUS_SCALE else 1f
        scaleX = scale
        scaleY = scale
        // Keep the artwork opaque under the scrim so the running app cannot bleed through.
        content.foreground = when {
            raised && stopped -> ColorDrawable(0x66000000)
            raised -> null
            stopped -> ColorDrawable(0xAE000000.toInt())
            else -> ColorDrawable(0x99000000.toInt())
        }
        translationZ = if (raised) dp(1).toFloat() else 0f
        stopGlow()
        if (raised && isAttachedToWindow) glow.visibility = View.VISIBLE
        if (focused && isAttachedToWindow) {
            glowAnimator = ObjectAnimator.ofFloat(glow, View.ALPHA, 1f, 0.55f).apply {
                duration = 1100L
                interpolator = AccelerateDecelerateInterpolator()
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        }
    }

    private fun outline(stroke: Int, radius: Float, color: Int) = GradientDrawable().apply {
        setStroke(dp(stroke), color)
        cornerRadius = radius * resources.displayMetrics.density
    }
}

private fun View.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

package dev.ranjan.tvrecents

/** How a window affects the tracked foreground and MRU list. */
enum class PackageKind { APP, HOME, IGNORE }

/** Package lookups needed to recognize foreground apps. */
interface PackageFacts {
    fun isHome(pkg: String, cls: String): Boolean
    fun isIme(pkg: String): Boolean
    fun isLaunchable(pkg: String): Boolean
}

/** Classifies window changes so transient surfaces leave recents alone. */
class PackageRules(
    private val ownPackage: String,
    private val facts: PackageFacts,
    private val ignored: List<Pair<String, String>> = DEFAULT_IGNORED,
) {
    fun classify(pkg: String?, cls: String?): PackageKind {
        if (pkg == null || cls == null) return PackageKind.IGNORE
        // Setup replaces the foreground app; our overlay windows do not.
        if (pkg == ownPackage && cls == "dev.ranjan.tvrecents.SetupActivity") return PackageKind.HOME
        if (pkg == ownPackage || pkg == SYSTEM_UI || facts.isIme(pkg)) return PackageKind.IGNORE
        if (ignored.any { (name, prefix) -> pkg == name && cls.startsWith(prefix) }) return PackageKind.IGNORE
        if ("Dialog" in cls || "PopupWindow" in cls) return PackageKind.IGNORE
        // Checked before launchability: a launcher with no front door must still count as Home.
        if (facts.isHome(pkg, cls)) return PackageKind.HOME
        return if (facts.isLaunchable(pkg)) PackageKind.APP else PackageKind.IGNORE
    }

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        val DEFAULT_IGNORED: List<Pair<String, String>> = listOf(
            SYSTEM_UI to "",
            "com.android.tv.settings" to "android.widget.FrameLayout",
        )
    }
}

/** Stores packages in most-recent-first order. */
interface MruStore {
    fun load(): List<String>
    fun save(packages: List<String>)
    fun loadPins(): List<String>
    fun savePins(packages: List<String>)
}

/** Encodes the ordered package list as one preference value. */
object MruCodec {
    fun encode(p: List<String>): String = p.joinToString("\n")

    fun decode(s: String?): List<String> = s.orEmpty().lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
}

/** Maintains the persisted MRU list and its current foreground app. */
class RecentsTracker(
    private val store: MruStore,
    private val rules: PackageRules,
    private val facts: PackageFacts,
    private val keep: Int = 16,
) {
    private var packages = store.load().distinct().take(keep)
    private var pins = store.loadPins().distinct().take(PIN_LIMIT)

    var currentForeground: String? = null
        private set

    fun onWindowChanged(pkg: String?, cls: String?) {
        when (rules.classify(pkg, cls)) {
            PackageKind.IGNORE -> Unit
            PackageKind.HOME -> currentForeground = null
            PackageKind.APP -> {
                val app = requireNotNull(pkg)
                currentForeground = app
                update((listOf(app) + packages.filterNot { it == app }).take(keep))
            }
        }
    }

    fun visible(limit: Int = 8): List<String> = (pins.asSequence() + packages.asSequence())
        .distinct()
        .filter(facts::isLaunchable)
        .take(limit)
        .toList()

    fun remove(pkg: String) {
        update(packages.filterNot { it == pkg })
        if (isPinned(pkg)) updatePins(pins - pkg)
    }

    fun isPinned(pkg: String): Boolean = pkg in pins

    fun togglePin(pkg: String): Boolean {
        val next = if (isPinned(pkg)) {
            pins - pkg
        } else {
            val availablePins = pins.filter(facts::isLaunchable)
            if (availablePins.size >= PIN_LIMIT || pkg !in packages || !facts.isLaunchable(pkg)) return false
            availablePins + pkg
        }
        updatePins(next)
        return true
    }

    private fun updatePins(next: List<String>) {
        pins = next
        store.savePins(next)
    }

    /** Starts on the most recent shown app other than the foreground, regardless of pin order. */
    fun initialFocusIndex(shown: List<String>): Int {
        val previous = packages.firstOrNull { it != currentForeground && it in shown }
            ?: shown.firstOrNull { it != currentForeground }
            ?: shown.firstOrNull()
        return previous?.let(shown::indexOf) ?: -1
    }

    private fun update(next: List<String>) {
        if (next == packages) return
        packages = next
        store.save(next)
    }

    companion object {
        const val PIN_LIMIT = 3
    }
}

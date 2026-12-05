package dev.ranjan.tvrecents

import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.inputmethod.InputMethodManager

/** Resolves launcher, keyboard and front-door activity information from Android. */
class AndroidPackageFacts(context: Context) : PackageFacts {
    private val pm = context.packageManager
    private val inputMethods = context.getSystemService(InputMethodManager::class.java)
    private var homeActivities = emptyMap<String, List<String>>()

    override fun isHome(pkg: String, cls: String): Boolean {
        if (pkg !in homeActivities) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            homeActivities = pm.queryIntentActivities(intent, 0)
                .groupBy({ it.activityInfo.packageName }, { it.activityInfo.name })
        }
        return homeActivities[pkg]?.any { matchesHomeActivity(it, cls) } == true
    }

    override fun isIme(pkg: String): Boolean =
        inputMethods?.enabledInputMethodList?.any { it.packageName == pkg } == true

    override fun isLaunchable(pkg: String): Boolean = try {
        AppLauncher.frontDoorIntent(pm, pkg) != null
    } catch (e: RuntimeException) {
        Log.w("TvRecents", "Could not resolve launch activity for $pkg", e)
        false
    }
}

// Settings can provide Android's boot-time fallback without being the launcher.
internal fun matchesHomeActivity(homeClass: String, windowClass: String): Boolean =
    homeClass.substringAfterLast('.') != "FallbackHome" || windowClass == homeClass

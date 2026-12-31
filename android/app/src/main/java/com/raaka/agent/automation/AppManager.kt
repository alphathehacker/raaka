package com.raaka.agent.automation

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
)

/**
 * Pure Kotlin app discovery & matching logic (JVM-testable without a device).
 */
class AppCatalogMatcher {
    fun filterApps(apps: List<InstalledAppInfo>, query: String?): List<InstalledAppInfo> {
        val sorted = apps
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
        val needle = query?.trim()?.lowercase().orEmpty()
        if (needle.isEmpty()) return sorted
        return sorted.filter {
            it.label.lowercase().contains(needle) || it.packageName.lowercase().contains(needle)
        }
    }

    fun findBestMatch(apps: List<InstalledAppInfo>, nameOrPackage: String): InstalledAppInfo? {
        val needle = nameOrPackage.trim().lowercase()
        if (needle.isEmpty()) return null
        // 1. Exact package name
        apps.firstOrNull { it.packageName.lowercase() == needle }?.let { return it }
        // 2. Exact display label
        apps.firstOrNull { it.label.trim().lowercase() == needle }?.let { return it }
        // 3. Label prefix match
        apps.firstOrNull { it.label.trim().lowercase().startsWith(needle) }?.let { return it }
        // 4. Label or package substring match
        return apps.firstOrNull {
            it.label.lowercase().contains(needle) || it.packageName.lowercase().contains(needle)
        }
    }
}

/**
 * Discovers and launches launchable installed apps via official PackageManager APIs.
 * Respects Android 11+ `<queries>` package visibility restrictions.
 */
class AppManager(
    private val context: Context,
    private val matcher: AppCatalogMatcher = AppCatalogMatcher(),
) : AppDiscoveryContract {

    private val packageManager: PackageManager get() = context.packageManager

    fun discoverApps(query: String? = null): List<InstalledAppInfo> {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                launcherIntent,
                PackageManager.ResolveInfoFlags.of(0L),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(launcherIntent, 0)
        }
        val apps = resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = info.loadLabel(packageManager)?.toString()?.trim().orEmpty().ifBlank { pkg }
            InstalledAppInfo(packageName = pkg, label = label)
        }
        return matcher.filterApps(apps, query)
    }

    fun findByName(nameOrPackage: String): InstalledAppInfo? {
        val apps = discoverApps()
        return matcher.findBestMatch(apps, nameOrPackage)
    }

    override suspend fun listLaunchablePackages(): List<Pair<String, String>> =
        discoverApps().map { it.packageName to it.label }

    override suspend fun openApp(packageName: String): Boolean {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }
}

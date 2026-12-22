package com.skyphone.overlay.agent

import android.content.ComponentName
import android.content.Context
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.input.SkyAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Root is used ONLY for the fixed commands below, each triggered by an explicit user action/toggle.
 * The AI never gets shell access, never sees this class, and no command touches user files:
 * they only change the accessibility-service and battery-whitelist settings for this app.
 */
object RootShell {
    @Volatile var available: Boolean? = null
        private set

    private val SAFE_TOKEN = Regex("[A-Za-z0-9._/:$-]+")

    private suspend fun su(command: String, timeoutSec: Long = 6): Pair<Int, String> = withContext(Dispatchers.IO) {
        runCatching {
            val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                p.destroy()
                return@runCatching -1 to "timeout"
            }
            p.exitValue() to p.inputStream.bufferedReader().readText().trim()
        }.getOrElse { -1 to (it.message ?: "su failed") }
    }

    suspend fun check(): Boolean {
        val (code, out) = su("id", timeoutSec = 10)
        val ok = code == 0 && out.contains("uid=0")
        available = ok
        OverlayLog.i("root available=$ok")
        return ok
    }

    /** Adds this app's accessibility service to the enabled list (keeps every other service). */
    suspend fun enableAccessibility(context: Context): Boolean {
        val component = ComponentName(context, SkyAccessibilityService::class.java).flattenToString()
        if (!SAFE_TOKEN.matches(component)) return false
        val (_, current) = su("settings get secure enabled_accessibility_services")
        val list = current.lines().lastOrNull().orEmpty().trim().takeUnless { it == "null" }.orEmpty()
        val entries = list.split(':').filter { it.isNotBlank() }
        if (entries.any { it.equals(component, ignoreCase = true) } && SkyAccessibilityService.instance != null) return true
        val merged = (entries.filterNot { it.equals(component, ignoreCase = true) } + component).joinToString(":")
        if (!merged.split(':').all { SAFE_TOKEN.matches(it) }) return false
        val (code, _) = su("settings put secure enabled_accessibility_services '$merged' && settings put secure accessibility_enabled 1")
        OverlayLog.i("root enableAccessibility ok=${code == 0}")
        return code == 0
    }

    /** Exempts this app from Doze so it stays ready ("随叫随到"). */
    suspend fun whitelistBattery(context: Context): Boolean {
        val pkg = context.packageName
        if (!SAFE_TOKEN.matches(pkg)) return false
        val (code, out) = su("dumpsys deviceidle whitelist +$pkg")
        OverlayLog.i("root battery whitelist code=$code ${out.take(80)}")
        return code == 0
    }
}

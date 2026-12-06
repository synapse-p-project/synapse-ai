package com.example.synapse.feature.capture

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.example.synapse.feature.ondevice.DeviceAccounts
import java.security.MessageDigest

data class CapturedLine(
    val id: String,
    val sender: String,
    val text: String,
    val date: String,
    val time: String,
    val kind: String
)

object KakaoCapture {
    internal const val PREFERENCES = "kakao_capture_consent"
    internal const val OWNER = "enabledAccount"
    private fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    // A process may be killed between sign-out and service shutdown. Validate the owner again
    // before even looking at a window. Avoid a Keystore decryption on every accessibility event.
    private var checkedSession: String? = null
    private var checkedAccount: String? = null

    @Synchronized internal fun activeAccount(context: Context): String? {
        val prefs = preferences(context)
        val owner = prefs.getString(OWNER, null) ?: return null
        val session = context.getSharedPreferences("device_session", Context.MODE_PRIVATE).getString("login", null)
        if (session == null || session != checkedSession) {
            checkedAccount = if (session == null) null else DeviceAccounts.current(context)?.id
            checkedSession = session
        }
        if (owner == checkedAccount) return owner
        prefs.edit().remove(OWNER).commit()
        return null
    }

    fun isEnabled(context: Context, accountKey: String): Boolean =
        accountKey.isNotBlank() && activeAccount(context) == accountKey

    fun setEnabled(context: Context, accountKey: String, enabled: Boolean) {
        require(accountKey.isNotBlank())
        val prefs = preferences(context)
        if (enabled) {
            require(DeviceAccounts.current(context)?.id == accountKey) { "로그인 계정을 확인해 주세요." }
            check(prefs.edit().putString(OWNER, accountKey).commit())
        } else if (prefs.getString(OWNER, null) == accountKey) {
            check(prefs.edit().remove(OWNER).commit())
        }
    }

    fun hasAccessibility(context: Context): Boolean {
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
        val service = ComponentName(context, KakaoCaptureService::class.java)
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { ComponentName.unflattenFromString(it.id) == service }
    }

    fun settingsIntent() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
}

internal fun captureFingerprint(vararg fields: String): String {
    val input = fields.joinToString("") { it.length.toString() + ":" + it }
    return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
}

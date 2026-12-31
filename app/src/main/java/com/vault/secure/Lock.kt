package com.vault.secure

import android.accessibilityservice.AccessibilityService
import android.content.*
import android.util.Base64
import android.widget.Toast
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.*
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.biometric.BiometricManager.Authenticators.*
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.*
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

fun finger(a: FragmentActivity, ok: () -> Unit) {
    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = ok()
    }
    BiometricPrompt(a, ContextCompat.getMainExecutor(a), callback).authenticate(
        BiometricPrompt.PromptInfo.Builder().setTitle("بصمة الإصبع").setNegativeButtonText("استخدم الرمز")
            .setAllowedAuthenticators(BIOMETRIC_WEAK).build())
}

object Pin {
    private fun p(c: Context) = c.getSharedPreferences("pin", Context.MODE_PRIVATE)
    private fun hash(pin: String, salt: ByteArray) = Base64.encodeToString(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pin.toCharArray(), salt, 100_000, 256)).encoded, Base64.NO_WRAP)
    fun has(c: Context) = p(c).contains("real")
    fun set(c: Context, key: String, pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        p(c).edit().putString(key, Base64.encodeToString(salt, Base64.NO_WRAP) + ":" + hash(pin, salt)).apply()
    }
    fun check(c: Context, key: String, pin: String): Boolean {
        val (salt, h) = p(c).getString(key, null)?.split(":") ?: return false
        return hash(pin, Base64.decode(salt, Base64.NO_WRAP)) == h
    }
    /** يعيد real أو decoy أو no، و wait بعد 5 محاولات خاطئة */
    fun match(c: Context, pin: String): String {
        val now = System.currentTimeMillis()
        if (now < p(c).getLong("until", 0)) return "wait"
        val k = listOf("real", "decoy").firstOrNull { check(c, it, pin) }
        val n = if (k == null) p(c).getInt("fails", 0) + 1 else 0
        p(c).edit().putInt("fails", n).putLong("until", if (n >= 5) now + 30_000 else 0).apply()
        return k ?: "no"
    }
}

@Composable fun PinPad(title: String, onFinger: (() -> Unit)? = null, submit: (String) -> String?) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), Arrangement.Center, Alignment.CenterHorizontally) {
        Text("🔐", fontSize = 48.sp)
        Text(title, style = MaterialTheme.typography.titleLarge)
        Text("●".repeat(pin.length).ifEmpty { " " }, fontSize = 28.sp)
        Text(error, color = MaterialTheme.colorScheme.error)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            listOf("123", "456", "789", "⌫0✓").forEach { row ->
                Row {
                    row.forEach { k ->
                        FilledTonalButton({
                            error = ""
                            when (k) {
                                '⌫' -> pin = pin.dropLast(1)
                                '✓' -> { error = submit(pin) ?: ""; pin = "" }
                                else -> if (pin.length < 8) pin += k
                            }
                        }, Modifier.padding(6.dp).size(76.dp), contentPadding = PaddingValues(0.dp)) { Text(k.toString(), fontSize = 24.sp) }
                    }
                }
            }
        }
        if (onFinger != null) TextButton(onFinger) { Text("استخدام البصمة") }
    }
}

@Composable fun NewPin(title: String, done: (String) -> Unit) {
    var first by remember { mutableStateOf<String?>(null) }
    PinPad(if (first == null) title else "أعد إدخال الرمز") { p ->
        when {
            p.length < 4 -> "4 أرقام على الأقل"
            first == null -> { first = p; null }
            first == p -> { done(p); null }
            else -> { first = null; "الرمزان غير متطابقين" }
        }
    }
}

class LockService : AccessibilityService() {
    companion object { var unlocked: String? = null }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { unlocked = null }
    }
    override fun onServiceConnected() { registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF)) }
    override fun onDestroy() { runCatching { unregisterReceiver(screenOff) }; super.onDestroy() }
    override fun onInterrupt() {}
    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName || pkg == unlocked) return
        val locked = getSharedPreferences("lock", MODE_PRIVATE).getStringSet("apps", emptySet())!!
        if (pkg in locked) {
            startActivity(Intent(this, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("pkg", pkg))
        } else if (runCatching { packageManager.getActivityInfo(ComponentName(pkg, e.className.toString()), 0) }.isSuccess) {
            unlocked = null // انتقل المستخدم إلى تطبيق آخر
        }
    }
}

class LockActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = home()
        })
        if (!Pin.has(this)) { Toast.makeText(this, "افتح الخزنة وعيّن الرمز أولاً", Toast.LENGTH_LONG).show(); home(); return }
        val ok = { LockService.unlocked = intent.getStringExtra("pkg"); finish() }
        setContent {
            MaterialTheme(darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    PinPad("التطبيق مقفل", { finger(this, ok) }) { pin ->
                        when (Pin.match(this, pin)) { "real" -> { ok(); null }; "wait" -> "انتظر 30 ثانية"; else -> { intruder(this); "رمز خاطئ" } }
                    }
                }
            }
        }
        finger(this, ok)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent) }
    private fun home() {
        startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}

package com.scanx.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat

/** App lock: fingerprint, face or the screen lock, asked when ScanX opens or returns after 30 s away. */
object Lock {
    private const val PREFS = "scanx"
    private const val KEY = "app_lock"
    private const val GRACE_MS = 30_000L
    const val AUTHENTICATORS = BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    var locked = true
        private set
    /** Set before opening the scanner or a share sheet, so coming back doesn't ask again. */
    var expectingReturn = false
    private var started = 0
    private var backgroundAt = 0L

    fun isEnabled(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        if (on) locked = false
    }

    fun canUse(ctx: Context) =
        BiometricManager.from(ctx).canAuthenticate(AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS

    fun unlocked() {
        locked = false
    }

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                if (started == 0 && backgroundAt > 0 && !expectingReturn &&
                    System.currentTimeMillis() - backgroundAt > GRACE_MS) locked = true
                if (started == 0) expectingReturn = false
                started++
            }
            override fun onActivityStopped(a: Activity) {
                started--
                if (started == 0) backgroundAt = System.currentTimeMillis()
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }

    /** Asks for biometrics or the screen lock. */
    fun prompt(activity: AppCompatActivity, title: String, onResult: (Boolean) -> Unit) {
        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onResult(true)
                override fun onAuthenticationError(code: Int, msg: CharSequence) = onResult(false)
            })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(AUTHENTICATORS)
            .build()
        prompt.authenticate(info)
    }
}

/** Base for every screen: hides its content until the app is unlocked. */
open class LockedActivity : AppCompatActivity() {
    private var prompting = false

    /** Called each time the screen starts and is free to use (unlocked, or no lock set). */
    protected open fun onUnlocked() {}

    override fun onStart() {
        super.onStart()
        val content = findViewById<View>(android.R.id.content)
        if (!Lock.isEnabled(this) || !Lock.locked) {
            content.visibility = View.VISIBLE
            onUnlocked()
            return
        }
        if (!Lock.canUse(this)) { // lock was removed from the phone: don't trap the user out
            Lock.unlocked()
            onUnlocked()
            return
        }
        content.visibility = View.INVISIBLE
        if (prompting) return
        prompting = true
        Lock.prompt(this, getString(R.string.unlock_title)) { ok ->
            prompting = false
            if (ok) {
                Lock.unlocked()
                content.visibility = View.VISIBLE
                onUnlocked()
            } else {
                finishAffinity()
            }
        }
    }
}

class ScanXApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.applyTheme(Prefs.theme(this))
        Ocr.mode = Prefs.ocrMode(this)
        Lock.install(this)
        Feedback.install(this)
        Thread { try { Trash.purgeExpired(this) } catch (_: Exception) {} }.start()
        Thread { try { Reminders.rearm(this) } catch (_: Exception) {} }.start()
    }
}

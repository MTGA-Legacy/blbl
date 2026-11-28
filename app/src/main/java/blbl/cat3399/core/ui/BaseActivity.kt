package blbl.cat3399.core.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.remote.RemoteCommandHost
import blbl.cat3399.core.remote.RemoteKeyDispatchContext
import blbl.cat3399.core.remote.RemoteControlManager
import blbl.cat3399.core.theme.ThemePresets
import blbl.cat3399.ui.MainActivity

open class BaseActivity : AppCompatActivity(), RemoteCommandHost {
    private var createdUiScaleFactor: Float? = null
    private var pendingUiScaleRecreate: Boolean = false
    protected var restoredState: Bundle? = null
        private set

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiDensity.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (shouldApplyThemePreset()) {
            ThemePresets.applyTo(this)
        }
        restoredState = sanitizeSavedInstanceState(savedInstanceState)
        super.onCreate(restoredState)
        createdUiScaleFactor = UiScale.factor(this)
    }

    override fun onResume() {
        super.onResume()
        maybeRecreateOnUiScaleChanged()
    }

    fun reapplyWindowDisplayPolicy() {
        WindowDisplayPolicy.reapply(this)
    }

    protected open fun shouldRecreateOnUiScaleChange(): Boolean = true

    protected open fun shouldApplyThemePreset(): Boolean = true

    override fun handleRemoteKey(keyCode: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0)
        RemoteKeyDispatchContext.withRemote {
            dispatchKeyEvent(down)
            dispatchKeyEvent(up)
        }
        return true
    }

    override fun handleRemoteText(text: String): Boolean {
        val focused = currentFocus
        val editText = focused as? EditText ?: return false
        editText.setText(text)
        editText.setSelection(editText.text?.length ?: 0)
        return true
    }

    override fun handleRemoteSubmit(): Boolean {
        val editText = currentFocus as? EditText ?: return false
        val action = editText.imeOptions and EditorInfo.IME_MASK_ACTION
        val resolvedAction = if (action == EditorInfo.IME_ACTION_NONE) EditorInfo.IME_ACTION_DONE else action
        editText.onEditorAction(resolvedAction)
        return true
    }

    override fun handleRemoteHome(): Boolean {
        if (isFinishing || isDestroyed) return false
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(RemoteControlManager.EXTRA_HOME_REQUEST, true),
        )
        return true
    }

    private fun sanitizeSavedInstanceState(savedInstanceState: Bundle?): Bundle? {
        val state = savedInstanceState ?: return null
        state.classLoader = javaClass.classLoader
        return try {
            // Force unparcel up front so a bad saved state degrades to cold start instead of
            // crashing inside Activity/Fragment restoration.
            state.keySet()
            state
        } catch (t: Throwable) {
            if (!isBadSavedStateThrowable(t)) throw t
            AppLog.w("SavedState", "drop corrupted savedInstanceState for ${javaClass.simpleName}", t)
            null
        }
    }

    private fun isBadSavedStateThrowable(t: Throwable): Boolean {
        var current: Throwable? = t
        while (current != null) {
            when (current) {
                is BadParcelableException,
                is ClassNotFoundException,
                -> return true
            }
            if (current.message?.contains("ClassNotFoundException when unmarshalling") == true) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun maybeRecreateOnUiScaleChanged() {
        if (!shouldRecreateOnUiScaleChange()) return
        if (isFinishing || isDestroyed) return

        val created = createdUiScaleFactor ?: UiScale.factor(this).also { createdUiScaleFactor = it }
        val now = UiScale.factor(this)
        if (created == now) return

        if (pendingUiScaleRecreate) return
        pendingUiScaleRecreate = true
        createdUiScaleFactor = now

        // Post to avoid triggering recreate while subclasses are still running their own onResume logic.
        window?.decorView?.post {
            pendingUiScaleRecreate = false
            if (!shouldRecreateOnUiScaleChange()) return@post
            if (isFinishing || isDestroyed) return@post
            recreate()
        }
    }

    protected fun applyCloseTransitionNoAnim() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}

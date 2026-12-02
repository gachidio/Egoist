package com.egoist.app

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class EditActivity : ComponentActivity() {
    private var edit: EditSession? = null
    private var video: VideoViewport? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = EgoistService.activeEdit?.takeIf {
            it.id == intent.getLongExtra(SESSION_ID, -1L)
        }
        if (session == null) {
            finish()
            return
        }
        edit = session
        onBackPressedDispatcher.addCallback(this) {
            session.dismissPresentation()
            finish()
        }
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val copy = localized(this, session.english)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val viewport = VideoViewport(this).apply {
            contentDescription = copy.getString(R.string.video_description)
        }
        video = viewport
        root.addView(viewport, FrameLayout.LayoutParams(-1, -1))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        fun warningText(message: Int) = TextView(copy).apply {
            setText(message)
            setTextColor(Color.WHITE)
            setBackgroundColor(0xe6000000.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isVisible = false
        }
        val warning = warningText(R.string.speaker_unavailable)
        val videoWarning = warningText(R.string.video_unavailable)
        val stop = Button(copy).apply {
            setText(R.string.action_stop)
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(0xffaa2126.toInt())
            minHeight = dp(52)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setOnClickListener { EgoistService.request(this@EditActivity, EgoistService.STOP, session.id) }
        }
        controls.addView(warning, LinearLayout.LayoutParams(-2, -2))
        controls.addView(videoWarning, LinearLayout.LayoutParams(-2, -2))
        controls.addView(stop, LinearLayout.LayoutParams(-2, -2))
        root.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        ViewCompat.setOnApplyWindowInsetsListener(controls) { view, insets ->
            val safe = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemGestures(),
            )
            view.setPadding(safe.left + dp(16), dp(8), safe.right + dp(16), safe.bottom + dp(12))
            insets
        }
        setContentView(root)
        WindowCompat.getInsetsController(window, root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }

        lifecycleScope.launch {
            AppState.state.collect { state ->
                if (state.mode != Mode.PLAYING || EgoistService.activeEdit !== session) {
                    finish()
                } else {
                    warning.isVisible = state.speakerUnavailable
                }
            }
        }
        lifecycleScope.launch {
            session.videoUnavailable.collect { videoWarning.isVisible = it }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val id = intent.getLongExtra(SESSION_ID, -1L)
        if (edit?.id == id || EgoistService.activeEdit?.id != id) return
        setIntent(intent)
        recreate()
    }

    override fun onStart() {
        super.onStart()
        video?.let { edit?.attach(it) }
    }

    override fun onStop() {
        video?.let { edit?.detach(it) }
        super.onStop()
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    companion object {
        private const val SESSION_ID = "session_id"

        internal fun intent(context: Context, id: Long): Intent =
            Intent(context, EditActivity::class.java)
                .putExtra(SESSION_ID, id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        internal fun present(context: Context, id: Long) {
            runCatching { context.startActivity(intent(context, id)) }
        }
    }
}

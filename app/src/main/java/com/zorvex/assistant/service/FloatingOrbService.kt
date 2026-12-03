package com.zorvex.assistant.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import com.zorvex.assistant.MainActivity
import com.zorvex.assistant.R
import kotlin.math.abs

class FloatingOrbService : Service() {

    private var windowManager: WindowManager? = null
    private var orbView: ImageView? = null
    private var params: WindowManager.LayoutParams? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            isRunning = false
            stateListener?.invoke()
            stopSelf()
            return
        }
        attachOrbIfNeeded()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            isRunning = false
            stateListener?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        attachOrbIfNeeded()
        return START_STICKY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOrbIfNeeded() {
        if (orbView != null) {
            isRunning = true
            stateListener?.invoke()
            return
        }

        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            isRunning = false
            stopSelf()
            return
        }
        windowManager = wm

        val sizePx = (68 * resources.displayMetrics.density).toInt()
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val orb = ImageView(this).apply {
            setImageResource(R.drawable.ic_zorvex_orb)
            contentDescription = "ZORVEX Floating Orb"
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 260
        }

        var isDragging = false
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!isDragging) launchMain(MainActivity.ACTION_START_VOICE)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!isDragging) launchMain(MainActivity.ACTION_OPEN_TYPE_PROMPT)
                return true
            }
        })

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        orb.setOnTouchListener { _: View, event: MotionEvent ->
            gestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isDragging = false
                    initialX = lp.x
                    initialY = lp.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        isDragging = true
                    }
                    if (isDragging) {
                        lp.x = initialX + dx
                        lp.y = initialY + dy
                        runCatching { windowManager?.updateViewLayout(orb, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(orb, lp)
            orbView = orb
            params = lp
            isRunning = true
            stateListener?.invoke()
        } catch (_: Exception) {
            orbView = null
            isRunning = false
            stateListener?.invoke()
            stopSelf()
        }
    }

    private fun launchMain(action: String) {
        val intent = Intent(this, MainActivity::class.java).apply {
            this.action = action
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }

    override fun onDestroy() {
        orbView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        orbView = null
        isRunning = false
        stateListener?.invoke()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var stateListener: (() -> Unit)? = null
    }
}

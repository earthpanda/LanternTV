package com.dongpiandi.douyintv

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged

/** PlayTV-style loading card tied to the page's existing loading status. */
internal class PageLoadingIndicator(private val activity: Activity, status: TextView) {
    private val host = activity.findViewById<FrameLayout>(android.R.id.content)
    private val icon = ImageView(activity).apply {
        setImageResource(R.drawable.lantern_loading_indicator)
        imageTintList = ColorStateList.valueOf(Color.rgb(50, 131, 245))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val card = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val inset = resources.designPoints(24f)
        setPadding(inset, inset, inset, inset)
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#CC20232B"))
            cornerRadius = resources.designPoints(16f).toFloat()
        }
        elevation = resources.designPoints(16f).toFloat()
        addView(icon, LinearLayout.LayoutParams(resources.designPoints(32f), resources.designPoints(32f)))
        addView(TextView(context).apply {
            text = "加载中"
            setTextColor(Color.parseColor("#F2FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_PT, 14f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = resources.designPoints(8f) })
        visibility = View.GONE
    }
    private val spinner = ObjectAnimator.ofFloat(icon, View.ROTATION, 0f, 360f).apply {
        duration = 800
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
    }

    init {
        host.addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        status.doAfterTextChanged { text ->
            val message = text?.toString().orEmpty()
            val loading = message.startsWith("正在加载") || message.startsWith("正在读取账号资料")
            card.visibility = if (loading) View.VISIBLE else View.GONE
            val started = (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState
                ?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) == true
            if (loading && started && !spinner.isStarted) spinner.start()
            if (!loading) { spinner.cancel(); icon.rotation = 0f }
        }
        (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.addObserver(
            object : androidx.lifecycle.DefaultLifecycleObserver {
                override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                    if (card.visibility == View.VISIBLE && !spinner.isStarted) spinner.start()
                }
                override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
                    spinner.cancel()
                    icon.rotation = 0f
                }
                override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                    spinner.cancel()
                }
            }
        )
    }
}

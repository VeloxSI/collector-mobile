package com.example.csicollector

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/** Shared instrument palette: system light/dark, one teal accent, semantic red for errors. */
internal class NativeUi(val context: Context) {
    val background get() = context.getColor(R.color.csi_canvas)
    val surface get() = context.getColor(R.color.csi_surface)
    val ink get() = context.getColor(R.color.csi_ink)
    val muted get() = context.getColor(R.color.csi_muted)
    val accent get() = context.getColor(R.color.csi_accent)
    val onAccent get() = context.getColor(R.color.csi_on_accent)
    val border get() = context.getColor(R.color.csi_border)
    val danger get() = context.getColor(R.color.csi_danger)

    fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun text(size: Float = 14f, bold: Boolean = false, muted: Boolean = false): TextView = TextView(context).apply {
        textSize = size
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        setTextColor(if (muted) this@NativeUi.muted else ink)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    fun button(label: String, primary: Boolean = false, destructive: Boolean = false): MaterialButton {
        val attr = if (primary) com.google.android.material.R.attr.materialButtonStyle
            else com.google.android.material.R.attr.materialButtonOutlinedStyle
        return MaterialButton(context, null, attr).apply {
            text = label
            isAllCaps = false
            cornerRadius = dp(12)
            minHeight = dp(48)
            insetTop = 0
            insetBottom = 0
            maxLines = 1
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 12, 15, 1, TypedValue.COMPLEX_UNIT_SP)
            val color = if (destructive) danger else accent
            val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
            setTextColor(ColorStateList(states, intArrayOf(muted, if (primary) onAccent else color)))
            backgroundTintList = ColorStateList(states, intArrayOf(surface, if (primary) color else surface))
            strokeColor = ColorStateList.valueOf(if (primary) color else border)
            strokeWidth = if (primary) 0 else dp(1)
        }
    }

    fun rounded(color: Int = surface, radius: Int = 16, stroke: Boolean = false): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke) setStroke(dp(1), border)
    }

    data class Input(val view: TextInputLayout, val edit: TextInputEditText)

    fun field(label: String, hint: String = ""): Input {
        val wrapper = TextInputLayout(context).apply {
            this.hint = label
            placeholderText = hint
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxCornerRadii(dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat())
            boxBackgroundColor = surface
            boxStrokeColor = accent
            defaultHintTextColor = ColorStateList.valueOf(muted)
        }
        val edit = TextInputEditText(wrapper.context).apply {
            textSize = 15f
            setTextColor(ink)
            setHintTextColor(muted)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            minHeight = dp(52)
        }
        wrapper.addView(edit)
        return Input(wrapper, edit)
    }
}

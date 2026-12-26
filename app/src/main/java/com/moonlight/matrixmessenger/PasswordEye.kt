package com.moonlight.matrixmessenger

import android.annotation.SuppressLint
import android.text.method.PasswordTransformationMethod
import android.widget.EditText

// Puts an eye on the right of a password box. Tap it to see what you typed, tap again to hide.
// It only ever shows the text in that one box; it can't reveal a saved or forgotten password.
object PasswordEye {
    @SuppressLint("ClickableViewAccessibility")
    fun attach(field: EditText) {
        var showing = false
        val set = {
            field.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (showing) R.drawable.ic_eye_off else R.drawable.ic_eye, 0)
            field.compoundDrawablePadding = 8
        }
        set()
        field.setOnTouchListener { _, e ->
            if (e.action != android.view.MotionEvent.ACTION_UP) return@setOnTouchListener false
            val icon = field.compoundDrawablesRelative[2] ?: return@setOnTouchListener false
            val rtl = field.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            val hit = if (rtl) e.x <= field.paddingLeft + icon.bounds.width()
                      else e.x >= field.width - field.paddingRight - icon.bounds.width()
            if (!hit) return@setOnTouchListener false
            showing = !showing
            // Keep the cursor where it was, and don't lose the chosen font.
            val at = field.selectionEnd
            val font = field.typeface
            field.transformationMethod = if (showing) null else PasswordTransformationMethod.getInstance()
            field.typeface = font
            field.setSelection(at.coerceIn(0, field.text.length))
            set()
            field.performClick()
            true
        }
    }
}

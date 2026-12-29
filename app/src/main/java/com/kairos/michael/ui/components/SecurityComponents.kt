package com.kairos.michael.ui.components

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.kairos.michael.crypto.CryptoEnvelope
import com.kairos.michael.ui.theme.SlateTextMuted

/**
 * Hardened EditText rejecting full/partial obscuration and copy/cut/share context actions.
 */
private class SecureEditText(context: Context) : EditText(context) {
    var suppressWatcher: Boolean = false

    override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
        val flags = event.flags
        if ((flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0 ||
            (flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
        ) {
            return false
        }
        return super.onFilterTouchEventForSecurity(event)
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id == android.R.id.copy || id == android.R.id.cut || id == android.R.id.shareText) {
            return false
        }
        return super.onTextContextMenuItem(id)
    }
}

private val blockCopyShareCallback = object : ActionMode.Callback {
    override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
    override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
    override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean = false
    override fun onDestroyActionMode(mode: ActionMode?) = Unit
}

private fun roundedBg(colorArgb: Int, outlineArgb: Int, density: Float, strokeDp: Float = 1f): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 12f * density
        setColor(colorArgb)
        setStroke((strokeDp * density).toInt().coerceAtLeast(1), outlineArgb)
    }

/**
 * Security-hardened density-scaled text field backed by native EditText.
 */
@Composable
fun PrivateTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    minLines: Int = 3,
    maxLength: Int = 4000,
    singleLine: Boolean = false
) {
    val textColor = MaterialTheme.colorScheme.onSurface.toArgb()
    // Verified >= 4.8:1 contrast on SlateElevated (#222637).
    val hintColor = SlateTextMuted.toArgb()
    val bgColor = MaterialTheme.colorScheme.surfaceVariant.toArgb()
    val outlineColor = MaterialTheme.colorScheme.outline.toArgb()
    val focusOutlineColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f).toArgb()

    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentMaxLen by rememberUpdatedState(maxLength)

    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (singleLine) 52.dp else (minLines * 24 + 24).dp),
        factory = { ctx ->
            val d = ctx.resources.displayMetrics.density
            SecureEditText(ctx).apply {
                background = roundedBg(bgColor, outlineColor, d)
                setOnFocusChangeListener { v, hasFocus ->
                    v.background = roundedBg(bgColor, if (hasFocus) focusOutlineColor else outlineColor, d, if (hasFocus) 1.5f else 1f)
                }
                setTextColor(textColor)
                setHintTextColor(hintColor)
                hint = placeholder
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                val pxH = (14 * d).toInt()
                val pxV = (12 * d).toInt()
                setPadding(pxH, pxV, pxH, pxV)
                gravity = if (singleLine) Gravity.CENTER_VERTICAL else Gravity.TOP or Gravity.START
                isSingleLine = singleLine
                maxLines = if (singleLine) 1 else 10
                inputType = if (singleLine) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                } else {
                    InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
                    EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                    (if (singleLine) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NONE)
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                filterTouchesWhenObscured = true
                customSelectionActionModeCallback = blockCopyShareCallback
                customInsertionActionModeCallback = blockCopyShareCallback
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                }
                setText(value)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        if (suppressWatcher) return
                        val raw = s?.toString().orEmpty()
                        if (raw.length > currentMaxLen) {
                            suppressWatcher = true
                            val clamped = raw.take(currentMaxLen)
                            s?.replace(0, s.length, clamped)
                            suppressWatcher = false
                            currentOnChange(clamped)
                        } else {
                            currentOnChange(raw)
                        }
                    }
                })
            }
        },
        update = { edit ->
            val sec = edit as SecureEditText
            if (edit.text.toString() != value) {
                sec.suppressWatcher = true
                edit.setText(value)
                edit.setSelection(value.length.coerceAtMost(edit.text.length))
                sec.suppressWatcher = false
            }
            edit.hint = placeholder
        }
    )
}

class PassphraseHandle {
    internal var editText: EditText? = null

    fun extractCharArray(): CharArray {
        val e = editText?.text ?: return CharArray(0)
        val out = CharArray(e.length)
        for (i in 0 until e.length) {
            out[i] = e[i]
        }
        return out
    }

    fun clear() {
        val e = editText?.text ?: return
        if (e.isNotEmpty()) {
            val zeros = "\u0000".repeat(e.length)
            e.replace(0, e.length, zeros)
            e.clear()
        }
    }

    internal fun release() {
        clear()
        editText = null
    }
}

@Composable
fun rememberPassphraseHandle(): PassphraseHandle {
    val handle = remember { PassphraseHandle() }
    DisposableEffect(Unit) {
        onDispose { handle.release() }
    }
    return handle
}

@Composable
fun PassphraseField(
    handle: PassphraseHandle,
    placeholder: String,
    modifier: Modifier = Modifier,
    maxLength: Int = 512
) {
    val textColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val hintColor = SlateTextMuted.toArgb()
    val bgColor = MaterialTheme.colorScheme.surfaceVariant.toArgb()
    val outlineColor = MaterialTheme.colorScheme.outline.toArgb()
    val focusOutlineColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f).toArgb()

    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp),
        factory = { ctx ->
            val d = ctx.resources.displayMetrics.density
            SecureEditText(ctx).apply {
                background = roundedBg(bgColor, outlineColor, d)
                setOnFocusChangeListener { v, hasFocus ->
                    v.background = roundedBg(bgColor, if (hasFocus) focusOutlineColor else outlineColor, d, if (hasFocus) 1.5f else 1f)
                }
                setTextColor(textColor)
                setHintTextColor(hintColor)
                hint = placeholder
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                val pxH = (14 * d).toInt()
                val pxV = (12 * d).toInt()
                setPadding(pxH, pxV, pxH, pxV)
                isSingleLine = true
                maxLines = 1
                // Cap paste allocation (max 256 Unicode code points <= 512 UTF-16 code units by default).
                filters = arrayOf(InputFilter.LengthFilter(maxLength))
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
                    EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                    EditorInfo.IME_ACTION_DONE
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                filterTouchesWhenObscured = true
                customSelectionActionModeCallback = blockCopyShareCallback
                customInsertionActionModeCallback = blockCopyShareCallback
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                }
                handle.editText = this
            }
        }
    )
}

@Composable
fun PrimaryActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        )
    ) {
        Text(text = text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun SecondaryActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Text(text = text, style = MaterialTheme.typography.labelLarge)
    }
}

inline fun withClearedPassphrase(handle: PassphraseHandle, block: (CharArray) -> Unit) {
    val chars = handle.extractCharArray()
    try {
        block(chars)
    } finally {
        CryptoEnvelope.zeroize(chars)
        handle.clear()
    }
}

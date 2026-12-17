package app.dsh.mobile

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.CircularProgressIndicator
import java.text.NumberFormat

/** Shared non-cancelable Material progress UI; callers own its activity lifecycle. */
internal class MaterialProgressDialog(
    context: Context,
    message: CharSequence,
    title: CharSequence? = null,
    determinate: Boolean = false,
) {
    private val builder = MaterialAlertDialogBuilder(context)
    private val label = TextView(builder.context)
    private val indicator = CircularProgressIndicator(builder.context).apply {
        isIndeterminate = !determinate
        max = 100
    }
    private val percentFormat = if (determinate) NumberFormat.getPercentInstance() else null
    private var messageText = message
    private val dialog: AlertDialog

    init {
        val density = builder.context.resources.displayMetrics.density
        val padding = (24 * density).toInt()
        val content = LinearLayout(builder.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(padding, if (title == null) padding else (16 * density).toInt(), padding, padding)
            addView(indicator, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = (16 * density).toInt() })
            addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        updateLabel()
        dialog = builder.setTitle(title).setView(content).setCancelable(false).show()
    }

    val isShowing: Boolean get() = dialog.isShowing

    fun setMessage(message: CharSequence) {
        messageText = message
        updateLabel()
    }

    fun setProgress(percent: Int) {
        indicator.progress = percent.coerceIn(0, indicator.max)
        updateLabel()
    }

    fun dismiss() = dialog.dismiss()

    private fun updateLabel() {
        label.text = percentFormat?.let {
            "$messageText\n${it.format(indicator.progress.toDouble() / indicator.max)}"
        } ?: messageText
    }
}

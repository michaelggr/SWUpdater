package com.swupdater.ui

import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import com.swupdater.R

object SnackbarHelper {

    fun success(view: View, message: String, duration: Int = Snackbar.LENGTH_SHORT): Snackbar =
        make(view, message, duration, SnackbarType.SUCCESS)

    fun error(view: View, message: String, duration: Int = Snackbar.LENGTH_SHORT): Snackbar =
        make(view, message, duration, SnackbarType.ERROR)

    fun warning(view: View, message: String, duration: Int = Snackbar.LENGTH_SHORT): Snackbar =
        make(view, message, duration, SnackbarType.WARNING)

    fun info(view: View, message: String, duration: Int = Snackbar.LENGTH_SHORT): Snackbar =
        make(view, message, duration, SnackbarType.INFO)

    fun show(view: View, message: String, duration: Int = Snackbar.LENGTH_SHORT): Snackbar =
        make(view, message, duration, SnackbarType.DEFAULT)

    private fun make(view: View, message: String, duration: Int, type: SnackbarType): Snackbar {
        val snackbar = Snackbar.make(view, message, duration)
        styleSnackbar(snackbar, type)
        return snackbar
    }

    private fun styleSnackbar(snackbar: Snackbar, type: SnackbarType) {
        val snackbarView = snackbar.view
        val context = snackbarView.context
        val (bg, fg) = when (type) {
            SnackbarType.SUCCESS -> R.color.status_success_container to R.color.status_success
            SnackbarType.ERROR -> R.color.status_error_container to R.color.status_error
            SnackbarType.WARNING -> R.color.status_warning_container to R.color.status_warning
            SnackbarType.INFO -> R.color.status_info_container to R.color.status_info
            SnackbarType.DEFAULT -> 0 to 0
        }
        if (bg != 0) {
            snackbarView.setBackgroundColor(ContextCompat.getColor(context, bg))
            styleTextAndAction(snackbarView, ContextCompat.getColor(context, fg))
        } else {
            val surface = MaterialColors.getColor(
                snackbarView,
                com.google.android.material.R.attr.colorSurfaceContainerHighest
            )
            val onSurface = MaterialColors.getColor(
                snackbarView,
                com.google.android.material.R.attr.colorOnSurface
            )
            snackbarView.setBackgroundColor(surface)
            styleTextAndAction(snackbarView, onSurface)
        }
    }

    private fun styleTextAndAction(snackbarView: View, color: Int) {
        snackbarView.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.setTextColor(color)
        snackbarView.findViewById<TextView>(com.google.android.material.R.id.snackbar_action)?.setTextColor(color)
    }

    private enum class SnackbarType {
        DEFAULT, SUCCESS, ERROR, WARNING, INFO
    }
}

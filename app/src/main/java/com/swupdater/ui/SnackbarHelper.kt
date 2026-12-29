package com.swupdater.ui

import android.graphics.drawable.GradientDrawable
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
            SnackbarType.SUCCESS -> R.color.status_success_container to R.color.status_success_on_container
            SnackbarType.ERROR -> R.color.status_error_container to R.color.status_error_on_container
            SnackbarType.WARNING -> R.color.status_warning_container to R.color.status_warning_on_container
            SnackbarType.INFO -> R.color.status_info_container to R.color.status_info_on_container
            SnackbarType.DEFAULT -> 0 to 0
        }
        val bgColor: Int
        val fgColor: Int
        if (bg != 0) {
            bgColor = ContextCompat.getColor(context, bg)
            fgColor = ContextCompat.getColor(context, fg)
        } else {
            bgColor = MaterialColors.getColor(
                snackbarView,
                com.google.android.material.R.attr.colorSurfaceContainerHighest
            )
            fgColor = MaterialColors.getColor(
                snackbarView,
                com.google.android.material.R.attr.colorOnSurface
            )
        }
        snackbarView.backgroundTintList = null
        snackbarView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(bgColor)
            cornerRadius = 20f * context.resources.displayMetrics.density
        }
        styleTextAndAction(snackbarView, fgColor)
    }

    private fun styleTextAndAction(snackbarView: View, color: Int) {
        snackbarView.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.setTextColor(color)
        snackbarView.findViewById<TextView>(com.google.android.material.R.id.snackbar_action)?.setTextColor(color)
    }

    private enum class SnackbarType {
        DEFAULT, SUCCESS, ERROR, WARNING, INFO
    }
}

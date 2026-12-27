package com.mesh.ui

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.mesh.R

/**
 * One shared look for every popup menu in the app (device long-press actions, a chat message's
 * Copy/Edit/Delete, the "+" attach menu): background darker than the screen behind it, muted
 * gray item text, thin dividers between items. See raw/design/1.jpg and 2.jpg.
 */
object DarkPopup {
    // Item color by meaning, not by position: affirmative/connect actions read green, destructive
    // or negative ones read red, everything else stays the shared muted gray. Also used by
    // PinConfirmDialog so every popup/dialog in the app colors its buttons the same way.
    private val POSITIVE = setOf("Connect", "Yes", "OK", "Save", "Allow", "Re-pair", "Submit")
    private val NEGATIVE = setOf("Disconnect", "Unpair", "Delete", "Delete all", "Cancel", "No", "Deny")

    // Every label any popup in the app can show. One shared item width is measured from this
    // whole set — not from whichever subset the current call passes — so a 1-item "Copy" popup
    // and a 3-item "Copy/Edit/Delete" popup are the same width as every device-action popup too.
    private val ALL_LABELS = POSITIVE + NEGATIVE + setOf("Copy", "Edit", "Image", "File")

    /** The one popup currently showing, if any. A [PopupWindow] is its own overlay window, not
     * part of the fragment it was shown from — swiping/navigating away (e.g. system Back from a
     * device page to Devices) destroys that fragment's view without ever touching this window,
     * so it would otherwise keep floating on screen. Fragments call [dismissCurrent] from
     * onDestroyView to close it when their view goes away. */
    private var currentPopup: PopupWindow? = null

    /** Closes the currently showing popup, if any — see [currentPopup]. Safe to call when none
     * is showing. */
    fun dismissCurrent() {
        currentPopup?.dismiss()
    }

    /** The color a button/menu item labelled [label] should read, by meaning rather than by
     * position (an "Unpair" button is destructive even sitting in a dialog's positive slot). */
    fun colorFor(label: String): Int = when (label) {
        in POSITIVE -> R.color.action_positive
        in NEGATIVE -> R.color.action_negative
        else -> R.color.text_muted
    }

    /** Android's native AlertDialog button tint can be black despite the dark dialog theme. */
    fun colorDialogButtons(dialog: AlertDialog, positive: String, negative: String) {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(dialog.context.getColor(colorFor(positive)))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            ?.setTextColor(dialog.context.getColor(colorFor(negative)))
    }

    /** Shows a popup with one row per entry in [items], in order, centered on the screen
     * regardless of where the triggering tap landed. [onSelected] fires with the clicked item's
     * text. [onDismiss] fires once the popup closes either way (used to clear a
     * tap-highlighted row). The default is not focusable, so a tap on another row/message passes
     * through to that row's click listener. Device long-press actions use [focusable] so the
     * gesture's release does not immediately dismiss their popup. */
    fun show(
        anchor: View,
        items: List<String>,
        onDismiss: () -> Unit = {},
        belowAnchor: Boolean = false,
        focusable: Boolean = false,
        onSelected: (String) -> Unit
    ) {
        val context = anchor.context
        val television = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_TYPE_MASK == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
        val itemWidth = fixedItemWidthPx(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.getDrawable(R.drawable.popup_background)
            clipToOutline = true
        }
        items.forEachIndexed { index, label ->
            if (index > 0) {
                container.addView(View(context).apply {
                    setBackgroundColor(context.getColor(R.color.divider_popup))
                }, LinearLayout.LayoutParams(itemWidth, dp(context, 1)))
            }
            container.addView(TextView(context).apply {
                text = label
                setTextColor(context.getColor(colorFor(label)))
                textSize = 15f
                gravity = Gravity.CENTER
                // Vertical padding is the original 13dp — height was never meant to change.
                // Horizontal padding doesn't control width any more: every item gets the same
                // fixed itemWidth below, regardless of its own text or which other items are in
                // this particular popup.
                setPadding(0, dp(context, 13), 0, dp(context, 13))
                background = context.getDrawable(R.drawable.popup_item_background)
                isClickable = true
                isFocusable = true
            }, LinearLayout.LayoutParams(itemWidth, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        // The default non-focusable mode lets an outside tap reach the view underneath. Long-press
        // actions opt in to focus so their initiating ACTION_UP cannot dismiss this window.
        val popup = PopupWindow(container, itemWidth,
            LinearLayout.LayoutParams.WRAP_CONTENT, focusable || television)
        popup.isOutsideTouchable = true
        popup.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        popup.elevation = dp(context, 8).toFloat()
        popup.setOnDismissListener {
            if (currentPopup === popup) currentPopup = null
            onDismiss()
            if (television && anchor.isAttachedToWindow) anchor.requestFocus()
        }

        currentPopup?.dismiss()
        currentPopup = popup

        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child is TextView) {
                child.setOnClickListener {
                    popup.dismiss()
                    onSelected(child.text.toString())
                }
            }
        }

        if (belowAnchor) {
            // A status in the last visible row needs its actions above the anchor when there
            // is not enough room below. Measure the actual popup, not a fixed row count.
            container.measure(
                View.MeasureSpec.makeMeasureSpec(itemWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val visible = Rect().also(anchor::getWindowVisibleDisplayFrame)
            val position = IntArray(2).also(anchor::getLocationOnScreen)
            val below = visible.bottom - position[1] - anchor.height
            val above = position[1] - visible.top
            val yOffset = if (below < container.measuredHeight && above > below)
                -anchor.height - container.measuredHeight else 0
            popup.showAsDropDown(anchor, anchor.width - itemWidth, yOffset)
        }
        else popup.showAtLocation(anchor.rootView, Gravity.CENTER, 0, 0)
        if (television) container.getChildAt(0)?.requestFocus()
    }

    /** Widest label in [ALL_LABELS] at the shared 15sp item text size, plus the halved horizontal
     * padding (3dp each side) that items used to carry themselves — same width for every popup
     * in the app, independent of which labels any one call actually shows. */
    private fun fixedItemWidthPx(context: android.content.Context): Int {
        val probe = TextView(context).apply { textSize = 15f }
        val widestTextPx = ALL_LABELS.maxOf { probe.paint.measureText(it) }
        val base = widestTextPx.toInt() + dp(context, 3) * 2
        return (base * 1.5f).toInt()
    }

    private fun dp(context: android.content.Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}

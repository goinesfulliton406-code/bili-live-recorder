package com.mumaomeme.bilidanmaku.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.textfield.TextInputEditText
import com.mumaomeme.bilidanmaku.R

object SheetHelper {

    internal fun pocket(context: Context, @androidx.annotation.LayoutRes layout: Int): BottomSheetDialog =
        BottomSheetDialog(context, R.style.ThemeOverlay_Bili_BottomSheetDialog).apply {
            setContentView(layout)
            behavior.maxHeight = (context.resources.displayMetrics.heightPixels * .9f).toInt()
            behavior.skipCollapsed = true
            behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
            findViewById<View>(R.id.closeSheet)?.setOnClickListener { dismiss() }
        }

    data class ActionItem(
        @DrawableRes val iconRes: Int,
        val label: String,
        val hint: String = "",
        val destructive: Boolean = false,
        val enabled: Boolean = true,
        val onClick: () -> Unit,
    )

    data class ChoiceItem<T>(
        val value: T,
        @DrawableRes val iconRes: Int,
        val label: String,
        val hint: String = "",
    )

    fun showActionSheet(
        context: Context,
        title: String,
        subtitle: String = "",
        items: List<ActionItem>,
    ) {
        val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_Bili_BottomSheetDialog)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_menu, null)
        view.findViewById<TextView>(R.id.tvSheetTitle).text = title
        view.findViewById<TextView>(R.id.tvSheetSubtitle).apply {
            text = subtitle
            visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
        }
        val container = view.findViewById<LinearLayout>(R.id.sheetItemsContainer)
        val inflater = LayoutInflater.from(context)
        val normalActions = items.filterNot { it.destructive }
        val destructiveActions = items.filter { it.destructive }

        fun addRow(action: ActionItem) {
            val row = inflater.inflate(R.layout.sheet_menu_item, container, false)
            val iv = row.findViewById<ImageView>(R.id.ivSheetItemIcon)
            val tv = row.findViewById<TextView>(R.id.tvSheetItemLabel)
            val tvHint = row.findViewById<TextView>(R.id.tvSheetItemHint)
            iv.setImageResource(action.iconRes)
            tv.text = action.label
            tvHint.text = action.hint
            tvHint.visibility = if (action.hint.isBlank()) View.GONE else View.VISIBLE
            if (action.destructive) {
                val errColor = ContextCompat.getColor(context, R.color.status_error)
                iv.imageTintList = ColorStateList.valueOf(errColor)
                tv.setTextColor(errColor)
            }
            row.isEnabled = action.enabled
            if (action.enabled) {
                row.setOnClickListener {
                    dialog.dismiss()
                    action.onClick()
                }
            } else {
                row.alpha = 0.5f
            }
            container.addView(row)
        }

        normalActions.forEach(::addRow)
        if (normalActions.isNotEmpty() && destructiveActions.isNotEmpty()) {
            val div = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    context.resources.displayMetrics.density.toInt().coerceAtLeast(1)
                ).apply {
                    val marginV = (6 * context.resources.displayMetrics.density).toInt()
                    setMargins(0, marginV, 0, marginV)
                }
                setBackgroundColor(ContextCompat.getColor(context, R.color.border_subtle))
            }
            container.addView(div)
        }
        destructiveActions.forEach(::addRow)

        dialog.setContentView(view)
        dialog.show()
    }

    fun <T> showSingleChoiceSheet(
        context: Context,
        title: String,
        subtitle: String = "",
        choices: List<ChoiceItem<T>>,
        selectedValue: T,
        onSelected: (T) -> Unit,
    ) {
        val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_Bili_BottomSheetDialog)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_menu, null)
        view.findViewById<TextView>(R.id.tvSheetTitle).text = title
        view.findViewById<TextView>(R.id.tvSheetSubtitle).apply {
            text = subtitle
            visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
        }
        val container = view.findViewById<LinearLayout>(R.id.sheetItemsContainer)
        val inflater = LayoutInflater.from(context)

        for (choice in choices) {
            val row = inflater.inflate(R.layout.sheet_menu_item, container, false)
            val iv = row.findViewById<ImageView>(R.id.ivSheetItemIcon)
            val tv = row.findViewById<TextView>(R.id.tvSheetItemLabel)
            val tvHint = row.findViewById<TextView>(R.id.tvSheetItemHint)
            val rb = row.findViewById<MaterialRadioButton>(R.id.rbSheetItemRadio)
            iv.setImageResource(choice.iconRes)
            tv.text = choice.label
            tvHint.text = choice.hint
            tvHint.visibility = if (choice.hint.isBlank()) View.GONE else View.VISIBLE
            rb.visibility = View.VISIBLE
            rb.isChecked = choice.value == selectedValue
            row.setOnClickListener {
                dialog.dismiss()
                onSelected(choice.value)
            }
            container.addView(row)
        }

        dialog.setContentView(view)
        dialog.show()
    }

    fun showConfirmSheet(
        context: Context,
        title: String,
        message: String,
        confirmText: String,
        destructive: Boolean = true,
        onConfirm: () -> Unit,
    ): BottomSheetDialog {
        val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_Bili_BottomSheetDialog)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_confirm, null)
        view.findViewById<TextView>(R.id.tvConfirmTitle).text = title
        view.findViewById<TextView>(R.id.tvConfirmMessage).text = message
        view.findViewById<MaterialButton>(R.id.btnConfirmCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<MaterialButton>(R.id.btnConfirmOk).apply {
            text = confirmText
            if (destructive) {
                backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.status_error))
                setTextColor(ContextCompat.getColor(context, R.color.status_on_error))
            }
            setOnClickListener {
                dialog.dismiss()
                onConfirm()
            }
        }
        dialog.setContentView(view)
        dialog.show()
        return dialog
    }

    fun showAddRoomSheet(
        context: Context,
        onSubmit: (rawRoom: String, alias: String) -> Unit,
    ) {
        val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_Bili_BottomSheetDialog)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_add_room, null)
        val etRoom = view.findViewById<TextInputEditText>(R.id.etSheetRoomInput)
        val etAlias = view.findViewById<TextInputEditText>(R.id.etSheetRoomAlias)
        view.findViewById<MaterialButton>(R.id.btnSheetCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<MaterialButton>(R.id.btnSheetSubmit).setOnClickListener {
            val rawRoom = etRoom.text?.toString().orEmpty()
            val alias = etAlias.text?.toString().orEmpty().trim()
            dialog.dismiss()
            onSubmit(rawRoom, alias)
        }
        dialog.setContentView(view)
        dialog.show()
    }

    fun showEditAliasSheet(
        context: Context,
        roomTitle: String,
        currentAlias: String,
        onSave: (newAlias: String) -> Unit,
    ) {
        val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_Bili_BottomSheetDialog)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_edit_alias, null)
        view.findViewById<TextView>(R.id.tvEditAliasSub).text = roomTitle
        val etAlias = view.findViewById<TextInputEditText>(R.id.etSheetEditAlias).apply {
            setText(currentAlias)
            setSelection(currentAlias.length)
        }
        view.findViewById<MaterialButton>(R.id.btnSheetAliasCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<MaterialButton>(R.id.btnSheetAliasSave).setOnClickListener {
            val updated = etAlias.text?.toString().orEmpty().trim()
            dialog.dismiss()
            onSave(updated)
        }
        dialog.setContentView(view)
        dialog.show()
    }

    fun showXmlPreviewSheet(
        context: Context,
        fileName: String,
        previewContent: String,
    ) {
        val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_Bili_BottomSheetDialog)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_xml_preview, null)
        view.findViewById<TextView>(R.id.tvXmlPreviewTitle).text = fileName
        view.findViewById<TextView>(R.id.tvXmlPreviewBody).text = previewContent
        view.findViewById<MaterialButton>(R.id.btnXmlPreviewClose).setOnClickListener { dialog.dismiss() }
        dialog.setContentView(view)
        dialog.show()
    }
}

internal fun <T : View> BottomSheetDialog.child(id: Int): T = requireNotNull(findViewById<T>(id))

internal fun Context.copyClip(clip: android.content.ClipData): Boolean = try {
    checkNotNull(getSystemService(android.content.ClipboardManager::class.java)).setPrimaryClip(clip)
    true
} catch (_: RuntimeException) {
    android.widget.Toast.makeText(this, "无法访问剪贴板", android.widget.Toast.LENGTH_SHORT).show()
    false
}

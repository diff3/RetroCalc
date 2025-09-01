package com.retrocalc.app

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.net.Uri
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.*
import android.graphics.Color
import android.content.res.ColorStateList
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.core.text.HtmlCompat
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.URLSpan
import android.view.ViewConfiguration
import android.widget.Toast
import androidx.preference.PreferenceManager
import android.util.Log
import java.io.File
import com.retrocalc.app.util.LcdPalette
import com.retrocalc.app.util.RomUtils
import com.retrocalc.app.MainActivity

class SettingsDialog : DialogFragment() {

    private val TAG = "RetroCalc SettingsDialog.kt"
    private var selectedTheme: String? = null
    private var pendingSelectedRomPath: String? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = Dialog(requireContext())
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_settings)

        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        val prefs = requireActivity().getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)

        // Haptics
        dialog.findViewById<CheckBox>(R.id.checkboxFeedback)?.apply {
            isChecked = prefs.getBoolean("feedback_enabled", true)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.edit().putBoolean("feedback_enabled", isChecked).apply()
                Log.d(TAG, "onCreateDialog: feedback_enabled = $isChecked")
            }
        }

        // Auto-save
        dialog.findViewById<CheckBox>(R.id.checkboxAutoSave)?.apply {
            isChecked = SettingsHelper.isAutoSaveEnabled(requireContext())
            setOnCheckedChangeListener { _, isChecked ->
                SettingsHelper.setAutoSaveEnabled(requireContext(), isChecked)
                Log.d(TAG, "onCreateDialog: autoSave_enabled = $isChecked")
            }
        }

        // Theme radios
        dialog.findViewById<RadioGroup>(R.id.radioGroupThemes)?.apply {
            val currentTheme = ThemeManager.getCurrentTheme(requireContext())
            Log.d(TAG, "onCreateDialog: current_theme = $currentTheme")
            when (currentTheme) {
                "classic" -> check(R.id.radioClassic)
                "simple"  -> check(R.id.radioSimple)
            }
            setOnCheckedChangeListener { _, id ->
                selectedTheme = when (id) {
                    R.id.radioClassic -> "classic"
                    R.id.radioSimple  -> "simple"
                    else -> null
                }
                Log.d(TAG, "onCreateDialog: selected_theme = $selectedTheme")
            }
        }

        // LCD palette
        dialog.findViewById<RadioGroup>(R.id.radioGroupLcdPalette)?.apply {
            val lcdIdx = PreferenceManager
                .getDefaultSharedPreferences(requireContext())
                .getInt(PREFS_KEY_PALETTE, LcdPalette.TI_MONO.ordinal)
            Log.d(TAG, "onCreateDialog: current_palette_idx = $lcdIdx")

            when (LcdPalette.fromOrdinal(lcdIdx)) {
                LcdPalette.CLASSIC    -> check(R.id.radioPaletteClassic)
                LcdPalette.TI_MONO    -> check(R.id.radioPaletteTiMono)
                LcdPalette.BLUE_GHOST -> check(R.id.radioPaletteBlueGhost)
                LcdPalette.AMBER      -> check(R.id.radioPaletteAmber)
                LcdPalette.INVERTED   -> check(R.id.radioPaletteInverted)
            }

            setOnCheckedChangeListener { _, id ->
                val newIdx = when (id) {
                    R.id.radioPaletteClassic   -> LcdPalette.CLASSIC.ordinal
                    R.id.radioPaletteTiMono    -> LcdPalette.TI_MONO.ordinal
                    R.id.radioPaletteBlueGhost -> LcdPalette.BLUE_GHOST.ordinal
                    R.id.radioPaletteAmber     -> LcdPalette.AMBER.ordinal
                    R.id.radioPaletteInverted  -> LcdPalette.INVERTED.ordinal
                    else -> LcdPalette.TI_MONO.ordinal
                }
                PreferenceManager.getDefaultSharedPreferences(requireContext())
                    .edit().putInt(PREFS_KEY_PALETTE, newIdx).apply()
                Log.d(TAG, "onCreateDialog: selected_palette_idx = $newIdx")
            }
        }

        dialog.findViewById<Button>(R.id.btnImportProgram)?.setOnClickListener {
            Log.d(TAG, "onCreateDialog: ImportProgram clicked")
            (requireActivity() as MainActivity).launchProgramPicker()
            dismiss()
        }

        dialog.findViewById<Button>(R.id.btnLoadRom)?.setOnClickListener {
            Log.d(TAG, "onCreateDialog: LoadRom clicked")
            (requireActivity() as? MainActivity)?.launchRomPicker()
            dismiss()
        }

        renderRomList(dialog)

        dialog.findViewById<TextView>(R.id.textAbout)?.apply {
            Log.d(TAG, "onCreateDialog: Setting up About section")
           val aboutHtml = """
            RetroCalc is a TI calculator emulator based on code from Tilem.<br/><br/>

            Parts of this project include code from Tilem,<br/>
            Copyright © 2007–2025 Romain Liévin, Benjamin Moody, and contributors,
            licensed under the GNU General Public License v3.0 or later.<br/>
            Source: <a href="https://sourceforge.net/p/tilem/code/HEAD/tree/">Tilem source</a><br/>
            Page: <a href="http://lpg.ticalc.org/prj_tilem/">Tilem project page</a><br/><br/>

            This program is free software: you can redistribute it and/or modify
            it under the terms of the GNU General Public License as published by
            the Free Software Foundation, either version 3 of the License, or
            (at your option) any later version.<br/>
            Full license text (readable summary): <a href="https://choosealicense.com/licenses/gpl-3.0/">GPLv3 summary</a><br/>
            Official legal text: <a href="https://www.gnu.org/licenses/gpl-3.0.en.html">GPLv3 full text</a><br/><br/>

            <b>ROM Notice</b><br/>
            This emulator does not include any calculator ROMs or operating systems.
            To use it, you must dump the ROM from a calculator you legally own.
            Do not use ROMs obtained from sources that do not permit use on third-party emulators.<br/>
            More info: <a href="https://www.ticalc.org/programming/emulators/romdump.html">ticalc.org</a><br/><br/>

            <b>Credits</b><br/>
            Petri Tuori (graphics)<br/>
            Grender (beta testing)<br/><br/>

            Project page: <a href="https://github.com/diff3/retrocalc">GitHub - RetroCalc</a><br/>
            Copyright © 2025 Magnus
	    """.trimIndent()
            val spanned = HtmlCompat.fromHtml(aboutHtml, HtmlCompat.FROM_HTML_MODE_LEGACY)
            val spannable = SpannableString(spanned)

            val urlSpans = spannable.getSpans(0, spannable.length, URLSpan::class.java)
            urlSpans.forEach { urlSpan ->
                val start = spannable.getSpanStart(urlSpan)
                val end = spannable.getSpanEnd(urlSpan)
                spannable.removeSpan(urlSpan)
                spannable.setSpan(object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        openUrl(widget.context, urlSpan.url)
                        Log.d(TAG, "onCreateDialog clicked link: ${urlSpan.url}")
                    }
                }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            text = spannable
            movementMethod = LinkMovementMethod.getInstance()
            linksClickable = true
            isClickable = false
            isLongClickable = false
            highlightColor = Color.TRANSPARENT
        }

        return dialog
    }

    private fun openUrl(ctx: Context, url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        try {
            ctx.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(ctx, "Hittar ingen webbläsare.", Toast.LENGTH_LONG).show()
            Log.w(TAG, "openUrl: failed: $url")
        }
    }
override fun onDismiss(dialog: DialogInterface) {
    super.onDismiss(dialog)

    selectedTheme?.let { newTheme ->
        val current = ThemeManager.getCurrentTheme(requireContext())
        if (newTheme != current) {
            ThemeManager.setCurrentTheme(requireContext(), newTheme)
            (activity as? MainActivity)?.applyTheme(newTheme)
        }
    }

    pendingSelectedRomPath?.let { newPath ->
        val prefs = requireActivity().getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
        val currentRom = prefs.getString("current_rom", null)

        if (newPath != currentRom) {
            if (SettingsHelper.autoSaveState) {
                (activity as? MainActivity)?.trySaveStateIfReady()
            }
            prefs.edit().putString("current_rom", newPath).apply()
            (activity as? MainActivity)?.activateRomAndRestart(File(newPath))
        }

        pendingSelectedRomPath = null
    }

    // 🔁 Fallback: se till att emulator startas om inget tema/rom ändrats
    if ((selectedTheme == null || ThemeManager.getCurrentTheme(requireContext()) == selectedTheme)
        && pendingSelectedRomPath == null) {
        (activity as? MainActivity)?.startIfRomValid()
    }
}

    private fun renderRomList(dialog: Dialog) {
        val prefs = requireActivity().getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
        val currentRom = prefs.getString("current_rom", null)

        val radioGroup = dialog.findViewById<RadioGroup>(R.id.romRadioGroup)
        val romScroll = dialog.findViewById<ScrollView>(R.id.romScrollView)

        radioGroup?.removeAllViews()

        val romFiles = requireContext().filesDir
            .listFiles { f -> f.name.endsWith(".rom", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()

        Log.d(TAG, "renderRomList: found ${romFiles.size} ROMs")

        val hasRoms = romFiles.isNotEmpty()
        if (romScroll != null) {
            romScroll.visibility = if (hasRoms) View.VISIBLE else View.GONE
        } else {
            radioGroup?.visibility = if (hasRoms) View.VISIBLE else View.GONE
        }

        if (!hasRoms) return

        val dp = resources.displayMetrics.density
        val icon = android.R.drawable.ic_menu_delete
        val paddingH = (16 * dp).toInt()
        val drawablePad = (8 * dp).toInt()

        romFiles.forEach { file ->
            val rb = RadioButton(requireContext()).apply {
                id = View.generateViewId()
                text = file.name
                tag = file.absolutePath
                setBackgroundColor(Color.TRANSPARENT)
                setTextColor(Color.WHITE)
                buttonTintList = ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_checked),
                        intArrayOf(android.R.attr.state_checked)
                    ),
                    intArrayOf(
                        Color.parseColor("#888888"),
                        Color.parseColor("#26A69A")
                    )
                )
                layoutParams = RadioGroup.LayoutParams(
                    RadioGroup.LayoutParams.MATCH_PARENT,
                    RadioGroup.LayoutParams.WRAP_CONTENT
                )
                isChecked = (file.absolutePath == currentRom)
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
                compoundDrawablePadding = drawablePad
                setPadding(paddingLeft, paddingTop, paddingRight + paddingH, paddingBottom)
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            }

            rb.setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_UP) {
                    val end = rb.compoundDrawablesRelative[2]
                    if (end != null) {
                        val iconWidth = end.bounds.width()
                        val deleteZoneStart = rb.width - rb.paddingRight - iconWidth - drawablePad / 2
                        if (ev.x >= deleteZoneStart) {
                            confirmAndDeleteRom(File(rb.tag as String))
                            return@setOnTouchListener true
                        }
                    }
                }
                false
            }

            radioGroup?.addView(rb)
        }

        radioGroup?.setOnCheckedChangeListener { group, checkedId ->
            val checked = group?.findViewById<RadioButton>(checkedId) ?: return@setOnCheckedChangeListener
            pendingSelectedRomPath = checked.tag as String
            Log.d(TAG, "renderRomList: selected = ${checked.text}")
        }
    }

    private fun confirmAndDeleteRom(file: File) {
        val prefs = requireContext().getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)

        AlertDialog.Builder(requireContext())
            .setTitle("Delete ROM")
            .setMessage("Are you sure you want to delete ${file.name}?")
            .setPositiveButton("Yes") { _, _ ->
                val current = prefs.getString("current_rom", null)
                val wasCurrent = current == file.absolutePath
                if (file.exists()) file.delete()

                if (pendingSelectedRomPath == file.absolutePath) pendingSelectedRomPath = null
                if (wasCurrent) prefs.edit().remove("current_rom").apply()

                (dialog as? Dialog)?.let { renderRomList(it) }
                Log.d(TAG, "confirmAndDeleteRom: deleted = ${file.name}")
                Toast.makeText(requireContext(), "ROM deleted", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

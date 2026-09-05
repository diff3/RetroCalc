package com.retrocalc.app

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.URLSpan
import android.util.Log
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.text.HtmlCompat
import androidx.fragment.app.DialogFragment
import androidx.preference.PreferenceManager
import com.retrocalc.app.util.LcdPalette
import com.retrocalc.app.MainActivity
import com.retrocalc.app.KeypadBinder
import java.io.File
import java.text.DecimalFormat


import android.content.res.ColorStateList


class SettingsDialog : DialogFragment() {

    private val TAG = "RetroCalc SettingsDialog.kt"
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
                Log.d(TAG, "feedback_enabled = $isChecked")
            }
        }

        // Auto-save
        dialog.findViewById<CheckBox>(R.id.checkboxAutoSave)?.apply {
            isChecked = SettingsHelper.isAutoSaveEnabled(requireContext())
            setOnCheckedChangeListener { _, isChecked ->
                SettingsHelper.setAutoSaveEnabled(requireContext(), isChecked)
                Log.d(TAG, "autoSave_enabled = $isChecked")
            }
        }

        // Emulation speed: 20%..200% in 10% steps (SeekBar progress 0..18 -> percent 20..200).
        val speedLabel = dialog.findViewById<TextView>(R.id.labelEmulationSpeed)
        dialog.findViewById<SeekBar>(R.id.seekEmulationSpeed)?.apply {
            val currentPercent = SettingsHelper.getEmulationSpeedPercent(requireContext())
            progress = (currentPercent - 20) / 10
            speedLabel?.text = "Emulation speed: $currentPercent%"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val percent = 20 + progress * 10
                    speedLabel?.text = "Emulation speed: $percent%"
                    if (fromUser) {
                        SettingsHelper.setEmulationSpeedPercent(requireContext(), percent)
                        com.retrocalc.app.jni.TilemJniBridge.setEmulationSpeed(percent / 100f)
                        Log.d(TAG, "emulationSpeed = $percent%")
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        // Delite save state
        // val prefs = requireContext().getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
        val romPath = prefs.getString("current_rom", null)
        val stateInfoText = dialog.findViewById<TextView>(R.id.textStateFileInfo)
   
        
        dialog.findViewById<Button>(R.id.btnDeleteState)?.setOnClickListener {
          

            if (romPath == null) {
                Toast.makeText(requireContext(), "No ROM selected", Toast.LENGTH_SHORT).show()
                Log.w(TAG, "DeleteState: No active ROM")
                return@setOnClickListener
            }

            val fileName = File(romPath).name
            val stateFile = File(requireContext().filesDir, "$fileName.state")

            if (stateFile.exists()) {
                if (stateFile.delete()) {
                    Toast.makeText(requireContext(), "Saved state deleted.", Toast.LENGTH_SHORT).show()
                    Log.i(TAG, "Deleted state file: ${stateFile.absolutePath}")
                    stateInfoText?.text = "No saved state for this ROM"
                } else {
                    Toast.makeText(requireContext(), "Failed to delete saved state.", Toast.LENGTH_SHORT).show()
                    Log.e(TAG, "Failed to delete state: ${stateFile.absolutePath}")
                }
            } else {
                Toast.makeText(requireContext(), "No saved state found.", Toast.LENGTH_SHORT).show()
                Log.d(TAG, "No state file to delete: ${stateFile.absolutePath}")
            }
        }

       

        if (romPath != null) {
            val fileName = File(romPath).name
            val stateFile = File(requireContext().filesDir, "$fileName.state")

            if (stateFile.exists()) {
                val sizeBytes = stateFile.length()
                val sizeText = if (sizeBytes > 1024 * 1024) {
                    val mb = sizeBytes.toDouble() / 1024 / 1024
                    "${DecimalFormat("#.##").format(mb)} MB"
                } else {
                    val kb = sizeBytes.toDouble() / 1024
                    "${DecimalFormat("#").format(kb)} KB"
                }

                stateInfoText?.text = "Saved state: ${stateFile.name} ($sizeText)"
            } else {
                stateInfoText?.text = "No saved state for this ROM"
            }
        } else {
            stateInfoText?.text = "No ROM loaded"
        }


        dialog.findViewById<Button>(R.id.btnLoadRom)?.setOnClickListener {
            Log.d(TAG, "LoadRom clicked")
            (requireActivity() as? MainActivity)?.romPickerLauncher?.launch(arrayOf("*/*"))

            dismiss()
        }

        val transferAllowed = com.retrocalc.app.util.RomUtils.supportsProgramTransfer(requireContext())
        Log.d(TAG, "onCreateDialog: programTransferAllowed=$transferAllowed")

        dialog.findViewById<Button>(R.id.btnImportProgram)?.apply {
            isEnabled = transferAllowed
            alpha = if (transferAllowed) 1f else 0.4f
            setOnClickListener {
                if (!transferAllowed) {
                    Toast.makeText(requireContext(), com.retrocalc.app.util.RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                Log.d(TAG, "ImportProgram clicked")
                (requireActivity() as? MainActivity)?.programPickerLauncher?.launch(arrayOf("*/*"))
                dismiss()
            }
        }

        dialog.findViewById<Button>(R.id.btnExportProgram)?.apply {
            isEnabled = transferAllowed
            alpha = if (transferAllowed) 1f else 0.4f
            setOnClickListener {
                if (!transferAllowed) {
                    Toast.makeText(requireContext(), com.retrocalc.app.util.RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                Log.d(TAG, "ExportProgram clicked")
                (requireActivity() as? MainActivity)?.startProgramExport()
                dismiss()
            }
        }

        renderRomList(dialog)
        setupAboutSection(dialog)

        return dialog
    }

override fun onDismiss(dialog: DialogInterface) {
    super.onDismiss(dialog)

    var romChanged = false

    pendingSelectedRomPath?.let { newPath ->
        val prefs = requireActivity().getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
        val currentRom = prefs.getString("current_rom", null)

        if (newPath != currentRom) {
            romChanged = true

            if (SettingsHelper.autoSaveState) {
                (activity as? MainActivity)?.trySaveStateIfReady()
            }

            prefs.edit().putString("current_rom", newPath).apply()
            (activity as? MainActivity)?.activateRomAndRestart(File(newPath))
        }

        pendingSelectedRomPath = null
    }

    if (!romChanged) {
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
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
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

    private fun setupAboutSection(dialog: Dialog) {
        // ABOUT-sektionen längst ner i inställningarna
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
        Gits (Graphics)<br/>
        Grender (Beta Testing)<br/>
        Turbo (Beta Testing)<br/><br/>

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
                Log.d(TAG, "About section: clicked link ${urlSpan.url}")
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

    }

    private fun openUrl(ctx: Context, url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        try {
            ctx.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(ctx, "Hittar ingen webbläsare.", Toast.LENGTH_LONG).show()
            Log.w(TAG, "openUrl: failed: $url")
        }
    }
}

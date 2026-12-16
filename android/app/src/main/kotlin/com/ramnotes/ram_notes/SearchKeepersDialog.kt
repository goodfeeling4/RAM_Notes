package com.ramnotes.ram_notes

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.ramnotes.ram_notes.data.CaptureItem
import com.ramnotes.ram_notes.data.LifecycleStage
import com.ramnotes.ram_notes.data.RamNotesRepository

object SearchKeepersDialog {

    fun show(
        context: Context,
        repo: RamNotesRepository,
        onStateChanged: () -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_search_keepers, null)
        val countBadge = view.findViewById<TextView>(R.id.search_keepers_count)
        val searchInput = view.findViewById<EditText>(R.id.search_keepers_input)
        val coldSwitch = view.findViewById<Switch>(R.id.search_include_cold_switch)
        val coldLabel = view.findViewById<TextView>(R.id.search_cold_label)
        val emptyPrompt = view.findViewById<TextView>(R.id.search_empty_prompt)
        val listView = view.findViewById<ListView>(R.id.search_results_list)

        var results = emptyList<CaptureItem>()

        lateinit var refreshResults: () -> Unit

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = results.size
            override fun getItem(position: Int): CaptureItem = results[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: LayoutInflater.from(context)
                    .inflate(R.layout.item_archive_result, parent, false)
                val item = results[position]
                val titleView = row.findViewById<TextView>(R.id.archive_item_title)
                val textView = row.findViewById<TextView>(R.id.archive_item_text)
                val badgeView = row.findViewById<TextView>(R.id.archive_item_badge)
                val primaryBtn = row.findViewById<TextView>(R.id.btn_archive_primary)
                val deleteBtn = row.findViewById<TextView>(R.id.btn_archive_delete)

                if (item.title.isNotBlank()) {
                    titleView.visibility = View.VISIBLE
                    titleView.text = item.title
                } else {
                    titleView.visibility = View.GONE
                }
                textView.text = item.text

                val isCold = item.stage == LifecycleStage.coldBuffer
                val nowMs = System.currentTimeMillis()
                badgeView.text = item.ageLabel(nowMs)
                badgeView.setTextColor(
                    context.getColor(if (isCold) R.color.runway_amber else R.color.keeper_tint)
                )

                primaryBtn.text = if (isCold) "Restore" else "Copy"
                primaryBtn.setOnClickListener {
                    if (isCold) {
                        repo.restoreFromArchive(item.id)
                        Toast.makeText(context, "Restored to active stream", Toast.LENGTH_SHORT).show()
                        onStateChanged()
                        refreshResults()
                    } else {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clipText = if (item.title.isNotBlank()) "${item.title}\n${item.text}" else item.text
                        cm?.setPrimaryClip(ClipData.newPlainText("RAM-Notes Keeper", clipText))
                        Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                    }
                }

                deleteBtn.setOnClickListener {
                    repo.deleteArchivedItem(item.id)
                    refreshResults()
                }
                return row
            }
        }
        listView.adapter = adapter

        refreshResults = {
            val keeperCount = repo.countKeepers()
            val coldCount = repo.countColdBuffer()
            countBadge.text = "$keeperCount kept"
            coldLabel.text = "Include Cold Buffer (Days 6–30) · $coldCount"

            val query = searchInput.text?.toString()?.trim().orEmpty()
            val includeCold = coldSwitch.isChecked

            if (query.isEmpty() && !includeCold) {
                results = emptyList()
                emptyPrompt.text = "Type to search Keepers — no browsing wall of old cards"
                emptyPrompt.visibility = View.VISIBLE
                listView.visibility = View.GONE
            } else {
                val keepers = if (query.isNotEmpty()) repo.searchKeepers(query) else emptyList()
                val cold = if (includeCold) repo.searchColdBuffer(query) else emptyList()
                results = keepers + cold
                if (results.isEmpty()) {
                    emptyPrompt.text = "No matching items found."
                    emptyPrompt.visibility = View.VISIBLE
                    listView.visibility = View.GONE
                } else {
                    emptyPrompt.visibility = View.GONE
                    listView.visibility = View.VISIBLE
                }
            }
            adapter.notifyDataSetChanged()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshResults()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        coldSwitch.setOnCheckedChangeListener { _, _ -> refreshResults() }

        refreshResults()
        searchInput.requestFocus()

        AlertDialog.Builder(context)
            .setView(view)
            .setPositiveButton("Close", null)
            .show()
    }
}

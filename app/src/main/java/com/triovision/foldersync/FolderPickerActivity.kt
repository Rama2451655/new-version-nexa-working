package com.triovision.foldersync

import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.triovision.foldersync.databinding.ActivityPickerBinding
import com.triovision.foldersync.databinding.RowPickerBinding
import java.io.File

/** Browse the phone's storage and tick any number of folders at once. */
class FolderPickerActivity : AppCompatActivity() {

    private lateinit var b: ActivityPickerBinding

    @Suppress("DEPRECATION")
    private val root: File = Environment.getExternalStorageDirectory()
    private var current: File = root
    private val selected = linkedSetOf<String>()
    private val adapter = FolderAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPickerBinding.inflate(layoutInflater)
        setContentView(b.root)

        intent.getStringArrayListExtra("selected")?.let { selected.addAll(it) }

        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { goUpOrFinish() }
        })
        b.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        b.btnUp.setOnClickListener { if (!atRoot()) navigate(current.parentFile ?: root) }
        b.btnSelectAll.setOnClickListener { toggleAllHere() }
        b.btnDone.setOnClickListener {
            setResult(RESULT_OK, Intent().putStringArrayListExtra("folders", ArrayList(selected)))
            finish()
        }

        val shortcuts = listOf("Internal storage" to root) +
            listOf("DCIM", "Pictures", "Download", "Documents", "Movies")
                .map { it to File(root, it) }
                .filter { it.second.isDirectory }
        for ((label, dir) in shortcuts) {
            val chip = Chip(this)
            chip.text = label
            chip.setOnClickListener { navigate(dir) }
            b.quick.addView(chip)
        }

        navigate(root)
    }

    private fun atRoot() = current.absolutePath == root.absolutePath

    private fun goUpOrFinish() {
        if (atRoot()) finish() else navigate(current.parentFile ?: root)
    }

    private fun navigate(dir: File) {
        current = dir
        val kids = dir.listFiles()
        adapter.items = kids
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()
        adapter.notifyDataSetChanged()
        b.list.scrollToPosition(0)
        b.tvPath.text = "Internal storage" + dir.absolutePath.removePrefix(root.absolutePath)
        b.btnUp.isEnabled = !atRoot()
        b.tvEmpty.text = if (kids == null) "Can't read this folder" else "No subfolders here"
        b.tvEmpty.visibility = if (adapter.items.isEmpty()) View.VISIBLE else View.GONE
        updateBar()
    }

    private fun toggleAllHere() {
        val paths = adapter.items.map { it.absolutePath }
        if (paths.isEmpty()) return
        if (selected.containsAll(paths)) selected.removeAll(paths.toSet()) else selected.addAll(paths)
        adapter.notifyDataSetChanged()
        updateBar()
    }

    private fun updateBar() {
        b.tvSelected.text = "${selected.size} selected"
    }

    private inner class FolderAdapter : RecyclerView.Adapter<FolderAdapter.VH>() {
        var items: List<File> = emptyList()

        inner class VH(val v: RowPickerBinding) : RecyclerView.ViewHolder(v.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(RowPickerBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val f = items[position]
            holder.v.tvName.text = f.name
            val kids = f.listFiles()
            val dirs = kids?.count { it.isDirectory } ?: 0
            val files = (kids?.size ?: 0) - dirs
            holder.v.tvInfo.text = "$dirs folders · $files files"
            holder.v.cb.setOnCheckedChangeListener(null)
            holder.v.cb.isChecked = selected.contains(f.absolutePath)
            holder.v.cb.setOnCheckedChangeListener { _, checked ->
                if (checked) selected.add(f.absolutePath) else selected.remove(f.absolutePath)
                updateBar()
            }
            holder.v.root.setOnClickListener { navigate(f) }
        }
    }
}

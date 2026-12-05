package com.example.mydownloader

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mydownloader.databinding.ActivityBrowserHistoryBinding
import com.example.mydownloader.databinding.ItemBrowserHistoryBinding
import com.google.android.material.snackbar.Snackbar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BrowserHistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBrowserHistoryBinding
    private lateinit var adapter: BrowserHistoryAdapter

    private var currentItems: List<BrowserHistoryItem> = emptyList()
    private var isSelectionMode = false
    private val selectedIds = LinkedHashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyThemeBeforeSetContent(this)
        super.onCreate(savedInstanceState)
        BrowserHistoryManager.init(this)
        enableEdgeToEdge()
        binding = ActivityBrowserHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applySystemBars(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.browserHistoryRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setupRecyclerView()
        setupToolbarActions()
        setupBackNavigation()
        reloadHistory()
    }

    override fun onResume() {
        super.onResume()
        reloadHistory()
    }

    private fun setupRecyclerView() {
        adapter = BrowserHistoryAdapter(
            isSelectionModeProvider = { isSelectionMode },
            isSelectedProvider = { id -> selectedIds.contains(id) },
            onItemClick = { item ->
                if (isSelectionMode) {
                    toggleSelection(item.id)
                } else {
                    openUrlInBrowser(item.url)
                }
            },
            onItemLongClick = { item ->
                if (!isSelectionMode) {
                    enterSelectionMode(initialSelectedId = item.id)
                } else {
                    toggleSelection(item.id)
                }
            },
            onSingleDeleteClick = { item ->
                deleteSingleItem(item)
            }
        )
        binding.rvBrowserHistory.layoutManager = LinearLayoutManager(this)
        binding.rvBrowserHistory.adapter = adapter
    }

    private fun setupToolbarActions() {
        binding.btnHistoryBack.setOnClickListener { finish() }

        binding.btnSelectMode.setOnClickListener {
            if (currentItems.isNotEmpty()) {
                enterSelectionMode(initialSelectedId = null)
            }
        }

        binding.btnClearAllHistory.setOnClickListener {
            if (currentItems.isEmpty()) return@setOnClickListener
            val snapshot = currentItems.toList()
            AlertDialog.Builder(this)
                .setTitle("Clear All Browser History")
                .setMessage("Delete all ${snapshot.size} visited link(s) from browser history?")
                .setPositiveButton("Clear All") { _, _ ->
                    BrowserHistoryManager.clearAll(this)
                    exitSelectionMode()
                    reloadHistory()
                    showUndoSnackbar("Cleared ${snapshot.size} history item(s)", snapshot)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.btnCloseSelectMode.setOnClickListener {
            exitSelectionMode()
        }

        binding.btnSelectAll.setOnClickListener {
            if (selectedIds.size == currentItems.size && currentItems.isNotEmpty()) {
                selectedIds.clear()
            } else {
                selectedIds.clear()
                currentItems.forEach { selectedIds.add(it.id) }
            }
            updateSelectionToolbar()
            adapter.notifyDataSetChanged()
        }

        binding.btnDeleteSelected.setOnClickListener {
            if (selectedIds.isEmpty()) return@setOnClickListener
            val idsToDelete = selectedIds.toSet()
            val deletedSnapshot = currentItems.filter { it.id in idsToDelete }
            AlertDialog.Builder(this)
                .setTitle("Delete Selected History")
                .setMessage("Delete ${idsToDelete.size} selected link(s) from browser history?")
                .setPositiveButton("Delete") { _, _ ->
                    BrowserHistoryManager.deleteByIds(idsToDelete, this)
                    exitSelectionMode()
                    reloadHistory()
                    showUndoSnackbar("Deleted ${deletedSnapshot.size} item(s)", deletedSnapshot)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSelectionMode) {
                    exitSelectionMode()
                } else {
                    finish()
                }
            }
        })
    }

    private fun reloadHistory() {
        currentItems = BrowserHistoryManager.getAllHistory(this)
        val validIds = currentItems.mapTo(HashSet()) { it.id }
        selectedIds.retainAll(validIds)

        if (currentItems.isEmpty() && isSelectionMode) {
            isSelectionMode = false
            selectedIds.clear()
        }

        adapter.submitList(currentItems) {
            adapter.notifyDataSetChanged()
        }

        val isEmpty = currentItems.isEmpty()
        binding.emptyStateBrowserHistory.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.rvBrowserHistory.visibility = if (isEmpty) View.GONE else View.VISIBLE
        binding.btnSelectMode.isEnabled = !isEmpty
        binding.btnSelectMode.alpha = if (isEmpty) 0.4f else 1f
        binding.btnClearAllHistory.isEnabled = !isEmpty
        binding.btnClearAllHistory.alpha = if (isEmpty) 0.4f else 1f

        updateSelectionToolbar()
    }

    private fun enterSelectionMode(initialSelectedId: String?) {
        isSelectionMode = true
        selectedIds.clear()
        if (!initialSelectedId.isNullOrBlank()) {
            selectedIds.add(initialSelectedId)
        }
        updateSelectionToolbar()
        adapter.notifyDataSetChanged()
    }

    private fun exitSelectionMode() {
        isSelectionMode = false
        selectedIds.clear()
        updateSelectionToolbar()
        adapter.notifyDataSetChanged()
    }

    private fun toggleSelection(id: String) {
        if (!selectedIds.add(id)) {
            selectedIds.remove(id)
        }
        updateSelectionToolbar()
        adapter.notifyDataSetChanged()
    }

    private fun updateSelectionToolbar() {
        if (isSelectionMode) {
            binding.toolbarNormal.visibility = View.GONE
            binding.toolbarSelect.visibility = View.VISIBLE
            binding.tvSelectedCount.text = "${selectedIds.size} selected"
            val allSelected = currentItems.isNotEmpty() && selectedIds.size == currentItems.size
            binding.btnSelectAll.text = if (allSelected) "Deselect All" else "Select All"
            val hasSelection = selectedIds.isNotEmpty()
            binding.btnDeleteSelected.isEnabled = hasSelection
            binding.btnDeleteSelected.alpha = if (hasSelection) 1f else 0.4f
        } else {
            binding.toolbarNormal.visibility = View.VISIBLE
            binding.toolbarSelect.visibility = View.GONE
        }
    }

    private fun deleteSingleItem(item: BrowserHistoryItem) {
        BrowserHistoryManager.deleteById(item.id, this)
        reloadHistory()
        showUndoSnackbar("Removed from history", listOf(item))
    }

    private fun showUndoSnackbar(message: String, deletedItems: List<BrowserHistoryItem>) {
        Snackbar.make(binding.browserHistoryRoot, message, Snackbar.LENGTH_LONG)
            .setAction("Undo") {
                BrowserHistoryManager.restoreItems(deletedItems, this)
                reloadHistory()
            }
            .show()
    }

    private fun openUrlInBrowser(url: String) {
        val intent = Intent(this, BrowserActivity::class.java).apply {
            putExtra("initial_url", url)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(intent)
        finish()
    }

    private class BrowserHistoryAdapter(
        private val isSelectionModeProvider: () -> Boolean,
        private val isSelectedProvider: (String) -> Boolean,
        private val onItemClick: (BrowserHistoryItem) -> Unit,
        private val onItemLongClick: (BrowserHistoryItem) -> Unit,
        private val onSingleDeleteClick: (BrowserHistoryItem) -> Unit
    ) : ListAdapter<BrowserHistoryItem, BrowserHistoryAdapter.ViewHolder>(DiffCallback) {

        private val dateFormat = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault())

        object DiffCallback : DiffUtil.ItemCallback<BrowserHistoryItem>() {
            override fun areItemsTheSame(oldItem: BrowserHistoryItem, newItem: BrowserHistoryItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: BrowserHistoryItem, newItem: BrowserHistoryItem): Boolean =
                oldItem == newItem
        }

        inner class ViewHolder(val b: ItemBrowserHistoryBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemBrowserHistoryBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = getItem(position)
            val b = holder.b
            val ctx = holder.itemView.context
            val selecting = isSelectionModeProvider()
            val selected = selecting && isSelectedProvider(item.id)

            b.tvHistoryTitle.text = item.title.ifBlank { item.url }
            b.tvHistoryUrl.text = item.url
            b.tvHistoryTimestamp.text = dateFormat.format(Date(item.timestamp))

            b.cbSelectItem.visibility = if (selecting) View.VISIBLE else View.GONE
            b.cbSelectItem.isChecked = selected
            b.cbSelectItem.setOnClickListener { onItemClick(item) }

            b.btnDeleteSingleHistory.visibility = if (selecting) View.GONE else View.VISIBLE
            b.btnDeleteSingleHistory.setOnClickListener { onSingleDeleteClick(item) }

            val density = ctx.resources.displayMetrics.density
            b.cardHistoryItem.strokeColor = ContextCompat.getColor(
                ctx,
                if (selected) R.color.app_accent else R.color.app_border
            )
            b.cardHistoryItem.strokeWidth = ((if (selected) 2 else 1) * density).toInt()

            b.cardHistoryItem.setOnClickListener { onItemClick(item) }
            b.cardHistoryItem.setOnLongClickListener {
                onItemLongClick(item)
                true
            }
        }
    }
}

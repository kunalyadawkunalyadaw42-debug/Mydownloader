package com.example.mydownloader

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.mydownloader.databinding.BottomSheetTabsBookmarksBinding
import com.example.mydownloader.databinding.ItemBrowserBookmarkBinding
import com.example.mydownloader.databinding.ItemBrowserTabBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class TabsAndBookmarksBottomSheet : BottomSheetDialogFragment() {

    data class TabSummary(
        val id: String,
        val title: String,
        val url: String,
        val isActive: Boolean
    )

    interface Listener {
        fun onSelectTab(tabId: String)
        fun onCloseTab(tabId: String): List<TabSummary>
        fun onCreateNewTab()
        fun onOpenBookmark(url: String)
        fun onBookmarkDeleted()
    }

    private var _binding: BottomSheetTabsBookmarksBinding? = null
    private val binding get() = _binding!!

    private var openTabs: List<TabSummary> = emptyList()
    private var bookmarks: List<BrowserBookmark> = emptyList()
    private var showingBookmarks = false

    companion object {
        private const val ARG_TABS_JSON = "arg_tabs_json"
        private const val ARG_START_BOOKMARKS = "arg_start_bookmarks"

        fun newInstance(
            tabs: List<TabSummary>,
            startOnBookmarks: Boolean = false
        ): TabsAndBookmarksBottomSheet {
            return TabsAndBookmarksBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_TABS_JSON, Gson().toJson(tabs))
                    putBoolean(ARG_START_BOOKMARKS, startOnBookmarks)
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetTabsBookmarksBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val tabsJson = arguments?.getString(ARG_TABS_JSON).orEmpty()
        val listType = object : TypeToken<List<TabSummary>>() {}.type
        openTabs = runCatching { Gson().fromJson<List<TabSummary>>(tabsJson, listType) }.getOrNull() ?: emptyList()
        showingBookmarks = arguments?.getBoolean(ARG_START_BOOKMARKS, false) ?: false

        bookmarks = BookmarkManager.getAllBookmarks(requireContext())

        binding.rvTabsAndBookmarks.layoutManager = LinearLayoutManager(requireContext())

        binding.toggleTabsBookmarks.check(
            if (showingBookmarks) R.id.btnTabViewBookmarks else R.id.btnTabViewTabs
        )
        binding.toggleTabsBookmarks.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            showingBookmarks = (checkedId == R.id.btnTabViewBookmarks)
            renderCurrentSection()
        }

        binding.btnNewTab.setOnClickListener {
            (activity as? Listener)?.onCreateNewTab()
            dismiss()
        }

        refreshCountsAndRender()
    }

    override fun onStart() {
        super.onStart()
        val sheetDialog = dialog as? BottomSheetDialog ?: return
        val sheet = sheetDialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        BottomSheetBehavior.from(sheet).apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    private fun refreshCountsAndRender() {
        if (_binding == null) return
        binding.btnTabViewTabs.text = "Tabs (${openTabs.size})"
        binding.btnTabViewBookmarks.text = "Bookmarks (${bookmarks.size})"
        renderCurrentSection()
    }

    private fun renderCurrentSection() {
        if (_binding == null) return
        if (!showingBookmarks) {
            binding.btnNewTab.visibility = View.VISIBLE
            binding.emptyStateSheet.visibility = View.GONE
            binding.rvTabsAndBookmarks.visibility = View.VISIBLE
            binding.rvTabsAndBookmarks.adapter = TabsAdapter(
                items = openTabs,
                onClickTab = { tab ->
                    (activity as? Listener)?.onSelectTab(tab.id)
                    dismiss()
                },
                onCloseTab = { tab ->
                    val updated = (activity as? Listener)?.onCloseTab(tab.id)
                    if (updated != null) {
                        openTabs = updated
                        refreshCountsAndRender()
                    }
                }
            )
        } else {
            binding.btnNewTab.visibility = View.GONE
            bookmarks = BookmarkManager.getAllBookmarks(requireContext())
            binding.btnTabViewBookmarks.text = "Bookmarks (${bookmarks.size})"
            val isEmpty = bookmarks.isEmpty()
            binding.emptyStateSheet.visibility = if (isEmpty) View.VISIBLE else View.GONE
            binding.rvTabsAndBookmarks.visibility = if (isEmpty) View.GONE else View.VISIBLE
            binding.rvTabsAndBookmarks.adapter = BookmarksAdapter(
                items = bookmarks,
                onClickBookmark = { bookmark ->
                    (activity as? Listener)?.onOpenBookmark(bookmark.url)
                    dismiss()
                },
                onDeleteBookmark = { bookmark ->
                    BookmarkManager.removeBookmarkById(bookmark.id, requireContext())
                    bookmarks = BookmarkManager.getAllBookmarks(requireContext())
                    (activity as? Listener)?.onBookmarkDeleted()
                    refreshCountsAndRender()
                }
            )
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class TabsAdapter(
        private val items: List<TabSummary>,
        private val onClickTab: (TabSummary) -> Unit,
        private val onCloseTab: (TabSummary) -> Unit
    ) : RecyclerView.Adapter<TabsAdapter.ViewHolder>() {

        inner class ViewHolder(val b: ItemBrowserTabBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemBrowserTabBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val b = holder.b
            val ctx = holder.itemView.context

            b.tvTabItemTitle.text = item.title.ifBlank { "New Tab" }
            b.tvTabItemUrl.text = item.url.ifBlank { "about:blank" }
            b.tvTabActiveBadge.visibility = if (item.isActive) View.VISIBLE else View.GONE

            val density = ctx.resources.displayMetrics.density
            b.cardBrowserTab.strokeColor = ContextCompat.getColor(
                ctx,
                if (item.isActive) R.color.app_accent else R.color.app_border
            )
            b.cardBrowserTab.strokeWidth = ((if (item.isActive) 2 else 1) * density).toInt()

            b.cardBrowserTab.setOnClickListener { onClickTab(item) }
            b.btnCloseTabItem.setOnClickListener { onCloseTab(item) }
        }

        override fun getItemCount(): Int = items.size
    }

    private class BookmarksAdapter(
        private val items: List<BrowserBookmark>,
        private val onClickBookmark: (BrowserBookmark) -> Unit,
        private val onDeleteBookmark: (BrowserBookmark) -> Unit
    ) : RecyclerView.Adapter<BookmarksAdapter.ViewHolder>() {

        inner class ViewHolder(val b: ItemBrowserBookmarkBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemBrowserBookmarkBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val b = holder.b
            b.tvBookmarkTitle.text = item.title.ifBlank { item.url }
            b.tvBookmarkUrl.text = item.url
            b.cardBookmarkItem.setOnClickListener { onClickBookmark(item) }
            b.btnDeleteBookmarkItem.setOnClickListener { onDeleteBookmark(item) }
        }

        override fun getItemCount(): Int = items.size
    }
}

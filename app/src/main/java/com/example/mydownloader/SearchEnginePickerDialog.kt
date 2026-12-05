package com.example.mydownloader

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import com.example.mydownloader.databinding.DialogSearchEnginePickerBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.card.MaterialCardView

class SearchEnginePickerDialog : BottomSheetDialogFragment() {

    interface Listener {
        fun onSearchEngineSelected(engine: SearchEngine, safeSearch: UniversalSafeSearch)
        fun onUniversalSafeSearchChanged(safeSearch: UniversalSafeSearch)
    }

    private var _binding: DialogSearchEnginePickerBinding? = null
    private val binding get() = _binding!!

    var listener: Listener? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogSearchEnginePickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val ctx = requireContext()
        val selectedEngine = SearchEngineManager.getSelectedEngine(ctx)
        val currentSafe = SearchEngineManager.getUniversalSafeSearch(ctx)

        val engineCards: Map<SearchEngine, MaterialCardView> = mapOf(
            SearchEngine.GOOGLE to binding.cardEngineGoogle,
            SearchEngine.BRAVE to binding.cardEngineBrave,
            SearchEngine.DUCKDUCKGO to binding.cardEngineDdg,
            SearchEngine.BING to binding.cardEngineBing,
            SearchEngine.ECOSIA to binding.cardEngineEcosia,
            SearchEngine.YAHOO to binding.cardEngineYahoo
        )

        val accentColor = ContextCompat.getColor(ctx, R.color.app_accent)
        val borderColor = ContextCompat.getColor(ctx, R.color.app_border)
        val strokeSelectedPx = (2f * resources.displayMetrics.density).toInt()
        val strokeNormalPx = (1.5f * resources.displayMetrics.density).toInt()

        for ((engine, card) in engineCards) {
            val isSelected = engine == selectedEngine
            card.strokeColor = if (isSelected) accentColor else borderColor
            card.strokeWidth = if (isSelected) strokeSelectedPx else strokeNormalPx
            card.setOnClickListener {
                val activeSafe = SearchEngineManager.getUniversalSafeSearch(ctx)
                SearchEngineManager.setSelectedEngine(ctx, engine)
                SearchEngineManager.applyAllEngineSafeSearchCookies(activeSafe)
                val host = (listener ?: activity as? Listener ?: parentFragment as? Listener)
                host?.onSearchEngineSelected(engine, activeSafe)
                dismiss()
            }
        }

        binding.toggleUniversalSafeSearch.check(
            when (currentSafe) {
                UniversalSafeSearch.OFF -> R.id.btnSafeOff
                UniversalSafeSearch.MODERATE -> R.id.btnSafeModerate
                UniversalSafeSearch.STRICT -> R.id.btnSafeStrict
            }
        )

        binding.toggleUniversalSafeSearch.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val chosenSafe = when (checkedId) {
                R.id.btnSafeOff -> UniversalSafeSearch.OFF
                R.id.btnSafeStrict -> UniversalSafeSearch.STRICT
                else -> UniversalSafeSearch.MODERATE
            }
            SearchEngineManager.setUniversalSafeSearch(ctx, chosenSafe, applyCookies = true)
            val host = (listener ?: activity as? Listener ?: parentFragment as? Listener)
            host?.onUniversalSafeSearchChanged(chosenSafe)
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        context?.let { ctx ->
            if (!AppPreferences.hasChosenSearchEngine(ctx)) {
                AppPreferences.setSearchEngineChosen(ctx, true)
            }
        }
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        fun newInstance(): SearchEnginePickerDialog = SearchEnginePickerDialog()
    }
}

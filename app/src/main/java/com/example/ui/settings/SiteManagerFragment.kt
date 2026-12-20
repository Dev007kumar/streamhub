package com.example.ui.settings

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.PopupMenu
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.SiteHubApp
import com.example.data.model.Site
import com.example.data.model.SiteSettings
import com.example.databinding.DialogRenameSiteBinding
import com.example.databinding.DialogSiteSettingsBinding
import com.example.databinding.FragmentSiteManagerBinding
import com.example.util.ClipboardUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SiteManagerFragment : Fragment() {

    private var _binding: FragmentSiteManagerBinding? = null
    private val binding get() = _binding!!

    private val viewModel: SiteManagerViewModel by viewModels {
        SiteManagerViewModel.Factory((requireActivity().application as SiteHubApp).siteRepository)
    }

    private lateinit var siteAdapter: ManagedSiteAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper

    private val exportJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                val (json, count) = viewModel.buildExportJson()
                withContext(Dispatchers.IO) {
                    requireContext().contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(json.toByteArray(Charsets.UTF_8))
                        stream.flush()
                    } ?: throw IllegalStateException("Unable to open destination file.")
                }
                count
            }.onSuccess { count ->
                showSnackbar(getString(R.string.manager_export_success, count))
            }.onFailure { error ->
                showSnackbar(
                    getString(R.string.manager_export_failed, error.message ?: "Unknown error"),
                    isError = true
                )
            }
        }
    }

    private val importJsonLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch {
            val rawResult = withContext(Dispatchers.IO) {
                runCatching {
                    requireContext().contentResolver.openInputStream(uri)?.use { stream ->
                        stream.bufferedReader(Charsets.UTF_8).readText()
                    } ?: throw IllegalStateException("Unable to read selected file.")
                }
            }
            rawResult.onSuccess { json ->
                viewModel.importFromJson(json)
            }.onFailure { error ->
                showSnackbar(
                    getString(R.string.manager_import_failed, error.message ?: "Read error"),
                    isError = true
                )
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSiteManagerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupRecyclerView()
        setupInputsAndActions()
        setupAppearanceControls()
        observeViewModel()

        arguments?.getString(ARG_PENDING_SHARED_URL)?.let { sharedUrl ->
            arguments?.remove(ARG_PENDING_SHARED_URL)
            binding.etUrl.setText(sharedUrl)
            binding.etUrl.setSelection(sharedUrl.length)
            viewModel.addSite(sharedUrl)
        }
    }

    private fun setupAppearanceControls() {
        val preferences = (requireActivity().application as SiteHubApp).preferences
        var isInitializing = true

        viewLifecycleOwner.lifecycleScope.launch {
            val savedMode = preferences.getThemeModeBlocking()
            val dynamicEnabled = preferences.getDynamicColorsBlocking()
            if (_binding == null) return@launch

            val checkedId = when (savedMode) {
                AppCompatDelegate.MODE_NIGHT_NO -> R.id.btnThemeLight
                AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM -> R.id.btnThemeSystem
                else -> R.id.btnThemeDark
            }
            binding.toggleThemeMode.check(checkedId)
            binding.switchDynamicColors.isChecked = dynamicEnabled
            isInitializing = false
        }

        binding.toggleThemeMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isInitializing) return@addOnButtonCheckedListener
            val targetMode = when (checkedId) {
                R.id.btnThemeLight -> AppCompatDelegate.MODE_NIGHT_NO
                R.id.btnThemeSystem -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                else -> AppCompatDelegate.MODE_NIGHT_YES
            }
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setThemeMode(targetMode)
                AppCompatDelegate.setDefaultNightMode(targetMode)
                activity?.recreate()
            }
        }

        binding.switchDynamicColors.setOnCheckedChangeListener { _, isChecked ->
            if (isInitializing) return@setOnCheckedChangeListener
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setDynamicColorsEnabled(isChecked)
                showSnackbar(getString(R.string.settings_theme_restart_hint))
                activity?.recreate()
            }
        }
    }

    private fun setupRecyclerView() {
        siteAdapter = ManagedSiteAdapter(
            onStartDrag = { holder -> itemTouchHelper.startDrag(holder) },
            onReloadClick = { site -> viewModel.reloadSiteMetadata(site) },
            onMoreClick = { anchor, site -> showSiteOverflowMenu(anchor, site) },
            onRowClick = { site -> showSiteSettingsDialog(site) }
        )

        binding.rvManagedSites.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = siteAdapter
            itemAnimator?.changeDuration = 120L
        }

        val touchCallback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                return siteAdapter.moveItem(
                    viewHolder.bindingAdapterPosition,
                    target.bindingAdapterPosition
                )
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    siteAdapter.isDragging = true
                    (viewHolder as? ManagedSiteAdapter.ManagedSiteViewHolder)?.setDragActive(true)
                }
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                (viewHolder as? ManagedSiteAdapter.ManagedSiteViewHolder)?.setDragActive(false)
                if (siteAdapter.isDragging) {
                    siteAdapter.isDragging = false
                    viewModel.persistOrder(siteAdapter.currentOrderedIds())
                }
            }
        }

        itemTouchHelper = ItemTouchHelper(touchCallback)
        itemTouchHelper.attachToRecyclerView(binding.rvManagedSites)
    }

    private fun setupInputsAndActions() {
        binding.etUrl.doAfterTextChanged {
            viewModel.clearUrlError()
        }

        binding.etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitUrl()
                true
            } else {
                false
            }
        }

        binding.btnPaste.setOnClickListener {
            val clipboardText = ClipboardUtils.readPlainText(requireContext())
            if (clipboardText.isNullOrBlank()) {
                showSnackbar(getString(R.string.manager_clipboard_empty))
            } else {
                binding.etUrl.setText(clipboardText)
                binding.etUrl.setSelection(clipboardText.length)
                viewModel.clearUrlError()
            }
        }

        binding.btnAddSite.setOnClickListener { submitUrl() }

        binding.btnExportJson.setOnClickListener {
            exportJsonLauncher.launch("sitehub_sites.json")
        }

        binding.btnImportJson.setOnClickListener {
            importJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        val openPlayer = View.OnClickListener {
            startActivity(com.example.player.NativePlayerActivity.createIntent(requireContext()))
        }
        binding.cardOpenMediaPlayer.setOnClickListener(openPlayer)
        binding.btnOpenNativePlayer.setOnClickListener(openPlayer)
    }

    private fun submitUrl() {
        val raw = binding.etUrl.text?.toString().orEmpty()
        hideKeyboard()
        viewModel.addSite(raw)
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        binding.tilUrl.error = state.urlError
                        binding.btnAddSite.isEnabled = !state.isAdding
                        binding.btnAddSite.text = if (state.isAdding) "" else getString(R.string.manager_add)
                        binding.btnAddSite.icon = if (state.isAdding) {
                            null
                        } else {
                            androidx.core.content.ContextCompat.getDrawable(requireContext(), R.drawable.ic_add)
                        }
                        binding.progressAddSite.isVisible = state.isAdding
                        binding.btnExportJson.isEnabled = !state.isTransferringJson && state.sites.isNotEmpty()
                        binding.btnImportJson.isEnabled = !state.isTransferringJson

                        val isEmpty = state.sites.isEmpty()
                        binding.layoutManagerEmpty.isVisible = isEmpty
                        binding.rvManagedSites.isVisible = !isEmpty
                        binding.tvSavedSectionTitle.text = if (isEmpty) {
                            getString(R.string.manager_saved_sites_section)
                        } else {
                            "${getString(R.string.manager_saved_sites_section)} (${state.sites.size})"
                        }

                        siteAdapter.submitSites(state.sites, state.reloadingSiteIds)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is SiteManagerEvent.ClearUrlInput -> binding.etUrl.text?.clear()
                            is SiteManagerEvent.ShowMessage -> showSnackbar(event.message, event.isError)
                        }
                    }
                }
            }
        }
    }

    private fun showSiteOverflowMenu(anchor: View, site: Site) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menuInflater.inflate(R.menu.site_item_menu, popup.menu)
        popup.menu.findItem(R.id.menu_set_default)?.apply {
            isEnabled = !site.isDefault
            title = getString(
                if (site.isDefault) R.string.action_already_default else R.string.action_set_default
            )
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_set_default -> {
                    viewModel.setDefaultSite(site)
                    true
                }
                R.id.menu_reload -> {
                    viewModel.reloadSiteMetadata(site)
                    true
                }
                R.id.menu_rename -> {
                    showRenameDialog(site)
                    true
                }
                R.id.menu_settings -> {
                    showSiteSettingsDialog(site)
                    true
                }
                R.id.menu_delete -> {
                    showDeleteConfirmation(site)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showRenameDialog(site: Site) {
        val dialogBinding = DialogRenameSiteBinding.inflate(layoutInflater)
        dialogBinding.etRename.setText(site.name)
        dialogBinding.etRename.setSelection(site.name.length)

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_rename_title)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val newName = dialogBinding.etRename.text?.toString().orEmpty().trim()
                if (newName.isEmpty()) {
                    dialogBinding.tilRename.error = getString(R.string.dialog_rename_empty_error)
                } else {
                    viewModel.renameSite(site, newName)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun showSiteSettingsDialog(site: Site) {
        val dialogBinding = DialogSiteSettingsBinding.inflate(layoutInflater)
        dialogBinding.switchDesktopMode.isChecked = site.settings.desktopMode
        dialogBinding.switchBlockPopups.isChecked = site.settings.blockPopups
        dialogBinding.switchKeepScreenOn.isChecked = site.settings.keepScreenOn
        dialogBinding.switchUseNativePlayer.isChecked = site.settings.useNativePlayer

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("${site.name} · ${getString(R.string.settings_sheet_title)}")
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val updated = SiteSettings(
                    desktopMode = dialogBinding.switchDesktopMode.isChecked,
                    blockPopups = dialogBinding.switchBlockPopups.isChecked,
                    keepScreenOn = dialogBinding.switchKeepScreenOn.isChecked,
                    useNativePlayer = dialogBinding.switchUseNativePlayer.isChecked
                )
                viewModel.updateSiteSettings(site, updated)
            }
            .show()
    }

    private fun showDeleteConfirmation(site: Site) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_delete_title)
            .setMessage(getString(R.string.dialog_delete_message, site.name, site.url))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.dialog_delete_confirm) { _, _ ->
                viewModel.deleteSite(site)
            }
            .show()
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etUrl.windowToken, 0)
    }

    private fun showSnackbar(message: String, isError: Boolean = false) {
        val snackbar = Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
        if (isError) {
            snackbar.setBackgroundTint(
                androidx.core.content.ContextCompat.getColor(requireContext(), R.color.status_error_bg)
            )
            snackbar.setTextColor(
                androidx.core.content.ContextCompat.getColor(requireContext(), R.color.status_error)
            )
        }
        snackbar.show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val ARG_PENDING_SHARED_URL = "pending_shared_url"
    }
}

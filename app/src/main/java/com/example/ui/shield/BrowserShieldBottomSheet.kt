package com.example.ui.shield

import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.R
import com.example.SiteHubApp
import com.example.adblock.AdBlockSiteConfig
import com.example.adblock.AdBlockStatistics
import com.example.adblock.PrivacyLevel
import com.example.databinding.BottomSheetBrowserShieldBinding
import com.example.util.UrlUtils
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch

/**
 * Interactive Browser Shield control panel displaying live per-category and per-site statistics,
 * privacy level selector, category toggles, allowlisting, temporary disable/restore, custom rule
 * entry, and filter list update status.
 */
class BrowserShieldBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetBrowserShieldBinding? = null
    private val binding get() = _binding!!

    private var siteUrl: String = ""
    private var suppressSwitchCallbacks = false
    private var onReloadRequested: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        siteUrl = arguments?.getString(ARG_SITE_URL).orEmpty()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetBrowserShieldBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val app = requireActivity().application as SiteHubApp
        val engine = app.adBlockEngine

        val displayHost = if (siteUrl.isNotBlank()) UrlUtils.displayHost(siteUrl) else getString(R.string.app_name)
        binding.tvShieldSiteHost.text = displayHost

        bindControls(app)
        renderConfig(app)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    engine.statsFlow.collect { snapshot ->
                        renderStats(snapshot, engine.statistics.forSite(siteUrl))
                    }
                }
                launch {
                    engine.listUpdateStateFlow.collect { listState ->
                        val diag = engine.diagnostics()
                        binding.tvFilterListStatus.text = getString(
                            R.string.bs_filter_status_fmt,
                            diag.activeLists,
                            formatCount(diag.totalNetworkRules),
                            diag.totalCosmeticSelectors
                        )
                        binding.tvFilterListMeta.text = when {
                            listState.isUpdating -> getString(R.string.bs_filter_updating)
                            !listState.lastError.isNullOrBlank() -> listState.lastError
                            listState.lastRefreshMs > 0L -> getString(
                                R.string.bs_filter_updated_fmt,
                                DateUtils.getRelativeTimeSpanString(listState.lastRefreshMs)
                            )
                            else -> getString(R.string.bs_filter_never_updated)
                        }
                        binding.btnUpdateFilterLists.isEnabled = !listState.isUpdating
                    }
                }
                launch {
                    engine.configRevisionFlow.collect {
                        renderConfig(app)
                    }
                }
            }
        }
    }

    private fun bindControls(app: SiteHubApp) {
        val engine = app.adBlockEngine

        binding.switchGlobalShield.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            engine.setGlobalEnabled(checked)
            notifyAndReload()
        }

        binding.togglePrivacyLevel.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressSwitchCallbacks) return@addOnButtonCheckedListener
            val level = when (checkedId) {
                R.id.btnLevelStrict -> PrivacyLevel.STRICT
                R.id.btnLevelCustom -> PrivacyLevel.CUSTOM
                else -> PrivacyLevel.STANDARD
            }
            engine.setPrivacyLevel(level)
            binding.tvStrictWarning.isVisible = level == PrivacyLevel.STRICT
        }

        fun updateCurrentSite(transform: (AdBlockSiteConfig) -> AdBlockSiteConfig) {
            if (suppressSwitchCallbacks || siteUrl.isBlank()) return
            val updated = transform(engine.getSiteConfig(siteUrl))
            engine.updateSiteConfig(updated)
            if (engine.allowlistManager.privacyLevel != PrivacyLevel.CUSTOM) {
                engine.setPrivacyLevel(PrivacyLevel.CUSTOM)
            }
        }

        binding.switchBlockAds.setOnCheckedChangeListener { _, checked ->
            updateCurrentSite { it.copy(blockAds = checked) }
        }
        binding.switchBlockPopups.setOnCheckedChangeListener { _, checked ->
            updateCurrentSite { it.copy(blockPopups = checked) }
        }
        binding.switchBlockTrackers.setOnCheckedChangeListener { _, checked ->
            updateCurrentSite { it.copy(blockTrackers = checked) }
        }
        binding.switchBlockRedirects.setOnCheckedChangeListener { _, checked ->
            updateCurrentSite { it.copy(blockRedirects = checked) }
        }
        binding.switchBlockVideoAds.setOnCheckedChangeListener { _, checked ->
            updateCurrentSite { it.copy(blockVideoAds = checked) }
        }
        binding.switchBlockCosmetic.setOnCheckedChangeListener { _, checked ->
            updateCurrentSite { it.copy(blockCosmetic = checked) }
        }

        binding.btnToggleAllowlist.setOnClickListener {
            if (siteUrl.isBlank()) return@setOnClickListener
            val cfg = engine.getSiteConfig(siteUrl)
            engine.toggleSiteAllowlist(siteUrl, !cfg.allowlisted)
            notifyAndReload()
        }

        binding.btnTempDisable.setOnClickListener {
            if (siteUrl.isBlank()) return@setOnClickListener
            val cfg = engine.getSiteConfig(siteUrl)
            if (cfg.isTemporarilyDisabled() || cfg.allowlisted || !cfg.enabled) {
                engine.restoreSiteProtection(siteUrl)
            } else {
                engine.temporarilyDisableSite(siteUrl)
            }
            notifyAndReload()
        }

        binding.btnAddCustomRule.setOnClickListener {
            val raw = binding.etCustomRule.text?.toString()?.trim().orEmpty()
            if (raw.isNotEmpty() && engine.addCustomRule(raw)) {
                binding.etCustomRule.setText("")
                Toast.makeText(requireContext(), R.string.bs_custom_rule_added, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnUpdateFilterLists.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val result = engine.updateFilterLists(force = true)
                val ctx = context ?: return@launch
                if (result.lastError.isNullOrBlank()) {
                    Toast.makeText(
                        ctx,
                        getString(R.string.bs_filter_updated_toast, formatCount(result.totalRuleCount)),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(ctx, R.string.bs_filter_failed_toast, Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnResetShieldStats.setOnClickListener {
            engine.statistics.reset()
        }
    }

    private fun renderConfig(app: SiteHubApp) {
        val engine = app.adBlockEngine
        val globalOn = engine.allowlistManager.globalEnabled
        val cfg = engine.getSiteConfig(siteUrl)
        val tempOff = cfg.isTemporarilyDisabled()
        val level = engine.allowlistManager.privacyLevel

        suppressSwitchCallbacks = true
        binding.switchGlobalShield.isChecked = globalOn
        binding.switchBlockAds.isChecked = cfg.blockAds
        binding.switchBlockPopups.isChecked = cfg.blockPopups
        binding.switchBlockTrackers.isChecked = cfg.blockTrackers
        binding.switchBlockRedirects.isChecked = cfg.blockRedirects
        binding.switchBlockVideoAds.isChecked = cfg.blockVideoAds
        binding.switchBlockCosmetic.isChecked = cfg.blockCosmetic

        val levelId = when (level) {
            PrivacyLevel.STANDARD -> R.id.btnLevelStandard
            PrivacyLevel.STRICT -> R.id.btnLevelStrict
            PrivacyLevel.CUSTOM -> R.id.btnLevelCustom
        }
        binding.togglePrivacyLevel.check(levelId)
        binding.tvStrictWarning.isVisible = level == PrivacyLevel.STRICT

        val controlsEnabled = globalOn && cfg.isProtectionActive()
        binding.switchBlockAds.isEnabled = controlsEnabled
        binding.switchBlockPopups.isEnabled = controlsEnabled
        binding.switchBlockTrackers.isEnabled = controlsEnabled
        binding.switchBlockRedirects.isEnabled = controlsEnabled
        binding.switchBlockVideoAds.isEnabled = controlsEnabled
        binding.switchBlockCosmetic.isEnabled = controlsEnabled

        val hasSite = siteUrl.isNotBlank()
        binding.btnToggleAllowlist.isEnabled = hasSite
        binding.btnTempDisable.isEnabled = hasSite

        binding.btnToggleAllowlist.setText(
            if (cfg.allowlisted) R.string.bs_allowlist_remove else R.string.bs_allowlist_add
        )
        binding.btnTempDisable.setText(
            if (tempOff || cfg.allowlisted || !cfg.enabled) R.string.bs_restore_protection else R.string.bs_temp_disable
        )

        val (statusRes, tintRes) = when {
            !globalOn -> R.string.bs_status_global_off to R.color.text_muted
            cfg.allowlisted -> R.string.bs_status_allowlisted to R.color.text_muted
            tempOff -> R.string.bs_status_temp_off to R.color.badge_default_amber
            else -> R.string.bs_status_active to R.color.brand_cyan
        }
        val tint = ContextCompat.getColor(requireContext(), tintRes)
        binding.tvShieldStatus.setText(statusRes)
        binding.tvShieldStatus.setTextColor(tint)
        binding.ivShieldHeaderIcon.setColorFilter(tint)
        suppressSwitchCallbacks = false
    }

    private fun renderStats(
        snapshot: com.example.adblock.AdBlockStatsSnapshot,
        siteStats: com.example.adblock.AdBlockSiteStats
    ) {
        binding.tvShieldSummary.text = getString(
            R.string.bs_total_blocked_fmt,
            formatCount(snapshot.totalBlocked),
            formatCount(snapshot.todayBlocked)
        )
        binding.tvShieldSiteSummary.text = getString(
            R.string.bs_this_site_blocked_fmt,
            formatCount(siteStats.totalBlocked)
        )
        binding.tvStatAds.text = formatCount(snapshot.adsBlocked)
        binding.tvStatTrackers.text = formatCount(snapshot.trackersBlocked + snapshot.fingerprintBlocked)
        binding.tvStatPopups.text = formatCount(snapshot.popupsBlocked)
        binding.tvStatRedirects.text = formatCount(snapshot.redirectsBlocked)
        binding.tvStatVideoAds.text = formatCount(snapshot.videoAdsBlocked)
        binding.tvStatDataSaved.text = AdBlockStatistics.formatBytes(snapshot.estimatedBytesSaved)
    }

    private fun notifyAndReload() {
        context?.let {
            Toast.makeText(it, R.string.bs_reloaded_toast, Toast.LENGTH_SHORT).show()
        }
        onReloadRequested?.invoke()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun formatCount(value: Number): String = String.format(java.util.Locale.US, "%,d", value.toLong())

    companion object {
        private const val ARG_SITE_URL = "site_url"
        const val TAG = "browser_shield_sheet"

        fun newInstance(siteUrl: String, onReloadRequested: () -> Unit): BrowserShieldBottomSheet {
            return BrowserShieldBottomSheet().apply {
                arguments = Bundle().apply { putString(ARG_SITE_URL, siteUrl) }
                this.onReloadRequested = onReloadRequested
            }
        }
    }
}

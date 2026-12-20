package com.example.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.model.Site
import com.example.data.model.SiteSettings
import com.example.data.repository.SiteRepository
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class SiteManagerViewModel(
    private val repository: SiteRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(SiteManagerUiState())
    val uiState: StateFlow<SiteManagerUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<SiteManagerEvent>()
    val events: SharedFlow<SiteManagerEvent> = _events.asSharedFlow()

    init {
        viewModelScope.launch {
            repository.sitesFlow.collect { sites ->
                _uiState.update { it.copy(sites = sites) }
            }
        }
    }

    fun clearUrlError() {
        if (_uiState.value.urlError != null) {
            _uiState.update { it.copy(urlError = null) }
        }
    }

    fun updateSearchQuery(query: String) {
        if (_uiState.value.searchQuery != query) {
            _uiState.update { it.copy(searchQuery = query) }
        }
    }

    fun selectCategory(category: String) {
        if (_uiState.value.selectedCategory != category) {
            _uiState.update { it.copy(selectedCategory = category) }
        }
    }

    fun addSite(rawUrl: String) {
        if (_uiState.value.isAdding) return
        viewModelScope.launch {
            _uiState.update { it.copy(isAdding = true, urlError = null) }
            val result = repository.addSiteFromUrl(rawUrl)
            result.onSuccess { added ->
                _uiState.update { it.copy(isAdding = false, urlError = null) }
                _events.emit(SiteManagerEvent.ClearUrlInput)
                _events.emit(SiteManagerEvent.ShowMessage("Added ${added.name}"))
                if (added.faviconBytes == null) {
                    viewModelScope.launch {
                        runCatching { repository.refreshSiteMetadata(added.id) }
                    }
                }
            }.onFailure { error ->
                val msg = error.message ?: "Could not add this site."
                _uiState.update { it.copy(isAdding = false, urlError = msg) }
                _events.emit(SiteManagerEvent.ShowMessage(msg, isError = true))
            }
        }
    }

    fun reloadSiteMetadata(site: Site) {
        if (_uiState.value.reloadingSiteIds.contains(site.id)) return
        viewModelScope.launch {
            _uiState.update { it.copy(reloadingSiteIds = it.reloadingSiteIds + site.id) }
            val result = repository.refreshSiteMetadata(site.id)
            _uiState.update { it.copy(reloadingSiteIds = it.reloadingSiteIds - site.id) }
            result.onSuccess { updated ->
                _events.emit(SiteManagerEvent.ShowMessage("Updated ${updated.name}"))
            }.onFailure { error ->
                val msg = error.message ?: "Failed to reload site."
                _events.emit(
                    SiteManagerEvent.ShowMessage("Could not reload ${site.name}: $msg", isError = true)
                )
            }
        }
    }

    fun reloadAllSitesMetadata() {
        if (_uiState.value.isRefreshingAll || _uiState.value.sites.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshingAll = true) }
            val summary = repository.refreshAllSitesMetadata()
            _uiState.update { it.copy(isRefreshingAll = false) }
            _events.emit(SiteManagerEvent.CacheChanged)
            val msg = if (summary.failedCount > 0) {
                "Refreshed ${summary.refreshedCount} site(s), ${summary.failedCount} failed"
            } else {
                "Refreshed ${summary.refreshedCount} site(s)"
            }
            _events.emit(SiteManagerEvent.ShowMessage(msg, isError = summary.refreshedCount == 0 && summary.failedCount > 0))
        }
    }

    fun renameSite(site: Site, newName: String) {
        viewModelScope.launch {
            repository.renameSite(site.id, newName).onSuccess {
                _events.emit(SiteManagerEvent.ShowMessage("Renamed to ${newName.trim()}"))
            }.onFailure { error ->
                _events.emit(
                    SiteManagerEvent.ShowMessage(
                        error.message ?: "Could not rename site.",
                        isError = true
                    )
                )
            }
        }
    }

    fun editSiteDetails(
        site: Site,
        newName: String,
        newUrl: String,
        newCategory: String,
        onError: (String) -> Unit,
        onSuccess: () -> Unit
    ) {
        viewModelScope.launch {
            repository.updateSiteDetails(
                siteId = site.id,
                newName = newName,
                newUrl = newUrl,
                newCategory = newCategory
            ).onSuccess { updated ->
                _events.emit(SiteManagerEvent.CacheChanged)
                _events.emit(SiteManagerEvent.ShowMessage("Updated ${updated.name}"))
                onSuccess()
            }.onFailure { error ->
                onError(error.message ?: "Could not update site.")
            }
        }
    }

    fun updateSiteSettings(site: Site, newSettings: SiteSettings) {
        viewModelScope.launch {
            repository.updateSiteSettings(site.id, newSettings)
            _events.emit(SiteManagerEvent.ShowMessage("Saved settings for ${site.name}"))
        }
    }

    fun deleteSite(site: Site) {
        viewModelScope.launch {
            repository.deleteSite(site.id)
            _events.emit(SiteManagerEvent.ShowMessage("Deleted ${site.name}"))
        }
    }

    fun setDefaultSite(site: Site) {
        if (site.isDefault) return
        viewModelScope.launch {
            repository.setDefaultSite(site.id)
            _events.emit(SiteManagerEvent.ShowMessage("${site.name} is now your default start tab"))
        }
    }

    fun persistOrder(orderedSiteIds: List<Long>) {
        viewModelScope.launch {
            repository.reorderSites(orderedSiteIds)
        }
    }

    suspend fun buildExportJson(): Pair<String, Int> {
        val count = _uiState.value.sites.size
        val json = repository.exportSitesToJson()
        return json to count
    }

    fun importFromJson(rawJson: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isTransferringJson = true) }
            val result = repository.importSitesFromJson(rawJson)
            _uiState.update { it.copy(isTransferringJson = false) }
            result.onSuccess { summary ->
                val message = when {
                    summary.skippedInvalidCount > 0 ->
                        "Imported ${summary.addedCount}, skipped ${summary.duplicateCount} duplicate(s) & ${summary.skippedInvalidCount} invalid"
                    summary.duplicateCount > 0 ->
                        "Imported ${summary.addedCount}, skipped ${summary.duplicateCount} duplicate(s)"
                    else -> "Imported ${summary.addedCount} site(s)"
                }
                _events.emit(SiteManagerEvent.ShowMessage(message))
            }.onFailure { error ->
                _events.emit(
                    SiteManagerEvent.ShowMessage(
                        "Import failed: ${error.message ?: "Invalid file"}",
                        isError = true
                    )
                )
            }
        }
    }

    class Factory(private val repository: SiteRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SiteManagerViewModel(repository) as T
        }
    }
}

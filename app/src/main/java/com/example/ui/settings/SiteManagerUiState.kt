package com.example.ui.settings

import com.example.data.model.Site

data class SiteManagerUiState(
    val sites: List<Site> = emptyList(),
    val searchQuery: String = "",
    val selectedCategory: String = "",
    val isAdding: Boolean = false,
    val isRefreshingAll: Boolean = false,
    val urlError: String? = null,
    val reloadingSiteIds: Set<Long> = emptySet(),
    val isTransferringJson: Boolean = false
) {
    val isFiltered: Boolean
        get() = searchQuery.isNotBlank() || selectedCategory.isNotBlank()

    val availableCategories: List<String>
        get() = sites.mapNotNull { it.category.trim().takeIf { c -> c.isNotEmpty() } }
            .distinctBy { it.lowercase() }
            .sortedBy { it.lowercase() }

    val filteredSites: List<Site>
        get() {
            val q = searchQuery.trim().lowercase()
            val cat = selectedCategory.trim().lowercase()
            return sites.filter { site ->
                val matchesCategory = cat.isEmpty() || site.category.trim().lowercase() == cat
                val matchesQuery = q.isEmpty() ||
                    site.name.lowercase().contains(q) ||
                    site.url.lowercase().contains(q) ||
                    site.category.lowercase().contains(q)
                matchesCategory && matchesQuery
            }
        }
}

sealed interface SiteManagerEvent {
    data class ShowMessage(val message: String, val isError: Boolean = false) : SiteManagerEvent
    data object ClearUrlInput : SiteManagerEvent
    data object CacheChanged : SiteManagerEvent
}

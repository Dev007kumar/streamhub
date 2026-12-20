package com.example.ui.settings

import com.example.data.model.Site

data class SiteManagerUiState(
    val sites: List<Site> = emptyList(),
    val isAdding: Boolean = false,
    val urlError: String? = null,
    val reloadingSiteIds: Set<Long> = emptySet(),
    val isTransferringJson: Boolean = false
)

sealed interface SiteManagerEvent {
    data class ShowMessage(val message: String, val isError: Boolean = false) : SiteManagerEvent
    data object ClearUrlInput : SiteManagerEvent
}

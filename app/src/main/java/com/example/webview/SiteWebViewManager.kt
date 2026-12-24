package com.example.webview

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.isVisible
import com.example.data.model.Site

/**
 * Maintains one persistent [SiteWebViewTab] per saved site ID.
 * Switching tabs toggles visibility without destroying or reloading WebViews,
 * preserving scroll position, login cookies, SPA hash routes, and playback state.
 */
class SiteWebViewManager(
    private val context: Context,
    private val hostContainer: FrameLayout,
    private val callbacks: SiteWebViewTab.Callbacks
) {

    private val tabsById = linkedMapOf<Long, SiteWebViewTab>()
    var activeSiteId: Long? = null
        private set

    fun syncSites(sites: List<Site>) {
        val currentIds = sites.map { it.id }.toSet()

        // Remove & destroy WebViews only for sites that were deleted
        val removedIds = tabsById.keys.filter { it !in currentIds }
        removedIds.forEach { removedId ->
            tabsById.remove(removedId)?.let { tab ->
                hostContainer.removeView(tab.rootContainer)
                tab.onDestroy()
            }
            if (activeSiteId == removedId) {
                activeSiteId = null
            }
        }

        // Push live name/setting changes to already-mounted tabs without reloading unnecessarily
        sites.forEach { site ->
            tabsById[site.id]?.updateSite(site)
        }
    }

    fun showSite(site: Site): SiteWebViewTab {
        val tab = tabsById.getOrPut(site.id) {
            SiteWebViewTab(context, site, callbacks).also { created ->
                hostContainer.addView(created.rootContainer)
            }
        }
        tab.updateSite(site)
        activeSiteId = site.id

        tabsById.forEach { (id, holder) ->
            holder.rootContainer.isVisible = (id == site.id)
        }
        return tab
    }

    fun activeTab(): SiteWebViewTab? = activeSiteId?.let { tabsById[it] }

    fun loadUrlInActive(url: String): Boolean {
        val tab = activeTab() ?: return false
        tab.loadUrl(url)
        return true
    }

    fun reloadSite(site: Site) {
        val tab = tabsById[site.id]
        if (tab != null) {
            tab.reload()
        } else {
            showSite(site)
        }
    }

    fun canActiveGoBack(): Boolean = activeTab()?.canGoBack() == true

    fun goBackInActive(): Boolean {
        val tab = activeTab() ?: return false
        return if (tab.canGoBack()) {
            tab.goBack()
            true
        } else {
            false
        }
    }

    fun hideAll() {
        tabsById.values.forEach { it.rootContainer.isVisible = false }
    }

    fun revealActive() {
        val active = activeSiteId ?: return
        tabsById.forEach { (id, holder) ->
            holder.rootContainer.isVisible = (id == active)
        }
    }

    fun retryOfflineTabs(): Int {
        var retried = 0
        tabsById.values.forEach { tab ->
            if (tab.retryIfOfflineError()) retried++
        }
        return retried
    }

    fun applyDataSaverMode(useCacheFirst: Boolean) {
        tabsById.values.forEach { tab ->
            tab.applyDataSaverCacheMode(useCacheFirst)
        }
    }

    fun destroyAll() {
        tabsById.values.forEach { tab ->
            hostContainer.removeView(tab.rootContainer)
            tab.onDestroy()
        }
        tabsById.clear()
        activeSiteId = null
    }
}

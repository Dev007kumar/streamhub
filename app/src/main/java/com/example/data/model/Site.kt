package com.example.data.model

/**
 * Domain model representing a saved web app / site inside SiteHub.
 */
data class Site(
    val id: Long = 0L,
    val name: String,
    val url: String,
    val faviconUrl: String? = null,
    val faviconBytes: ByteArray? = null,
    val order: Int = 0,
    val isDefault: Boolean = false,
    val category: String = "",
    val settings: SiteSettings = SiteSettings(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Site) return false
        return id == other.id &&
            name == other.name &&
            url == other.url &&
            faviconUrl == other.faviconUrl &&
            faviconBytes.contentEquals(other.faviconBytes) &&
            order == other.order &&
            isDefault == other.isDefault &&
            category == other.category &&
            settings == other.settings &&
            createdAt == other.createdAt &&
            updatedAt == other.updatedAt
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + url.hashCode()
        result = 31 * result + (faviconUrl?.hashCode() ?: 0)
        result = 31 * result + (faviconBytes?.contentHashCode() ?: 0)
        result = 31 * result + order
        result = 31 * result + isDefault.hashCode()
        result = 31 * result + category.hashCode()
        result = 31 * result + settings.hashCode()
        result = 31 * result + createdAt.hashCode()
        result = 31 * result + updatedAt.hashCode()
        return result
    }
}

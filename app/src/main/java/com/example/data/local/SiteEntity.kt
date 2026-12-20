package com.example.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.data.model.Site
import com.example.data.model.SiteSettings

@Entity(
    tableName = "sites",
    indices = [Index(value = ["url"], unique = true)]
)
data class SiteEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val name: String,
    val url: String,
    @ColumnInfo(name = "favicon_url")
    val faviconUrl: String? = null,
    @ColumnInfo(name = "favicon_bytes", typeAffinity = ColumnInfo.BLOB)
    val faviconBytes: ByteArray? = null,
    @ColumnInfo(name = "sort_order")
    val sortOrder: Int = 0,
    @ColumnInfo(name = "is_default")
    val isDefault: Boolean = false,
    @ColumnInfo(name = "desktop_mode")
    val desktopMode: Boolean = false,
    @ColumnInfo(name = "block_popups")
    val blockPopups: Boolean = true,
    @ColumnInfo(name = "keep_screen_on")
    val keepScreenOn: Boolean = false,
    @ColumnInfo(name = "use_native_player")
    val useNativePlayer: Boolean = false,
    @ColumnInfo(name = "block_ads")
    val blockAds: Boolean = true,
    @ColumnInfo(name = "category")
    val category: String = "",
    @ColumnInfo(name = "created_at")
    val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toDomain(): Site = Site(
        id = id,
        name = name,
        url = url,
        faviconUrl = faviconUrl,
        faviconBytes = faviconBytes,
        order = sortOrder,
        isDefault = isDefault,
        category = category,
        settings = SiteSettings(
            desktopMode = desktopMode,
            blockPopups = blockPopups,
            keepScreenOn = keepScreenOn,
            useNativePlayer = useNativePlayer,
            blockAds = blockAds
        ),
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SiteEntity) return false
        return id == other.id &&
            name == other.name &&
            url == other.url &&
            faviconUrl == other.faviconUrl &&
            faviconBytes.contentEquals(other.faviconBytes) &&
            sortOrder == other.sortOrder &&
            isDefault == other.isDefault &&
            desktopMode == other.desktopMode &&
            blockPopups == other.blockPopups &&
            keepScreenOn == other.keepScreenOn &&
            useNativePlayer == other.useNativePlayer &&
            blockAds == other.blockAds &&
            category == other.category &&
            createdAt == other.createdAt &&
            updatedAt == other.updatedAt
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + url.hashCode()
        result = 31 * result + (faviconUrl?.hashCode() ?: 0)
        result = 31 * result + (faviconBytes?.contentHashCode() ?: 0)
        result = 31 * result + sortOrder
        result = 31 * result + isDefault.hashCode()
        result = 31 * result + desktopMode.hashCode()
        result = 31 * result + blockPopups.hashCode()
        result = 31 * result + keepScreenOn.hashCode()
        result = 31 * result + useNativePlayer.hashCode()
        result = 31 * result + blockAds.hashCode()
        result = 31 * result + category.hashCode()
        result = 31 * result + createdAt.hashCode()
        result = 31 * result + updatedAt.hashCode()
        return result
    }

    companion object {
        fun fromDomain(site: Site): SiteEntity = SiteEntity(
            id = site.id,
            name = site.name,
            url = site.url,
            faviconUrl = site.faviconUrl,
            faviconBytes = site.faviconBytes,
            sortOrder = site.order,
            isDefault = site.isDefault,
            desktopMode = site.settings.desktopMode,
            blockPopups = site.settings.blockPopups,
            keepScreenOn = site.settings.keepScreenOn,
            useNativePlayer = site.settings.useNativePlayer,
            blockAds = site.settings.blockAds,
            category = site.category,
            createdAt = site.createdAt,
            updatedAt = site.updatedAt
        )
    }
}

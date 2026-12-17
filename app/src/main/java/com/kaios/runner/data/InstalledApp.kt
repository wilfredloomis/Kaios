package com.kaios.runner.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "apps")
data class InstalledApp(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val version: String = "1.0",
    @ColumnInfo(name = "icon_path") val iconPath: String? = null,
    @ColumnInfo(name = "launch_path") val launchPath: String,
    val origin: String,
    val orientation: String = "portrait",
    @ColumnInfo(name = "declared_permissions") val declaredPermissions: String = "",
    @ColumnInfo(name = "granted_permissions") val grantedPermissions: String = "",
    @ColumnInfo(name = "last_opened") val lastOpened: Long = 0,
    @ColumnInfo(name = "install_path") val installPath: String,
    @ColumnInfo(name = "manifest_type") val manifestType: String = "webapp",
    @ColumnInfo(name = "profile") val profile: String = "kaios_2x",
    @ColumnInfo(name = "trust_level") val trustLevel: String = "WEB",
    /**
     * Fixed CSS viewport detected for this package at install time (see
     * [com.kaios.runner.compatibility.LegacyViewportDetector]). Null means the
     * compatibility profile's own dimensions are used unchanged.
     */
    @ColumnInfo(name = "viewport_width") val viewportWidth: Int? = null,
    @ColumnInfo(name = "viewport_height") val viewportHeight: Int? = null,
    @ColumnInfo(name = "viewport_source") val viewportSource: String? = null,
    /**
     * User-Agent preference: a [com.kaios.runner.compatibility.UserAgentMode] id, or null
     * to follow the global setting.
     */
    @ColumnInfo(name = "user_agent_mode") val userAgentMode: String? = null,
    /** Verbatim User-Agent declared by the package, overriding the mode. */
    @ColumnInfo(name = "user_agent") val userAgent: String? = null
)

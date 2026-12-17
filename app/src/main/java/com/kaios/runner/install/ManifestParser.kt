package com.kaios.runner.install

import org.json.JSONObject

data class ParsedManifest(
    val name: String,
    val version: String,
    val launchPath: String,
    val orientation: String,
    val icons: Map<String, String>,
    val permissions: List<String>,
    val type: String,
    val origin: String,
    val rawJson: String
)

object ManifestParser {

    fun parse(content: String, origin: String): ParsedManifest {
        // Strip UTF-8 BOM if present
        val cleanContent = if (content.startsWith('\uFEFF')) content.substring(1) else content
        val json = JSONObject(cleanContent)

        val type = when {
            json.has("manifest_version") -> "webapp_v3"
            json.has("name") && !json.has("manifest_version") -> "webapp_v2"
            else -> "webapp"
        }

        val name = json.optString("name", "Unnamed App")
        val version = json.optString("version", "1.0")
        val rawLaunchPath = json.optString("launch_path",
            json.optString("start_url", "/index.html")
        ).removePrefix("/")

        // Strip absolute URL origin (e.g. "app://abc/index.html" -> "index.html")
        val launchPath = rawLaunchPath.substringAfter("://").substringAfter("/").let {
            if (it.isNotEmpty()) "/$it" else rawLaunchPath
        }.removePrefix("/")

        val orientation = when (json.optString("orientation", "default")) {
            "landscape", "landscape-primary", "landscape-secondary" -> "landscape"
            else -> "portrait"
        }

        val icons = mutableMapOf<String, String>()
        val iconObj = json.optJSONObject("icons")
        if (iconObj != null) {
            for (key in iconObj.keys()) {
                icons[key] = iconObj.getString(key)
            }
        }

        val permissions = mutableListOf<String>()
        val permObj = json.optJSONObject("permissions")
        if (permObj != null) {
            for (key in permObj.keys()) {
                permissions.add(key)
            }
        }

        return ParsedManifest(
            name = name,
            version = version,
            launchPath = launchPath,
            orientation = orientation,
            icons = icons,
            permissions = permissions,
            type = type,
            origin = origin,
            rawJson = content
        )
    }

    fun isManifestFile(name: String): Boolean {
        val lower = name.lowercase()
        return lower == "manifest.webapp" || lower == "manifest.json" || lower == "manifest.webmanifest"
    }
}

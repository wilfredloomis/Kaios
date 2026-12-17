package com.kaios.runner.compatibility

data class CompatibilityProfile(
    val id: String,
    val name: String,
    val userAgent: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val availableApis: List<String>,
    val keyboardMode: KeyboardMode,
    val manifestFormat: ManifestFormat,
    val description: String
)

enum class KeyboardMode { DPAD_SOFTKEYS, TOUCH, HYBRID }
enum class ManifestFormat { WEBAPP_V1, WEBAPP_V2, WEBAPP_V3 }

object CompatibilityProfiles {
    val GENERIC_WEB = CompatibilityProfile(
        id = "generic_web",
        name = "Generic Web App",
        userAgent = "Mozilla/5.0 (Android 14; Mobile; rv:133.0) Gecko/133.0 Firefox/133.0",
        screenWidth = 360,
        screenHeight = 640,
        availableApis = listOf("geolocation", "vibrate", "notifications"),
        keyboardMode = KeyboardMode.TOUCH,
        manifestFormat = ManifestFormat.WEBAPP_V2,
        description = "Standard web app without KaiOS-specific APIs"
    )

    val KAIOS_2X = CompatibilityProfile(
        id = "kaios_2x",
        name = "KaiOS 2.x Compatibility",
        userAgent = "Mozilla/5.0 (Mobile; Nokia; rv:48.0) Gecko/48.0 Firefox/48.0 KAIOS/2.5",
        screenWidth = 240,
        screenHeight = 320,
        availableApis = listOf(
            "geolocation", "vibrate", "notifications", "battery",
            "device-storage", "alarms", "contacts", "audio-capture",
            "telephony"
        ),
        keyboardMode = KeyboardMode.DPAD_SOFTKEYS,
        manifestFormat = ManifestFormat.WEBAPP_V2,
        description = "KaiOS 2.5 feature phone compatibility"
    )

    val KAIOS_3X = CompatibilityProfile(
        id = "kaios_3x",
        name = "KaiOS 3.x Compatibility",
        userAgent = "Mozilla/5.0 (Mobile; rv:84.0) Gecko/84.0 Firefox/84.0 KAIOS/3.0",
        screenWidth = 320,
        screenHeight = 480,
        availableApis = listOf(
            "geolocation", "vibrate", "notifications", "battery",
            "device-storage", "alarms", "contacts", "camera",
            "audio-capture", "bluetooth", "telephony",
            "wifi", "settings"
        ),
        keyboardMode = KeyboardMode.HYBRID,
        manifestFormat = ManifestFormat.WEBAPP_V3,
        description = "KaiOS 3.0+ smart feature phone compatibility"
    )

    val KAIOS_4X = CompatibilityProfile(
        id = "kaios_4x",
        name = "Experimental KaiOS 4.x/PWA",
        userAgent = "Mozilla/5.0 (Mobile; rv:120.0) Gecko/120.0 Firefox/120.0 KAIOS/4.0",
        screenWidth = 480,
        screenHeight = 854,
        availableApis = listOf(
            "geolocation", "vibrate", "notifications", "battery",
            "device-storage", "alarms", "contacts", "camera",
            "audio-capture", "bluetooth", "nfc", "tethering",
            "wifi", "settings"
        ),
        keyboardMode = KeyboardMode.TOUCH,
        manifestFormat = ManifestFormat.WEBAPP_V3,
        description = "Experimental KaiOS 4.x with expanded APIs"
    )

    /**
     * User-Agent for packages that browse the live web rather than run a fixed KaiOS app.
     *
     * The KaiOS profiles advertise Firefox 48 and 84, which is truthful for the platform
     * they emulate but not for the engine actually rendering. Modern sites feature-detect
     * against the claimed version, so a browser package announcing Firefox 48 invites the
     * degraded or unsupported path on exactly the sites a browser is used for.
     */
    const val BROWSING_USER_AGENT =
        "Mozilla/5.0 (Android 14; Mobile; rv:152.0) Gecko/152.0 Firefox/152.0"

    /** Desktop Firefox, for sites whose mobile build drops features. */
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64; rv:152.0) Gecko/20100101 Firefox/152.0"

    /** The same profile, but identifying as the engine that is really running. */
    fun forBrowsing(profile: CompatibilityProfile): CompatibilityProfile =
        profile.copy(userAgent = BROWSING_USER_AGENT)

    /**
     * Settles which User-Agent a package browses with.
     *
     * An explicit choice always wins over the automatic rule — whether it came from the
     * package's manifest or from the user in settings. Only [UserAgentMode.AUTO] falls back
     * to inferring one, and it leaves a fixed-viewport KaiOS package alone: those are
     * packaged apps that often check for KAIOS in the string, and switching it under them
     * breaks the very compatibility the profile exists to provide.
     *
     * @param literalUserAgent a verbatim string from the manifest, which overrides [mode].
     * @param isBrowsing true when the package has no fixed viewport, so it loads the live web.
     */
    fun resolveUserAgent(
        profile: CompatibilityProfile,
        mode: UserAgentMode,
        isBrowsing: Boolean,
        literalUserAgent: String? = null,
    ): String {
        literalUserAgent?.takeIf { it.isNotBlank() }?.let { return it }
        return when (mode) {
            UserAgentMode.KAIOS -> profile.userAgent
            UserAgentMode.MODERN -> BROWSING_USER_AGENT
            UserAgentMode.DESKTOP -> DESKTOP_USER_AGENT
            UserAgentMode.AUTO -> if (isBrowsing) BROWSING_USER_AGENT else profile.userAgent
        }
    }

    val all = listOf(GENERIC_WEB, KAIOS_2X, KAIOS_3X, KAIOS_4X)

    fun fromName(name: String): CompatibilityProfile =
        all.find { it.name.contains(name, ignoreCase = true) } ?: KAIOS_2X

    fun fromId(id: String): CompatibilityProfile? =
        all.find { it.id == id }

    fun fromManifestType(manifestType: String): CompatibilityProfile = when {
        manifestType == "webapp_v3" -> KAIOS_3X
        manifestType.startsWith("kaios_4") -> KAIOS_4X
        manifestType == "generic" -> GENERIC_WEB
        else -> KAIOS_2X
    }
}

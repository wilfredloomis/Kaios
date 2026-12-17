package com.kaios.runner.compatibility

/**
 * Which identity a package presents to the sites it loads.
 *
 * There is no single right answer, which is why this is a choice rather than a rule.
 * Announcing KaiOS gets the feature-phone build of a site — far less markup, script and
 * imagery, which on a small screen and a slow link is the difference between usable and
 * not. Announcing a current Firefox gets the full site, which some services now require
 * because they feature-detect on the claimed version and route old ones down a degraded
 * path or refuse sign-in outright.
 */
enum class UserAgentMode(val id: String, val label: String) {
    /** Fixed-viewport packages keep their KaiOS identity; browsing packages get a current one. */
    AUTO("auto", "Automatic"),

    /** Always the compatibility profile's KaiOS User-Agent — the lightweight web. */
    KAIOS("kaios", "KaiOS (lightweight sites)"),

    /** Always a current Firefox for Android. */
    MODERN("modern", "Modern mobile"),

    /** Desktop Firefox, for sites whose mobile build is missing features. */
    DESKTOP("desktop", "Desktop site");

    companion object {
        fun fromId(id: String?): UserAgentMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO

        /**
         * Reads a package's declared preference from its `kai_runtime` manifest block.
         * A value that is not one of the known modes is treated as a literal User-Agent,
         * so a package can pin an exact string when it needs one.
         */
        fun fromManifest(rawManifestJson: String): Pair<UserAgentMode, String?>? {
            val options = runCatching {
                org.json.JSONObject(rawManifestJson).optJSONObject("kai_runtime")
            }.getOrNull() ?: return null
            val declared = options.optString("user_agent").takeIf { it.isNotBlank() } ?: return null
            val known = entries.firstOrNull { it.id.equals(declared, ignoreCase = true) }
            return if (known != null) known to null else AUTO to declared
        }
    }
}

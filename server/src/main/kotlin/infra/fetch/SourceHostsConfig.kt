package ch.nokillswit.infra.fetch

import io.ktor.server.config.ApplicationConfig

/** Thrown at module start when a source-host token is malformed: the app refuses to boot. The message names the key, never a value. */
class SourceHostsConfigException(message: String) : IllegalStateException(message)

/**
 * One operator-supplied, read-only provider token (2.66.0). The value leaves this class through [reveal] only, which exactly one
 * caller uses — the request interceptor bound to the provider's own API origin (`SourceTokens.kt`) — and [toString] hides it, so a
 * log line, an exception message, a template or a debugger rendering of any object holding a token cannot print it. Deliberately
 * not a data class: no generated `toString`, `copy` or `component1`.
 */
class SourceToken private constructor(private val value: String) {
    internal fun reveal(): String = value

    override fun toString(): String = "SourceToken(redacted)"

    companion object {
        /** Null when [raw] is not a usable header value: printable ASCII without spaces, 1 to [MAX_LENGTH] characters. */
        internal fun parse(raw: String): SourceToken? = raw.takeIf {
            // Quotes are refused: a value pasted with its quotes (or as `github.com=<token>`) is a mistake worth a boot refusal.
            it.length in 1..MAX_LENGTH && it.all { c -> c in '!'..'~' && c != '"' && c != '\'' } &&
                !it.startsWith("github.com=", ignoreCase = true)
        }?.let(::SourceToken)

        const val MAX_LENGTH = 512
    }
}

/**
 * The validated `sourceHosts:` configuration (`application.yaml`, 2.66.0; the checks switch 2.67.0): an optional read-only token for
 * github.com (`SOURCE_GITHUB_TOKEN`) and one for gitlab.com (`SOURCE_GITLAB_TOKENS`, written `gitlab.com=<token>` so a later self-managed
 * host can join the list). Blank = no token = Toadie behaves exactly as before. Follows `auth/sso/SsoConfig.kt`: [fromConfig]
 * throws [SourceHostsConfigException] naming the KEY only, [bootWarnings] states the exposure, and [toString] shows nothing secret.
 */
class SourceHostsConfig internal constructor(
    val github: SourceToken?,
    val gitlab: SourceToken?,
    /**
     * The operator switch `sourceHosts.checksEnabled` (`SOURCE_CHECKS_ENABLED`, 2.67.0, default true). False = the server makes NO
     * last-commit lookup at all, whatever tokens are set (`SourceRemoteStates`): not for the Source locations checks, not at fetch time.
     */
    val checksEnabled: Boolean = true,
) {
    /** The token of [provider], or null (also for [SourceProvider.OTHER]: no token ever exists for another host). */
    fun tokenOf(provider: SourceProvider): SourceToken? = when (provider) {
        SourceProvider.GITHUB -> github
        SourceProvider.GITLAB -> gitlab
        SourceProvider.OTHER -> null
    }

    /** Boot-time WARN lines: what a configured token lets every signed-in user do. Empty when no token is configured. */
    fun bootWarnings(): List<String> = buildList {
        if (github != null) add(exposure("github.com", "SOURCE_GITHUB_TOKEN"))
        if (gitlab != null) add(exposure("gitlab.com", "SOURCE_GITLAB_TOKENS"))
    }

    private fun exposure(host: String, variable: String) =
        "A $host token is configured ($variable): every signed-in user can read, through Toadie, any file this token can read " +
            "(up to 1 MiB, plus its last-commit id and date) in every repository it can reach — create it read-only and limited to " +
            "the catalog repositories"

    /** Which tokens exist, never their values. */
    override fun toString(): String = "SourceHostsConfig(github=${github != null}, gitlab=${gitlab != null}, checksEnabled=$checksEnabled)"

    companion object {
        val NONE = SourceHostsConfig(null, null)

        private const val GITHUB_KEY = "sourceHosts.github.token (SOURCE_GITHUB_TOKEN)"
        private const val GITLAB_KEY = "sourceHosts.gitlab.tokens (SOURCE_GITLAB_TOKENS)"
        private const val GITLAB_HOST = "gitlab.com"
        private const val CHECKS_KEY = "sourceHosts.checksEnabled (SOURCE_CHECKS_ENABLED)"

        /** Reads `sourceHosts.*`. Every violation names the property, never its value (the token above all). */
        fun fromConfig(config: ApplicationConfig): SourceHostsConfig {
            fun read(key: String): String = config.propertyOrNull("sourceHosts.$key")?.getString().orEmpty().trim()
            val github = read("github.token").takeIf { it.isNotEmpty() }?.let {
                SourceToken.parse(it)
                    ?: throw SourceHostsConfigException("$GITHUB_KEY is malformed: a token is printable ASCII without spaces or quotes")
            }
            val gitlab = read("gitlab.tokens").takeIf { it.isNotEmpty() }?.let(::gitlabToken)
            val checksEnabled = checksEnabled(read("checksEnabled"))
            return if (github == null && gitlab == null && checksEnabled) NONE else SourceHostsConfig(github, gitlab, checksEnabled)
        }

        /**
         * `true`/`false` in any letter case (the `conformance.enabled` idiom); anything else refuses the boot, naming the key and never
         * the value. Blank is "not set" = true: compose passes an unset variable through as the empty string.
         */
        private fun checksEnabled(raw: String): Boolean {
            if (raw.isEmpty()) return true
            return raw.lowercase().toBooleanStrictOrNull() ?: throw SourceHostsConfigException("$CHECKS_KEY must be true or false")
        }

        /** `gitlab.com=<token>`: exactly one entry, the host spelled gitlab.com, the token (everything after the first `=`) valid. */
        private fun gitlabToken(raw: String): SourceToken {
            val entries = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val separator = entries.singleOrNull()?.indexOf('=') ?: -1
            val entry = entries.singleOrNull()
            if (entry == null || separator <= 0) {
                throw SourceHostsConfigException("$GITLAB_KEY must be one gitlab.com=<token> entry")
            }
            if (!entry.substring(0, separator).trim().equals(GITLAB_HOST, ignoreCase = true)) {
                throw SourceHostsConfigException("$GITLAB_KEY may only name gitlab.com")
            }
            return SourceToken.parse(entry.substring(separator + 1).trim())
                ?: throw SourceHostsConfigException("$GITLAB_KEY is malformed: a token is printable ASCII without spaces or quotes")
        }
    }
}

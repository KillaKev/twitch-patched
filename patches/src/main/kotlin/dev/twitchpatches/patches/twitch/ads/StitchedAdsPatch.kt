package dev.twitchpatches.patches.twitch.ads

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.stringOption
import dev.twitchpatches.patches.twitch.settings.settingsPatch
import dev.twitchpatches.patches.twitch.shared.TwitchTarget
import dev.twitchpatches.patches.twitch.shared.resolveIvsHttp
import dev.twitchpatches.patches.twitch.shared.applyIvsHttp
import dev.twitchpatches.patches.twitch.shared.IVS_NET
import dev.twitchpatches.patches.twitch.shared.uniqueHook

@Suppress("unused")
val blockStitchedAdsPatch = bytecodePatch(
    name = "Block stream ads",
    description = "Replaces detected preroll and midroll ads with direct Twitch playback.",
    default = true,
) {
    compatibleWith(TwitchTarget.compatibility)
    dependsOn(settingsPatch, reactNativeStreamAdsPatch)
    // Lurk fork: optional last-resort backup through an HTTP proxy such as a TTV LOL PRO proxy.
    val backupProxy by stringOption(
        key = "backupProxy",
        default = "",
        title = "Backup proxy",
        description = "Optional. An HTTP proxy, as user:password@host:port or host:port (a TTV LOL PRO proxy works). " +
            "Used only during an ad break when every other backup has the ad, and only for playlists. The request " +
            "is tunnelled over HTTPS, so the proxy sees only Twitch's host name. Leave blank to disable.",
    ) { it.isNullOrBlank() || proxyProblem(it.trim()) == null }
    execute {
        val proxy = backupProxy?.trim().orEmpty()
        if (proxy.isNotEmpty()) {
            proxyProblem(proxy)?.let { throw PatchException("Backup proxy: $it") }
            val stub = mutableClassDefBy(PROXY_FETCH).methods.filter {
                it.name == "configured" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;"
            }.uniqueHook("backup proxy stub")
            stub.addInstructions(0, """
                const-string v0, "$proxy"
                return-object v0
            """)
        }
        val http = resolveIvsHttp()
        val tokens = resolveNativeTokens()
        applyNativeTokens(tokens)
        applyIvsHttp(http, "$AD_RUNTIME->wrap(${IVS_NET}HttpClient;)${IVS_NET}HttpClient;")
        initializeAdFeature(2)
    }
}

private const val PROXY_FETCH = "Ldev/twitchpatches/extension/ads/ProxyFetch;"

internal fun proxyProblem(value: String): String? {
    if (value.any { it == '"' || it == '\\' || it.isWhitespace() || it.code < 0x20 }) return "contains a quote, backslash or space"
    val address = value.substringAfterLast('@')
    val host = address.substringBeforeLast(':', "")
    val port = address.substringAfterLast(':', "").toIntOrNull()
    if (host.isEmpty() || !host.matches(Regex("[A-Za-z0-9.-]+"))) return "expected user:password@host:port or host:port"
    if (port == null || port !in 1..65535) return "the port must be a number from 1 to 65535"
    if ('@' in value && !value.substringBeforeLast('@').contains(':')) return "credentials must be user:password"
    return null
}

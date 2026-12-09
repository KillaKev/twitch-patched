package dev.twitchpatches.patches.twitch.shared

import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.patch.ResourcePatchContext
import dev.twitchpatches.patches.twitch.shared.hermes.MetroExports
import dev.twitchpatches.patches.twitch.shared.hermes.twitchBundle

internal const val RN_ASSET = "assets/twitchpatches-runtime.js"

// Lurk fork: the Hermes bundle is only read, never rewritten, so Lurk's bundle fingerprint check still passes.
// Upstream's feed theme (a bundle rewrite) and DJ playback settings scripts are left out.
internal val reactNativeAssetsPatch = resourcePatch {
    execute {
        val exports = MetroExports(twitchBundle())
        val react = exports.reactModule()
        val core = exports.resolve("AppCore", setOf("identity", "initialRoute", "colorScheme"))
        get(RN_ASSET).writeText(assetSource("bootstrap.js").replace("__TWITCH_REACT_MODULE__", react.toString()))
        get(RN_ASSET).appendText("\n" + assetSource("theme.js")
            .replace("__TWITCH_APP_CORE_MODULE__", core.module.toString()))
    }
}

internal fun ResourcePatchContext.appendReactAdapter(export: String, properties: Set<String>, policy: Int?) {
    val target = MetroExports(twitchBundle()).resolve(export, properties)
    val source = if (policy == null) assetSource("auto-claim.js") else assetSource("hide-component.js")
    get(RN_ASSET).appendText("\n" + source.replace("__TWITCH_TARGET_MODULE__", target.module.toString())
        .replace("__TWITCH_TARGET_EXPORT__", export).replace("__TWITCH_POLICY_INDEX__", policy.toString())
        .replace("__TWITCH_TARGET_REGISTRATION__", "undefined"))
}

internal fun assetSource(name: String): String = requireNotNull(TwitchTarget::class.java
    .getResourceAsStream("/reactnative/$name")).bufferedReader().use { it.readText() }

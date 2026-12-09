package dev.twitchpatches.patches.twitch.shared

import app.morphe.patcher.patch.bytecodePatch

// Lurk fork: Lurk's "Fix notifications" edits the same Firebase Installations request, so this base leaves
// notification registration to Lurk.
internal val twitchExtensionPatch = bytecodePatch {
    extendWith("extensions/twitch.mpe")
}

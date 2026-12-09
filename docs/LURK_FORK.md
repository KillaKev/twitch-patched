# Lurk-compatible fork: maintenance

This fork tracks [ryykitty/twitch-patched](https://github.com/ryykitty/twitch-patched) and keeps it usable next to
[Lurk](https://github.com/jordanwoodson/lurk-morphe-patches). Versions are `<upstream version>-lurk.<n>`; every
release goes to both `main` and `dev`, and Morphe reads `patches-bundle.json` from either branch.

## What differs from upstream

Changes that make the fork apply together with Lurk:

- `shared/TwitchExtensionPatch.kt`: no dependency on notification registration (Lurk's *Fix notifications* owns it).
- `shared/ReactNativeBridgePatch.kt`, `shared/ReactNativeAssets.kt`: no Hermes bundle rewrite, no picture-in-picture
  playback restore, no feed theme. Lurk checks the bundle's hash and edits the same picture-in-picture method.
- `ui/UiFullscreenHooks.kt`: accepts Lurk's *Fill screen* inset filter between the inset query and its mask.
- `SharedIntegrationTest.kt`: expects the dependency removal above.

Ad blocking additions (`extensions/.../ads/`):

- `AnonymousTokens.java`: anonymous backups (Twitch serves the ad to every backup requested as the signed-in app).
- Sticky backup during a break, and a ready proxied backup tried first (`PlaylistSessions.java`).
- `ProxyFetch.java`, `ProxyConnection.java`, `ProxyWarm.java`: the *Backup proxy* option on Block stream ads
  (`StitchedAdsPatch.kt`), signed-in and anonymous backups through an HTTP CONNECT proxy, kept warm between breaks.
- `hls/Variant.java`: the lower fallback may switch codec (1440p HEVC is offered only to signed-in requests).

UI fix: `reactnative/ui-chat-overlays.js` marks hype trains hidden instead of removing them (the Pinata hype train
looped otherwise).

## Updating from upstream

The *Upstream sync* workflow checks upstream every day. A clean merge is built, tested and opened as a pull request
into `dev`; a conflicting one opens an issue. To do it by hand:

```bash
scripts/lurk/sync-upstream.sh      # status=current | merged | conflict
```

The script keeps the fork's `patches-bundle.json` and `patches-list.json`, takes upstream's `CHANGELOG.md`, and sets
`gradle.properties` to the next `-lurk.<n>`. On a conflict it aborts and lists the files in
`.git/upstream-conflicts.txt`; run `git merge upstream/dev`, keep the fork changes listed above, and commit.

Watch for upstream changes that bring the clashes back: new edits to the Hermes bundle, the picture-in-picture
"theatre left" method, notification registration, or the fullscreen inset query.

## Checking Lurk compatibility

GitHub cannot do this step: it needs the Twitch APK, which is not in the repository.

1. Build the bundle and patch the APK with Lurk first and this fork second, then the other order, using
   morphe-desktop with patches selected by name after each `-p`, and options (`-O key=value`) before the `-e` they
   apply to.
2. Every selected patch must apply in both orders, and the Hermes bundle in the output must match a Lurk-only build.
3. Install on a device and watch `adb logcat -s TwitchPatchesAds` through an ad break.

## Releasing

```bash
scripts/lurk/release.sh "One line describing the change"            # build, test, publish
scripts/lurk/release.sh "One line describing the change" --dry-run  # build and update the bundle only
```

It builds, runs the Kotlin, Java and JavaScript tests, prepends the entry to the `patches-bundle.json` description,
checks the file still parses, commits, pushes to `main` and `dev` of the fork remote (`FORK_REMOTE`, default `mine`)
and creates the GitHub release. raw.githubusercontent.com caches the bundle for about five minutes, so Morphe may
show the previous version until then.

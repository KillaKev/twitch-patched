package dev.twitchpatches.extension.ads;

import com.amazonaws.ivs.net.Request;
import dev.twitchpatches.extension.ads.hls.HlsPlaylist;
import dev.twitchpatches.extension.ads.hls.Variant;
import dev.twitchpatches.extension.ads.hls.MasterIdentity;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

final class BackupSource {
    final String playerType;
    final boolean anonymous;
    final boolean proxied;
    final String label;
    private volatile List<Variant> variants;
    private final ReentrantLock loading = new ReentrantLock();
    private long expires;
    private long retryAfter;
    private volatile TokenResult pending;
    private volatile boolean closed;
    /** Set once keepWarm has fetched a clean media playlist, so the tunnel to the media host exists too. */
    volatile boolean warmed;
    private long lastDiagnostic;

    BackupSource(String playerType) { this(playerType, false, false); }

    BackupSource(String playerType, boolean anonymous) { this(playerType, anonymous, false); }

    /** A proxied source fetches its master and media playlists through the configured proxy (ProxyFetch). */
    BackupSource(String playerType, boolean anonymous, boolean proxied) {
        this.playerType = playerType; this.anonymous = anonymous; this.proxied = proxied;
        this.label = proxied ? playerType + (anonymous ? "/proxy" : "/signed-in-proxy") : anonymous ? playerType + "/anonymous" : playerType;
    }

    private String fetchPlaylist(DirectFetch fetch, String url, Request parent, long deadline) throws InterruptedException {
        if (!proxied) return fetch.playlist(url, parent, deadline);
        if (parent.isCancelled()) { diagnose("request cancelled"); return null; }
        return ProxyFetch.playlist(url, parent.getHeaders().get("User-Agent"), deadline);
    }

    HlsPlaylist load(String channel, String originalMaster, Variant original, boolean lower,
            Request parent, DirectFetch fetch, long deadline) throws InterruptedException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || !loading.tryLock(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)) return null;
        try { return loadOwned(channel, originalMaster, original, lower, parent, fetch, deadline); }
        finally { loading.unlock(); }
    }

    private HlsPlaylist loadOwned(String channel, String originalMaster, Variant original, boolean lower,
            Request parent, DirectFetch fetch, long deadline) throws InterruptedException {
        if (closed || System.nanoTime() < retryAfter || System.nanoTime() >= deadline) return null;
        if (variants == null || System.nanoTime() >= expires) {
            TokenResult request = anonymous ? AnonymousTokens.request(channel, playerType)
                    : AdRuntime.requestToken(channel, playerType);
            pending = request;
            TokenResult.Token token;
            try { token = request.await(Math.max(1, Math.min(1200,
                    TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))),
                    () -> !closed && !parent.isCancelled() && AdSettings.enabled(2)); }
            finally { pending = null; }
            if (closed || token == null || parent.isCancelled()) { diagnose("token unavailable"); coolDown(); return null; }
            String url = MasterIdentity.replaceToken(originalMaster, token.signature, token.value);
            String text = fetchPlaylist(fetch, url, parent, deadline);
            if (text == null) { diagnose("master fetch failed"); coolDown(); return null; }
            HlsPlaylist parsed = HlsPlaylist.parse(text, url);
            if (!parsed.supported || parsed.variants.isEmpty()) { diagnose("unsupported master"); coolDown(); return null; }
            variants = parsed.variants;
            expires = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        }
        Variant rendition = Variant.match(variants, original, lower);
        if (rendition == null) { diagnose("compatible rendition unavailable; playing " + describe(original) + "; offered " + describe(variants)); return null; }
        String text = fetchPlaylist(fetch, rendition.uri, parent, deadline);
        if (text == null) {
            diagnose("media fetch failed");
            // A proxied fetch usually fails on its capped deadline; keep its master (the warm thread refreshes it).
            if (!proxied) { variants = null; coolDown(); }
            return null;
        }
        HlsPlaylist playlist = HlsPlaylist.parse(text, rendition.uri);
        if (!playlist.supported || playlist.ads || playlist.segments.isEmpty() ||
                playlist.segments.stream().anyMatch(segment -> segment.liveSequence == null)) {
            diagnose(!playlist.supported ? "unsupported media" : playlist.ads ? "backup contains ads" : "live sequence unavailable");
            coolDown(); return null;
        }
        return playlist;
    }

    /**
     * Lurk fork: refreshes a proxied backup outside ad breaks with a generous deadline, so the slow token, master and
     * tunnel setup are already done when an ad starts and only one media refresh is left inside the 2.2 s deadline.
     */
    void keepWarm(String channel, String originalMaster, Variant variant, Request parent, DirectFetch fetch)
            throws InterruptedException {
        if (closed || !loading.tryLock(1, TimeUnit.SECONDS)) return;
        try {
            if (variants != null && expires - System.nanoTime() < TimeUnit.SECONDS.toNanos(45)) variants = null;
            retryAfter = 0;
            boolean wasReady = variants != null;
            long start = System.nanoTime();
            HlsPlaylist playlist = loadOwned(channel, originalMaster, variant, true, parent, fetch,
                    start + TimeUnit.SECONDS.toNanos(8));
            retryAfter = 0;
            if (playlist != null) warmed = true;
            if (!wasReady && variants != null) android.util.Log.i("TwitchPatchesAds", "Alternate " + label + ": ready in "
                    + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms" + (playlist == null ? " (media pending)" : ""));
        } finally { loading.unlock(); }
    }

    /** True when the master playlist is cached and not close to expiring, so an ad break needs only a media fetch. */
    boolean ready() {
        return variants != null && expires - System.nanoTime() > TimeUnit.SECONDS.toNanos(45);
    }

    private static String describe(Variant variant) {
        return variant.height == 0 ? "audio/" + variant.codec
                : variant.width + "x" + variant.height + "@" + Math.round(variant.frameRate) + "/" + variant.codec;
    }

    private static String describe(List<Variant> list) {
        StringBuilder text = new StringBuilder();
        for (Variant variant : list) text.append(text.length() == 0 ? "" : ",").append(describe(variant));
        return text.toString();
    }

    private void coolDown() { retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(3); }

    private void diagnose(String category) {
        if (System.nanoTime() - lastDiagnostic < TimeUnit.SECONDS.toNanos(5)) return;
        android.util.Log.i("TwitchPatchesAds", "Alternate " + label + ": " + category);
        lastDiagnostic = System.nanoTime();
    }

    Variant lowerRendition(Variant original) {
        List<Variant> cached = variants;
        return cached == null || closed ? null : Variant.match(cached, original, true);
    }

    /** The backups tried for an ad break, in order. */
    static BackupSource[] defaults() {
        // Lurk fork: anonymous popout and autoplay come right after the app's mobile_feed backup, because Twitch
        // often puts a pre-roll in every backup requested with the app's identity.
        BackupSource[] sources = {new BackupSource("mobile_feed"), new BackupSource("popout", true),
                new BackupSource("autoplay", true), new BackupSource("popout"), new BackupSource("autoplay")};
        if (!ProxyFetch.available()) return sources;
        // Lurk fork: last resorts through the configured proxy. The signed-in request comes first: only it is offered
        // 1440p (HEVC), and the proxy's location decides whether it carries an ad. The anonymous one caps at 1080p.
        BackupSource[] withProxy = java.util.Arrays.copyOf(sources, sources.length + 2);
        withProxy[sources.length] = new BackupSource("popout", false, true);
        withProxy[sources.length + 1] = new BackupSource("popout", true, true);
        return withProxy;
    }

    /** Sources whose cached master has a lower rendition, best (height, then frame rate) first. */
    static List<BackupSource> lowerFirst(BackupSource[] sources, Variant original) {
        List<BackupSource> lower = new java.util.ArrayList<>();
        for (BackupSource source : sources) if (source.lowerRendition(original) != null) lower.add(source);
        lower.sort((left, right) -> {
            Variant a = left.lowerRendition(original), b = right.lowerRendition(original);
            if (a == null || b == null) return 0;
            int height = Integer.compare(b.height, a.height);
            return height != 0 ? height : Double.compare(b.frameRate, a.frameRate);
        });
        return lower;
    }

    void close() {
        closed = true;
        TokenResult request = pending;
        if (request != null) request.cancel();
    }
}

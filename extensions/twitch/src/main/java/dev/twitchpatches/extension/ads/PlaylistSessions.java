package dev.twitchpatches.extension.ads;

import android.util.Log;
import com.amazonaws.ivs.net.HttpClient;
import com.amazonaws.ivs.net.Request;
import dev.twitchpatches.extension.ads.hls.HlsPlaylist;
import dev.twitchpatches.extension.ads.hls.LiveWindow;
import dev.twitchpatches.extension.ads.hls.Variant;
import dev.twitchpatches.extension.ads.hls.MasterIdentity;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class PlaylistSessions implements AutoCloseable {
    private final DirectFetch fetch;
    private final Map<String, Session> sessions = new LinkedHashMap<>();
    private boolean closed;
    private long lastUnsupportedLog;
    private boolean unmatchedMediaObserved;
    private long policyRevision = AdRuntime.policyRevision();

    PlaylistSessions(HttpClient original) { fetch = new DirectFetch(original); }

    String transform(Request request, String url, String text, boolean enabled) {
        HlsPlaylist playlist = HlsPlaylist.parse(text, url);
        if (!playlist.supported) {
            unsupported("Unsupported HLS; route=" + MasterIdentity.route(url));
            return text;
        }
        Session session;
        Variant variant;
        synchronized (this) {
            if (closed) return text;
            long revision = AdRuntime.policyRevision();
            if (policyRevision != revision) {
                for (Session candidate : sessions.values()) candidate.suspend();
                policyRevision = revision;
            }
            if (!playlist.variants.isEmpty()) {
                String channel = MasterIdentity.channel(url);
                if (channel == null) {
                    unsupported("Unrecognized live master route; original retained");
                    return text;
                }
                sessions.entrySet().removeIf(entry -> {
                    if (System.nanoTime() - entry.getValue().lastAccess > TimeUnit.MINUTES.toNanos(2)) {
                        entry.getValue().close(); return true;
                    }
                    return false;
                });
                Session previous = sessions.remove(url);
                if (previous != null) previous.close();
                Session created = new Session(channel, url, playlist);
                AdRuntime.masters.register(url, playlist);
                sessions.put(url, created);
                while (sessions.size() > 3) {
                    String oldest = sessions.keySet().iterator().next();
                    sessions.remove(oldest).close();
                }
                Log.i("TwitchPatchesAds", "IVS master playlist observed; route=" + MasterIdentity.route(url));
                Request warmRequest = new Request(url, "GET");
                String agent = request.getHeaders().get("User-Agent");
                if (agent != null) warmRequest.setHeader("User-Agent", agent);
                if (enabled) created.startWarmup(warmRequest);
                return text;
            }
            if (!enabled) {
                for (Session candidate : sessions.values()) candidate.suspend();
                return text;
            }
            session = null; variant = null;
            MasterCatalog.Entry manifest = AdRuntime.masters.find(url);
            for (Session candidate : sessions.values()) {
                Variant match = candidate.variants.get(url);
                if (match != null) { session = candidate; variant = match; break; }
            }
            if (session == null) {
                if (manifest != null) {
                    session = sessions.get(manifest.url);
                    if (session == null) {
                        session = new Session(manifest.channel, manifest.url, manifest.playlist);
                        sessions.put(manifest.url, session);
                        while (sessions.size() > 3) sessions.remove(sessions.keySet().iterator().next()).close();
                        Log.i("TwitchPatchesAds", "IVS media session adopted from master handoff");
                    }
                    variant = session.variants.get(url);
                }
            }
        }
        if (session == null || variant == null || playlist.segments.isEmpty()) {
            if (session == null || variant == null) {
                if (playlist.ads || !unmatchedMediaObserved) {
                    unsupported("Media association missing; ads=" + playlist.ads + "; "
                            + AdRuntime.masters.associationEvidence(request.getUrl(), url));
                    unmatchedMediaObserved = true;
                }
            } else if (playlist.ads) unsupported("Ad media has no playable segments; original retained");
            return text;
        }
        session.lastAccess = System.nanoTime();
        return session.media(request, text, playlist, variant, enabled);
    }

    @Override public synchronized void close() {
        closed = true;
        reset(); fetch.close();
    }

    private synchronized void unsupported(String category) {
        if (System.nanoTime() - lastUnsupportedLog < TimeUnit.SECONDS.toNanos(5)) return;
        lastUnsupportedLog = System.nanoTime();
        Log.i("TwitchPatchesAds", category);
    }

    synchronized void reset() {
        for (Session session : sessions.values()) session.close();
        sessions.clear();
    }

    private final class Session implements ProxyWarm.Owner {
        final String channel;
        final String master;
        final Map<String, Variant> variants = new LinkedHashMap<>();
        final Map<String, LiveWindow> lanes = new LinkedHashMap<>();
        BackupSource[] backups = BackupSource.defaults();
        volatile long lastAccess = System.nanoTime();
        volatile boolean stopped;
        BackupWarmup warmup;
        int nextBackup;
        long lastLog;
        // Lurk fork: the backup (and resolution mode) that last replaced an ad in this break. Tried first on the
        // next refresh, so retries of sources that carry the ad can't use up the deadline before it.
        BackupSource sticky;
        boolean stickyLower;
        ProxyWarm proxyWarm;

        Session(String channel, String master, HlsPlaylist playlist) {
            this.channel = channel; this.master = master;
            for (Variant variant : playlist.variants) variants.put(variant.uri, variant);
        }

        void startWarmup(Request request) {
            Variant best = null;
            for (Variant candidate : variants.values())
                if (best == null || candidate.height > best.height) best = candidate;
            warmup = new BackupWarmup(backups, fetch, channel, master, request, best);
            if (proxyWarm == null) proxyWarm = ProxyWarm.start(this, channel, master, request, fetch, best);
        }

        @Override public BackupSource[] backups() { return backups; }
        @Override public boolean stopped() { return stopped; }
        @Override public long lastAccess() { return lastAccess; }

        synchronized String media(Request request, String original, HlsPlaylist primary, Variant variant, boolean enabled) {
            if (stopped || request.isCancelled()) return original;
            if (warmup == null && enabled) {
                Request warmRequest = new Request(master, "GET");
                String agent = request.getHeaders().get("User-Agent");
                if (agent != null) warmRequest.setHeader("User-Agent", agent);
                startWarmup(warmRequest);
            }
            boolean knownLive = primary.segments.stream().allMatch(segment -> segment.liveSequence != null);
            boolean needsReplacement = primary.ads || !knownLive;
            LiveWindow window = lanes.get(variant.uri);
            if (window == null) { window = new LiveWindow(); lanes.put(variant.uri, window); }
            if (warmup != null) warmup.watch(variant);
            if (proxyWarm != null) proxyWarm.watch(variant, needsReplacement);
            window.absorb(primary, "main");
            window.advance(true);
            boolean backupUsed = false;
            if (enabled && needsReplacement) {
                BackupWarmup.Snapshot warm = warmup == null ? null : warmup.snapshot(variant);
                if (warm != null) backupUsed = window.acceptCleanBackup(warm.playlist, warm.source);
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2200);
                try {
                    if (!backupUsed && sticky != null) {
                        HlsPlaylist backup = sticky.load(channel, master, variant, stickyLower, request, fetch, deadline);
                        if (backup != null && !stopped && !request.isCancelled() &&
                                window.acceptCleanBackup(backup, sticky.label)) backupUsed = true;
                        else sticky = null;
                    }
                    // Lurk fork: a proxied backup that is already loaded goes first; it needs one quick refresh, while
                    // the direct ones usually carry the same ad and would use up the deadline before it is reached.
                    for (BackupSource source : backups) {
                        if (backupUsed || !source.proxied || source == sticky || !source.ready() ||
                                System.nanoTime() >= deadline) continue;
                        // Capped: a warm proxy answers in ~0.3 s; a cold tunnel (new channel or rendition) must not
                        // hold the player's request until it gives up.
                        long proxyDeadline = Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(900));
                        HlsPlaylist backup = source.load(channel, master, variant, false, request, fetch, proxyDeadline);
                        if (backup != null && !stopped && !request.isCancelled() && window.acceptCleanBackup(backup, source.label)) {
                            backupUsed = true; sticky = source; stickyLower = false;
                        }
                    }
                    for (int attempt = 0; !backupUsed && attempt < backups.length && System.nanoTime() < deadline; attempt++) {
                        int index = (nextBackup + attempt) % backups.length;
                        HlsPlaylist backup = backups[index].load(channel, master, variant, false, request, fetch, deadline);
                        if (backup == null || stopped || request.isCancelled()) continue;
                        if (window.acceptCleanBackup(backup, backups[index].label)) {
                            backupUsed = true; nextBackup = index; sticky = backups[index]; stickyLower = false; break;
                        }
                    }
                    if (!backupUsed) {
                        for (BackupSource source : BackupSource.lowerFirst(backups, variant)) {
                            if (System.nanoTime() >= deadline) break;
                            HlsPlaylist backup = source.load(channel, master, variant, true, request, fetch, deadline);
                            if (backup == null || stopped || request.isCancelled()) continue;
                            if (window.acceptCleanBackup(backup, source.label)) {
                                backupUsed = true; sticky = source; stickyLower = true; break;
                            }
                        }
                    }
                    if (!backupUsed && !stopped && !request.isCancelled() && warmup != null) {
                        BackupWarmup.Snapshot completed = warmup.snapshot(variant);
                        if (completed != null) backupUsed = window.acceptCleanBackup(completed.playlist, completed.source);
                    }
                    if (!backupUsed) nextBackup = (nextBackup + 1) % backups.length;
                } catch (InterruptedException exception) { Thread.currentThread().interrupt(); return original; }
            }
            if (!needsReplacement) sticky = null;
            String result = window.finish(primary, backupUsed);
            if (result == null) lanes.remove(variant.uri);
            if (System.nanoTime() - lastLog > TimeUnit.SECONDS.toNanos(15)) {
                Log.i("TwitchPatchesAds", needsReplacement ? (backupUsed ? "Ad replacement playlist accepted; primaryAds=" + primary.ads
                        + (sticky != null ? "; source=" + sticky.label + (stickyLower ? " (lower)" : "") : "") :
                        "Ad detected; blocking incomplete, original media retained; cancelled=" + request.isCancelled()) : "IVS live media playlist observed");
                lastLog = System.nanoTime();
            }
            return result == null ? original : result;
        }

        synchronized void suspend() {
            if (warmup == null && lanes.isEmpty()) return;
            if (warmup != null) { warmup.close(); warmup = null; }
            if (proxyWarm != null) { proxyWarm.close(); proxyWarm = null; }
            lanes.clear();
            for (BackupSource backup : backups) backup.close();
            backups = BackupSource.defaults();
            sticky = null;
        }

        synchronized void close() {
            stopped = true;
            if (warmup != null) warmup.close();
            if (proxyWarm != null) { proxyWarm.close(); proxyWarm = null; }
            for (BackupSource backup : backups) backup.close();
        }
    }

}

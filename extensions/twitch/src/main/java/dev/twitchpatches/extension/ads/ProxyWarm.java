package dev.twitchpatches.extension.ads;

import com.amazonaws.ivs.net.Request;
import dev.twitchpatches.extension.ads.hls.Variant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Lurk fork: keeps a session's proxied backups loaded (see BackupSource.keepWarm). Runs from the start of playback,
 * because pre-rolls arrive before any refresh otherwise. Outside breaks it refreshes every 20 s to keep the tunnel
 * alive; during a break only until the proxied backup is ready, after which the break's own refreshes use it.
 */
final class ProxyWarm implements AutoCloseable {
    interface Owner {
        BackupSource[] backups();
        boolean stopped();
        long lastAccess();
    }

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "TwitchPatchProxyWarm"); thread.setDaemon(true); return thread;
    });
    private volatile Variant watching;
    private volatile long lastAd;
    private volatile long lastWarm;

    private ProxyWarm(Owner owner, String channel, String master, Request request, DirectFetch fetch) {
        worker.scheduleWithFixedDelay(() -> {
            Variant variant = watching;
            BackupSource[] current = owner.backups();
            if (owner.stopped() || variant == null || !AdSettings.enabled(2) ||
                    System.nanoTime() - owner.lastAccess() > TimeUnit.SECONDS.toNanos(30)) return;
            boolean inBreak = System.nanoTime() - lastAd < TimeUnit.SECONDS.toNanos(10);
            boolean due = System.nanoTime() - lastWarm > TimeUnit.SECONDS.toNanos(20);
            try {
                for (BackupSource source : current) {
                    if (!source.proxied || (source.ready() && (inBreak || !due))) continue;
                    source.keepWarm(channel, master, variant, request, fetch);
                    lastWarm = System.nanoTime();
                }
            } catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
        }, 0, 2, TimeUnit.SECONDS);
    }

    /** Null when no proxy is configured. */
    static ProxyWarm start(Owner owner, String channel, String master, Request request, DirectFetch fetch) {
        return ProxyFetch.available() ? new ProxyWarm(owner, channel, master, request, fetch) : null;
    }

    /** Records the rendition being played and whether its playlist carries an ad. */
    void watch(Variant variant, boolean ad) {
        watching = variant;
        if (ad) lastAd = System.nanoTime();
    }

    @Override public void close() { worker.shutdownNow(); }
}

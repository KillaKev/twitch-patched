package dev.twitchpatches.extension.ads;

import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * Lurk fork: playback tokens requested the way a signed-out web visitor does. Twitch often puts a pre-roll in
 * every backup requested with the app's own identity, while anonymous tokens for the same channel come back
 * clean. Only Twitch's own GraphQL endpoint is contacted, with the channel name and a per-process device ID.
 */
final class AnonymousTokens {
    private static final String CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko";
    private static final String DEVICE_ID = UUID.randomUUID().toString().replace("-", "");
    private static final String QUERY = "query($login:String!,$pt:String!,$pf:String!){streamPlaybackAccessToken("
            + "channelName:$login,params:{platform:$pf,playerBackend:\"mediaplayer\",playerType:$pt}){value signature}}";
    private static final ExecutorService worker = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "TwitchPatchesAnonToken");
        thread.setDaemon(true);
        return thread;
    });

    private AnonymousTokens() { }

    static TokenResult request(String channel, String playerType) {
        TokenResult result = new TokenResult(accepted -> Log.i("TwitchPatchesAds",
                accepted ? "Anonymous alternate token accepted" : "Anonymous alternate token unavailable"));
        if (channel == null || channel.isEmpty() || !AdSettings.enabled(2)) { result.fail(); return result; }
        worker.execute(() -> {
            HttpURLConnection connection = null;
            try {
                JSONObject body = new JSONObject().put("query", QUERY).put("variables", new JSONObject()
                        .put("login", channel).put("pt", playerType).put("pf", AdRuntime.platform(playerType)));
                connection = (HttpURLConnection) new URL("https://gql.twitch.tv/gql").openConnection();
                connection.setConnectTimeout(1500);
                connection.setReadTimeout(1500);
                connection.setDoOutput(true);
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Client-ID", CLIENT_ID);
                connection.setRequestProperty("X-Device-Id", DEVICE_ID);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (connection.getResponseCode() != 200) { result.fail(); return; }
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                try (InputStream input = connection.getInputStream()) {
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (data.size() + count > 65536) { result.fail(); return; }
                        data.write(buffer, 0, count);
                    }
                }
                JSONObject token = new JSONObject(data.toString("UTF-8")).optJSONObject("data");
                token = token == null ? null : token.optJSONObject("streamPlaybackAccessToken");
                if (token == null) { result.fail(); return; }
                result.receive(token.optString("signature", null), token.optString("value", null));
            } catch (Exception error) {
                result.fail();
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
        return result;
    }
}

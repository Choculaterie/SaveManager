package com.choculaterie.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

public final class UpdateChecker {
    private static final String PROJECT = "fK3WGrPb";
    public static final String PAGE = "https://modrinth.com/mod/" + PROJECT + "/versions";

    private static volatile String latest;
    private static volatile boolean started;

    private UpdateChecker() {
    }

    public static String available() {
        return ConfigManager.isUpdateAlertsEnabled() ? latest : null;
    }

    public static void start() {
        if (started)
            return;
        started = true;
        String mine = version("savemanager");
        String game = version("minecraft");
        if (mine.isEmpty() || game.isEmpty())
            return;
        String filter = URLEncoder.encode("[\"" + game + "\"]", StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://api.modrinth.com/v2/project/" + PROJECT + "/version?game_versions=" + filter
                        + "&loaders=" + URLEncoder.encode("[\"fabric\"]", StandardCharsets.UTF_8)))
                .header("User-Agent", "Choculaterie/SaveManager/" + mine + " (choculaterie.com)")
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
        HttpClient.newHttpClient().sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenAccept(res -> {
                    if (res.statusCode() != 200)
                        return;
                    JsonArray versions = JsonParser.parseString(res.body()).getAsJsonArray();
                    String best = null;
                    for (JsonElement el : versions) {
                        String v = el.getAsJsonObject().get("version_number").getAsString();
                        if (best == null || compare(v, best) > 0)
                            best = v;
                    }
                    if (best != null && compare(best, mine) > 0)
                        latest = best;
                })
                .exceptionally(e -> null);
    }

    private static String version(String modId) {
        return FabricLoader.getInstance().getModContainer(modId)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("");
    }

    static int compare(String a, String b) {
        String[] x = a.split("[^0-9]+");
        String[] y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length && !x[i].isEmpty() ? Long.parseLong(x[i]) : 0;
            long q = i < y.length && !y[i].isEmpty() ? Long.parseLong(y[i]) : 0;
            if (p != q)
                return Long.compare(p, q);
        }
        return 0;
    }
}

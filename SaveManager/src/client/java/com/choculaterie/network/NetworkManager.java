package com.choculaterie.network;

import com.choculaterie.SaveManagerMod;
import com.choculaterie.sync.PackBuilder;
import com.choculaterie.sync.WorldManifest;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public class NetworkManager {
    private static final String BASE_URL = "https://api.choculaterie.com";
    private static final String API_BASE_PATH = "/api/SaveManagerAPI";
    private static final String SYNC_BASE_PATH = "/api/SaveSync";

    private static final String UPLOAD_BASE_URL = "https://upload.choculaterie.com";
    private static final String API_KEY_HEADER = "X-Save-Key";
    private static final String R2_HEADER = "X-SaveManager-R2";

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final HttpClient httpClient;
    private String apiKey;

    public NetworkManager() {
        this.httpClient = HTTP_CLIENT;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getApiKey() {
        return apiKey;
    }

    public CompletableFuture<JsonObject> initiateOAuthFlow(String clientName) {
        String body = "\"" + (clientName != null ? clientName : "SaveManager Mod") + "\"";
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + API_BASE_PATH + "/flow/initiate"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(this::handleJsonResponse);
    }

    public CompletableFuture<JsonObject> getOAuthFlowStatus(String flowId) {
        return getOAuthFlowStatus(flowId, null);
    }

    public CompletableFuture<JsonObject> getOAuthFlowStatus(String flowId, String pollToken) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + API_BASE_PATH + "/flow/status/" + flowId))
                .GET();
        if (pollToken != null && !pollToken.isEmpty())
            builder.header("X-Flow-Token", pollToken);
        return httpClient.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString())
                .thenApply(this::handleJsonResponse);
    }

    public String getOAuthAuthorizeUrl(String flowId) {
        return "https://choculaterie.com/save-manager/authorize/" + flowId;
    }

    public CompletableFuture<JsonObject> cancelOAuthFlow(String flowId) {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + API_BASE_PATH + "/flow/cancel/" + flowId))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(this::handleJsonResponse);
    }

    public CompletableFuture<JsonObject> getQuotaInfo() {
        validateApiKey();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + API_BASE_PATH + "/quota-info"))
                .header(API_KEY_HEADER, apiKey)
                .header(R2_HEADER, "1")
                .GET()
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(this::handleJsonResponse);
    }

    public CompletableFuture<JsonArray> syncVersions(String worldName) {
        validateApiKey();
        String encodedWorld = URLEncoder.encode(worldName, StandardCharsets.UTF_8).replace("+", "%20");
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + SYNC_BASE_PATH + "/" + encodedWorld + "/versions"))
                .header(API_KEY_HEADER, apiKey)
                .header(R2_HEADER, "1")
                .GET()
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() >= 400)
                        throw new ApiException(response.statusCode(), response.body());
                    return JsonParser.parseString(response.body()).getAsJsonArray();
                });
    }

    public CompletableFuture<JsonObject> listWorldSaves() {
        validateApiKey();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + API_BASE_PATH + "/list"))
                .header(API_KEY_HEADER, apiKey)
                .header(R2_HEADER, "1")
                .GET()
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(this::handleJsonResponse);
    }


    public CompletableFuture<JsonObject> syncBegin(String worldName, String parentVersionId,
            List<WorldManifest.Entry> entries) {
        validateApiKey();

        JsonArray files = new JsonArray();
        for (WorldManifest.Entry e : entries) {
            JsonObject f = new JsonObject();
            f.addProperty("path", e.path);
            f.addProperty("sha256", e.sha256);
            f.addProperty("size", e.size);
            f.addProperty("crc32", e.crc32);
            files.add(f);
        }
        JsonObject body = new JsonObject();
        if (parentVersionId != null)
            body.addProperty("parentVersionId", parentVersionId);
        body.addProperty("clientId", com.choculaterie.sync.SyncState.clientId());
        body.add("files", files);

        String encodedWorld = URLEncoder.encode(worldName, StandardCharsets.UTF_8).replace("+", "%20");
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + SYNC_BASE_PATH + "/" + encodedWorld + "/begin"))
                .header(API_KEY_HEADER, apiKey)
                .header(R2_HEADER, "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(this::handleJsonResponse);
    }

    public JsonObject syncUpload(String sessionId, List<WorldManifest.Entry> missing,
            BiConsumer<Long, Long> progressCallback) throws IOException {
        return syncUpload(sessionId, missing, progressCallback, () -> false);
    }

    public JsonObject syncUpload(String sessionId, List<WorldManifest.Entry> missing,
            BiConsumer<Long, Long> progressCallback, BooleanSupplier cancelled) throws IOException {
        validateApiKey();

        URL url = URI.create(UPLOAD_BASE_URL + SYNC_BASE_PATH + "/upload/" + sessionId).toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        conn.setRequestProperty(API_KEY_HEADER, apiKey);
        conn.setRequestProperty(R2_HEADER, "1");
        conn.setRequestProperty("Content-Type", "application/octet-stream");
        conn.setRequestProperty("User-Agent", "SaveManager/1.0");
        conn.setConnectTimeout(30_000);
        conn.setReadTimeout(600_000);
        conn.setChunkedStreamingMode(1024 * 1024);

        try (OutputStream raw = conn.getOutputStream();
                BufferedOutputStream out = new BufferedOutputStream(raw, 256 * 1024)) {
            PackBuilder.writePack(out, missing, (done, total) -> {
                if (cancelled.getAsBoolean())
                    throw new java.util.concurrent.CancellationException("Cancelled");
                if (progressCallback != null)
                    progressCallback.accept(done, total);
            });
        }

        int status = conn.getResponseCode();
        InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String responseBody = stream == null ? "" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        if (status >= 400)
            throw new IOException("Upload failed: " + status + " - " + responseBody);
        return JsonParser.parseString(responseBody.isEmpty() ? "{}" : responseBody).getAsJsonObject();
    }

    public CompletableFuture<JsonObject> syncCommit(String sessionId) {
        validateApiKey();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + SYNC_BASE_PATH + "/" + sessionId + "/commit"))
                .header(API_KEY_HEADER, apiKey)
                .header(R2_HEADER, "1")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(this::handleJsonResponse);
    }

    public CompletableFuture<JsonObject> uploadWorldSave(String worldName, Path zipFilePath,
            BiConsumer<Long, Long> progressCallback) throws IOException {
        validateApiKey();

        String safeWorldName = (worldName == null || worldName.isBlank()) ? "world" : worldName;
        String fileName = safeWorldName + ".zip";
        String boundary = "----savemanager-" + UUID.randomUUID();
        final String CRLF = "\r\n";

        long fileSize = Files.size(zipFilePath);
        String uploadBase = "https://upload.choculaterie.com";

        SaveManagerMod.LOGGER.info("Upload: preparing multipart upload for world='{}', file='{}', size={}B",
                safeWorldName, zipFilePath.getFileName(), fileSize);

        String partWorldName = "--" + boundary + CRLF +
                "Content-Disposition: form-data; name=\"WorldName\"" + CRLF + CRLF +
                safeWorldName + CRLF;

        String partFileHeader = "--" + boundary + CRLF +
                "Content-Disposition: form-data; name=\"SaveFile\"; filename=\"" + fileName + "\"" + CRLF +
                "Content-Type: application/zip" + CRLF + CRLF;

        byte[] preamble = (partWorldName + partFileHeader).getBytes(StandardCharsets.UTF_8);
        byte[] closing = (CRLF + "--" + boundary + "--" + CRLF).getBytes(StandardCharsets.UTF_8);
        long contentLength = preamble.length + fileSize + closing.length;

        return CompletableFuture.supplyAsync(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(uploadBase + API_BASE_PATH + "/upload");
                SaveManagerMod.LOGGER.info("Upload: connecting to {} (world='{}', contentLength={})",
                        url, safeWorldName, contentLength);
                conn = (HttpURLConnection) url.openConnection();

                conn.setDoOutput(true);
                conn.setDoInput(true);
                conn.setRequestMethod("POST");
                conn.setRequestProperty(API_KEY_HEADER, apiKey);
                conn.setRequestProperty(R2_HEADER, "1");
                conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("Connection", "keep-alive");
                conn.setRequestProperty("User-Agent", "SaveManager/1.0");
                conn.setConnectTimeout(30_000);
                conn.setReadTimeout(600_000);
                conn.setFixedLengthStreamingMode(contentLength);

                SaveManagerMod.LOGGER.info("Upload: sending multipart body (preamble={}B, file={}B, closing={}B)",
                        preamble.length, fileSize, closing.length);

                try (OutputStream rawOut = conn.getOutputStream();
                        BufferedOutputStream out = new BufferedOutputStream(rawOut, 128 * 1024);
                        InputStream in = Files.newInputStream(zipFilePath)) {

                    out.write(preamble);

                    byte[] buf = new byte[128 * 1024];
                    long sentFileBytes = 0L;
                    if (progressCallback != null)
                        progressCallback.accept(0L, fileSize);

                    int r;
                    while ((r = in.read(buf)) != -1) {
                        out.write(buf, 0, r);
                        sentFileBytes += r;
                        if (progressCallback != null)
                            progressCallback.accept(sentFileBytes, fileSize);
                        if (sentFileBytes % (1024 * 1024) == 0)
                            out.flush();
                    }

                    out.write(closing);
                    out.flush();

                    if (progressCallback != null)
                        progressCallback.accept(fileSize, fileSize);

                    SaveManagerMod.LOGGER.info("Upload: finished writing body ({} bytes sent), waiting for server response...", contentLength);
                }

                int status = conn.getResponseCode();
                SaveManagerMod.LOGGER.info("Upload: server responded with HTTP {}", status);
                InputStream respStream = (status >= 400) ? conn.getErrorStream() : conn.getInputStream();
                String body = "";
                if (respStream != null) {
                    try (respStream) {
                        body = new String(respStream.readAllBytes(), StandardCharsets.UTF_8);
                    }
                }

                if (status >= 400) {
                    SaveManagerMod.LOGGER.warn("Upload: server error HTTP {} - body: {}", status, body);
                    String errorMsg;
                    if (status == 413) {
                        errorMsg = "File too large: Server's reverse proxy is blocking uploads.";
                    } else if (status == 401 || status == 403) {
                        errorMsg = "Authentication failed: Please check your API key.";
                    } else if (status == 429) {
                        errorMsg = "Rate limit exceeded. Please try again later.";
                    } else {
                        String cleanBody = body.replaceAll("<[^>]+>", "").trim();
                        if (cleanBody.length() > 200)
                            cleanBody = cleanBody.substring(0, 200) + "...";
                        errorMsg = "HTTP " + status + (cleanBody.isEmpty() ? "" : ": " + cleanBody);
                    }
                    throw new RuntimeException(errorMsg);
                }

                if (body.isBlank()) {
                    JsonObject result = new JsonObject();
                    result.addProperty("status", "success");
                    return result;
                }

                try {
                    return JsonParser.parseString(body).getAsJsonObject();
                } catch (Exception parseEx) {
                    JsonObject obj = new JsonObject();
                    obj.addProperty("raw", body);
                    obj.addProperty("status", "success");
                    return obj;
                }
            } catch (IOException ioEx) {
                String errorDetails = "IO Error: " + ioEx.getMessage();
                SaveManagerMod.LOGGER.warn("Upload: IOException during upload", ioEx);
                if (conn != null) {
                    try {
                        int status = conn.getResponseCode();
                        InputStream errStream = conn.getErrorStream();
                        if (errStream != null) {
                            String errBody = new String(errStream.readAllBytes(), StandardCharsets.UTF_8);
                            SaveManagerMod.LOGGER.warn("Upload: error stream body after IOException - HTTP {}: {}", status, errBody);
                            errorDetails = "HTTP " + status + ": " + errBody;
                        }
                    } catch (Exception ignored) {
                    }
                }
                throw new RuntimeException("Upload failed: " + errorDetails, ioEx);
            } catch (Exception e) {
                SaveManagerMod.LOGGER.warn("Upload: unexpected exception - {}", e.getMessage(), e);
                throw new RuntimeException("Upload failed: " + e.getMessage(), e);
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    public CompletableFuture<java.util.List<String>> listWorldSaveNames() {
        validateApiKey();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + API_BASE_PATH + "/names"))
                .header(API_KEY_HEADER, apiKey)
                .header(R2_HEADER, "1")
                .GET()
                .build();

        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() >= 400) {
                        throw new RuntimeException(
                                "Request failed: " + response.statusCode() + " - " + response.body());
                    }
                    String body = response.body();
                    java.util.Optional<String> ct = response.headers().firstValue("Content-Type");
                    if (ct.map(s -> s.contains("text/html")).orElse(false) || body.startsWith("<!DOCTYPE")) {
                        throw new RuntimeException("Unexpected HTML response from server.");
                    }
                    com.google.gson.JsonArray arr = com.google.gson.JsonParser.parseString(body).getAsJsonArray();
                    java.util.List<String> out = new java.util.ArrayList<>();
                    for (com.google.gson.JsonElement e : arr) {
                        if (e != null && e.isJsonPrimitive())
                            out.add(e.getAsString());
                    }
                    return out;
                });
    }

    public CompletableFuture<Path> downloadWorldSave(String saveId, Path destinationDirectory,
            BiConsumer<Long, Long> progressCallback, BooleanSupplier cancelled) {
        String fallback = BASE_URL + API_BASE_PATH + "/download/" + saveId;
        return fetchJson(BASE_URL + API_BASE_PATH + "/download/" + saveId + "/link")
                .thenCompose(link -> {
                    if (link == null || !link.has("url"))
                        return downloadFrom(fallback, destinationDirectory, progressCallback, cancelled);
                    return downloadFrom(link.get("url").getAsString(), false, destinationDirectory,
                            progressCallback, cancelled)
                            .exceptionallyCompose(e -> isCancellation(e)
                                    ? CompletableFuture.failedFuture(e)
                                    : downloadFrom(fallback, destinationDirectory, progressCallback, cancelled));
                });
    }

    public CompletableFuture<Path> downloadVersion(String versionId, Path destinationDirectory,
            BiConsumer<Long, Long> progressCallback, BooleanSupplier cancelled) {
        String fallback = BASE_URL + SYNC_BASE_PATH + "/download/" + versionId;
        return fetchJson(fallback + "/links")
                .thenCompose(links -> {
                    if (links == null || !links.has("entries"))
                        return downloadFrom(fallback, destinationDirectory, progressCallback, cancelled);
                    return CompletableFuture.supplyAsync(() -> {
                        try {
                            return R2Download.downloadVersion(httpClient, links, destinationDirectory,
                                    progressCallback, cancelled);
                        } catch (IOException e) {
                            throw new java.util.concurrent.CompletionException(e);
                        }
                    }).exceptionallyCompose(e -> isCancellation(e)
                            ? CompletableFuture.failedFuture(e)
                            : downloadFrom(fallback, destinationDirectory, progressCallback, cancelled));
                });
    }

    public CompletableFuture<Boolean> assembleVersion(String versionId, Path currentWorld,
            java.util.Map<String, String> hashCache, Path target,
            BiConsumer<Long, Long> progressCallback, BooleanSupplier cancelled) {
        return fetchJson(BASE_URL + SYNC_BASE_PATH + "/download/" + versionId + "/links")
                .thenCompose(links -> {
                    if (links == null || !links.has("entries"))
                        return CompletableFuture.completedFuture(false);
                    return CompletableFuture.supplyAsync(() -> {
                        try {
                            R2Download.assemble(httpClient, links, currentWorld, hashCache, target,
                                    progressCallback, cancelled);
                            return true;
                        } catch (IOException e) {
                            throw new java.util.concurrent.CompletionException(e);
                        }
                    });
                });
    }

    private CompletableFuture<JsonObject> fetchJson(String url) {
        validateApiKey();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header(API_KEY_HEADER, apiKey)
                .header(R2_HEADER, "1")
                .GET()
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(res -> {
                    if (res.statusCode() != 200)
                        return (JsonObject) null;
                    try {
                        return JsonParser.parseString(res.body()).getAsJsonObject();
                    } catch (Exception e) {
                        return (JsonObject) null;
                    }
                })
                .exceptionally(e -> null);
    }

    private static boolean isCancellation(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.util.concurrent.CancellationException)
                return true;
        }
        return false;
    }

    private CompletableFuture<Path> downloadFrom(String url, Path destinationDirectory,
            BiConsumer<Long, Long> progressCallback) {
        return downloadFrom(url, destinationDirectory, progressCallback, () -> false);
    }

    private CompletableFuture<Path> downloadFrom(String url, Path destinationDirectory,
            BiConsumer<Long, Long> progressCallback, BooleanSupplier cancelled) {
        return downloadFrom(url, true, destinationDirectory, progressCallback, cancelled);
    }

    private CompletableFuture<Path> downloadFrom(String url, boolean authenticated, Path destinationDirectory,
            BiConsumer<Long, Long> progressCallback, BooleanSupplier cancelled) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept-Encoding", "identity")
                .GET();
        if (authenticated) {
            validateApiKey();
            builder.header(API_KEY_HEADER, apiKey).header(R2_HEADER, "1");
        }
        HttpRequest req = builder.build();

        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream())
                .thenCompose(response -> CompletableFuture.supplyAsync(() -> {
                    int status = response.statusCode();
                    if (status >= 400) {
                        try (InputStream err = response.body()) {
                            String body = new String(err.readAllBytes(), StandardCharsets.UTF_8);
                            throw new RuntimeException("Request failed: " + status + " - " + body);
                        } catch (IOException e) {
                            throw new RuntimeException("Request failed: " + status, e);
                        }
                    }

                    long total = firstLongHeader(response, "Content-Length", "X-Content-Length", "X-File-Size",
                            "X-Total-Length").orElse(-1L);
                    if (progressCallback != null) {
                        try {
                            progressCallback.accept(0L, total);
                        } catch (Throwable ignored) {
                        }
                    }

                    String fileName = extractFileNameFromResponse(response);
                    try {
                        Files.createDirectories(destinationDirectory);
                        Path temp = Files.createTempFile(destinationDirectory, "download-", ".tmp");

                        long downloaded = 0L;
                        try (InputStream in = response.body();
                                OutputStream out = Files.newOutputStream(temp)) {
                            byte[] buffer = new byte[256 * 1024];
                            int read;
                            while ((read = in.read(buffer)) != -1) {
                                if (cancelled.getAsBoolean())
                                    throw new java.util.concurrent.CancellationException("Cancelled");
                                out.write(buffer, 0, read);
                                downloaded += read;
                                if (progressCallback != null) {
                                    try {
                                        progressCallback.accept(downloaded, total);
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                            out.flush();
                        }

                        Path finalPath = destinationDirectory.resolve(fileName);
                        try {
                            Files.move(temp, finalPath, StandardCopyOption.REPLACE_EXISTING,
                                    StandardCopyOption.ATOMIC_MOVE);
                        } catch (Exception e) {
                            Files.move(temp, finalPath, StandardCopyOption.REPLACE_EXISTING);
                        }

                        long finalSize = Files.size(finalPath);
                        if (progressCallback != null) {
                            long finalTotal = (total > 0) ? total : finalSize;
                            try {
                                progressCallback.accept(finalSize, finalTotal);
                            } catch (Throwable ignored) {
                            }
                        }
                        return finalPath;
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }));
    }

    public CompletableFuture<JsonObject> deleteWorldSave(String saveId) {
        validateApiKey();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + API_BASE_PATH + "/delete/" + saveId))
                .header(API_KEY_HEADER, apiKey)
                .header(R2_HEADER, "1")
                .DELETE()
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(this::handleJsonResponse);
    }

    private String extractFileNameFromResponse(HttpResponse<?> response) {
        String def = "world_save.zip";
        return response.headers()
                .firstValue("Content-Disposition")
                .map(header -> {
                    String lower = header.toLowerCase(java.util.Locale.ROOT);
                    int idx = lower.indexOf("filename=");
                    if (idx >= 0) {
                        String raw = header.substring(idx + 9).trim();
                        if (raw.startsWith("\"")) {
                            int end = raw.indexOf('"', 1);
                            if (end > 1)
                                return raw.substring(1, end);
                        }
                        int semi = raw.indexOf(';');
                        String v = (semi >= 0 ? raw.substring(0, semi) : raw).replace("\"", "").trim();
                        if (!v.isEmpty())
                            return v;
                    }
                    return def;
                }).orElse(def);
    }

    private Optional<Long> firstLongHeader(HttpResponse<?> response, String... names) {
        for (String n : names) {
            Optional<String> v = response.headers().firstValue(n);
            if (v.isPresent()) {
                try {
                    return Optional.of(Long.parseLong(v.get().trim()));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return Optional.empty();
    }

    private void validateApiKey() {
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IllegalStateException("API key is not set");
        }
    }

    private JsonObject handleJsonResponse(HttpResponse<String> response) {
        if (response.statusCode() >= 400) {
            throw new ApiException(response.statusCode(), response.body());
        }
        Optional<String> ct = response.headers().firstValue("Content-Type");
        String body = response.body();
        if (ct.map(s -> s.contains("text/html")).orElse(false) || body.startsWith("<!DOCTYPE")) {
            throw new RuntimeException("Unexpected HTML response from server.");
        }
        return JsonParser.parseString(body).getAsJsonObject();
    }

}

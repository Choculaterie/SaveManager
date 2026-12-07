package com.choculaterie.network;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import com.choculaterie.sync.WorldManifest;

final class R2Download {
    private static final int PARALLEL = 6;
    private static final int ATTEMPTS = 3;

    private static final int LOCAL_HEADER = 30;
    private static final int CENTRAL_HEADER = 46;
    private static final int ZIP64_EXTRA_LOCAL = 20;
    private static final int ZIP64_EXTRA_CENTRAL = 28;
    private static final int VERSION_ZIP64 = 45;
    private static final int FLAG_UTF8 = 0x0800;

    private record Entry(String path, String sha256, long size, long deflated, long crc32, String url) {
        long payload() {
            return size == 0 ? 0 : deflated;
        }

        boolean zip64Local() {
            return size > 0xFFFFFFFFL || payload() > 0xFFFFFFFFL;
        }
    }

    private R2Download() {
    }

    static Path downloadVersion(HttpClient http, JsonObject links, Path destinationDirectory,
            BiConsumer<Long, Long> progress, BooleanSupplier cancelled) throws IOException {
        List<Entry> entries = parse(links.getAsJsonArray("entries"));
        String worldName = links.has("worldName") ? links.get("worldName").getAsString() : "world";
        OffsetDateTime createdAt = parseTime(links);

        Map<String, Entry> distinct = new LinkedHashMap<>();
        for (Entry e : entries) {
            if (e.payload() > 0)
                distinct.putIfAbsent(e.sha256(), e);
        }
        long total = distinct.values().stream().mapToLong(Entry::deflated).sum();
        AtomicLong done = new AtomicLong();
        report(progress, 0, total);

        Files.createDirectories(destinationDirectory);
        Path blobDir = Files.createTempDirectory(destinationDirectory, "r2-");
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL, r -> {
            Thread t = new Thread(r, "SaveManager-R2");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Entry e : distinct.values()) {
                futures.add(pool.submit(() -> {
                    fetch(http, e, blobDir.resolve(e.sha256()), done, total, progress, cancelled);
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException ex) {
                    futures.forEach(x -> x.cancel(true));
                    Throwable cause = ex.getCause();
                    if (cause instanceof CancellationException c)
                        throw c;
                    if (cause instanceof IOException io)
                        throw io;
                    throw new IOException(cause);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
            }

            Path temp = Files.createTempFile(destinationDirectory, "download-", ".tmp");
            try (OutputStream out = Files.newOutputStream(temp)) {
                writeZip(out, entries, blobDir, createdAt);
            }
            Path finalPath = destinationDirectory.resolve(safeFileName(worldName) + ".zip");
            Files.move(temp, finalPath, StandardCopyOption.REPLACE_EXISTING);
            report(progress, total, total);
            return finalPath;
        } finally {
            pool.shutdownNow();
            deleteTree(blobDir);
        }
    }

    static void assemble(HttpClient http, JsonObject links, Path currentWorld, Map<String, String> hashCache,
            Path target, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) throws IOException {
        List<Entry> entries = parse(links.getAsJsonArray("entries"));

        Map<String, Path> local = new HashMap<>();
        if (currentWorld != null && Files.isDirectory(currentWorld)) {
            Map<String, String> cache = new HashMap<>(hashCache == null ? Map.of() : hashCache);
            for (WorldManifest.Entry e : WorldManifest.buildCached(currentWorld, cache))
                local.putIfAbsent(e.sha256.toLowerCase(Locale.ROOT), e.source);
        }
        if (cancelled.getAsBoolean())
            throw new CancellationException("Cancelled");

        Map<String, Entry> missing = new LinkedHashMap<>();
        for (Entry e : entries) {
            if (e.payload() > 0 && !local.containsKey(e.sha256()))
                missing.putIfAbsent(e.sha256(), e);
        }
        long total = missing.values().stream().mapToLong(Entry::deflated).sum();
        AtomicLong done = new AtomicLong();
        report(progress, 0, total);

        Files.createDirectories(target);
        Path root = target.toAbsolutePath().normalize();
        Path blobDir = Files.createTempDirectory(target.getParent(), "r2-");
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL, r -> {
            Thread t = new Thread(r, "SaveManager-R2");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Entry e : missing.values()) {
                futures.add(pool.submit(() -> {
                    fetch(http, e, blobDir.resolve(e.sha256()), done, total, progress, cancelled);
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException ex) {
                    futures.forEach(x -> x.cancel(true));
                    Throwable cause = ex.getCause();
                    if (cause instanceof CancellationException c)
                        throw c;
                    if (cause instanceof IOException io)
                        throw io;
                    throw new IOException(cause);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
            }

            for (Entry e : entries) {
                if (cancelled.getAsBoolean())
                    throw new CancellationException("Cancelled");
                Path dest = root.resolve(e.path()).normalize();
                if (!dest.startsWith(root) || dest.equals(root))
                    throw new IOException("Unsafe path in cloud version: " + e.path());
                Files.createDirectories(dest.getParent());
                if (e.payload() == 0) {
                    Files.write(dest, new byte[0]);
                    continue;
                }
                Path source = local.get(e.sha256());
                if (source != null) {
                    try {
                        Files.createLink(dest, source);
                    } catch (IOException | UnsupportedOperationException linkFailed) {
                        Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING);
                    }
                } else {
                    inflate(blobDir.resolve(e.sha256()), dest, e);
                }
            }
            report(progress, total, total);
        } finally {
            pool.shutdownNow();
            deleteTree(blobDir);
        }
    }

    private static void inflate(Path blob, Path dest, Entry e) throws IOException {
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (Exception ex) {
            throw new IOException("SHA-256 unavailable", ex);
        }
        long size = 0;
        try (InputStream in = new InflaterInputStream(Files.newInputStream(blob), new Inflater(true), 128 * 1024);
                OutputStream out = Files.newOutputStream(dest)) {
            byte[] buffer = new byte[128 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                sha.update(buffer, 0, read);
                size += read;
            }
        }
        if (size != e.size() || !HexFormat.of().formatHex(sha.digest()).equals(e.sha256()))
            throw new IOException("Downloaded file doesn't match the cloud copy: " + e.path());
    }

    private static void fetch(HttpClient http, Entry e, Path target, AtomicLong done, long total,
            BiConsumer<Long, Long> progress, BooleanSupplier cancelled) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            if (cancelled.getAsBoolean())
                throw new CancellationException("Cancelled");
            long counted = 0;
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(e.url()))
                        .timeout(Duration.ofMinutes(10))
                        .GET()
                        .build();
                HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = res.body()) {
                    if (res.statusCode() != 200)
                        throw new IOException("R2 returned " + res.statusCode() + " for " + e.path());
                    try (OutputStream out = Files.newOutputStream(target)) {
                        byte[] buffer = new byte[128 * 1024];
                        int read;
                        while ((read = in.read(buffer)) != -1) {
                            if (cancelled.getAsBoolean())
                                throw new CancellationException("Cancelled");
                            out.write(buffer, 0, read);
                            counted += read;
                            report(progress, done.addAndGet(read), total);
                        }
                    }
                }
                if (Files.size(target) != e.deflated())
                    throw new IOException("Size mismatch for " + e.path());
                return;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Interrupted");
            } catch (IOException ex) {
                done.addAndGet(-counted);
                last = ex;
            }
        }
        throw last != null ? last : new IOException("R2 download failed for " + e.path());
    }

    private static void writeZip(OutputStream rawOut, List<Entry> entries, Path blobDir, OffsetDateTime createdAt)
            throws IOException {
        CountingOutputStream out = new CountingOutputStream(new java.io.BufferedOutputStream(rawOut, 256 * 1024));
        int[] dos = dosTime(createdAt);
        long[] offsets = new long[entries.size()];

        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            offsets[i] = out.count;
            byte[] name = e.path().getBytes(StandardCharsets.UTF_8);
            boolean z64 = e.zip64Local();
            ByteBuffer h = le(LOCAL_HEADER + name.length + (z64 ? ZIP64_EXTRA_LOCAL : 0));
            h.putInt(0x04034b50).putShort((short) VERSION_ZIP64).putShort((short) FLAG_UTF8)
                    .putShort((short) method(e)).putShort((short) dos[0]).putShort((short) dos[1])
                    .putInt((int) e.crc32())
                    .putInt(z64 ? -1 : (int) e.payload())
                    .putInt(z64 ? -1 : (int) e.size())
                    .putShort((short) name.length).putShort((short) (z64 ? ZIP64_EXTRA_LOCAL : 0))
                    .put(name);
            if (z64)
                h.putShort((short) 1).putShort((short) (ZIP64_EXTRA_LOCAL - 4)).putLong(e.size()).putLong(e.payload());
            out.write(h.array());
            if (e.payload() > 0)
                Files.copy(blobDir.resolve(e.sha256()), out);
        }

        long centralStart = out.count;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            byte[] name = e.path().getBytes(StandardCharsets.UTF_8);
            ByteBuffer c = le(CENTRAL_HEADER + name.length + ZIP64_EXTRA_CENTRAL);
            c.putInt(0x02014b50).putShort((short) VERSION_ZIP64).putShort((short) VERSION_ZIP64)
                    .putShort((short) FLAG_UTF8).putShort((short) method(e))
                    .putShort((short) dos[0]).putShort((short) dos[1])
                    .putInt((int) e.crc32()).putInt(-1).putInt(-1)
                    .putShort((short) name.length).putShort((short) ZIP64_EXTRA_CENTRAL)
                    .putShort((short) 0).putShort((short) 0).putShort((short) 0).putInt(0).putInt(-1)
                    .put(name)
                    .putShort((short) 1).putShort((short) (ZIP64_EXTRA_CENTRAL - 4))
                    .putLong(e.size()).putLong(e.payload()).putLong(offsets[i]);
            out.write(c.array());
        }
        long centralSize = out.count - centralStart;
        long zip64End = out.count;

        ByteBuffer t = le(56 + 20 + 22);
        t.putInt(0x06064b50).putLong(44).putShort((short) VERSION_ZIP64).putShort((short) VERSION_ZIP64)
                .putInt(0).putInt(0).putLong(entries.size()).putLong(entries.size())
                .putLong(centralSize).putLong(centralStart);
        t.putInt(0x07064b50).putInt(0).putLong(zip64End).putInt(1);
        t.putInt(0x06054b50).putShort((short) 0).putShort((short) 0)
                .putShort((short) 0xFFFF).putShort((short) 0xFFFF)
                .putInt(-1).putInt(-1).putShort((short) 0);
        out.write(t.array());
        out.flush();
    }

    private static int method(Entry e) {
        return e.size() == 0 ? 0 : 8;
    }

    private static ByteBuffer le(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int[] dosTime(OffsetDateTime t) {
        LocalDateTime l = t.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        if (l.getYear() < 1980)
            l = LocalDateTime.of(1980, 1, 1, 0, 0);
        int time = (l.getHour() << 11) | (l.getMinute() << 5) | (l.getSecond() / 2);
        int date = ((l.getYear() - 1980) << 9) | (l.getMonthValue() << 5) | l.getDayOfMonth();
        return new int[] { time, date };
    }

    private static List<Entry> parse(JsonArray array) {
        List<Entry> list = new ArrayList<>(array.size());
        for (JsonElement el : array) {
            JsonObject o = el.getAsJsonObject();
            list.add(new Entry(
                    o.get("path").getAsString(),
                    o.get("sha256").getAsString().toLowerCase(java.util.Locale.ROOT),
                    o.get("sizeBytes").getAsLong(),
                    o.get("deflatedBytes").getAsLong(),
                    o.get("crc32").getAsLong() & 0xFFFFFFFFL,
                    o.get("url").getAsString()));
        }
        return list;
    }

    private static OffsetDateTime parseTime(JsonObject links) {
        try {
            String s = links.get("createdAt").getAsString();
            if (!s.endsWith("Z") && !s.matches(".*[+-]\\d\\d:\\d\\d$"))
                s = s + "Z";
            return OffsetDateTime.parse(s);
        } catch (Exception e) {
            return OffsetDateTime.now(ZoneOffset.UTC);
        }
    }

    static String safeFileName(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (char c : name.toCharArray())
            sb.append(c >= ' ' && c <= '~' && c != '"' && c != '\\' && c != '/' ? c : '_');
        return sb.isEmpty() ? "world" : sb.toString();
    }

    private static void report(BiConsumer<Long, Long> progress, long done, long total) {
        if (progress == null)
            return;
        try {
            progress.accept(done, total);
        } catch (Throwable ignored) {
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static final class CountingOutputStream extends java.io.FilterOutputStream {
        long count;

        CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }
    }
}

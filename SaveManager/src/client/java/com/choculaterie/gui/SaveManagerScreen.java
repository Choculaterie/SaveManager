package com.choculaterie.gui;

import com.choculaterie.SaveManagerMod;
import com.choculaterie.mixin.SelectWorldScreenAccessor;
import com.choculaterie.network.ApiException;
import com.choculaterie.network.NetworkManager;
import com.choculaterie.sync.AutoSync;
import com.choculaterie.sync.CloudPull;
import com.choculaterie.sync.SyncState;
import com.choculaterie.sync.WorldManifest;
import com.choculaterie.util.AccountState;
import com.choculaterie.util.ConfigManager;
import com.choculaterie.vanilib.util.ScreenUtils;
import com.choculaterie.vanilib.util.WatchManager;
import com.choculaterie.vanilib.gui.theme.ButtonStyle;
import com.choculaterie.vanilib.gui.theme.UIDraw;
import com.choculaterie.vanilib.gui.theme.UIIcon;
import com.choculaterie.vanilib.gui.theme.UITheme;
import com.choculaterie.vanilib.gui.widget.ConfirmPopup;
import com.choculaterie.vanilib.gui.widget.LoadingSpinner;
import com.choculaterie.vanilib.gui.widget.CustomButton;
import com.choculaterie.vanilib.gui.widget.ScrollBar;
import com.choculaterie.vanilib.gui.widget.ToastManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.network.chat.Component;

import java.io.InputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.concurrent.CompletableFuture;
import com.mojang.blaze3d.platform.InputConstants;

import static com.choculaterie.vanilib.util.FormatUtils.*;

public class SaveManagerScreen extends Screen {
    private static final int ROW_HEIGHT = 25;
    private static final int PANEL_GAP = 20;
    private static final int HEADER_BUTTON_GAP = 2;
    private static final int BUTTON_GAP = 4;
    private static final int HEADER_Y = 50;
    private static final int LIST_GAP = 20;
    private static final int STAR_SLOT = 17;
    private static final int ROW_LINE_GAP = 3;
    private static final int PREMIUM_ACCENT = 0xFFE879F9;
    private final LoadingSpinner quotaSpinner = new LoadingSpinner(0, 0, 19);
    private final LoadingSpinner localSpinner = new LoadingSpinner(0, 0);
    private final LoadingSpinner cloudSpinner = new LoadingSpinner(0, 0);

    private static long lastLoadTimeMs = 0L;
    private static final List<LocalSave> cachedLocalSaves = new ArrayList<>();
    private static final List<CloudSave> cachedCloudSaves = new ArrayList<>();
    private static String cachedQuotaFormatted = "Loading";

    private final Screen parent;
    private final NetworkManager networkManager = new NetworkManager();
    private final ToastManager toastManager;
    private final List<LocalSave> localSaves = new ArrayList<>();
    private final List<CloudSave> cloudSaves = new ArrayList<>();
    private VersionPickerPopup<?> versionPopup;
    private ScrollBar localScrollBar, cloudScrollBar;
    private int localScrollOffset = 0, cloudScrollOffset = 0;
    private int localSelectedIndex = -1, cloudSelectedIndex = -1;
    private boolean localLoading = true, cloudLoading = true;
    private int localPanelX, localPanelW, cloudPanelX, cloudPanelW, listY, listH;
    private int visibleRows = 1;
    private ConfirmPopup confirmPopup = null;
    private boolean wasDeleteDown;
    private CustomButton uploadBtn, downloadBtn, deleteBtn, refreshBtn, settingsBtn;
    private String quotaFormatted = "Loading";
    private long quotaBytes = 5L * 1024L * 1024L * 1024L;
    private boolean quotaLoading = false;
    private long serverUsedBytes = -1L;
    private static final java.util.Map<String, Integer> LOCKED_VERSIONS = new java.util.concurrent.ConcurrentHashMap<>();
    private int premiumHintX = -1, premiumHintY = -1, premiumHintW = 0;
    private static final TransferState ACTIVE = new TransferState();
    private static volatile SaveManagerScreen activeScreen = null;
    private String autoUploadWorld = null;
    private boolean closed = false;
    private String starTooltipText = null;

    private static final class TransferState {
        volatile boolean dlActive, upActive, zipping, unzipping, cancelled;
        volatile String worldName;
        volatile long bytes, total = -1L, lastBytes, lastTickNanos;
        volatile double speedBps;

        boolean isActive() {
            return dlActive || upActive || zipping || unzipping;
        }

        void reset(boolean download, String worldName) {
            this.worldName = worldName;
            if (download) {
                dlActive = true;
                unzipping = false;
            } else {
                upActive = true;
                zipping = true;
            }
            cancelled = false;
            bytes = 0L;
            total = -1L;
            lastBytes = 0L;
            lastTickNanos = System.nanoTime();
            speedBps = 0.0;
        }

        void abortIfCancelled() {
            if (cancelled)
                throw new java.util.concurrent.CancellationException("Cancelled");
        }

        void updateSpeed() {
            long now = System.nanoTime();
            long dtNs = now - lastTickNanos;
            long dBytes = bytes - lastBytes;
            if (dtNs > 50_000_000L) {
                double instBps = dBytes > 0 ? (dBytes * 1_000_000_000.0) / dtNs : 0.0;
                speedBps = speedBps <= 0 ? instBps : (0.2 * instBps + 0.8 * speedBps);
                lastTickNanos = now;
                lastBytes = bytes;
            }
        }
    }

    public SaveManagerScreen(Screen parent) {
        super(Component.literal("Save Manager"));
        this.parent = parent;
        this.toastManager = new ToastManager(net.minecraft.client.Minecraft.getInstance());
    }

    public SaveManagerScreen(Screen parent, String autoUploadWorld) {
        this(parent);
        this.autoUploadWorld = autoUploadWorld;
    }

    @Override
    protected void init() {
        clearStaleTransferState();
        int btnSize = UITheme.Dimensions.BUTTON_HEIGHT, margin = UITheme.Dimensions.PADDING_SMALL + 1;
        addBtn(margin, margin, btnSize, btnSize, "", b -> closeScreen()).setIcon(UIIcon.ARROW_LEFT);
        refreshBtn = addBtn(margin + btnSize + HEADER_BUTTON_GAP, margin, btnSize, btnSize, "", b -> refresh());
        refreshBtn.setIcon(UIIcon.REFRESH);
        addBtn(this.width - margin - btnSize * 2 - HEADER_BUTTON_GAP, margin, btnSize, btnSize, "", b -> openSavesFolder()).setIcon(UIIcon.FOLDER);
        settingsBtn = addBtn(this.width - margin - btnSize, margin, btnSize, btnSize, "",
                b -> minecraft.gui.setScreen(new AccountLinkingScreen(this)));
        settingsBtn.setIcon(UIIcon.SLIDERS);

        int totalW = this.width - 60;
        int panelW = (totalW - PANEL_GAP) / 2;
        localPanelX = 30;
        localPanelW = panelW;
        cloudPanelX = localPanelX + panelW + PANEL_GAP;
        cloudPanelW = panelW;

        int btnW = 84, btnH = UITheme.Dimensions.BUTTON_HEIGHT, actionBtnY = this.height - btnH - UITheme.Dimensions.PADDING;
        uploadBtn = addBtn(localPanelX + (localPanelW - btnW) / 2, actionBtnY, btnW, btnH, "Upload",
                b -> { if (ACTIVE.isActive()) cancelTransfer(); else onUpload(); });
        uploadBtn.setIcon(UIIcon.UPLOAD).setStyle(ButtonStyle.PRIMARY);

        downloadBtn = addBtn(cloudPanelX + (cloudPanelW - btnW * 2 - BUTTON_GAP) / 2, actionBtnY, btnW, btnH, "Download",
                b -> { if (ACTIVE.isActive()) cancelTransfer(); else onDownload(); });
        downloadBtn.setIcon(UIIcon.DOWNLOAD).setStyle(ButtonStyle.PRIMARY);
        deleteBtn = addBtn(cloudPanelX + (cloudPanelW - btnW * 2 - BUTTON_GAP) / 2 + btnW + BUTTON_GAP, actionBtnY, btnW, btnH, "Delete",
                b -> onDelete());
        deleteBtn.setIcon(UIIcon.TRASH).setStyle(ButtonStyle.DANGER);

        listY = HEADER_Y + LIST_GAP;
        listH = Math.max(ROW_HEIGHT, actionBtnY - LIST_GAP - listY);
        visibleRows = Math.max(1, listH / ROW_HEIGHT);
        localScrollBar = new ScrollBar(localPanelX + localPanelW + 4, listY, listH);
        cloudScrollBar = new ScrollBar(cloudPanelX + cloudPanelW + 4, listY, listH);

        String apiKey = ConfigManager.loadApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            minecraft.gui.setScreen(new AccountLinkingScreen(this));
            return;
        }
        networkManager.setApiKey(apiKey);
        activeScreen = this;

        if (ACTIVE.isActive()) {
            localLoading = false;
            cloudLoading = false;
            quotaLoading = false;
            localSaves.clear();
            cloudSaves.clear();
            localSaves.addAll(cachedLocalSaves);
            cloudSaves.addAll(cachedCloudSaves);
            quotaFormatted = cachedQuotaFormatted;
            quotaBytes = parseQuotaBytes(cachedQuotaFormatted);
            return;
        }

        quotaFormatted = cachedQuotaFormatted;
        quotaBytes = parseQuotaBytes(cachedQuotaFormatted);

        localSaves.clear();
        localSaves.addAll(cachedLocalSaves);
        cloudSaves.clear();
        cloudSaves.addAll(cachedCloudSaves);
        fetchLocalSaves();
        quotaLoading = true;
        fetchQuotaInfo();
        fetchCloudSaves();
    }

    private static void runOnActive(java.util.function.Consumer<SaveManagerScreen> action) {
        SaveManagerScreen s = activeScreen;
        if (s == null) return;
        net.minecraft.client.Minecraft.getInstance().execute(() -> {
            SaveManagerScreen cur = activeScreen;
            if (cur != null && !cur.closed) action.accept(cur);
        });
    }

    private CustomButton addBtn(int x, int y, int w, int h,
            @org.checkerframework.checker.nullness.qual.NonNull String label, Button.OnPress onPress) {
        CustomButton btn = new CustomButton(x, y, w, h, Component.literal(label), onPress);
        addRenderableWidget(btn);
        return btn;
    }

    public static void onCloudChanged() {
        lastLoadTimeMs = 0L;
        runOnActive(sc -> {
            if (!ACTIVE.isActive())
                sc.fetchCloudSaves();
        });
    }

    public static void resetAccountCaches() {
        lastLoadTimeMs = 0L;
        cachedCloudSaves.clear();
        cachedQuotaFormatted = "Loading";
        AccountState.clear();
    }

    public void refresh() {
        localSelectedIndex = -1;
        cloudSelectedIndex = -1;
        localScrollOffset = 0;
        cloudScrollOffset = 0;
        localSaves.clear();
        cloudSaves.clear();
        fetchLocalSaves();
        fetchCloudSaves();
        fetchQuotaInfo();
    }

    public Screen getParent() {
        return parent;
    }

    // ── Data fetching ──

    private void fetchLocalSaves() {
        localLoading = true;
        CompletableFuture.runAsync(() -> {
            List<LocalSave> tmp = new ArrayList<>();
            try {
                Path savesDir = minecraft.gameDirectory.toPath().resolve("saves");
                if (Files.exists(savesDir) && Files.isDirectory(savesDir)) {
                    try (DirectoryStream<Path> ds = Files.newDirectoryStream(savesDir)) {
                        for (Path p : ds) {
                            Path name = p.getFileName();
                            if (Files.isDirectory(p) && (name == null || !name.toString().startsWith("."))
                                    && Files.isRegularFile(p.resolve("level.dat")))
                                tmp.add(LocalSave.fromDir(p));
                        }
                    }
                }
                tmp.sort(Comparator.comparingLong((LocalSave s) -> s.lastModified).reversed());
            } catch (Exception e) {
                SaveManagerMod.LOGGER.warn("LocalSaves: scan error - {}", extractErrorMessage(e));
            }
            runOnClient(() -> {
                localSaves.clear();
                localSaves.addAll(tmp);
                cachedLocalSaves.clear();
                cachedLocalSaves.addAll(tmp);
                lastLoadTimeMs = System.currentTimeMillis();
                localScrollOffset = 0;
                localSelectedIndex = -1;
                localLoading = false;
                triggerAutoUpload();
            });
        });
    }

    private void fetchCloudSaves() {
        cloudLoading = true;
        networkManager.listWorldSaves().whenComplete((json, err) -> {
            if (err != null) {
                String msg = extractErrorMessage(err);
                SaveManagerMod.LOGGER.warn("CloudSaves: list failed - {}", msg);
                runOnClient(() -> {
                    cloudLoading = false;
                    cloudSaves.clear();
                    if (msg.contains("account must be linked"))
                        toastManager.showError(msg + " (Profile -> Edit profile -> Link)");
                    else
                        toastManager.showError(msg);
                });
                return;
            }
            List<CloudSave> tmp = new ArrayList<>();
            try {
                JsonArray arr = findArray(json, "saves", "items", "data", "list", "worlds");
                if (arr == null && json.has("result") && json.get("result").isJsonObject())
                    arr = findArray(json.getAsJsonObject("result"), "saves", "items", "data", "list", "worlds");
                if (arr == null) {
                    for (var e : json.entrySet()) {
                        if (e.getValue() != null && e.getValue().isJsonArray()) {
                            arr = e.getValue().getAsJsonArray();
                            break;
                        }
                    }
                }
                if (arr != null) {
                    for (int i = 0; i < arr.size(); i++) {
                        if (arr.get(i).isJsonObject())
                            tmp.add(CloudSave.from(arr.get(i).getAsJsonObject()));
                    }
                }
            } catch (Throwable e) {
                SaveManagerMod.LOGGER.warn("CloudSaves: parse error - {}", extractErrorMessage(e));
            }
            runOnClient(() -> {
                cloudSaves.clear();
                cloudSaves.addAll(tmp);
                cachedCloudSaves.clear();
                cachedCloudSaves.addAll(tmp);
                cloudLoading = false;
                cloudScrollOffset = 0;
                cloudSelectedIndex = -1;
            });
        });
    }

    private void fetchQuotaInfo() {
        networkManager.getQuotaInfo().whenComplete((json, err) -> {
            if (err != null) {
                SaveManagerMod.LOGGER.warn("Quota: fetch failed - {}", extractErrorMessage(err));
                quotaFormatted = cachedQuotaFormatted;
                runOnClient(() -> quotaLoading = false);
                return;
            }
            try {
                AccountState.update(json);
                String quota = json.has("quotaFormatted") ? json.get("quotaFormatted").getAsString() : "5 GB";
                if (json.has("usedBytes") && !json.get("usedBytes").isJsonNull())
                    serverUsedBytes = json.get("usedBytes").getAsLong();
                quotaFormatted = quota;
                cachedQuotaFormatted = quota;
                quotaBytes = parseQuotaBytes(quota);
            } catch (Exception e) {
                SaveManagerMod.LOGGER.warn("Quota: parse error - {}", extractErrorMessage(e));
                quotaFormatted = cachedQuotaFormatted;
            }
            runOnClient(() -> quotaLoading = false);
        });
    }

    // ── Actions ──

    private void onUpload() {
        if (localSelectedIndex < 0 || localSelectedIndex >= localSaves.size())
            return;
        if (networkManager.getApiKey() == null || networkManager.getApiKey().isBlank()) {
            minecraft.gui.setScreen(new AccountLinkingScreen(this));
            return;
        }
        LocalSave s = localSaves.get(localSelectedIndex);
        localLoading = true;
        networkManager.listWorldSaveNames().whenComplete((names, err) -> runOnClient(() -> {
            if (err != null) {
                localLoading = false;
                minecraft.gui.setScreen(new AccountLinkingScreen(this));
                return;
            }
            String sanitized = sanitizeFolderName(s.worldName);
            boolean exists = names != null && names.stream().anyMatch(n -> n != null
                    && (n.equalsIgnoreCase(s.worldName) || (!sanitized.isEmpty() && n.equalsIgnoreCase(sanitized))));
            if (!exists) {
                beginZipAndUpload(s);
                return;
            }
            confirmPopup = new ConfirmPopup(this, "Overwrite Cloud Save?",
                    "A save named \"" + s.worldName + "\" already exists. Overwrite?",
                    () -> {
                        confirmPopup = null;
                        beginZipAndUpload(s);
                    },
                    () -> {
                        confirmPopup = null;
                        localLoading = false;
                    }, "Overwrite");
        }));
    }

    private void beginZipAndUpload(LocalSave s) {
        beginDeltaSync(s);
    }

    private void beginLegacyZipUpload(LocalSave s) {
        ACTIVE.reset(false, s.worldName);
        if (s.sizeBytes > 0)
            ACTIVE.total = s.sizeBytes;
        localLoading = true;
        new Thread(() -> {
            Path zip;
            try {
                Path tempRoot = minecraft.gameDirectory.toPath().resolve("savemanager-temp");
                zip = zipWorld(s.dir, s.worldName.replaceAll("[\\\\/:*?\"<>|]+", "_"), tempRoot, n -> {
                    ACTIVE.bytes += n;
                    ACTIVE.updateSpeed();
                });
            } catch (Exception ex) {
                String msg = extractErrorMessage(ex);
                SaveManagerMod.LOGGER.warn("Zip failed - {}", msg);
                ACTIVE.upActive = false;
                ACTIVE.zipping = false;
                runOnActive(sc -> {
                    sc.localLoading = false;
                    sc.toastManager.showError(msg);
                });
                return;
            }
            final Path finalZip = zip;
            final String finalName = s.worldName;
            net.minecraft.client.Minecraft.getInstance().execute(() -> startUpload(finalZip, finalName));
        }, "SaveManager-zip").start();
    }

    private void beginDeltaSync(LocalSave s) {
        boolean inCloud = cloudSaves.stream().anyMatch(c -> s.worldName.equals(c.worldName));
        if (!inCloud && !cloudLoading)
            SyncState.forget(s.worldName);
        beginDeltaSync(s, s.worldName, inCloud || cloudLoading ? headVersionFor(s.worldName) : null);
    }

    private void beginDeltaSync(LocalSave s, String targetWorldName, String parentVersionId) {
        ACTIVE.reset(false, s.worldName);
        ACTIVE.zipping = true;
        localLoading = true;

        final String worldName = targetWorldName;
        final Path worldDir = s.dir;

        new Thread(() -> {
            AutoSync.acquireForManual();
            AutoSync.markTransferStarted(s.worldName);
            try {
                SaveManagerMod.LOGGER.info("[SM] manual: hashing '{}' (parent={})",
                        worldName, parentVersionId == null ? "none" : parentVersionId);
                if (!Files.isRegularFile(worldDir.resolve("level.dat")))
                    throw new IOException("\"" + s.worldName + "\" has no level.dat, so it is not a loadable world. "
                            + "Nothing was uploaded.");

                List<WorldManifest.Entry> entries = WorldManifest.build(worldDir, (done, total) -> {
                    ACTIVE.bytes = done;
                    ACTIVE.total = total;
                    ACTIVE.updateSpeed();
                });
                if (entries.isEmpty())
                    throw new IOException("World contains no files.");

                SaveManagerMod.LOGGER.info("[SM] manual: manifest {} file(s), calling begin", entries.size());
                JsonObject begun = networkManager.syncBegin(worldName, parentVersionId, entries).join();
                String sessionId = begun.get("sessionId").getAsString();

                Set<String> missingHashes = new HashSet<>();
                for (var el : begun.getAsJsonArray("missing"))
                    missingHashes.add(el.getAsString().toLowerCase(Locale.ROOT));

                List<WorldManifest.Entry> toSend = new ArrayList<>();
                Set<String> queued = new HashSet<>();
                for (WorldManifest.Entry e : entries) {
                    String h = e.sha256.toLowerCase(Locale.ROOT);
                    if (missingHashes.contains(h) && queued.add(h))
                        toSend.add(e);
                }

                long pending = 0L;
                for (WorldManifest.Entry e : toSend)
                    pending += e.size;
                SaveManagerMod.LOGGER.info("[SM] manual: server needs {} of {} blob(s), {} bytes",
                        toSend.size(), entries.size(), pending);

                ACTIVE.zipping = false;
                ACTIVE.bytes = 0L;
                ACTIVE.total = -1L;
                ACTIVE.lastTickNanos = System.nanoTime();
                ACTIVE.lastBytes = 0L;
                ACTIVE.speedBps = 0.0;

                if (!toSend.isEmpty()) {
                    networkManager.syncUpload(sessionId, toSend, (sent, total) -> {
                        ACTIVE.bytes = Math.max(0L, sent);
                        if (total > 0)
                            ACTIVE.total = total;
                        ACTIVE.updateSpeed();
                    }, () -> ACTIVE.cancelled);
                }

                ACTIVE.abortIfCancelled();

                JsonObject committed = networkManager.syncCommit(sessionId).join();
                if (committed.has("versionId")) {
                    SyncState.recordSuccess(worldName, committed.get("versionId").getAsString());
                    CloudPull.snapshotIfManual(worldDir, worldName);
                    SaveManagerMod.LOGGER.info("[SM] manual: COMMITTED version {} ({} file(s), pruned {})",
                            committed.get("versionId").getAsString(),
                            committed.has("fileCount") ? committed.get("fileCount").getAsInt() : -1,
                            committed.has("prunedVersions") ? committed.get("prunedVersions").getAsInt() : 0);
                }

                String localFolder = s.worldName;
                AutoSync.markClean(localFolder);
                WatchManager.clearPendingNotification(localFolder);
                WatchManager.updateLastKnown(localFolder, worldDir);

                ACTIVE.upActive = false;
                ACTIVE.zipping = false;
                final int sentCount = toSend.size();
                runOnActive(sc -> {
                    sc.localLoading = false;
                    String done;
                    if (parentVersionId == null)
                        done = "Uploaded \"" + worldName + "\"";
                    else if (sentCount > 0)
                        done = "Synced " + sentCount + (sentCount == 1 ? " changed file" : " changed files");
                    else
                        done = "Already up to date";
                    sc.toastManager.showSuccess(done);
                    sc.fetchLocalSaves();
                    sc.fetchCloudSaves();
                });
            } catch (Throwable ex) {
                Throwable cause = ex instanceof java.util.concurrent.CompletionException && ex.getCause() != null
                        ? ex.getCause()
                        : ex;
                ACTIVE.upActive = false;
                ACTIVE.zipping = false;

                if (cause instanceof java.util.concurrent.CancellationException) {
                    SaveManagerMod.LOGGER.info("[SM] manual: cancelled before commit, nothing was published");
                    runOnActive(sc -> {
                        sc.localLoading = false;
                        sc.toastManager.showInfo("Upload cancelled");
                    });
                    return;
                }

                if (cause instanceof ApiException api && api.isConflict()) {
                    String remote = api.field("head");
                    SyncState.markConflicted(worldName, remote);
                    SaveManagerMod.LOGGER.warn("[SM] manual: CONFLICT on '{}', remote head {}", worldName, remote);
                    runOnActive(sc -> {
                        sc.localLoading = false;
                        sc.promptConflict(s, worldName);
                    });
                    return;
                }

                String tooLarge = AutoSync.describe413(cause);
                if (tooLarge != null) {
                    SaveManagerMod.LOGGER.warn("[SM] manual: refused with 413 on '{}' - {}", worldName, cause.toString());
                    runOnActive(sc -> {
                        sc.localLoading = false;
                        sc.toastManager.showError(tooLarge);
                    });
                    return;
                }

                String msg = extractErrorMessage(cause);
                boolean versioned = isVersionedWorld(s.worldName);
                if (versioned) {
                    SaveManagerMod.LOGGER.warn("[SM] manual: delta FAILED on a synced world - {}", msg);
                    runOnActive(sc -> {
                        sc.localLoading = false;
                        sc.toastManager.showError(msg);
                    });
                    return;
                }

                SaveManagerMod.LOGGER.warn("[SM] manual: delta FAILED, falling back to full zip upload - {}", msg);
                runOnActive(sc -> sc.beginLegacyZipUpload(s));
            } finally {
                AutoSync.markTransferFinished();
                AutoSync.releaseManual();
            }
        }, "SaveManager-sync").start();
    }

    private static final String REPLACE_CLOUD = "Replace the cloud version with this copy";
    private static final String UPLOAD_AS_COPY = "Upload this copy as a separate world";

    private void promptConflict(LocalSave s, String worldName) {
        versionPopup = new VersionPickerPopup<>("\"" + worldName + "\" changed on another device",
                List.of(REPLACE_CLOUD, UPLOAD_AS_COPY), label -> label,
                choice -> {
                    versionPopup = null;
                    if (REPLACE_CLOUD.equals(choice)) {
                        String remote = SyncState.get(worldName).remoteHeadVersionId;
                        if (remote == null || remote.isEmpty()) {
                            toastManager.showError("Couldn't find the cloud version. Refresh and try again.");
                            return;
                        }
                        toastManager.showInfo("Replacing the cloud version of \"" + worldName + "\"");
                        beginDeltaSync(s, worldName, remote);
                        return;
                    }
                    String stamp = java.time.LocalDate.now().toString();
                    String copyName = worldName + " (conflict " + stamp + ")";
                    toastManager.showInfo("Uploading as \"" + copyName + "\"");
                    beginDeltaSync(s, copyName, null);
                },
                () -> versionPopup = null);
    }

    private boolean isVersionedWorld(String worldName) {
        if (SyncState.get(worldName).headVersionId != null)
            return true;
        for (CloudSave c : cloudSaves) {
            if (c.worldName != null && c.worldName.equals(worldName))
                return c.versioned;
        }
        return false;
    }

    private String headVersionFor(String worldName) {
        String known = SyncState.get(worldName).headVersionId;
        return known == null || known.isEmpty() ? null : known;
    }

    private void startUpload(Path zipFile, String worldName) {
        ACTIVE.zipping = false;
        ACTIVE.bytes = 0L;
        ACTIVE.total = -1L;
        ACTIVE.lastTickNanos = System.nanoTime();
        ACTIVE.lastBytes = 0L;
        ACTIVE.speedBps = 0.0;
        try {
            networkManager.uploadWorldSave(worldName, zipFile, (sent, total) -> {
                ACTIVE.bytes = Math.max(0L, sent);
                if (total > 0)
                    ACTIVE.total = total;
                ACTIVE.updateSpeed();
            }).whenComplete((json, err) -> {
                try { Files.deleteIfExists(zipFile); } catch (Throwable ignored) {}
                ACTIVE.upActive = false;
                ACTIVE.zipping = false;
                if (err != null) {
                    String msg = extractErrorMessage(err);
                    SaveManagerMod.LOGGER.warn("Upload failed - {}", msg);
                    runOnActive(sc -> {
                        sc.localLoading = false;
                        sc.toastManager.showError(msg);
                    });
                } else {
                    runOnActive(sc -> {
                        sc.localLoading = false;
                        sc.toastManager.showSuccess("Upload complete: " + worldName);
                        LocalSave uploaded = sc.localSaves.stream()
                                .filter(s -> s.worldName.equals(worldName)).findFirst().orElse(null);
                        if (uploaded != null)
                            WatchManager.updateLastKnown(worldName, uploaded.dir);
                        WatchManager.clearPendingNotification(worldName);
                        sc.fetchLocalSaves();
                        sc.fetchCloudSaves();
                    });
                }
            });
        } catch (Throwable t) {
            try { Files.deleteIfExists(zipFile); } catch (Throwable ignored) {}
            ACTIVE.upActive = false;
            runOnActive(sc -> {
                sc.localLoading = false;
                sc.toastManager.showError("Upload failed");
            });
        }
    }

    private void onDownload() {
        if (cloudSelectedIndex < 0 || cloudSelectedIndex >= cloudSaves.size())
            return;
        CloudSave s = cloudSaves.get(cloudSelectedIndex);
        Path savesDir = minecraft.gameDirectory.toPath().resolve("saves");
        try {
            Files.createDirectories(savesDir);
        } catch (Exception ignored) {
        }

        if (!s.versioned || !AccountState.isPremium()) {
            confirmDownload(s, savesDir, null);
            return;
        }

        cloudLoading = true;
        networkManager.syncVersions(s.worldName).whenComplete((arr, err) -> {
            List<CloudVersion> versions = new ArrayList<>();
            if (err == null && arr != null) {
                for (com.google.gson.JsonElement e : arr) {
                    if (e != null && e.isJsonObject())
                        versions.add(CloudVersion.from(e.getAsJsonObject()));
                }
            }
            for (CloudVersion v : versions) {
                if (v.isHead && v.versionId != null && !v.versionId.isEmpty())
                    s.headVersionId = v.versionId;
            }
            runOnActive(sc -> {
                sc.cloudLoading = false;
                if (versions.size() > 1)
                    sc.openVersionPopup(s, versions, savesDir);
                else
                    sc.confirmDownload(s, savesDir, null);
            });
        });
    }

    static final int UPDATE_DOT_SIZE = 6;

    static void drawUpdateDot(GuiGraphicsExtractor ctx, int x, int y) {
        ctx.fill(x, y, x + 6, y + 6, 0xFF1E0A0A);
        ctx.fill(x + 1, y + 1, x + 5, y + 5, 0xFFFF5555);
        ctx.fill(x + 1, y + 1, x + 2, y + 2, 0xFFFFAAAA);
        ctx.fill(x + 4, y + 4, x + 5, y + 5, 0xFFAA0000);
    }

    private void openVersionPopup(CloudSave s, List<CloudVersion> versions, Path savesDir) {
        versionPopup = new VersionPickerPopup<>("Which version of \"" + s.worldName + "\"?",
                versions, CloudVersion::label,
                v -> {
                    versionPopup = null;
                    if (v != null)
                        confirmDownload(s, savesDir, v.isHead ? null : v.versionId);
                },
                () -> versionPopup = null);
    }

    private void confirmDownload(CloudSave s, Path savesDir, String versionId) {
        String baseName = sanitizeFolderName(s.worldName);
        if (baseName.isEmpty())
            baseName = "world";
        Path target = savesDir.resolve(baseName);

        if (isWorldLocked(target)) {
            toastManager.showError("That world is open in another instance. Close it first.");
            return;
        }

        if (Files.exists(target)) {
            confirmPopup = new ConfirmPopup(this, "Overwrite Local Save?",
                    "A save named \"" + s.worldName + "\" already exists. Overwrite?",
                    () -> {
                        confirmPopup = null;
                        beginDownload(s, savesDir, versionId);
                    },
                    () -> confirmPopup = null, "Overwrite");
            return;
        }
        beginDownload(s, savesDir, versionId);
    }

    static boolean isWorldLocked(Path worldDir) {
        if (!Files.isDirectory(worldDir))
            return false;
        try {
            return net.minecraft.util.DirectoryLock.isLocked(worldDir);
        } catch (Exception e) {
            return false;
        }
    }

    private void beginDownload(CloudSave s, Path savesDir) {
        beginDownload(s, savesDir, null);
    }

    private void beginDownload(CloudSave s, Path savesDir, String versionId) {
        if (!AutoSync.tryAcquireForManual()) {
            String busy = AutoSync.syncingWorld();
            toastManager.showError("Still uploading \"" + (busy != null ? busy : s.worldName) + "\". Try again when it finishes.");
            return;
        }
        cloudLoading = true;
        Path tmpDir;
        try {
            Path tempBase = savesDir.resolve(".savemanager-temp");
            Files.createDirectories(tempBase);
            tmpDir = Files.createTempDirectory(tempBase, "savemanager-dl-");
        } catch (Exception e) {
            AutoSync.releaseManual();
            toastManager.showError("Failed to prepare temp dir");
            cloudLoading = false;
            return;
        }

        ACTIVE.reset(true, s.worldName);
        if (s.fileSizeBytes > 0)
            ACTIVE.total = s.fileSizeBytes;

        String fetchVersion = versionId != null ? versionId : s.headVersionId;
        var download = fetchVersion == null
                ? networkManager.downloadWorldSave(s.id, tmpDir, (downloaded, total) -> {
                    ACTIVE.bytes = Math.max(0L, downloaded);
                    if (total > 0)
                        ACTIVE.total = total;
                    ACTIVE.updateSpeed();
                }, () -> ACTIVE.cancelled)
                : networkManager.downloadVersion(fetchVersion, tmpDir, (downloaded, total) -> {
                    ACTIVE.bytes = Math.max(0L, downloaded);
                    if (total > 0)
                        ACTIVE.total = total;
                    ACTIVE.updateSpeed();
                }, () -> ACTIVE.cancelled);

        download.whenComplete((zipPath, err) -> {
            ACTIVE.dlActive = false;
            if (err != null) {
                AutoSync.releaseManual();
                Throwable dlCause = err instanceof java.util.concurrent.CompletionException && err.getCause() != null
                        ? err.getCause()
                        : err;
                if (dlCause instanceof java.util.concurrent.CancellationException) {
                    SaveManagerMod.LOGGER.info("[SM] download cancelled, the local world was not touched");
                    try { Files.deleteIfExists(tmpDir); } catch (Exception ignored) {}
                    runOnActive(sc -> {
                        sc.cloudLoading = false;
                        sc.toastManager.showInfo("Download cancelled");
                    });
                    return;
                }
                String msg = extractErrorMessage(err);
                SaveManagerMod.LOGGER.warn("Download failed - {}", msg);
                runOnActive(sc -> {
                    sc.cloudLoading = false;
                    sc.toastManager.showError(msg);
                });
                return;
            }
            ACTIVE.unzipping = true;
            String baseName = sanitizeFolderName(s.worldName);
            if (baseName.isEmpty())
                baseName = "world";
            try {
                installWorldZip(zipPath, savesDir, baseName, s.headVersionId, ACTIVE::abortIfCancelled);

                runOnActive(sc -> {
                    sc.toastManager.showSuccess(versionId == null
                            ? "Download complete"
                            : "Restored \"" + s.worldName + "\" from history");
                    sc.fetchLocalSaves();
                });
            } catch (java.util.concurrent.CancellationException cancel) {
                SaveManagerMod.LOGGER.info("[SM] download cancelled before the swap, the local world is unchanged");
                runOnActive(sc -> sc.toastManager.showInfo("Download cancelled"));
            } catch (Exception ex) {
                String msg = extractErrorMessage(ex);
                SaveManagerMod.LOGGER.warn("Unzip failed - {}", msg);
                runOnActive(sc -> sc.toastManager.showError(msg));
            } finally {
                try { Files.deleteIfExists(zipPath); } catch (Exception ignored) {}
                try { Files.deleteIfExists(tmpDir); } catch (Exception ignored) {}
                try { if (Files.exists(tmpDir)) deleteDirectoryRecursively(tmpDir); } catch (Exception ignored) {}
                ACTIVE.unzipping = false;
                AutoSync.releaseManual();
                runOnActive(sc -> sc.cloudLoading = false);
            }
        });
    }

    private void onDelete() {
        if (localSelectedIndex >= 0 && localSelectedIndex < localSaves.size()) {
            LocalSave s = localSaves.get(localSelectedIndex);
            confirmPopup = new ConfirmPopup(this, "Delete Local Save?",
                    "Are you sure you want to permanently delete \"" + safe(s.worldName) + "\"?",
                    () -> {
                        confirmPopup = null;
                        deleteLocalSave(s);
                    }, () -> confirmPopup = null, "Delete");
            return;
        }
        if (cloudSelectedIndex < 0 || cloudSelectedIndex >= cloudSaves.size())
            return;
        CloudSave s = cloudSaves.get(cloudSelectedIndex);
        confirmPopup = new ConfirmPopup(this, "Delete Cloud Save?",
                "Are you sure you want to permanently delete \"" + safe(s.worldName) + "\"?",
                () -> {
                    confirmPopup = null;
                    if (!AutoSync.tryAcquireForManual()) {
                        toastManager.showError("Still uploading. Try again when it finishes.");
                        return;
                    }
                    cloudLoading = true;
                    networkManager.deleteWorldSave(s.id).whenComplete((resp, err) -> runOnClient(() -> {
                        AutoSync.releaseManual();
                        if (err != null) {
                            String msg = extractErrorMessage(err);
                            SaveManagerMod.LOGGER.warn("Delete failed - {}", msg);
                            toastManager.showError(msg);
                            cloudLoading = false;
                            return;
                        }
                        if (s.worldName != null)
                            SyncState.forget(s.worldName);
                        toastManager.showSuccess("Deleted");
                        cloudLoading = false;
                        cloudSelectedIndex = -1;
                        fetchCloudSaves();
                    }));
                }, () -> confirmPopup = null, "Delete");
    }

    private void deleteLocalSave(LocalSave s) {
        if (isWorldLocked(s.dir)) {
            toastManager.showError("That world is open in another instance. Close it first.");
            return;
        }
        new Thread(() -> {
            try {
                deleteDirectoryRecursively(s.dir);
                runOnClient(() -> {
                    toastManager.showSuccess("Deleted");
                    localSelectedIndex = -1;
                    fetchLocalSaves();
                });
            } catch (Exception e) {
                String msg = extractErrorMessage(e);
                SaveManagerMod.LOGGER.warn("Local delete failed - {}", msg);
                runOnClient(() -> toastManager.showError(msg));
            }
        }, "SaveManager-delete").start();
    }

    private void triggerAutoUpload() {
        if (autoUploadWorld == null)
            return;
        for (int i = 0; i < localSaves.size(); i++) {
            if (localSaves.get(i).worldName.equals(autoUploadWorld)) {
                localSelectedIndex = i;
                autoUploadWorld = null;
                onUpload();
                return;
            }
        }
    }

    // ── Rendering ──

    @Override
    public void extractBackground(GuiGraphicsExtractor context, int mouseX, int mouseY, float delta) {
        if (ConfigManager.isSolidBackground()) {
            context.fill(0, 0, this.width, this.height, UITheme.Colors.BACKGROUND);
        } else {
            super.extractBackground(context, mouseX, mouseY, delta);
        }
    }

    @Override
    public void extractRenderState(@org.checkerframework.checker.nullness.qual.NonNull GuiGraphicsExtractor ctx,
            int mouseX,
            int mouseY, float delta) {
        super.extractRenderState(ctx, mouseX, mouseY, delta);
        updateButtonStates();
        boolean deleteDown = InputConstants.isKeyDown(InputConstants.KEY_DELETE);
        if (deleteDown && !wasDeleteDown && confirmPopup == null && versionPopup == null
                && deleteBtn != null && deleteBtn.active)
            onDelete();
        wasDeleteDown = deleteDown;
        int cx = this.width / 2;
        int titleY = UIDraw.flatContentY(UITheme.Dimensions.PADDING_SMALL + 1, UITheme.Dimensions.BUTTON_HEIGHT);
        UIDraw.centeredText(ctx, title, cx, titleY, UITheme.Colors.TEXT_HIGHLIGHT);

        if (quotaLoading) {
            quotaSpinner.setPosition(cx - quotaSpinner.getWidth() / 2, titleY + 12);
            quotaSpinner.extractRenderState(ctx, mouseX, mouseY, delta);
        } else {
            UIDraw.centeredText(ctx, java.util.Objects.requireNonNull(computeQuotaLine()), cx, titleY + 14,
                    UITheme.Colors.TEXT_MUTED);
        }
        renderPremiumHint(ctx, cx, titleY + 26);

        UIDraw.sectionHeader(ctx, "Local Saves", localPanelX, HEADER_Y, localPanelX + localPanelW);
        UIDraw.sectionHeader(ctx, "Cloud Saves", cloudPanelX, HEADER_Y, cloudPanelX + cloudPanelW);
        starTooltipText = null;
        renderSavePanel(ctx, mouseX, mouseY, delta, true);
        renderSavePanel(ctx, mouseX, mouseY, delta, false);
        if (starTooltipText != null) {
            ctx.setComponentTooltipForNextFrame(font,
                    List.of(Component.literal(starTooltipText)), mouseX, mouseY);
        }

        // Re-render action buttons on top of panels so they're always clickable
        uploadBtn.extractRenderState(ctx, mouseX, mouseY, delta);
        downloadBtn.extractRenderState(ctx, mouseX, mouseY, delta);
        deleteBtn.extractRenderState(ctx, mouseX, mouseY, delta);
        if (settingsBtn != null && com.choculaterie.util.UpdateChecker.available() != null)
            drawUpdateDot(ctx, settingsBtn.getX() + settingsBtn.getWidth() - 4, settingsBtn.getY() - 2);

        toastManager.render(ctx, delta, mouseX, mouseY);
        if (versionPopup != null)
            versionPopup.extractRenderState(ctx, mouseX, mouseY, delta);
        if (confirmPopup != null)
            confirmPopup.extractRenderState(ctx, mouseX, mouseY, delta);
    }

    private void renderSavePanel(GuiGraphicsExtractor ctx, int mouseX, int mouseY, float delta, boolean isLocal) {
        List<?> saves = isLocal ? localSaves : cloudSaves;
        ScrollBar scrollBar = isLocal ? localScrollBar : cloudScrollBar;
        int panelX = isLocal ? localPanelX : cloudPanelX;
        int panelW = isLocal ? localPanelW : cloudPanelW;
        int selectedIndex = isLocal ? localSelectedIndex : cloudSelectedIndex;
        int scrollOffset = isLocal ? localScrollOffset : cloudScrollOffset;

        int maxScroll = Math.max(0, saves.size() - visibleRows);
        scrollBar.setScrollData(saves.size() * ROW_HEIGHT, listH);
        if (maxScroll > 0)
            scrollBar.setScrollPercentage((double) scrollOffset / maxScroll);

        boolean blockHover = toastManager.isMouseOverToast(mouseX, mouseY) || confirmPopup != null
                || versionPopup != null;

        if (scrollBar.updateAndRender(ctx, mouseX, mouseY, delta, minecraft.getWindow().handle())) {
            int newOffset = (int) Math.round(scrollBar.getScrollPercentage() * maxScroll);
            if (isLocal)
                localScrollOffset = newOffset;
            else
                cloudScrollOffset = newOffset;
            scrollOffset = newOffset;
        }

        UIDraw.panel(ctx, panelX - 1, listY - 1, panelX + panelW + 1, listY + listH + 1,
                UITheme.Colors.FIELD_BG, UITheme.Colors.FIELD_BORDER);
        boolean loading = isLocal ? localLoading : cloudLoading;
        if (loading && saves.isEmpty()) {
            LoadingSpinner spinner = isLocal ? localSpinner : cloudSpinner;
            spinner.setPosition(panelX + (panelW - spinner.getWidth()) / 2, listY + (listH - spinner.getHeight()) / 2);
            spinner.extractRenderState(ctx, mouseX, mouseY, delta);
        }
        boolean pointerInList = !blockHover && mouseX >= panelX && mouseX < panelX + panelW
                && mouseY >= listY && mouseY < listY + listH;
        ctx.enableScissor(panelX, listY, panelX + panelW, listY + listH);
        int end = Math.min(scrollOffset + visibleRows + 1, saves.size());
        for (int i = scrollOffset; i < end; i++) {
            int ry = listY + (i - scrollOffset) * ROW_HEIGHT;

            String worldName, info;
            if (isLocal) {
                LocalSave s = (LocalSave) saves.get(i);
                if (s == null)
                    continue;
                worldName = s.worldName;
                info = formatBytes(s.sizeBytes) + " \u2022 " + shortDateMillis(s.lastModified);
            } else {
                CloudSave s = (CloudSave) saves.get(i);
                if (s == null)
                    continue;
                worldName = s.worldName;
                info = formatBytes(s.fileSizeBytes) + " \u2022 " + shortDate(s.updatedAt);
            }

            boolean rowHovered = pointerInList && mouseY >= ry && mouseY < ry + ROW_HEIGHT;
            if (isTransferring(worldName, isLocal)) {
                renderRowProgress(ctx, panelX, panelW, ry);
                info = transferInfo();
            } else if (i == selectedIndex) {
                ctx.fill(panelX, ry, panelX + panelW, ry + ROW_HEIGHT, UITheme.Colors.SURFACE_SELECTED);
                ctx.fill(panelX, ry, panelX + 2, ry + ROW_HEIGHT, UITheme.Colors.ACCENT);
            } else if (rowHovered) {
                ctx.fill(panelX, ry, panelX + panelW, ry + ROW_HEIGHT, UITheme.Colors.SURFACE_HOVER);
            }

            int textRight = isLocal ? panelW - STAR_SLOT - 4 : panelW - 6;
            int nameY = ry + (ROW_HEIGHT - (UITheme.Typography.CAP_HEIGHT * 2 + ROW_LINE_GAP)) / 2;
            UIDraw.text(ctx, UIDraw.ellipsize(java.util.Objects.requireNonNull(safe(worldName)), textRight),
                    panelX + 6, nameY, i == selectedIndex ? UITheme.Colors.TEXT_HIGHLIGHT : UITheme.Colors.TEXT_PRIMARY);
            UIDraw.text(ctx, UIDraw.ellipsize(java.util.Objects.requireNonNull(info), textRight),
                    panelX + 6, nameY + UITheme.Typography.CAP_HEIGHT + ROW_LINE_GAP, UITheme.Colors.TEXT_MUTED);
            if (isLocal) {
                boolean watching = WatchManager.isWatching(worldName);
                int starX = panelX + panelW - STAR_SLOT;
                boolean starHovered = pointerInList && mouseX >= starX && mouseX < panelX + panelW
                        && mouseY >= ry && mouseY < ry + ROW_HEIGHT;
                int starColor = watching ? UITheme.Palette.GOLD
                        : (starHovered ? UITheme.Colors.TEXT_PRIMARY : UITheme.Colors.TEXT_DISABLED);
                (watching ? UIIcon.STAR : UIIcon.STAR_EMPTY).drawCenteredIn(ctx, starX, ry, STAR_SLOT, ROW_HEIGHT, starColor);
                if (starHovered)
                    starTooltipText = watching ? "Remove from favorite" : "Add to favorite";
            }
        }
        ctx.disableScissor();
    }

    public static boolean isUploading() {
        return ACTIVE.upActive;
    }

    public static boolean isDownloading() {
        return ACTIVE.dlActive;
    }

    public static double transferProgress() {
        long total = ACTIVE.total, bytes = ACTIVE.bytes;
        return total > 0 ? Math.min(1.0, (double) bytes / total) : 0.0;
    }

    private boolean isTransferring(String worldName, boolean isLocal) {
        return ACTIVE.isActive() && worldName.equals(ACTIVE.worldName)
                && (isLocal ? ACTIVE.upActive : ACTIVE.dlActive);
    }

    private void renderRowProgress(GuiGraphicsExtractor ctx, int panelX, int panelW, int ry) {
        int top = ry, bot = ry + ROW_HEIGHT;
        ctx.fill(panelX, top, panelX + panelW, bot, UITheme.Colors.SURFACE_HOVER);
        long total = ACTIVE.total;
        if (total > 0) {
            double frac = Math.min(1.0, (double) ACTIVE.bytes / total);
            ctx.fill(panelX, top, panelX + (int) (panelW * frac), bot, UIDraw.withAlpha(UITheme.Colors.ACCENT, 0x60));
        }
    }

    private String transferInfo() {
        long bytes = ACTIVE.bytes, total = ACTIVE.total;
        if (bytes <= 0 || total <= 0)
            return ACTIVE.zipping ? "Zipping..." : ACTIVE.unzipping ? "Unzipping..." : "Preparing...";
        String prefix = ACTIVE.zipping ? "Zipping \u2022 " : ACTIVE.unzipping ? "Unzipping \u2022 " : "";
        String info = prefix + formatBytes(bytes) + " / " + formatBytes(total);
        double speed = ACTIVE.speedBps;
        if (speed > 1) {
            long etaSec = (long) Math.ceil(Math.max(0L, total - bytes) / Math.max(1.0, speed));
            info += " \u2022 " + formatBytes((long) speed) + "/s \u2022 ETA " + formatDuration(etaSec);
        }
        return info;
    }

    private static long lastStaleCheckMs;

    private static void clearStaleTransferState() {
        if (!ACTIVE.isActive())
            return;
        long now = System.currentTimeMillis();
        if (now - lastStaleCheckMs < 1000L)
            return;
        lastStaleCheckMs = now;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith("SaveManager-"))
                return;
        }
        SaveManagerMod.LOGGER.warn("[SM] clearing stale transfer state, no transfer thread is alive");
        ACTIVE.dlActive = false;
        ACTIVE.upActive = false;
        ACTIVE.zipping = false;
        ACTIVE.unzipping = false;
        ACTIVE.cancelled = false;
        AutoSync.releaseManualIfHeld();
    }

    private void cancelTransfer() {
        if (!ACTIVE.isActive() || ACTIVE.cancelled)
            return;
        ACTIVE.cancelled = true;
        toastManager.showInfo("Cancelling\u2026");
    }

    private void updateButtonStates() {
        clearStaleTransferState();
        boolean opActive = ACTIVE.isActive();
        boolean uploading = ACTIVE.upActive || ACTIVE.zipping;
        boolean downloading = ACTIVE.dlActive || ACTIVE.unzipping;
        boolean hasLocal = localSelectedIndex >= 0 && localSelectedIndex < localSaves.size();
        boolean hasCloud = cloudSelectedIndex >= 0 && cloudSelectedIndex < cloudSaves.size();
        if (uploadBtn != null) {
            uploadBtn.active = uploading ? !ACTIVE.cancelled : (hasLocal && !opActive);
            uploadBtn.setMessage(Component.literal(uploading ? "Cancel" : "Upload"));
            uploadBtn.setIcon(uploading ? UIIcon.CLOSE : UIIcon.UPLOAD).setStyle(uploading ? ButtonStyle.GRAY : ButtonStyle.PRIMARY);
        }
        if (downloadBtn != null) {
            downloadBtn.active = downloading ? !ACTIVE.cancelled : (hasCloud && !opActive);
            downloadBtn.setMessage(Component.literal(downloading ? "Cancel" : "Download"));
            downloadBtn.setIcon(downloading ? UIIcon.CLOSE : UIIcon.DOWNLOAD).setStyle(downloading ? ButtonStyle.GRAY : ButtonStyle.PRIMARY);
        }
        if (deleteBtn != null)
            deleteBtn.active = (hasLocal || hasCloud) && !opActive;
        if (refreshBtn != null)
            refreshBtn.active = !localLoading && !cloudLoading;
    }

    // ── Input handling ──

    @Override
    public boolean mouseClicked(
            net.minecraft.client.input.@org.checkerframework.checker.nullness.qual.NonNull MouseButtonEvent click,
            boolean doubleClick) {
        double mx = click.x(), my = click.y();
        if (confirmPopup != null)
            return confirmPopup.mouseClicked(click.x(), click.y(), click.button());
        if (versionPopup != null)
            return versionPopup.mouseClicked(click.x(), click.y(), click.button());
        if (toastManager.mouseClicked(click.x(), click.y()))
            return true;
        if (toastManager.isMouseOverToast(mx, my))
            return true;
        if (click.button() == InputConstants.MOUSE_BUTTON_LEFT && premiumHintX >= 0
                && mx >= premiumHintX && mx < premiumHintX + premiumHintW
                && my >= premiumHintY - 1 && my < premiumHintY + 9) {
            UIDraw.playClick();
            openPremiumPage();
            return true;
        }
        if (super.mouseClicked(click, false))
            return true;

        if (click.button() == InputConstants.MOUSE_BUTTON_LEFT && !localLoading && !cloudLoading && !ACTIVE.dlActive && !ACTIVE.upActive) {
            int idx = clickedRowIndex(mx, my, localPanelX, localPanelW, localScrollOffset, localSaves.size());
            if (idx >= 0) {
                int starX = localPanelX + localPanelW - STAR_SLOT;
                if (mx >= starX && mx < localPanelX + localPanelW) {
                    UIDraw.playClick();
                    LocalSave s = localSaves.get(idx);
                    boolean nowWatching = !WatchManager.isWatching(s.worldName);
                    WatchManager.setWatching(s.worldName, s.dir, nowWatching);
                    return true;
                }
                localSelectedIndex = idx;
                cloudSelectedIndex = -1;
                return true;
            }
            idx = clickedRowIndex(mx, my, cloudPanelX, cloudPanelW, cloudScrollOffset, cloudSaves.size());
            if (idx >= 0) {
                cloudSelectedIndex = idx;
                requestLockedVersions(cloudSaves.get(idx));
                localSelectedIndex = -1;
                return true;
            }
        }
        return false;
    }

    private int clickedRowIndex(double mx, double my, int panelX, int panelW, int scrollOffset, int count) {
        if (mx < panelX || mx >= panelX + panelW || my < listY || my >= listY + listH)
            return -1;
        int rowIdx = (int) ((my - listY) / ROW_HEIGHT) + scrollOffset;
        if (rowIdx < 0 || rowIdx >= count)
            return -1;
        int clickY = listY + ((rowIdx - scrollOffset) * ROW_HEIGHT);
        return (my >= clickY && my < clickY + ROW_HEIGHT) ? rowIdx : -1;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double h, double v) {
        if (confirmPopup != null && confirmPopup.mouseScrolled(mouseX, mouseY, h, v))
            return true;
        if (mouseX >= localPanelX && mouseX < localPanelX + localPanelW + 20) {
            localScrollOffset = clampScroll(localScrollOffset - (int) v, localSaves.size());
            return true;
        }
        if (mouseX >= cloudPanelX && mouseX < cloudPanelX + cloudPanelW + 20) {
            cloudScrollOffset = clampScroll(cloudScrollOffset - (int) v, cloudSaves.size());
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, h, v);
    }

    private int clampScroll(int offset, int count) {
        return Math.max(0, Math.min(Math.max(0, count - visibleRows), offset));
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return true;
    }

    @Override
    public void onClose() {
        if (confirmPopup != null) {
            confirmPopup = null;
            localLoading = false;
            cloudLoading = false;
        } else if (versionPopup != null) {
            versionPopup = null;
            cloudLoading = false;
            localLoading = false;
        } else {
            closeScreen();
        }
    }

    // ── Navigation & utilities ──

    private void closeScreen() {
        closed = true;
        activeScreen = null;
        autoUploadWorld = null;
        Screen dest;
        if (parent instanceof SelectWorldScreen) {
            Screen grandParent = ((SelectWorldScreenAccessor) parent).getParentScreen();
            dest = new SelectWorldScreen(java.util.Objects.requireNonNull(grandParent));
        } else {
            dest = new SelectWorldScreen(java.util.Objects.requireNonNull(ScreenUtils.resolveRootParent(parent)));
        }
        minecraft.gui.setScreen(dest);
    }

    private void openSavesFolder() {
        try {
            Path savesDir = minecraft.gameDirectory.toPath().resolve("saves");
            Files.createDirectories(savesDir);
            com.mojang.blaze3d.Blaze3D.openUri(java.util.Objects.requireNonNull(savesDir.toUri()));
        } catch (Exception e) {
            SaveManagerMod.LOGGER.warn("Failed to open saves folder - {}", extractErrorMessage(e));
            toastManager.showError("Failed to open saves folder");
        }
    }

    private void runOnClient(Runnable r) {
        if (minecraft != null)
            minecraft.execute(() -> {
                if (!closed)
                    r.run();
            });
    }

    private @org.checkerframework.checker.nullness.qual.NonNull String computeQuotaLine() {
        long used = usedBytes();
        return formatBytes(used) + " of " + quotaFormatted + " (" + formatBytes(Math.max(0L, quotaBytes - used))
                + " left)";
    }

    private long usedBytes() {
        if (serverUsedBytes >= 0L)
            return serverUsedBytes;
        return cloudSaves.stream().mapToLong(s -> Math.max(0L, s.fileSizeBytes)).sum();
    }

    private void requestLockedVersions(CloudSave s) {
        if (s == null || !s.versioned || AccountState.isPremium() || s.worldName == null)
            return;
        networkManager.syncVersions(s.worldName).whenComplete((arr, err) -> {
            if (err != null || arr == null)
                return;
            int locked = 0;
            for (com.google.gson.JsonElement e : arr) {
                if (e != null && e.isJsonObject() && e.getAsJsonObject().has("locked")
                        && e.getAsJsonObject().get("locked").getAsBoolean())
                    locked++;
            }
            LOCKED_VERSIONS.put(s.worldName, locked);
        });
    }

    private void renderPremiumHint(GuiGraphicsExtractor ctx, int cx, int y) {
        premiumHintX = -1;
        if (quotaLoading || AccountState.isPremium())
            return;
        String before = "", after;
        CloudSave sel = cloudSelectedIndex >= 0 && cloudSelectedIndex < cloudSaves.size() ? cloudSaves.get(cloudSelectedIndex) : null;
        Integer locked = sel != null ? LOCKED_VERSIONS.get(sel.worldName) : null;
        if (locked != null && locked > 0) {
            before = locked + (locked == 1 ? " older version" : " older versions") + " of this world "
                    + (locked == 1 ? "is" : "are") + " saved. Restore " + (locked == 1 ? "it" : "them") + " with ";
            after = ".";
        } else if (quotaBytes > 0 && usedBytes() >= quotaBytes * 8 / 10) {
            after = " gives you 15 GB of storage.";
        } else {
            return;
        }
        String word = "Premium";
        int wBefore = font.width(before), wWord = font.width(word);
        int startX = cx - (wBefore + wWord + font.width(after)) / 2;
        UIDraw.text(ctx, before, startX, y, UITheme.Colors.TEXT_MUTED);
        UIDraw.text(ctx, word, startX + wBefore, y, PREMIUM_ACCENT);
        UIDraw.text(ctx, after, startX + wBefore + wWord, y, UITheme.Colors.TEXT_MUTED);
        premiumHintX = startX + wBefore;
        premiumHintY = y;
        premiumHintW = wWord;
    }

    private static void openPremiumPage() {
        try {
            com.mojang.blaze3d.Blaze3D.openUri(new java.net.URI("https://choculaterie.com/premium"));
        } catch (Exception e) {
            SaveManagerMod.LOGGER.warn("[SM] premium link: failed to open - {}", e.toString());
        }
    }

    private static long parseQuotaBytes(String formatted) {
        if (formatted == null || formatted.isEmpty())
            return 5L * 1024L * 1024L * 1024L;
        try {
            String[] parts = formatted.trim().split("\\s+");
            if (parts.length >= 2) {
                double value = Double.parseDouble(parts[0]);
                long mult = switch (parts[1].toUpperCase()) {
                    case "B" -> 1L;
                    case "KB" -> 1024L;
                    case "MB" -> 1024L * 1024L;
                    case "GB" -> 1024L * 1024L * 1024L;
                    case "TB" -> 1024L * 1024L * 1024L * 1024L;
                    default -> 1024L * 1024L * 1024L;
                };
                return (long) (value * mult);
            }
        } catch (Exception ignored) {
        }
        return 5L * 1024L * 1024L * 1024L;
    }

    // ── File I/O helpers ──

    private static Path locateWorldRoot(Path extracted) throws IOException {
        if (Files.isRegularFile(extracted.resolve("level.dat")))
            return extracted;
        try (Stream<Path> kids = Files.list(extracted)) {
            for (Path kid : kids.toList()) {
                if (Files.isDirectory(kid) && Files.isRegularFile(kid.resolve("level.dat")))
                    return kid;
            }
        }
        return null;
    }

    private static String describeTree(Path dir) {
        try (Stream<Path> kids = Files.list(dir)) {
            List<String> names = kids.map(p -> p.getFileName().toString()
                    + (Files.isDirectory(p) ? "/" : "")).sorted().limit(12).toList();
            return names.isEmpty() ? "nothing" : String.join(", ", names);
        } catch (IOException e) {
            return "unreadable (" + e + ")";
        }
    }

    private static void unzipSmart(Path zipFile, Path targetBase) throws Exception {
        String root = detectSingleRootDir(zipFile);
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zipFile.toFile())) {
            var en = zf.entries();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry e = en.nextElement();
                if (e == null || e.isDirectory())
                    continue;
                String name = e.getName().replace('\\', '/');
                if (root != null && name.startsWith(root + "/"))
                    name = name.substring(root.length() + 1);
                if (name.isBlank())
                    continue;
                Path out = targetBase.resolve(name).normalize();
                if (!out.startsWith(targetBase))
                    throw new IllegalArgumentException("Blocked zip entry: " + name);
                Files.createDirectories(out.getParent());
                try (InputStream in = zf.getInputStream(e)) {
                    Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static String detectSingleRootDir(Path zipFile) throws Exception {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zipFile.toFile())) {
            String root = null;
            var en = zf.entries();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry entry = en.nextElement();
                if (entry == null)
                    continue;
                String name = entry.getName().replace('\\', '/');
                if (name.isBlank())
                    continue;
                String top = name.split("/", 2)[0];
                if (top.isBlank())
                    return null;
                if (root == null)
                    root = top;
                else if (!root.equals(top))
                    return null;
            }
            return root;
        }
    }

    private static Path zipWorld(Path worldDir, String worldName, Path tempRoot,
            java.util.function.LongConsumer onBytes) throws Exception {
        Path zip;
        try {
            Path parent = worldDir.getParent();
            Path dir = null;
            if (tempRoot != null) {
                try {
                    Files.createDirectories(tempRoot);
                    if (Files.isDirectory(tempRoot) && Files.isWritable(tempRoot))
                        dir = tempRoot;
                } catch (Exception ignored) {
                }
            }
            if (dir == null && parent != null && Files.isDirectory(parent) && Files.isWritable(parent))
                dir = parent;
            if (dir == null)
                throw new java.io.IOException("No writable temp directory for archive staging");
            zip = Files.createTempFile(dir, "savemanager-" + worldName + "-", ".zip");
        } catch (Exception e) {
            throw new java.io.IOException("Failed to create archive staging file", e);
        }
        try (var zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(zip, StandardOpenOption.WRITE))) {
            Files.walkFileTree(worldDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws java.io.IOException {
                    Path rel = worldDir.relativize(file);
                    if ("session.lock".equalsIgnoreCase(rel.getFileName().toString()))
                        return FileVisitResult.CONTINUE;
                    zos.putNextEntry(new java.util.zip.ZipEntry(rel.toString().replace('\\', '/')));
                    Files.copy(file, zos);
                    zos.closeEntry();
                    onBytes.accept(attrs.size());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            try {
                Files.deleteIfExists(zip);
            } catch (Exception ignored) {
            }
            throw e;
        }
        SaveManagerMod.LOGGER.info("Zip: created temp archive at {} (world={})", zip, worldName);
        return zip;
    }

    private static void keepDistantHorizonsData(Path oldWorld, Path newWorld) {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(oldWorld)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().startsWith("DistantHorizons"))
                    .forEach(files::add);
        } catch (Exception e) {
            SaveManagerMod.LOGGER.warn("[SM] download: could not look for Distant Horizons data - {}", e.toString());
            return;
        }
        for (Path f : files) {
            Path dest = newWorld.resolve(oldWorld.relativize(f).toString());
            try {
                if (Files.exists(dest))
                    continue;
                Files.createDirectories(dest.getParent());
                Files.move(f, dest);
                SaveManagerMod.LOGGER.info("[SM] download: kept {}", newWorld.relativize(dest));
            } catch (Exception e) {
                SaveManagerMod.LOGGER.warn("[SM] download: could not keep {} - {}", f.getFileName(), e.toString());
            }
        }
    }

    static void deleteDirectoryRecursively(Path dir) throws Exception {
        if (!Files.exists(dir))
            return;
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws java.io.IOException {
                Files.delete(f);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, java.io.IOException e) throws java.io.IOException {
                if (e != null)
                    throw e;
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    // ── JSON helpers ──

    private static JsonArray findArray(JsonObject obj, String... names) {
        for (String n : names) {
            if (!obj.has(n))
                continue;
            var e = obj.get(n);
            if (e != null && e.isJsonArray())
                return e.getAsJsonArray();
        }
        return null;
    }

    private static String getString(JsonObject obj, String... names) {
        for (String n : names) {
            if (!obj.has(n))
                continue;
            var e = obj.get(n);
            if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString())
                return e.getAsString();
        }
        return "";
    }

    private static long getLong(JsonObject obj, String... names) {
        for (String n : names) {
            if (!obj.has(n))
                continue;
            var e = obj.get(n);
            if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber())
                return e.getAsLong();
        }
        return 0L;
    }

    // ── Data classes ──

    static Path installWorldZip(Path zipPath, Path savesDir, String baseName, String headVersionId,
            Runnable abortCheck) throws Exception {
        Path stagedDir = null;
        try {
            Path work = savesDir.resolve(".savemanager-temp");
            Files.createDirectories(work);
            stagedDir = work.resolve(baseName + "-new-" + UUID.randomUUID());
            Files.createDirectories(stagedDir);
            unzipSmart(zipPath, stagedDir);

            abortCheck.run();

            Path worldRoot = locateWorldRoot(stagedDir);
            if (worldRoot == null) {
                SaveManagerMod.LOGGER.warn("[SM] download: no level.dat under {} - extracted {}",
                        stagedDir, describeTree(stagedDir));
                throw new IOException("That copy has no level.dat. Your save was left untouched.");
            }
            if (!worldRoot.equals(stagedDir)) {
                SaveManagerMod.LOGGER.info("[SM] download: archive was nested, using {}",
                        stagedDir.relativize(worldRoot));
                Path lifted = stagedDir.getParent().resolve(stagedDir.getFileName() + "-root");
                Files.move(worldRoot, lifted, StandardCopyOption.ATOMIC_MOVE);
                deleteDirectoryRecursively(stagedDir);
                stagedDir = lifted;
            }

            Path installed = installWorldDir(stagedDir, savesDir, baseName, headVersionId);
            stagedDir = null;
            return installed;
        } finally {
            if (stagedDir != null) {
                try { deleteDirectoryRecursively(stagedDir); } catch (Exception ignored) {}
            }
        }
    }

    static Path installWorldDir(Path stagedDir, Path savesDir, String baseName, String headVersionId)
            throws Exception {
        if (!Files.isRegularFile(stagedDir.resolve("level.dat")))
            throw new IOException("That copy has no level.dat. Your save was left untouched.");
        Path targetBase = savesDir.resolve(baseName);
        Path work = savesDir.resolve(".savemanager-temp");
        Path displaced = null;
        try {
            if (Files.exists(targetBase)) {
                displaced = work.resolve(baseName + "-old-" + UUID.randomUUID());
                Files.move(targetBase, displaced, StandardCopyOption.ATOMIC_MOVE);
            }
            try {
                Files.move(stagedDir, targetBase, StandardCopyOption.ATOMIC_MOVE);
                stagedDir = null;
            } catch (IOException swapFailed) {
                if (displaced != null && !Files.exists(targetBase)) {
                    Files.move(displaced, targetBase, StandardCopyOption.ATOMIC_MOVE);
                    displaced = null;
                }
                throw swapFailed;
            }
            if (displaced != null)
                keepDistantHorizonsData(displaced, targetBase);

            String folder = targetBase.getFileName().toString();
            boolean hasCloudHead = headVersionId != null && !headVersionId.isEmpty();
            if (hasCloudHead || SyncState.isConflicted(folder) || SyncState.get(folder).headVersionId != null) {
                AutoSync.discardStaging(folder);
                SyncState.clearConflict(folder, hasCloudHead ? headVersionId : null);
            }
            CloudPull.snapshotIfManual(targetBase, folder);
            WatchManager.updateLastKnown(folder, targetBase);
            return targetBase;
        } finally {
            if (stagedDir != null) {
                try { deleteDirectoryRecursively(stagedDir); } catch (Exception ignored) {}
            }
            if (displaced != null) {
                try { deleteDirectoryRecursively(displaced); } catch (Exception ignored) {}
            }
        }
    }

    static class LocalSave {
        final Path dir;
        final String worldName;
        final long sizeBytes;
        final long lastModified;

        LocalSave(Path dir, String worldName, long sizeBytes, long lastModified) {
            this.dir = dir;
            this.worldName = worldName;
            this.sizeBytes = sizeBytes;
            this.lastModified = lastModified;
        }

        static LocalSave fromDir(Path dir) {
            String name = dir.getFileName() != null ? dir.getFileName().toString() : dir.toString();
            long lm = 0L;
            try {
                lm = Files.getLastModifiedTime(dir).toMillis();
            } catch (Exception ignored) {
            }
            long size = 0L;
            try {
                size = computeDirSize(dir);
            } catch (Exception ignored) {
            }
            return new LocalSave(dir, name, size, lm);
        }

        static long computeDirSize(Path dir) throws Exception {
            final long[] sum = { 0L };
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    try {
                        sum[0] += Files.size(f);
                    } catch (Exception ignored) {
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            return sum[0];
        }
    }

    static class CloudVersion {
        String versionId, createdAt;
        int fileCount;
        long totalBytes;
        boolean isHead;

        static CloudVersion from(JsonObject o) {
            CloudVersion v = new CloudVersion();
            v.versionId = getString(o, "versionId", "id");
            v.createdAt = getString(o, "createdAt", "created");
            v.fileCount = (int) getLong(o, "fileCount");
            v.totalBytes = getLong(o, "totalBytes", "sizeBytes", "size");
            v.isHead = o.has("isHead") && o.get("isHead").getAsBoolean();
            return v;
        }

        String label() {
            String when = shortDate(createdAt);
            return (isHead ? "Current \u2022 " : "") + when
                    + " \u2022 " + fileCount + " files \u2022 " + formatBytes(totalBytes);
        }
    }

    static class CloudSave {
        String id, worldName, createdAt, updatedAt;
        long fileSizeBytes;
        String headVersionId;
        boolean versioned;

        static CloudSave from(JsonObject o) {
            CloudSave s = new CloudSave();
            s.id = getString(o, "id", "saveId", "guid");
            s.worldName = getString(o, "worldName", "name", "world", "title");
            s.fileSizeBytes = getLong(o, "sizeBytes", "fileSizeBytes", "fileSize", "size", "bytes");
            s.createdAt = getString(o, "createdAt", "created", "created_on");
            s.updatedAt = getString(o, "updatedAt", "updated", "updated_on", "lastModified");
            s.headVersionId = getString(o, "headVersionId");
            s.versioned = "Versioned".equalsIgnoreCase(getString(o, "storageMode"));
            return s;
        }
    }
}

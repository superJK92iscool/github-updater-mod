package com.superJK92.githubupdater;

import net.minecraftforge.fml.relauncher.IFMLLoadingPlugin;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Map;

@IFMLLoadingPlugin.SortingIndex(value = -1000)
public class GitHubUpdaterCoreMod implements IFMLLoadingPlugin {
    private static final Logger LOGGER = LogManager.getLogger("GitHubUpdater");

    private static final String[][] GITHUB_MODS = {
        {"ExCompressum_1.12.2-3.0.0.jar", "ExCompressum_1.12.2-3.0.0.jar"},
        {"JEIFishingLoot-1.0.0.jar", "JEIFishingLoot-1.0.0.jar"},
        {"Sync-1.12.2-cleanroom.jar", "Sync-1.12.2-cleanroom.jar"},
        {"TinkerSkyblock-1.12.2.jar", "TinkerSkyblock-1.12.2.jar"},
        {"extrautils2-1.12.2.jar", "extrautils2-1.12.2.jar"},
        {"packcompanion.jar", "packcompanion.jar"},
        {"pebbledrop.jar", "pebbledrop.jar"},
        {"skyspawnfix.jar", "pebbledrop.jar"}
    };

    private static final String REPO_BASE_URL = "https://raw.githubusercontent.com/superJK92iscool/mc-mods/main/";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;

    static {
        // Wrap EVERYTHING so a bad config row or a network hiccup can never abort
        // class init. If this block throws, the loader treats the jar as a plain
        // "non-mod file" and silently skips the whole updater - which is the exact
        // failure that is so hard to diagnose.
        try {
            LOGGER.info("==================== GitHubUpdater ====================");
            LOGGER.info("[GitHubUpdater] Checking for custom mod updates from GitHub...");
            LOGGER.info("[GitHubUpdater] Repo base URL : {}", REPO_BASE_URL);
            LOGGER.info("[GitHubUpdater] Working dir    : {}", new File(".").getAbsolutePath());
            LOGGER.info("[GitHubUpdater] {} mod entr{} configured.",
                GITHUB_MODS.length, GITHUB_MODS.length == 1 ? "y" : "ies");

            int updated = 0, failed = 0, skipped = 0;
            for (int i = 0; i < GITHUB_MODS.length; i++) {
                String[] entry = GITHUB_MODS[i];

                // ---- validate the row before touching entry[1] ----
                if (entry == null || entry.length == 0) {
                    LOGGER.error("[GitHubUpdater] Entry #{} is empty - skipping. "
                        + "Each row needs {{\"remoteName.jar\", \"localName.jar\"}}.", i);
                    skipped++;
                    continue;
                }
                String remote = entry[0];
                if (remote == null || remote.trim().isEmpty()) {
                    LOGGER.error("[GitHubUpdater] Entry #{} has a blank remote filename - skipping.", i);
                    skipped++;
                    continue;
                }
                String local;
                if (entry.length >= 2 && entry[1] != null && !entry[1].trim().isEmpty()) {
                    local = entry[1];
                } else {
                    // Tolerate a single-element row instead of throwing ArrayIndexOutOfBounds.
                    local = remote;
                    LOGGER.warn("[GitHubUpdater] Entry #{} ('{}') has no local name - "
                            + "defaulting local to the remote filename. "
                            + "Add a second element to silence this: {{\"{}\", \"{}\"}}.",
                        i, remote, remote, remote);
                }
                if (entry.length > 2) {
                    LOGGER.warn("[GitHubUpdater] Entry #{} ('{}') has {} elements; "
                        + "only the first two are used.", i, remote, entry.length);
                }

                if (downloadMod(remote, local)) {
                    updated++;
                } else {
                    failed++;
                }
            }

            LOGGER.info("[GitHubUpdater] Finished: {} updated, {} failed, {} skipped (of {} configured).",
                updated, failed, skipped, GITHUB_MODS.length);
            LOGGER.info("=======================================================");
        } catch (Throwable t) {
            LOGGER.error("[GitHubUpdater] Unexpected error during update check - "
                + "continuing load without updating.", t);
        }
    }

    private static boolean downloadMod(String remoteFileName, String localPath) {
        // NOTE: target path kept identical to the original (relative to the working
        // dir) so this matches your setup that was already working. The absolute
        // path is logged below so you can always see exactly where a file landed.
        File targetFile = new File(localPath);
        String fileUrl = REPO_BASE_URL + remoteFileName;
        long start = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            LOGGER.info("[GitHubUpdater] Fetching '{}'...", remoteFileName);
            LOGGER.debug("[GitHubUpdater]   URL    : {}", fileUrl);
            LOGGER.debug("[GitHubUpdater]   Target : {}", targetFile.getAbsolutePath());

            File parentDir = targetFile.getParentFile();
            if (parentDir != null && !parentDir.exists()) {
                if (parentDir.mkdirs()) {
                    LOGGER.debug("[GitHubUpdater]   Created directory {}", parentDir.getAbsolutePath());
                } else {
                    LOGGER.warn("[GitHubUpdater]   Could not create directory {}", parentDir.getAbsolutePath());
                }
            }

            URL url = new URL(fileUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "GitHubUpdater");

            int code = conn.getResponseCode();
            long reported = conn.getContentLengthLong();
            LOGGER.debug("[GitHubUpdater]   HTTP {} ({} bytes reported)", code, reported);

            if (code != HttpURLConnection.HTTP_OK) {
                LOGGER.error("[GitHubUpdater] FAILED '{}' - server returned HTTP {}. "
                    + "Check that the file exists at {}", remoteFileName, code, fileUrl);
                return false;
            }

            long bytes;
            try (InputStream in = conn.getInputStream()) {
                bytes = Files.copy(in, targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            long ms = System.currentTimeMillis() - start;
            LOGGER.info("[GitHubUpdater] OK     '{}' -> {} ({} bytes in {} ms)",
                remoteFileName, targetFile.getPath(), bytes, ms);
            return true;
        } catch (Exception e) {
            // Log the full stack trace (not just getMessage) so timeouts, DNS,
            // SSL, and IO errors are all distinguishable in the log.
            LOGGER.error("[GitHubUpdater] FAILED '{}' -> {}: {}",
                remoteFileName, targetFile.getPath(), e.toString(), e);
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    @Override
    public String[] getASMTransformerClass() { return new String[0]; }
    @Override
    public String getModContainerClass() { return null; }
    @Override
    public String getSetupClass() { return null; }
    @Override
    public void injectData(Map<String, Object> data) {}
    @Override
    public String getAccessTransformerClass() { return null; }
}

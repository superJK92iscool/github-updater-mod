package com.superJK92.githubupdater;

import net.minecraftforge.fml.relauncher.IFMLLoadingPlugin;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.lang.management.ManagementFactory;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
        {"skyspawnfix.jar", "skyspawnfix.jar"}
    };

    private static final String REPO_BASE_URL = "https://raw.githubusercontent.com/superJK92iscool/mc-mods/main/";
    // Downloaded jars must land in the "mods" folder so the loader picks them up.
    // Relative to the game's working directory (the instance folder).
    private static final String MODS_DIR = "mods";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;

    // When a mod is actually added/changed, the loader has already scanned the
    // mods folder, so it won't load until a restart. If true, we offer the user
    // a restart. Set to false to never prompt/restart (updates load next launch).
    private static final boolean OFFER_RESTART_ON_CHANGE = true;

    // Marker file written only when we actually relaunch, so the restarted
    // instance knows not to prompt/restart again (prevents any restart loop).
    private static final String RESTART_MARKER = ".githubupdater_restart";

    // downloadMod outcomes.
    private static final int DL_FAILED = 0;
    private static final int DL_UNCHANGED = 1;
    private static final int DL_CHANGED = 2;

    /*
     * Static initializer: runs once, early, the first time the loader touches
     * this coremod class. It downloads each configured mod into the mods folder,
     * and - because the loader scans that folder BEFORE this code runs - offers
     * a restart when a mod was actually added or changed, so the new content can
     * be picked up.
     *
     * EVERYTHING is wrapped in try/catch(Throwable): if this block throws, the
     * loader gives up on the class and treats the jar as a plain "non-mod file",
     * silently skipping the whole updater. Swallowing errors keeps the game loading.
     */
    static {
        try {
            LOGGER.info("==================== GitHubUpdater ====================");
            LOGGER.info("[GitHubUpdater] Checking for custom mod updates from GitHub...");
            LOGGER.info("[GitHubUpdater] Repo base URL : {}", REPO_BASE_URL);
            LOGGER.info("[GitHubUpdater] Working dir    : {}", new File(".").getAbsolutePath());
            LOGGER.info("[GitHubUpdater] {} mod entr{} configured.",
                GITHUB_MODS.length, GITHUB_MODS.length == 1 ? "y" : "ies");

            // Make sure the mods folder exists, and see whether we just came back
            // from a self-restart (if so, consume the marker and don't restart again).
            File modsDir = new File(MODS_DIR);
            modsDir.mkdirs();
            File marker = new File(modsDir, RESTART_MARKER);
            boolean justRestarted = marker.exists();
            if (justRestarted) {
                marker.delete();
                LOGGER.info("[GitHubUpdater] Resumed after an updater restart.");
            }

            int downloaded = 0, changed = 0, failed = 0, skipped = 0;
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

                switch (downloadMod(remote, local)) {
                    case DL_CHANGED:   downloaded++; changed++; break;
                    case DL_UNCHANGED: downloaded++;            break;
                    default:           failed++;                break;
                }
            }

            LOGGER.info("[GitHubUpdater] Finished: {} ok ({} new/updated), {} failed, {} skipped (of {} configured).",
                downloaded, changed, failed, skipped, GITHUB_MODS.length);
            LOGGER.info("=======================================================");

            // Newly added/changed mods arrived AFTER the loader scanned the mods
            // folder, so they won't load until a restart. Offer one - but never
            // if we just restarted (avoids a loop) or if disabled.
            if (changed > 0 && OFFER_RESTART_ON_CHANGE && !justRestarted) {
                offerRestart(changed, marker);
            } else if (changed > 0 && justRestarted) {
                LOGGER.warn("[GitHubUpdater] {} mod(s) still changed right after a restart - "
                    + "not restarting again to avoid a loop.", changed);
            }
        } catch (Throwable t) {
            LOGGER.error("[GitHubUpdater] Unexpected error during update check - "
                + "continuing load without updating.", t);
        }
    }

    /**
     * Downloads one file from the GitHub repo into the mods folder, writing to a
     * temp file first and only replacing the real file if the contents differ.
     *
     * @param remoteFileName the file's name in the repo, appended to REPO_BASE_URL.
     * @param localPath      the name (or sub-path) to save it as inside the mods folder.
     * @return {@link #DL_CHANGED} if the file was added or its bytes changed,
     *         {@link #DL_UNCHANGED} if it already matched, or {@link #DL_FAILED}
     *         on any HTTP/IO error (errors are logged, never thrown).
     */
    private static int downloadMod(String remoteFileName, String localPath) {
        File targetFile = new File(MODS_DIR, localPath);
        File tmpFile = new File(targetFile.getParentFile(), targetFile.getName() + ".gudownload");
        String fileUrl = REPO_BASE_URL + remoteFileName;
        long start = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            LOGGER.info("[GitHubUpdater] Fetching '{}'...", remoteFileName);
            LOGGER.debug("[GitHubUpdater]   URL    : {}", fileUrl);
            LOGGER.debug("[GitHubUpdater]   Target : {}", targetFile.getAbsolutePath());

            File parentDir = targetFile.getParentFile();
            if (parentDir != null && !parentDir.exists()) {
                parentDir.mkdirs();
            }

            URL url = new URL(fileUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "GitHubUpdater");

            int code = conn.getResponseCode();
            LOGGER.debug("[GitHubUpdater]   HTTP {} ({} bytes reported)", code, conn.getContentLengthLong());
            if (code != HttpURLConnection.HTTP_OK) {
                LOGGER.error("[GitHubUpdater] FAILED '{}' - server returned HTTP {}. "
                    + "Check that the file exists at {}", remoteFileName, code, fileUrl);
                return DL_FAILED;
            }

            // Download to a temp file so a half-download never clobbers a good jar.
            try (InputStream in = conn.getInputStream()) {
                Files.copy(in, tmpFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            // Compare with what's already there; only replace if it actually differs.
            boolean isNew = !targetFile.exists();
            boolean differs = isNew || !sha256(tmpFile).equals(sha256(targetFile));
            long bytes = tmpFile.length();
            long ms = System.currentTimeMillis() - start;

            if (!differs) {
                Files.deleteIfExists(tmpFile.toPath());
                LOGGER.info("[GitHubUpdater] OK     '{}' -> {} (unchanged, {} ms)",
                    remoteFileName, targetFile.getPath(), ms);
                return DL_UNCHANGED;
            }

            Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            LOGGER.info("[GitHubUpdater] {} '{}' -> {} ({} bytes in {} ms)",
                isNew ? "NEW   " : "UPDATED", remoteFileName, targetFile.getPath(), bytes, ms);
            return DL_CHANGED;
        } catch (Exception e) {
            LOGGER.error("[GitHubUpdater] FAILED '{}' -> {}: {}",
                remoteFileName, targetFile.getPath(), e.toString(), e);
            return DL_FAILED;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
            // Clean up a leftover temp file if anything went wrong mid-way.
            try { Files.deleteIfExists(tmpFile.toPath()); } catch (IOException ignored) { }
        }
    }

    /** Computes the SHA-256 of a file as a hex string, for change detection. */
    private static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file.toPath())) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /**
     * Asks the player whether to restart now so the freshly downloaded mods load.
     * On a headless (server) environment there is no one to ask, so it just logs
     * that a restart is needed. Any failure here is swallowed so the game keeps loading.
     */
    private static void offerRestart(int changedCount, File marker) {
        try {
            if (java.awt.GraphicsEnvironment.isHeadless()) {
                LOGGER.warn("[GitHubUpdater] {} mod(s) were added/updated. This is a headless/server "
                    + "environment, so no prompt was shown - please restart for them to load.", changedCount);
                return;
            }

            final String message = changedCount + " custom mod(s) were downloaded or updated.\n"
                + "They will only load after the game restarts.\n\nRestart now?";
            final int[] choice = { javax.swing.JOptionPane.NO_OPTION };

            // Show the dialog ON the Swing event thread (showing it directly on the
            // LaunchWrapper 'main' thread this early tends to hang / not paint), and
            // parent it to a tiny always-on-top frame so it comes up in FRONT of the
            // splash screen instead of hiding behind it and looking like a freeze.
            Runnable ask = () -> {
                javax.swing.JFrame anchor = new javax.swing.JFrame();
                try {
                    anchor.setAlwaysOnTop(true);
                    anchor.setUndecorated(true);
                    anchor.setLocationRelativeTo(null);
                    anchor.setVisible(true);
                    anchor.toFront();
                    anchor.requestFocus();
                    choice[0] = javax.swing.JOptionPane.showConfirmDialog(
                        anchor, message, "GitHub Updater - Updates Available",
                        javax.swing.JOptionPane.YES_NO_OPTION,
                        javax.swing.JOptionPane.QUESTION_MESSAGE);
                } finally {
                    anchor.dispose();
                }
            };

            if (javax.swing.SwingUtilities.isEventDispatchThread()) {
                ask.run();
            } else {
                javax.swing.SwingUtilities.invokeAndWait(ask);
            }

            if (choice[0] == javax.swing.JOptionPane.YES_OPTION) {
                restart(marker);
            } else {
                LOGGER.warn("[GitHubUpdater] User declined restart; "
                    + "updated mods will load on the next launch.");
            }
        } catch (Throwable t) {
            LOGGER.error("[GitHubUpdater] Could not show the restart prompt; "
                + "updated mods will load on the next launch.", t);
        }
    }

    /**
     * Relaunches the game by rebuilding this JVM's own launch command, starting it,
     * and WAITING for it - the same approach Cleanroom Relauncher uses. Because this
     * process stays alive (blocked on the child) and shares its console, the launcher
     * keeps tracking a live process and never sees an untracked orphan. When the new
     * game closes, this wrapper exits with the same code.
     *
     * (My earlier attempt used ProcessHandle.arguments(), which is empty on many
     * JVMs - it relaunched java with no classpath/main class, so nothing happened.)
     */
    private static void restart(File marker) {
        try {
            List<String> command = buildRelaunchCommand();
            if (command == null) {
                LOGGER.warn("[GitHubUpdater] Could not rebuild the launch command; asking for a manual restart.");
                manualRestartNotice(marker);
                return;
            }

            // Mark so the relaunched instance won't prompt/restart again.
            try { marker.createNewFile(); } catch (IOException ignored) { }

            LOGGER.info("[GitHubUpdater] Relaunching game ({} args):", command.size());
            boolean redactNext = false;
            for (String arg : command) {
                if (redactNext) {
                    LOGGER.info("[GitHubUpdater]   [REDACTED]");
                    redactNext = false;
                } else {
                    LOGGER.info("[GitHubUpdater]   {}", arg);
                    redactNext = "--accessToken".equals(arg);
                }
            }

            Process child = new ProcessBuilder(command)
                .inheritIO()   // share this console so the launcher keeps reading output
                .start();

            // Stay alive and wait, exactly like Cleanroom Relauncher, so the launcher
            // still sees a running process. Exit with the game's own exit code.
            int code = child.waitFor();
            LOGGER.info("[GitHubUpdater] Relaunched game exited with code {}; exiting wrapper.", code);
            System.exit(code);
        } catch (Throwable t) {
            LOGGER.error("[GitHubUpdater] Automatic restart failed; asking for a manual restart.", t);
            manualRestartNotice(marker);
        }
    }

    /**
     * Rebuilds the command that started THIS JVM, the way Cleanroom Relauncher does:
     * java binary + this process's JVM args + classpath + main class + game args.
     * Returns null if the essentials can't be read.
     */
    private static List<String> buildRelaunchCommand() {
        String javaHome = System.getProperty("java.home");
        String classpath = System.getProperty("java.class.path", "");
        String sunCommand = System.getProperty("sun.java.command", "");
        if (javaHome == null || classpath.isEmpty() || sunCommand.isEmpty()) {
            LOGGER.warn("[GitHubUpdater] Missing java.home/java.class.path/sun.java.command; cannot rebuild command.");
            return null;
        }

        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        String javaBin = javaHome + File.separator + "bin" + File.separator + (windows ? "java.exe" : "java");

        List<String> command = new ArrayList<>();
        command.add(javaBin);

        // JVM args this process was started with (-Xmx, -XX:..., -D..., etc.).
        command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());

        command.add("-cp");
        command.add(classpath);

        // Main class = first token of sun.java.command (a class name, never has spaces).
        String mainClass = sunCommand.split("\\s+", 2)[0];
        command.add(mainClass);

        // Game args: prefer LaunchWrapper's parsed arg map (space-safe - the game dir
        // path can contain spaces), else fall back to splitting sun.java.command.
        List<String> gameArgs = gameArgsFromBlackboard();
        if (gameArgs != null && !gameArgs.isEmpty()) {
            command.addAll(gameArgs);
        } else {
            String rest = sunCommand.length() > mainClass.length()
                ? sunCommand.substring(mainClass.length()).trim() : "";
            if (!rest.isEmpty()) {
                LOGGER.warn("[GitHubUpdater] LaunchWrapper arg map unavailable; splitting sun.java.command "
                    + "(paths containing spaces may be mangled).");
                command.addAll(Arrays.asList(rest.split("\\s+")));
            }
        }

        // Ensure the FML tweaker is present so Forge/Cleanroom boots normally; the
        // other tweakers cascade from the mods themselves, as on a normal launch.
        if (!command.contains("--tweakClass")) {
            command.add("--tweakClass");
            command.add("net.minecraftforge.fml.common.launcher.FMLTweaker");
        }
        return command;
    }

    /**
     * Reads the game launch arguments from LaunchWrapper's blackboard via reflection,
     * so values containing spaces (like the game directory) stay intact. Returns null
     * if the blackboard isn't available.
     */
    @SuppressWarnings("unchecked")
    private static List<String> gameArgsFromBlackboard() {
        try {
            Class<?> launchClass = Class.forName("net.minecraft.launchwrapper.Launch");
            Map<String, Object> blackboard =
                (Map<String, Object>) launchClass.getField("blackboard").get(null);
            if (blackboard == null) {
                return null;
            }
            Object raw = blackboard.get("launchArgs");
            if (!(raw instanceof Map)) {
                return null;
            }
            Map<String, String> launchArgs = (Map<String, String>) raw;
            List<String> args = new ArrayList<>();
            for (Map.Entry<String, String> e : launchArgs.entrySet()) {
                args.add(e.getKey());
                if (e.getValue() != null) {
                    args.add(e.getValue());
                }
            }
            return args.isEmpty() ? null : args;
        } catch (Throwable t) {
            LOGGER.debug("[GitHubUpdater] LaunchWrapper blackboard not available: {}", t.toString());
            return null;
        }
    }

    /** Falls back to telling the player to relaunch themselves, then closes the game. */
    private static void manualRestartNotice(File marker) {
        // Don't leave the marker behind if we didn't actually relaunch.
        try { Files.deleteIfExists(marker.toPath()); } catch (IOException ignored) { }
        try {
            if (!java.awt.GraphicsEnvironment.isHeadless()) {
                javax.swing.JOptionPane.showMessageDialog(null,
                    "Please close the game and start it again so the updated mods load.",
                    "GitHub Updater", javax.swing.JOptionPane.INFORMATION_MESSAGE);
            }
        } catch (Throwable ignored) { }
        System.exit(0);
    }

    // ---------------------------------------------------------------------
    // IFMLLoadingPlugin contract methods.
    //
    // This coremod does no bytecode transformation - all the real work happens
    // in the static initializer above. These methods exist only to satisfy the
    // interface, so they return empty/null ("nothing to do").
    // ---------------------------------------------------------------------

    /** @return the ASM transformer classes to run. None here, so an empty array. */
    @Override
    public String[] getASMTransformerClass() { return new String[0]; }

    /** @return an optional mod-container class. Not used, so null. */
    @Override
    public String getModContainerClass() { return null; }

    /** @return an optional setup/call-back class run during loading. Not used, so null. */
    @Override
    public String getSetupClass() { return null; }

    /** Receives loader-provided data (run location, obfuscation flags, etc.). Unused here. */
    @Override
    public void injectData(Map<String, Object> data) {}

    /** @return an optional access-transformer class. Not used, so null. */
    @Override
    public String getAccessTransformerClass() { return null; }
}

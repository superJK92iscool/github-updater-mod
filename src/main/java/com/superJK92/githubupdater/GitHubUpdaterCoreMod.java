package com.superJK92.githubupdater;

import net.minecraftforge.fml.relauncher.IFMLLoadingPlugin;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Point;
import java.awt.RenderingHints;
import java.awt.SecondaryLoop;
import java.awt.Toolkit;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.RoundRectangle2D;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import javax.swing.plaf.basic.BasicProgressBarUI;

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
        {"skyspawnfix.jar", "skyspawnfix.jar"},
        {"TIABS-1.12.2.jar", "TIABS-1.12.2.jar"},
        {"ae2-uel-1.12.2.jar", "ae2-uel-1.12.2.jar"},
        {"mgusawfix-1.12.2-1.0.0.jar","mgusawfix-1.12.2-1.0.0.jar"}
    };

    private static final String REPO_BASE_URL = "https://raw.githubusercontent.com/superJK92iscool/mc-mods/main/";
    private static final String MODS_DIR = "mods";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;

    private static final boolean OFFER_RESTART_ON_CHANGE = true;
    private static final String RESTART_MARKER = ".githubupdater_restart";
    private static final String THEME_PREF = ".githubupdater_theme";

    private static final int DL_FAILED = 0;
    private static final int DL_UNCHANGED = 1;
    private static final int DL_CHANGED = 2;

    private static volatile ProgressUI UI;
    private static volatile boolean STARTED;

    // Run from injectData(), NOT a static initializer. Doing GUI work on the Swing
    // event thread while THIS class is still being initialized deadlocks: the event
    // thread blocks trying to read this class's static fields (the palette colours)
    // until init finishes, while init is blocked waiting on the event thread. By the
    // time FML calls injectData, the class is fully initialized, so it's safe.
    private static synchronized void init() {
        if (STARTED) {
            return;
        }
        STARTED = true;
        try {
            LOGGER.info("==================== GitHubUpdater ====================");
            LOGGER.info("[GitHubUpdater] Checking for custom mod updates from GitHub...");
            LOGGER.info("[GitHubUpdater] Repo base URL : {}", REPO_BASE_URL);
            LOGGER.info("[GitHubUpdater] Working dir    : {}", new File(".").getAbsolutePath());
            LOGGER.info("[GitHubUpdater] {} mod entr{} configured.",
                GITHUB_MODS.length, GITHUB_MODS.length == 1 ? "y" : "ies");

            File modsDir = new File(MODS_DIR);
            modsDir.mkdirs();
            final File marker = new File(modsDir, RESTART_MARKER);
            final boolean justRestarted = marker.exists();
            if (justRestarted) {
                marker.delete();
                LOGGER.info("[GitHubUpdater] Resumed after an updater restart.");
            }

            if (GraphicsEnvironment.isHeadless()) {
                // No display (dedicated server): just run the work, no window, no prompt.
                if (runUpdate(marker, justRestarted)) {
                    restart(marker);
                }
                return;
            }

            // Build the window, run the downloads + prompt on a worker thread, and keep
            // the window alive and pumping via a SecondaryLoop (the same way Cleanroom
            // Relauncher shows its GUI this early in boot). The worker closes the window
            // when it's done, which ends the loop and returns control here.
            UI = new ProgressUI(modsDir);
            UI.build();

            final AtomicBoolean restartWanted = new AtomicBoolean(false);
            Thread worker = new Thread(() -> {
                try {
                    restartWanted.set(runUpdate(marker, justRestarted));
                } catch (Throwable t) {
                    LOGGER.error("[GitHubUpdater] Update worker failed.", t);
                } finally {
                    if (UI != null) {
                        UI.closeWindow();
                    }
                }
            }, "GitHubUpdater-Worker");
            worker.setDaemon(false);
            worker.start();

            UI.waitUntilClosed(); // blocks this thread; the event thread pumps the window

            if (restartWanted.get()) {
                restart(marker);
            }
        } catch (Throwable t) {
            LOGGER.error("[GitHubUpdater] Unexpected error during update check - continuing load without updating.", t);
            if (UI != null) {
                UI.closeWindow();
            }
        }
    }

    /** Downloads every configured mod and returns true if the user chose to restart. */
    private static boolean runUpdate(File marker, boolean justRestarted) {
        int downloaded = 0, changed = 0, failed = 0, skipped = 0;
        for (int i = 0; i < GITHUB_MODS.length; i++) {
            String[] entry = GITHUB_MODS[i];
            if (entry == null || entry.length == 0) {
                LOGGER.error("[GitHubUpdater] Entry #{} is empty - skipping.", i);
                skipped++;
                continue;
            }
            String remote = entry[0];
            if (remote == null || remote.trim().isEmpty()) {
                LOGGER.error("[GitHubUpdater] Entry #{} has a blank remote filename - skipping.", i);
                skipped++;
                continue;
            }
            String local = (entry.length >= 2 && entry[1] != null && !entry[1].trim().isEmpty()) ? entry[1] : remote;

            if (UI != null) {
                UI.startFile(remote, i + 1, GITHUB_MODS.length);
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

        if (UI != null) {
            UI.finished(changed);
        }

        if (changed > 0 && OFFER_RESTART_ON_CHANGE && !justRestarted) {
            if (UI != null) {
                return UI.askRestart(changed);
            }
            LOGGER.warn("[GitHubUpdater] {} mod(s) added/updated but no GUI - please restart for them to load.", changed);
            return false;
        }

        if (changed > 0 && justRestarted) {
            LOGGER.warn("[GitHubUpdater] {} mod(s) still changed right after a restart - not restarting again.", changed);
        }
        // Let the "up to date / done" state stay on screen briefly before the window closes.
        if (UI != null) {
            try { Thread.sleep(900); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        return false;
    }

    private static int downloadMod(String remoteFileName, String localPath) {
        File targetFile = new File(MODS_DIR, localPath);
        File tmpFile = new File(targetFile.getParentFile(), targetFile.getName() + ".gudownload");
        String fileUrl = REPO_BASE_URL + remoteFileName;
        long start = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            LOGGER.info("[GitHubUpdater] Fetching '{}'...", remoteFileName);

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
            long total = conn.getContentLengthLong();
            LOGGER.debug("[GitHubUpdater]   HTTP {} ({} bytes reported)", code, total);
            if (code != HttpURLConnection.HTTP_OK) {
                LOGGER.error("[GitHubUpdater] FAILED '{}' - server returned HTTP {}. Check that the file exists at {}",
                    remoteFileName, code, fileUrl);
                return DL_FAILED;
            }

            try (InputStream in = conn.getInputStream();
                 OutputStream out = Files.newOutputStream(tmpFile.toPath())) {
                byte[] buf = new byte[16384];
                long read = 0;
                int lastPct = -1;
                long lastTick = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    read += n;
                    if (UI != null) {
                        if (total > 0) {
                            int pct = (int) Math.min(100, read * 100L / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                UI.updateProgress(read, total);
                            }
                        } else if (read - lastTick >= 262144) {
                            lastTick = read;
                            UI.updateProgress(read, -1);
                        }
                    }
                }
            }

            boolean isNew = !targetFile.exists();
            boolean differs = isNew || !sha256(tmpFile).equals(sha256(targetFile));
            long bytes = tmpFile.length();
            long ms = System.currentTimeMillis() - start;

            if (!differs) {
                Files.deleteIfExists(tmpFile.toPath());
                LOGGER.info("[GitHubUpdater] OK     '{}' -> {} (unchanged, {} ms)", remoteFileName, targetFile.getPath(), ms);
                return DL_UNCHANGED;
            }

            Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            LOGGER.info("[GitHubUpdater] {} '{}' -> {} ({} bytes in {} ms)",
                isNew ? "NEW   " : "UPDATED", remoteFileName, targetFile.getPath(), bytes, ms);
            return DL_CHANGED;
        } catch (Exception e) {
            LOGGER.error("[GitHubUpdater] FAILED '{}' -> {}: {}", remoteFileName, targetFile.getPath(), e.toString(), e);
            return DL_FAILED;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
            try { Files.deleteIfExists(tmpFile.toPath()); } catch (IOException ignored) { }
        }
    }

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

    private static void restart(File marker) {
        try {
            List<String> command = buildRelaunchCommand();
            if (command == null) {
                LOGGER.warn("[GitHubUpdater] Could not rebuild the launch command; asking for a manual restart.");
                manualRestartNotice(marker);
                return;
            }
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

            Process child = new ProcessBuilder(command).inheritIO().start();
            int code = child.waitFor();
            LOGGER.info("[GitHubUpdater] Relaunched game exited with code {}; exiting wrapper.", code);
            System.exit(code);
        } catch (Throwable t) {
            LOGGER.error("[GitHubUpdater] Automatic restart failed; asking for a manual restart.", t);
            manualRestartNotice(marker);
        }
    }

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
        command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        command.add("-cp");
        command.add(classpath);

        String mainClass = sunCommand.split("\\s+", 2)[0];
        command.add(mainClass);

        List<String> gameArgs = gameArgsFromBlackboard();
        if (gameArgs != null && !gameArgs.isEmpty()) {
            command.addAll(gameArgs);
        } else {
            String rest = sunCommand.length() > mainClass.length() ? sunCommand.substring(mainClass.length()).trim() : "";
            if (!rest.isEmpty()) {
                LOGGER.warn("[GitHubUpdater] LaunchWrapper arg map unavailable; splitting sun.java.command (spaces may be mangled).");
                command.addAll(Arrays.asList(rest.split("\\s+")));
            }
        }

        if (!command.contains("--tweakClass")) {
            command.add("--tweakClass");
            command.add("net.minecraftforge.fml.common.launcher.FMLTweaker");
        }
        return command;
    }

    @SuppressWarnings("unchecked")
    private static List<String> gameArgsFromBlackboard() {
        try {
            Class<?> launchClass = Class.forName("net.minecraft.launchwrapper.Launch");
            Map<String, Object> blackboard = (Map<String, Object>) launchClass.getField("blackboard").get(null);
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

    private static void manualRestartNotice(File marker) {
        try { Files.deleteIfExists(marker.toPath()); } catch (IOException ignored) { }
        try {
            if (!GraphicsEnvironment.isHeadless()) {
                javax.swing.JOptionPane.showMessageDialog(null,
                    "Please close the game and start it again so the updated mods load.",
                    "GitHub Updater", javax.swing.JOptionPane.INFORMATION_MESSAGE);
            }
        } catch (Throwable ignored) { }
        System.exit(0);
    }

    // =====================================================================
    // Theme palette (Cleanroom Relauncher colours).
    // =====================================================================
    static final Color PRIMARY = new Color(32, 184, 176);
    static Color BG, SURFACE, CONTROL, CONTROL_HOVER, TEXT, MUTED, PRIMARY_HOVER, BORDER, FOCUS;
    static boolean darkTheme = true;

    static void setPalette(boolean dark) {
        darkTheme = dark;
        BG            = dark ? new Color(11, 17, 24)    : new Color(243, 247, 250);
        SURFACE       = dark ? new Color(18, 28, 38)    : Color.WHITE;
        CONTROL       = dark ? new Color(24, 37, 49)    : new Color(248, 250, 252);
        CONTROL_HOVER = dark ? new Color(31, 48, 62)    : new Color(229, 242, 243);
        TEXT          = dark ? new Color(238, 245, 247) : new Color(24, 35, 46);
        MUTED         = dark ? new Color(145, 164, 178) : new Color(92, 111, 126);
        PRIMARY_HOVER = dark ? new Color(44, 203, 194)  : new Color(22, 154, 148);
        BORDER        = dark ? new Color(41, 58, 72)    : new Color(204, 217, 227);
        FOCUS         = dark ? new Color(71, 220, 211)  : new Color(22, 143, 138);
    }

    /** Flat, rounded button in the Relauncher style: teal primary or neutral secondary. */
    private static final class FlatButton extends JButton {
        private final boolean primary;

        FlatButton(String text, boolean primary) {
            super(text);
            this.primary = primary;
            setFocusPainted(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setOpaque(false);
            setFont(getFont().deriveFont(Font.BOLD, 13f));
            setBorder(BorderFactory.createEmptyBorder(9, 20, 9, 20));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            Graphics2D g = (Graphics2D) graphics.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            boolean hover = getModel().isRollover() || getModel().isPressed();
            int arc = Math.min(getHeight(), 14);
            Color fill = primary ? (hover ? PRIMARY_HOVER : PRIMARY) : (hover ? CONTROL_HOVER : CONTROL);
            g.setColor(fill);
            g.fillRoundRect(0, 0, getWidth(), getHeight(), arc, arc);
            if (!primary) {
                g.setColor(hasFocus() ? FOCUS : BORDER);
                g.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);
            }
            g.dispose();
            setForeground(primary ? Color.WHITE : TEXT);
            super.paintComponent(graphics);
        }
    }

    // =====================================================================
    // Progress / restart window. Built and pumped on the Swing event thread
    // via a SecondaryLoop so it stays responsive during early boot.
    // =====================================================================
    private static final class ProgressUI {
        private final File modsDir;
        private JFrame frame;
        private JPanel root;
        private JLabel titleLabel;
        private FlatButton themeToggle;
        private JLabel statusLabel;
        private JLabel fileLabel;
        private JProgressBar bar;
        private JPanel south;
        private SecondaryLoop loop;
        private volatile boolean closed;
        private final Point dragOffset = new Point();

        private ProgressUI(File modsDir) {
            this.modsDir = modsDir;
            setPalette(readThemePref(modsDir));
        }

        private static void runOnEdt(Runnable r) {
            if (SwingUtilities.isEventDispatchThread()) {
                r.run();
                return;
            }
            try {
                SwingUtilities.invokeAndWait(r);
            } catch (Throwable t) {
                LOGGER.warn("[GitHubUpdater] UI task failed: {}", t.toString());
            }
        }

        /** Creates and shows the window on the event thread (does not block). */
        void build() {
            runOnEdt(this::buildUI);
        }

        private void buildUI() {
            frame = new JFrame("GitHub Updater");
            frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            frame.setUndecorated(true);
            frame.setAlwaysOnTop(true);
            try { frame.setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) { }

            root = new JPanel(new BorderLayout(0, 14)) {
                @Override
                protected void paintComponent(Graphics graphics) {
                    Graphics2D g = (Graphics2D) graphics.create();
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g.setColor(BG);
                    g.fillRoundRect(0, 0, getWidth(), getHeight(), 18, 18);
                    g.setColor(BORDER);
                    g.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 18, 18);
                    g.dispose();
                    super.paintComponent(graphics);
                }
            };
            root.setOpaque(false);
            root.setBorder(BorderFactory.createEmptyBorder(16, 18, 16, 18));

            JPanel header = new JPanel(new BorderLayout());
            header.setOpaque(false);
            titleLabel = new JLabel("GitHub Updater");
            titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD, 16f));
            themeToggle = new FlatButton(toggleLabel(), false);
            themeToggle.addActionListener(e -> toggleTheme());
            header.add(titleLabel, BorderLayout.WEST);
            header.add(themeToggle, BorderLayout.EAST);

            MouseAdapter dragger = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) { dragOffset.setLocation(e.getPoint()); }
                @Override public void mouseDragged(MouseEvent e) {
                    frame.setLocation(e.getXOnScreen() - dragOffset.x, e.getYOnScreen() - dragOffset.y);
                }
            };
            header.addMouseListener(dragger);
            header.addMouseMotionListener(dragger);
            titleLabel.addMouseListener(dragger);
            titleLabel.addMouseMotionListener(dragger);

            JPanel center = new JPanel();
            center.setOpaque(false);
            center.setLayout(new BoxLayout(center, BoxLayout.Y_AXIS));
            statusLabel = new JLabel("Checking for custom mod updates...");
            statusLabel.setAlignmentX(0f);
            fileLabel = new JLabel(" ");
            fileLabel.setFont(fileLabel.getFont().deriveFont(12f));
            fileLabel.setAlignmentX(0f);
            bar = new JProgressBar(0, 100);
            bar.setStringPainted(true);
            bar.setBorderPainted(false);
            bar.setAlignmentX(0f);
            bar.setPreferredSize(new Dimension(420, 22));
            bar.setMaximumSize(new Dimension(Integer.MAX_VALUE, 22));
            bar.setUI(new BasicProgressBarUI() {
                @Override protected Color getSelectionForeground() { return TEXT; }
                @Override protected Color getSelectionBackground() { return TEXT; }
            });
            center.add(statusLabel);
            center.add(Box.createVerticalStrut(6));
            center.add(fileLabel);
            center.add(Box.createVerticalStrut(12));
            center.add(bar);

            south = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
            south.setOpaque(false);

            root.add(header, BorderLayout.NORTH);
            root.add(center, BorderLayout.CENTER);
            root.add(south, BorderLayout.SOUTH);

            frame.setContentPane(root);
            applyTheme();
            frame.pack();
            frame.setMinimumSize(new Dimension(460, frame.getHeight()));
            reshape();
            frame.setLocationRelativeTo(null);
            frame.setVisible(true);
            frame.toFront();
        }

        /** Blocks the caller while the event thread pumps the window, until closeWindow(). */
        void waitUntilClosed() {
            runOnEdt(() -> {
                if (closed || frame == null || !frame.isDisplayable()) {
                    return;
                }
                loop = Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
                frame.addWindowListener(new WindowAdapter() {
                    @Override public void windowClosed(WindowEvent e) {
                        SecondaryLoop l = loop;
                        if (l != null) {
                            l.exit();
                        }
                    }
                });
                if (frame.isDisplayable()) {
                    loop.enter();
                }
            });
        }

        void closeWindow() {
            SwingUtilities.invokeLater(() -> {
                closed = true;
                if (frame != null) {
                    frame.dispose();
                }
            });
        }

        private String toggleLabel() {
            return darkTheme ? "Light mode" : "Dark mode";
        }

        private void toggleTheme() {
            setPalette(!darkTheme);
            writeThemePref(modsDir, darkTheme);
            themeToggle.setText(toggleLabel());
            applyTheme();
            frame.repaint();
        }

        private void applyTheme() {
            titleLabel.setForeground(TEXT);
            statusLabel.setForeground(MUTED);
            fileLabel.setForeground(TEXT);
            bar.setForeground(PRIMARY);
            bar.setBackground(CONTROL);
            bar.setBorder(BorderFactory.createLineBorder(BORDER));
            root.repaint();
            frame.repaint();
        }

        private void reshape() {
            try {
                frame.setShape(new RoundRectangle2D.Double(0, 0, frame.getWidth(), frame.getHeight(), 18, 18));
            } catch (Throwable ignored) {
                // Rounded shape unsupported here - leave the window square.
            }
        }

        void startFile(String name, int index, int count) {
            SwingUtilities.invokeLater(() -> {
                if (frame == null) { return; }
                statusLabel.setText("Updating custom mods (" + index + " of " + count + ")");
                fileLabel.setText("Downloading: " + name);
                bar.setIndeterminate(false);
                bar.setValue(0);
                bar.setString("0%");
            });
        }

        void updateProgress(long read, long total) {
            SwingUtilities.invokeLater(() -> {
                if (frame == null) { return; }
                if (total > 0) {
                    int pct = (int) Math.min(100, read * 100L / total);
                    bar.setIndeterminate(false);
                    bar.setValue(pct);
                    bar.setString(pct + "%   (" + human(read) + " / " + human(total) + ")");
                } else {
                    bar.setIndeterminate(true);
                    bar.setString(human(read) + " downloaded");
                }
            });
        }

        void finished(int changed) {
            SwingUtilities.invokeLater(() -> {
                if (frame == null) { return; }
                statusLabel.setText("Update check complete");
                fileLabel.setText(changed > 0
                    ? (changed + " mod(s) downloaded or updated.")
                    : "Everything is already up to date.");
                bar.setIndeterminate(false);
                bar.setValue(100);
                bar.setString("Done");
            });
        }

        /** Shows the Not now / Restart now buttons and blocks until the user chooses. */
        boolean askRestart(int changedCount) {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicBoolean yes = new AtomicBoolean(false);
            SwingUtilities.invokeLater(() -> {
                try {
                    if (frame == null) {
                        latch.countDown();
                        return;
                    }
                    statusLabel.setText("Updates downloaded");
                    fileLabel.setText("<html>" + changedCount + " mod(s) were downloaded or updated.<br>"
                        + "They will only load after the game restarts.</html>");
                    bar.setVisible(false);

                    FlatButton later = new FlatButton("Not now", false);
                    FlatButton restartBtn = new FlatButton("Restart now", true);
                    later.addActionListener(e -> { yes.set(false); latch.countDown(); });
                    restartBtn.addActionListener(e -> { yes.set(true); latch.countDown(); });

                    south.removeAll();
                    south.add(later);
                    south.add(restartBtn);
                    frame.getRootPane().setDefaultButton(restartBtn);
                    frame.pack();
                    frame.setMinimumSize(new Dimension(460, frame.getHeight()));
                    reshape();
                    frame.setLocationRelativeTo(null);
                    frame.toFront();
                    restartBtn.requestFocusInWindow();
                } catch (Throwable t) {
                    LOGGER.error("[GitHubUpdater] Failed to build restart prompt.", t);
                    latch.countDown();
                }
            });
            try {
                if (!latch.await(15, TimeUnit.MINUTES)) {
                    LOGGER.warn("[GitHubUpdater] Restart prompt timed out; continuing without restart.");
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return yes.get();
        }

        private static boolean readThemePref(File modsDir) {
            try {
                File f = new File(modsDir, THEME_PREF);
                if (f.isFile()) {
                    String v = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                    return !"light".equalsIgnoreCase(v);
                }
            } catch (Throwable ignored) { }
            return true;
        }

        private static void writeThemePref(File modsDir, boolean dark) {
            try {
                Files.write(new File(modsDir, THEME_PREF).toPath(),
                    (dark ? "dark" : "light").getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) { }
        }

        private static String human(long bytes) {
            if (bytes < 1024) {
                return bytes + " B";
            }
            if (bytes < 1024 * 1024) {
                return String.format("%.1f KB", bytes / 1024.0);
            }
            return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
        }
    }

    // ---------------------------------------------------------------------
    // IFMLLoadingPlugin contract methods (no bytecode transformation here).
    // ---------------------------------------------------------------------

    @Override
    public String[] getASMTransformerClass() { return new String[0]; }

    @Override
    public String getModContainerClass() { return null; }

    @Override
    public String getSetupClass() { return null; }

    @Override
    public void injectData(Map<String, Object> data) {
        init();
    }

    @Override
    public String getAccessTransformerClass() { return null; }
}

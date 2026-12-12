package cz.autoparkour.debug;

import cz.autoparkour.parkour.LocalWorldCache;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Černá skříňka (Flight Recorder) pro AutoParkour AI v7.
 * Ukládá 7sekundový tick-by-tick replay každého pádu, teleportu nebo abortu do:
 *   .minecraft/autoparkour_logs/latest.log
 */
public final class ParkourLogger {

    private static final int RING_SIZE = 140;
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
    private static final DateTimeFormatter LINE_TS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final Path logDir;
    private final Path latestFile;
    private Path sessionFile;

    private final String[] ring = new String[RING_SIZE];
    private int ringHead = 0;
    private int ringCount = 0;
    private long tickIndex = 0L;
    private int incidentCount = 0;
    private boolean enabled = true;

    public ParkourLogger() {
        this.logDir = FabricLoader.getInstance().getGameDir().resolve("autoparkour_logs");
        this.latestFile = logDir.resolve("latest.log");
        initSessionFile();
    }

    public static String fmtPos(BlockPos p) {
        if (p == null) return "null";
        return p.getX() + "," + p.getY() + "," + p.getZ();
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getIncidentCount() {
        return incidentCount;
    }

    public String getLatestLogRelativePath() {
        return "autoparkour_logs/latest.log";
    }

    private void initSessionFile() {
        try {
            Files.createDirectories(logDir);
            String stamp = LocalDateTime.now().format(FILE_TS);
            this.sessionFile = logDir.resolve("session_" + stamp + ".log");
            String header = "========================================================================\n"
                    + "AutoParkour AI v7 — Flight Recorder Session: " + stamp + "\n"
                    + "Minecraft 26.3 / Fabric | Format: tick-by-tick black-box telemetry\n"
                    + "========================================================================\n";
            Files.writeString(latestFile, header, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            Files.writeString(sessionFile, header, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException ignored) {
        }
    }

    public void logEvent(String tag, String message) {
        if (!enabled) return;
        String line = String.format(Locale.ROOT, "[%s][T%06d][%s] %s",
                LocalDateTime.now().format(LINE_TS), tickIndex, tag, message);
        pushRing(line);
        appendToDisk(line + "\n");
    }

    public void recordTick(
            String phase,
            String state,
            double x, double y, double z,
            double vx, double vy, double vz,
            float yaw, float goalYaw,
            boolean onGround, boolean crouching, boolean sprinting,
            boolean kW, boolean kA, boolean kS, boolean kD, boolean kJ, boolean kSh, boolean kSp,
            BlockPos target,
            double predClr,
            int walkLead,
            String note
    ) {
        tickIndex++;
        if (!enabled) return;

        String keys = (kW ? "W" : ".") + (kA ? "A" : ".") + (kS ? "S" : ".") + (kD ? "D" : ".")
                + (kJ ? "J" : ".") + (kSh ? "H" : ".") + (kSp ? "P" : ".");

        String tgtStr = (target != null) ? fmtPos(target) : "none";
        String flags = (onGround ? "G" : "A") + (crouching ? "C" : ".") + (sprinting ? "S" : ".");

        String line = String.format(Locale.ROOT,
                "T%06d %-8s %-11s pos=(%.3f,%.3f,%.3f) vel=(%.3f,%.3f,%.3f) yaw=%.1f->%.1f [%s] key=[%s] tgt=(%s) clr=%.3f wl=%d %s",
                tickIndex, phase, state,
                x, y, z, vx, vy, vz,
                yaw, goalYaw, flags, keys, tgtStr, predClr, walkLead,
                (note == null ? "" : note)
        );
        pushRing(line);
    }

    public void dumpIncident(
            String reason,
            int streakBeforeFail,
            double px, double py, double pz,
            BlockPos startBlock,
            BlockPos targetBlock,
            LocalWorldCache cache
    ) {
        if (!enabled) return;
        incidentCount++;

        StringBuilder sb = new StringBuilder(8192);
        sb.append("\n########################################################################\n");
        sb.append(String.format(Locale.ROOT, "INCIDENT #%d | %s | Time: %s | Streak: %d\n",
                incidentCount, reason, LocalDateTime.now().format(LINE_TS), streakBeforeFail));
        sb.append(String.format(Locale.ROOT, "PlayerPos=(%.3f, %.3f, %.3f) | StartBlk=%s | TargetBlk=%s\n",
                px, py, pz, fmtPos(startBlock), fmtPos(targetBlock)));

        if (cache != null && cache.isValid()) {
            sb.append("Nearby solid blocks in cache: ");
            int count = 0;
            int ox = cache.getOriginX();
            int oy = cache.getOriginY();
            int oz = cache.getOriginZ();
            boolean[] solid = cache.getSolidArray();
            int idx = 0;
            for (int ly = 0; ly < LocalWorldCache.SIZE_Y; ly++) {
                for (int lz = 0; lz < LocalWorldCache.SIZE_Z; lz++) {
                    for (int lx = 0; lx < LocalWorldCache.SIZE_X; lx++) {
                        if (solid[idx]) {
                            if (count < 48) {
                                sb.append("(").append(ox + lx).append(",")
                                  .append(oy + ly).append(",")
                                  .append(oz + lz).append(") ");
                            }
                            count++;
                        }
                        idx++;
                    }
                }
            }
            if (count >= 48) {
                sb.append("... (total ").append(count).append(" blocks)");
            }
            sb.append("\n");
        }

        sb.append("--- BLACK-BOX REPLAY (last ").append(ringCount).append(" ticks) ---\n");
        int startIdx = (ringCount < RING_SIZE) ? 0 : ringHead;
        for (int i = 0; i < ringCount; i++) {
            int pos = (startIdx + i) % RING_SIZE;
            if (ring[pos] != null) {
                sb.append(ring[pos]).append("\n");
            }
        }
        sb.append("########################################################################\n\n");

        appendToDisk(sb.toString());
    }

    private void pushRing(String line) {
        ring[ringHead] = line;
        ringHead = (ringHead + 1) % RING_SIZE;
        if (ringCount < RING_SIZE) {
            ringCount++;
        }
    }

    private void appendToDisk(String text) {
        writeAppend(latestFile, text);
        if (sessionFile != null) {
            writeAppend(sessionFile, text);
        }
    }

    private void writeAppend(Path path, String text) {
        try {
            Files.createDirectories(logDir);
            try (BufferedWriter bw = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                bw.write(text);
                bw.flush();
            }
        } catch (IOException ignored) {
        }
    }
}

package cz.autoparkour.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class ParkourConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance()
            .getConfigDir()
            .resolve("autoparkour_pro.json");

    public enum Mode {
        AUTO_PILOT("AUTO-PILOT"),
        EDGE_ASSIST("EDGE ASSIST");

        private final String displayName;

        Mode(String displayName) { this.displayName = displayName; }
        public String displayName() { return displayName; }

        public Mode next() {
            Mode[] values = values();
            return values[(ordinal() + 1) % values.length];
        }
    }

    public boolean enabled = false;
    public Mode mode = Mode.AUTO_PILOT;

    public boolean autoSprint = true;
    public boolean runwayOptimizer = true;
    public boolean smartSkipAlign = true;
    public boolean airBrake = true;
    public boolean omnidirectionalScan = true;
    public boolean neoJumps = true;

    public boolean debugLogging = true;

    public float cameraSmoothness = 16.0f;
    public float maxCameraDegPerSec = 380.0f;

    public boolean autoPitch = true;
    public double scanRadius = 5.8;
    public boolean avoidHazards = true;

    public boolean hudEnabled = true;
    public int hudMarginRight = 10;
    public int hudMarginTop = 10;

    public static ParkourConfig load() {
        if (Files.exists(CONFIG_PATH)) {
            try {
                String json = Files.readString(CONFIG_PATH);
                ParkourConfig loaded = GSON.fromJson(json, ParkourConfig.class);
                if (loaded != null) {
                    if (loaded.mode == null) loaded.mode = Mode.AUTO_PILOT;
                    if (loaded.cameraSmoothness < 6.0f || loaded.cameraSmoothness > 30.0f) {
                        loaded.cameraSmoothness = 16.0f;
                    }
                    if (loaded.maxCameraDegPerSec < 120.0f || loaded.maxCameraDegPerSec > 520.0f) {
                        loaded.maxCameraDegPerSec = 380.0f;
                    }
                    if (loaded.scanRadius < 4.5 || loaded.scanRadius > 6.0) loaded.scanRadius = 5.8;
                    if (loaded.hudMarginRight <= 0) loaded.hudMarginRight = 10;
                    if (loaded.hudMarginTop <= 0) loaded.hudMarginTop = 10;
                    return loaded;
                }
            } catch (Exception ignored) {
            }
        }
        ParkourConfig fresh = new ParkourConfig();
        fresh.save();
        return fresh;
    }

    public void save() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(this));
        } catch (IOException ignored) {
        }
    }
}

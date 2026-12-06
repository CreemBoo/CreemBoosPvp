package com.example.breachswap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** JSON config at config/breachswapwindow.json (replaces config.yml). */
public class BreachConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("breachswapwindow.json");

    // Allowed username (case-insensitive; Bedrock/Geyser prefix like .CreemBoo)
    public String allowedPlayer = ".CreemBoo";
    // Sword/axe -> mace swap window in ticks (1-60)
    public int swapWindowTicks = 50;
    public boolean feedbackEffects = true;
    // A sword hit disables a blocking player's shield (even if the hit was blocked)
    public boolean shieldDisableEnabled = true;
    public int shieldDisableTicks = 100;
    // Density mace swap: full smash damage (fall + density)
    public boolean densitySwapEnabled = true;
    // How long a landed fall still counts for a late hit/swap
    public int fallMemoryTicks = 10;
    // Wind Burst launch on a mace swap
    public boolean windburstEnabled = true;
    public double windburstBase = 0.9;
    public double windburstPerLevel = 0.3;
    // Spear reach swap
    public boolean reachSwapEnabled = true;
    public double reachMinDistance = 3.5;
    public int reachWindowTicks = 40;
    public boolean reachIgnoreLunge = true;
    // Prints what the mod sees in chat on each hit/swap. Set false when done testing.
    public boolean debug = true;

    public int clampedWindow() { return Math.max(1, Math.min(60, swapWindowTicks)); }
    public int clampedReachWindow() { return Math.max(1, Math.min(100, reachWindowTicks)); }

    public static BreachConfig load() {
        try {
            if (Files.exists(FILE)) {
                BreachConfig c = GSON.fromJson(Files.readString(FILE), BreachConfig.class);
                if (c != null) { c.save(); return c; }
            }
        } catch (Exception e) {
            BreachSwapMod.LOGGER.error("Could not read config, using defaults", e);
        }
        BreachConfig c = new BreachConfig();
        c.save();
        return c;
    }

    public void save() {
        try {
            Files.createDirectories(FILE.getParent());
            Files.writeString(FILE, GSON.toJson(this));
        } catch (IOException e) {
            BreachSwapMod.LOGGER.error("Could not save config", e);
        }
    }
}

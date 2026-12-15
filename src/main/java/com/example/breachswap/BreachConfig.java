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
    // Chat debug messages are always off
    public boolean debug = false;

    // Mace enchants on swords (/swordenchant)
    public boolean swordEnchantsEnabled = true;
    // Multiplies the vanilla Density bonus (0.5 damage per level per fallen block)
    public double swordDensityMultiplier = 1.0;
    // Upward launch speed = base + perLevel * Wind Burst level (1.1 is about 7 blocks, 1.7 about 15)
    public double swordWindBurstBase = 0.8;
    public double swordWindBurstPerLevel = 0.3;
    // true = only launch on a falling hit (like the mace), false = launch on any sword hit
    public boolean swordWindBurstNeedsFall = true;

    public int clampedWindow() { return Math.max(1, Math.min(60, swapWindowTicks)); }
    public int clampedReachWindow() { return Math.max(1, Math.min(100, reachWindowTicks)); }

    public static BreachConfig load() {
        try {
            if (Files.exists(FILE)) {
                BreachConfig c = GSON.fromJson(Files.readString(FILE), BreachConfig.class);
                if (c != null) {
                    c.debug = false;
                    c.save();
                    return c;
                }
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
            BreachSwapMod.LOGGER.error("Could not save config, ", e);
        }
    }
}

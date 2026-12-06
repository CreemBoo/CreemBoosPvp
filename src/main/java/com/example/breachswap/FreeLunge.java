package com.example.breachswap;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Players listed in config/freelunge.txt (one name per line) lunge without hunger cost. */
public final class FreeLunge {
    private static Set<String> allowed;

    private static synchronized Set<String> allowed() {
        if (allowed == null) {
            Set<String> s = new HashSet<>();
            Path f = FabricLoader.getInstance().getConfigDir().resolve("freelunge.txt");
            try {
                Files.createDirectories(f.getParent());
                if (!Files.exists(f)) Files.writeString(f, ".CreemBoo\n");
                for (String line : Files.readAllLines(f)) {
                    line = line.trim();
                    if (!line.isEmpty()) s.add(line.toLowerCase(Locale.ROOT));
                }
            } catch (IOException e) {
                BreachSwapMod.LOGGER.error("Could not read freelunge.txt", e);
                s.add(".creemboo");
            }
            allowed = s;
        }
        return allowed;
    }

    public static boolean isAllowed(Entity e) {
        return e instanceof ServerPlayer p
            && allowed().contains(p.getGameProfile().name().toLowerCase(Locale.ROOT));
    }

    private FreeLunge() {}
}

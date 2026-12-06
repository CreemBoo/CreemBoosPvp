package com.example.breachswap;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Spear jab (Lunge) -> ghost mode: clone left behind, hidden from other players.
 * Spear charge hit while ghost -> victim takes lethal damage (totems still work), ghost mode ends.
 */
public class GhostMode implements ModInitializer {
    private static final Set<UUID> GHOSTS = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> killing = new HashSet<>();
    private static final String[] SLOTS = {
        "armor.head", "armor.chest", "armor.legs", "armor.feet", "weapon.mainhand", "weapon.offhand"
    };
    private static Field invulnField;

    public static boolean isGhost(ServerPlayer p) {
        return GHOSTS.contains(p.getUUID());
    }

    /** Called when an allowed player does a Lunge jab. */
    public static void onJab(ServerPlayer p) {
        if (isGhost(p)) return;
        setGhost(p, true);
        p.sendSystemMessage(Component.literal("§bGhost mode ON - hit someone with a charge attack"));
    }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, ctx, env) -> dispatcher.register(
            Commands.literal("ghost").executes(c -> {
                ServerPlayer p = c.getSource().getPlayerOrException();
                if (!FreeLunge.isAllowed(p)) {
                    c.getSource().sendFailure(Component.literal("You can't use this."));
                    return 0;
                }
                boolean on = !isGhost(p);
                setGhost(p, on);
                p.sendSystemMessage(Component.literal(on ? "§bGhost mode ON" : "§7Ghost mode OFF"));
                return 1;
            })));

        ServerLivingEntityEvents.AFTER_DAMAGE.register(this::onDamage);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> setGhost(handler.getPlayer(), false));
        ServerLifecycleEvents.SERVER_STARTED.register(
            s -> run(s, "kill @e[type=minecraft:mannequin,tag=bsw_clone]"));
    }

    private static ServerLevel sl(Entity e) { return (ServerLevel) e.level(); }

    private static void run(MinecraftServer s, String cmd) {
        s.getCommands().performPrefixedCommand(s.createCommandSourceStack().withSuppressedOutput(), cmd);
    }

    /** Builds the clone's profile from the player's own GameProfile, including the skin textures. */
    private static String profileNbt(ServerPlayer p) {
        var gp = p.getGameProfile();
        String name = gp.name();
        if (!name.matches("[A-Za-z0-9_.]{1,32}")) return "";
        UUID id = gp.id();
        long m = id.getMostSignificantBits();
        long l = id.getLeastSignificantBits();
        StringBuilder sb = new StringBuilder("{name:\"").append(name).append("\",id:[I;")
            .append((int) (m >> 32)).append(',').append((int) m).append(',')
            .append((int) (l >> 32)).append(',').append((int) l).append(']');
        StringBuilder props = new StringBuilder();
        for (var prop : gp.properties().values()) {
            if (!"textures".equals(prop.name())) continue;
            if (props.length() > 0) props.append(',');
            props.append("{name:\"textures\",value:\"").append(prop.value()).append('"');
            if (prop.signature() != null) props.append(",signature:\"").append(prop.signature()).append('"');
            props.append('}');
        }
        if (props.length() > 0) sb.append(",properties:[").append(props).append(']');
        return ",profile:" + sb.append('}');
    }

    private static void setGhost(ServerPlayer p, boolean on) {
        MinecraftServer s = sl(p).getServer();
        String u = p.getUUID().toString();
        if (on) {
            run(s, "execute as " + u + " at @s run summon minecraft:mannequin ~ ~ ~ {Tags:[\"bsw_clone\",\"bsw_" + u
                + "\"],Invulnerable:1b,immovable:1b,hide_description:1b,Rotation:["
                + String.format(Locale.ROOT, "%.1f", p.getYRot()) + "f,0f]" + profileNbt(p) + "}");
            for (String slot : SLOTS) {
                run(s, "item replace entity @e[type=minecraft:mannequin,tag=bsw_" + u + ",limit=1] "
                    + slot + " from entity " + u + " " + slot);
            }
            GHOSTS.add(p.getUUID());
        } else if (GHOSTS.remove(p.getUUID())) {
            run(s, "kill @e[type=minecraft:mannequin,tag=bsw_" + u + "]");
        }
    }

    private void onDamage(LivingEntity victim, DamageSource source, float base, float taken, boolean blocked) {
        if (!(source.getEntity() instanceof ServerPlayer a)) return;
        UUID id = a.getUUID();
        if (!isGhost(a) || killing.contains(id) || victim == a || !victim.isAlive()) return;
        // charge attack only: the player is holding use with a spear
        if (!(a.isUsingItem() && a.getUseItem().is(ItemTags.SPEARS))) return;

        killing.add(id);
        int prev = getInvuln(victim);
        setInvuln(victim, 0);
        try {
            victim.hurtServer(sl(victim), a.damageSources().playerAttack(a), 1_000_000f);
        } finally {
            setInvuln(victim, prev);
            killing.remove(id);
        }
        setGhost(a, false);
        a.sendSystemMessage(Component.literal("§7Ghost mode OFF"));
    }

    private static Field invuln() throws NoSuchFieldException {
        if (invulnField == null) {
            invulnField = Entity.class.getDeclaredField("invulnerableTime");
            invulnField.setAccessible(true);
        }
        return invulnField;
    }

    private static int getInvuln(LivingEntity e) {
        try { return invuln().getInt(e); } catch (Exception ex) { return 0; }
    }

    private static void setInvuln(LivingEntity e, int v) {
        try { invuln().setInt(e, v); } catch (Exception ignored) { }
    }
}

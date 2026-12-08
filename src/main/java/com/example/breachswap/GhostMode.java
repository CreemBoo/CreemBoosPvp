package com.example.breachswap;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * /ghostspear marks the held spear as a ghost spear.
 * Lunge jab with a ghost spear -> ghost mode (clone left behind, hidden from other players).
 * Jab again -> exit ghost mode.
 * Charge hit with the ghost spear while ghost -> victim takes lethal damage (totems still work), ghost mode ends.
 */
public class GhostMode implements ModInitializer {
    private static final String MARK = "bsw_ghost";
    private static final Set<UUID> GHOSTS = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> killing = new HashSet<>();
    private static final Map<UUID, Integer> lastJab = new ConcurrentHashMap<>();
    private static final String[] SLOTS = {
        "armor.head", "armor.chest", "armor.legs", "armor.feet", "weapon.mainhand", "weapon.offhand"
    };
    private static Field invulnField;

    public static boolean isGhost(ServerPlayer p) {
        return GHOSTS.contains(p.getUUID());
    }

    public static boolean isGhostSpear(ItemStack s) {
        return s.is(ItemTags.SPEARS)
            && s.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().contains(MARK);
    }

    /** Called when an allowed player does a Lunge jab. */
    public static void onJab(ServerPlayer p) {
        UUID id = p.getUUID();
        int tick = sl(p).getServer().getTickCount();
        Integer last = lastJab.get(id);
        if (last != null && tick - last < 5) return;           // ignore double triggers

        if (isGhost(p)) {                                      // jab while ghost -> exit
            lastJab.put(id, tick);
            setGhost(p, false);
            p.sendSystemMessage(Component.literal("§7Ghost mode OFF"));
            return;
        }
        if (!isGhostSpear(p.getMainHandItem())) return;        // only the marked spear starts it
        lastJab.put(id, tick);
        setGhost(p, true);
        p.sendSystemMessage(Component.literal("§bGhost mode ON - charge-hit someone, or jab to exit"));
    }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, ctx, env) -> {
            dispatcher.register(Commands.literal("ghostspear").executes(c -> {
                ServerPlayer p = c.getSource().getPlayerOrException();
                if (!FreeLunge.isAllowed(p)) {
                    c.getSource().sendFailure(Component.literal("You can't use this."));
                    return 0;
                }
                ItemStack st = p.getMainHandItem();
                if (!st.is(ItemTags.SPEARS)) {
                    c.getSource().sendFailure(Component.literal("Hold a spear in your main hand."));
                    return 0;
                }
                if (isGhostSpear(st)) {
                    CustomData.update(DataComponents.CUSTOM_DATA, st, tag -> tag.remove(MARK));
                    p.sendSystemMessage(Component.literal("§7Ghost spear removed from this spear."));
                } else {
                    CustomData.update(DataComponents.CUSTOM_DATA, st, tag -> tag.putBoolean(MARK, true));
                    p.sendSystemMessage(Component.literal("§bThis spear is now a ghost spear (needs Lunge)."));
                }
                return 1;
            }));

            dispatcher.register(Commands.literal("ghost").executes(c -> {
                ServerPlayer p = c.getSource().getPlayerOrException();
                if (!FreeLunge.isAllowed(p)) {
                    c.getSource().sendFailure(Component.literal("You can't use this."));
                    return 0;
                }
                if (isGhost(p)) {
                    setGhost(p, false);
                    p.sendSystemMessage(Component.literal("§7Ghost mode OFF"));
                } else {
                    p.sendSystemMessage(Component.literal("§7Jab with your ghost spear to enter ghost mode."));
                }
                return 1;
            }));
        });

        ServerLivingEntityEvents.AFTER_DAMAGE.register(this::onDamage);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            setGhost(handler.getPlayer(), false);
            lastJab.remove(handler.getPlayer().getUUID());
        });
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
        // charge attack only: holding use with the ghost spear
        if (!(a.isUsingItem() && isGhostSpear(a.getUseItem()))) return;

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

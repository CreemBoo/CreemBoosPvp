package com.example.breachswap;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * /ghostspear marks the held spear as a ghost spear (it needs Lunge).
 * Lunge jab with it -> ghost mode: a mirage of you stays where you were and you are hidden from other players.
 *   - Hits on the mirage hurt you.
 *   - Your wind charges are fired from the mirage, which never moves, and launch you as if you stood there.
 * Jab again, or charge-hit someone with the ghost spear (lethal unless they have a totem)
 * -> ghost mode ends and the mirage simply disappears.
 */
public class GhostMode implements ModInitializer {
    private static final String MARK = "bsw_ghost";
    private static final long MIRAGE_MAGIC = 0x6273775F6D697261L;   // marks mirage UUIDs
    private static final double WIND_RADIUS = 2.4;                   // reach of a wind charge burst
    private static final double WIND_KNOCKBACK = 1.22;               // wind charge knockback strength
    private static final String[] SLOTS = {
        "armor.head", "armor.chest", "armor.legs", "armor.feet", "weapon.mainhand", "weapon.offhand"
    };

    record Mirage(UUID id, ServerLevel level, Vec3 pos, double eye) {}

    private static final class ChargeTrack {
        final Entity entity;
        final UUID owner;
        final int born;
        Vec3 lastPos;
        Vec3 lastVel;

        ChargeTrack(Entity entity, UUID owner, int born) {
            this.entity = entity;
            this.owner = owner;
            this.born = born;
            this.lastPos = entity.position();
            this.lastVel = entity.getDeltaMovement();
        }
    }

    private static final Set<UUID> GHOSTS = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, Mirage> MIRAGES = new ConcurrentHashMap<>();      // player -> mirage
    private static final Map<UUID, UUID> MIRAGE_OWNER = new ConcurrentHashMap<>();   // mirage -> player
    private static final Map<UUID, Integer> lastJab = new ConcurrentHashMap<>();
    private static final Map<UUID, double[]> impactY = new ConcurrentHashMap<>();    // player -> {safe y, tick}
    private static final List<Entity> newCharges = new ArrayList<>();
    private static final List<Entity> toDiscard = new ArrayList<>();
    private static final List<ChargeTrack> charges = new ArrayList<>();
    private static final Set<UUID> killing = new HashSet<>();
    private static final Set<UUID> redirecting = new HashSet<>();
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
            return;
        }
        if (!isGhostSpear(p.getMainHandItem())) return;        // only the marked spear starts it
        lastJab.put(id, tick);
        setGhost(p, true);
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

        ServerEntityEvents.ENTITY_LOAD.register(this::onEntityLoad);
        ServerTickEvents.START_SERVER_TICK.register(this::onStartTick);
        ServerTickEvents.END_SERVER_TICK.register(this::onEndTick);
        ServerLivingEntityEvents.ALLOW_DAMAGE.register(this::allowDamage);
        ServerLivingEntityEvents.AFTER_DAMAGE.register(this::onDamage);
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (MIRAGE_OWNER.containsKey(entity.getUUID())) {      // the mirage never dies
                entity.setHealth(entity.getMaxHealth());
                return false;
            }
            return true;
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer p = handler.getPlayer();
            setGhost(p, false);
            lastJab.remove(p.getUUID());
            impactY.remove(p.getUUID());
        });
    }

    // ---------------------------------------------------------------- helpers

    private static ServerLevel sl(Entity e) { return (ServerLevel) e.level(); }

    private static void run(MinecraftServer s, String cmd) {
        s.getCommands().performPrefixedCommand(s.createCommandSourceStack().withSuppressedOutput(), cmd);
    }

    private static String intArray(UUID id) {
        long m = id.getMostSignificantBits();
        long l = id.getLeastSignificantBits();
        return "[I;" + (int) (m >> 32) + "," + (int) m + "," + (int) (l >> 32) + "," + (int) l + "]";
    }

    /** Builds the mirage's profile from the player's own GameProfile, including the skin textures. */
    private static String profileNbt(ServerPlayer p) {
        var gp = p.getGameProfile();
        String name = gp.name();
        if (!name.matches("[A-Za-z0-9_.]{1,32}")) return "";
        StringBuilder sb = new StringBuilder("{name:\"").append(name).append("\",id:").append(intArray(gp.id()));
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

    // ---------------------------------------------------------------- ghost on / off

    private static void setGhost(ServerPlayer p, boolean on) {
        MinecraftServer s = sl(p).getServer();
        UUID pid = p.getUUID();
        if (on) {
            if (GHOSTS.contains(pid)) return;
            UUID mid = new UUID(MIRAGE_MAGIC, ThreadLocalRandom.current().nextLong());
            // register before summoning so the mirage isn't treated as a leftover
            MIRAGES.put(pid, new Mirage(mid, sl(p), p.position(), p.getEyeY() - p.getY()));
            MIRAGE_OWNER.put(mid, pid);
            GHOSTS.add(pid);
            run(s, "execute as " + pid + " at @s run summon minecraft:mannequin ~ ~ ~ {UUID:" + intArray(mid)
                + ",immovable:1b,hide_description:1b,attributes:[{id:\"minecraft:max_health\",base:1024.0d}]"
                + ",Health:1024.0f,Rotation:[" + String.format(Locale.ROOT, "%.1f", p.getYRot()) + "f,0f]"
                + profileNbt(p) + "}");
            for (String slot : SLOTS) {
                run(s, "item replace entity " + mid + " " + slot + " from entity " + pid + " " + slot);
            }
        } else if (GHOSTS.remove(pid)) {
            Mirage m = MIRAGES.remove(pid);
            if (m != null) {
                MIRAGE_OWNER.remove(m.id());
                Entity body = m.level().getEntity(m.id());
                if (body != null) body.discard();              // just vanishes, no death animation
            }
        }
    }

    // ---------------------------------------------------------------- entities and ticks

    private void onEntityLoad(Entity entity, ServerLevel level) {
        UUID id = entity.getUUID();
        if (id.getMostSignificantBits() == MIRAGE_MAGIC && !MIRAGE_OWNER.containsKey(id)) {
            toDiscard.add(entity);                             // leftover mirage from an old session
            return;
        }
        if ("minecraft:wind_charge".equals(EntityType.getKey(entity.getType()).toString())
                && entity instanceof Projectile proj
                && proj.getOwner() instanceof ServerPlayer p && isGhost(p)) {
            newCharges.add(entity);
        }
    }

    private void onStartTick(MinecraftServer server) {
        for (Entity e : toDiscard) {
            if (!e.isRemoved()) e.discard();
        }
        toDiscard.clear();

        int tick = server.getTickCount();
        for (Entity e : newCharges) {
            if (e.isRemoved() || !(e instanceof Projectile proj)
                    || !(proj.getOwner() instanceof ServerPlayer p)) continue;
            Mirage m = MIRAGES.get(p.getUUID());
            if (m == null || m.level() != e.level()) continue;
            // the mirage throws it: start at the mirage's eyes, same direction you threw it
            e.setPos(m.pos().x, m.pos().y + m.eye() - 0.1, m.pos().z);
            Entity body = m.level().getEntity(m.id());
            if (body != null) proj.setOwner(body);
            charges.add(new ChargeTrack(e, p.getUUID(), tick));
        }
        newCharges.clear();
    }

    private void onEndTick(MinecraftServer server) {
        int tick = server.getTickCount();

        // keep every mirage on its spot
        for (Mirage m : MIRAGES.values()) {
            Entity body = m.level().getEntity(m.id());
            if (body == null) continue;
            if (body.position().distanceToSqr(m.pos()) > 1.0E-4) body.setPos(m.pos().x, m.pos().y, m.pos().z);
            body.setDeltaMovement(Vec3.ZERO);
        }

        // wind charges fired from a mirage
        for (Iterator<ChargeTrack> it = charges.iterator(); it.hasNext(); ) {
            ChargeTrack t = it.next();
            if (t.entity.isRemoved()) {
                it.remove();
                launchFromMirage(server, t, tick);
            } else if (tick - t.born > 200) {
                it.remove();
            } else {
                t.lastPos = t.entity.position();
                t.lastVel = t.entity.getDeltaMovement();
            }
        }

        // forget the safe landing height once you're back on the ground
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            double[] im = impactY.get(p.getUUID());
            if (im != null && p.onGround() && tick - im[1] > 5) impactY.remove(p.getUUID());
        }
    }

    /** Gives you the push the mirage would have got from its own wind charge. */
    private static void launchFromMirage(MinecraftServer server, ChargeTrack t, int tick) {
        ServerPlayer p = server.getPlayerList().getPlayer(t.owner);
        Mirage m = MIRAGES.get(t.owner);
        if (p == null || m == null || !isGhost(p)) return;
        ServerLevel level = m.level();

        Vec3 to = t.lastPos.add(t.lastVel);
        BlockHitResult hit = level.clip(new ClipContext(t.lastPos, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p));
        Vec3 c = to;
        if (hit.getType() == HitResult.Type.BLOCK) {
            Direction d = hit.getDirection();
            c = hit.getLocation().add(d.getStepX() * 0.25, d.getStepY() * 0.25, d.getStepZ() * 0.25);
        }

        double dist = Math.sqrt(m.pos().distanceToSqr(c)) / WIND_RADIUS;
        if (dist > 1.0) return;                                // burst too far from the mirage
        if (p.level() == level && p.position().distanceToSqr(c) < WIND_RADIUS * WIND_RADIUS) return; // vanilla already pushes you

        Vec3 dir = new Vec3(m.pos().x - c.x, m.pos().y + m.eye() - c.y, m.pos().z - c.z);
        double len = dir.length();
        if (len < 1.0E-4) return;
        Vec3 push = dir.scale((1.0 - dist) * WIND_KNOCKBACK / len);
        p.setDeltaMovement(push);                              // fresh launch every time, so you keep climbing
        p.connection.send(new ClientboundSetEntityMotionPacket(p));
        p.resetFallDistance();
        impactY.put(p.getUUID(), new double[]{c.y, tick});
    }

    // ---------------------------------------------------------------- damage

    private boolean allowDamage(LivingEntity entity, DamageSource source, float amount) {
        // no fall damage when you land at or above the height the mirage launched you from
        if (entity instanceof ServerPlayer p && source.is(DamageTypeTags.IS_FALL)) {
            double[] im = impactY.get(p.getUUID());
            if (im != null && p.getY() >= im[0] - 0.5) return false;
        }
        return true;
    }

    private void onDamage(LivingEntity victim, DamageSource source, float base, float taken, boolean blocked) {
        // something hit the mirage -> it hits you
        UUID owner = MIRAGE_OWNER.get(victim.getUUID());
        if (owner != null) {
            victim.setHealth(victim.getMaxHealth());
            ServerPlayer p = sl(victim).getServer().getPlayerList().getPlayer(owner);
            Entity attacker = source.getEntity();
            if (p != null && attacker != null && attacker != p && redirecting.add(owner)) {
                try {
                    p.hurtServer(sl(p), source, base);
                } finally {
                    redirecting.remove(owner);
                }
            }
            return;
        }

        // ghost charge hit with the ghost spear -> lethal, then ghost mode ends
        if (!(source.getEntity() instanceof ServerPlayer a)) return;
        UUID id = a.getUUID();
        if (!isGhost(a) || killing.contains(id) || victim == a || !victim.isAlive()) return;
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

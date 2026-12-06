package com.example.breachswap;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlotGroup;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Fabric port of BreachSwapWindow (Paper plugin).
 * Server-side only. Polls the selected hotbar slot each tick instead of using a mixin.
 */
public class BreachSwapMod implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("BreachSwapWindow");

    record PendingHit(LivingEntity target, double baseDamage, int tick) {}
    record ReachHit(LivingEntity target, double spearDamage, int tick) {}
    record Fall(double dist, int tick) {}
    record Task(int runAt, Runnable run) {}

    private BreachConfig cfg;

    private final Map<UUID, PendingHit> recentHits = new HashMap<>();
    private final Map<UUID, ReachHit> reachHits = new HashMap<>();
    private final Set<UUID> applyingBonus = new HashSet<>();
    private final Map<UUID, Double> peakY = new HashMap<>();
    private final Map<UUID, Fall> fallMemory = new HashMap<>();
    private final Map<UUID, Integer> lastSlot = new HashMap<>();
    private final Map<UUID, Vec3> lastVel = new HashMap<>();
    private final List<Task> tasks = new ArrayList<>();

    @Override
    public void onInitialize() {
        cfg = BreachConfig.load();
        ServerLivingEntityEvents.AFTER_DAMAGE.register(this::onAttack);
        ServerTickEvents.END_SERVER_TICK.register(this::onTick);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> cleanup(handler.getPlayer().getUUID()));
        CommandRegistrationCallback.EVENT.register((dispatcher, ctx, env) -> dispatcher.register(
            Commands.literal("breachwindow")
                .requires(src -> src.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                .then(Commands.argument("ticks", IntegerArgumentType.integer(1, 60))
                    .suggests((c, b) -> SharedSuggestionProvider.suggest(List.of("5", "10", "20", "40", "50", "60"), b))
                    .executes(c -> {
                        int t = IntegerArgumentType.getInteger(c, "ticks");
                        cfg.swapWindowTicks = t;
                        cfg.save();
                        c.getSource().sendSuccess(() -> Component.literal(
                            "§aBreach swap window set to §f" + t + " ticks §7(" + (t * 50) + "ms)§a."), true);
                        return 1;
                    }))
                .then(Commands.literal("player")
                    .then(Commands.argument("name", StringArgumentType.word())
                        .executes(c -> {
                            String n = StringArgumentType.getString(c, "name");
                            cfg.allowedPlayer = n;
                            cfg.save();
                            c.getSource().sendSuccess(() -> Component.literal(
                                "§aAllowed breach swap player set to §f" + n + "§a."), true);
                            return 1;
                        })))
                .executes(c -> {
                    c.getSource().sendSuccess(() -> Component.literal(
                        "§eUsage: /breachwindow <1-60> | /breachwindow player <username>"), false);
                    return 1;
                })));
    }

    // ---------------------------------------------------------------- helpers

    private boolean isAllowed(ServerPlayer p) {
        return p.getGameProfile().name().equalsIgnoreCase(cfg.allowedPlayer.trim());
    }

    private void debug(ServerPlayer p, String msg) {
        if (cfg.debug) p.sendSystemMessage(Component.literal("§7[BreachSwap] " + msg));
    }

    private static ServerLevel sl(Entity e) { return (ServerLevel) e.level(); }

    private static int tickNow(Entity e) { return sl(e).getServer().getTickCount(); }

    private int ench(ServerPlayer p, ItemStack stack, ResourceKey<Enchantment> key) {
        var holder = sl(p).registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(key);
        return EnchantmentHelper.getItemEnchantmentLevel(holder, stack);
    }

    private void cleanup(UUID id) {
        recentHits.remove(id); reachHits.remove(id); peakY.remove(id);
        fallMemory.remove(id); lastSlot.remove(id); lastVel.remove(id); applyingBonus.remove(id);
    }

    // ---------------------------------------------------------------- ticking

    private void onTick(MinecraftServer server) {
        int tick = server.getTickCount();

        for (Iterator<Task> it = tasks.iterator(); it.hasNext(); ) {
            Task t = it.next();
            if (tick >= t.runAt()) { it.remove(); t.run().run(); }
        }

        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            UUID id = p.getUUID();

            if (isAllowed(p)) {
                trackFall(p, tick);

                int slot = p.getInventory().getSelectedSlot();
                Integer prev = lastSlot.put(id, slot);
                if (prev != null && prev != slot) onHotbarSwap(p, tick);

                lastVel.put(id, p.getDeltaMovement());
            }

            PendingHit h = recentHits.get(id);
            if (h != null && tick - h.tick() > cfg.clampedWindow() + 5) recentHits.remove(id);
            ReachHit r = reachHits.get(id);
            if (r != null && tick - r.tick() > cfg.clampedReachWindow() + 5) reachHits.remove(id);
        }
    }

    private void trackFall(ServerPlayer p, int tick) {
        UUID id = p.getUUID();
        double y = p.getY();
        Double peak = peakY.get(id);
        boolean resetting = p.onGround() || p.isInWater() || p.onClimbable()
            || p.getAbilities().flying || p.isFallFlying();
        if (resetting) {
            if (p.onGround() && peak != null && peak - y > 0.5) {
                fallMemory.put(id, new Fall(peak - y, tick));
            }
            peakY.put(id, y);
        } else {
            peakY.put(id, peak == null ? y : Math.max(peak, y));
        }
    }

    private double fallDistance(ServerPlayer p) {
        UUID id = p.getUUID();
        boolean airborne = !(p.onGround() || p.isInWater() || p.onClimbable()
            || p.getAbilities().flying || p.isFallFlying());
        if (airborne) {
            Double peak = peakY.get(id);
            double tracked = peak == null ? 0 : peak - p.getY();
            return Math.max(p.fallDistance, tracked);
        }
        Fall m = fallMemory.get(id);
        if (m != null && tickNow(p) - m.tick() <= cfg.fallMemoryTicks) return m.dist();
        return 0;
    }

    // ---------------------------------------------------------------- attack tracking

    private void onAttack(LivingEntity victim, DamageSource source, float baseDamage, float damageTaken, boolean blocked) {
        if (!(source.getEntity() instanceof ServerPlayer attacker)) return;
        if (source.getDirectEntity() != attacker) return;          // melee only
        if (!isAllowed(attacker) || applyingBonus.contains(attacker.getUUID())) return;

        UUID id = attacker.getUUID();
        ItemStack weapon = attacker.getMainHandItem();
        int tick = tickNow(attacker);

        // --- spear reach hit
        if (weapon.is(ItemTags.SPEARS)) {
            if (!cfg.reachSwapEnabled) return;
            double dist = attacker.distanceTo(victim);
            debug(attacker, String.format("spear hit, distance=%.1f (needs %.1f)", dist, cfg.reachMinDistance));
            if (dist >= cfg.reachMinDistance) {
                reachHits.put(id, new ReachHit(victim, baseDamage, tick));
                if (cfg.reachIgnoreLunge && ench(attacker, weapon, Enchantments.LUNGE) > 0) cancelLunge(attacker);
            }
            return;
        }

        // --- sword / axe hit
        boolean sword = weapon.is(ItemTags.SWORDS);
        boolean axe = weapon.is(ItemTags.AXES);
        if (!sword && !axe) return;

        if (sword && cfg.shieldDisableEnabled && victim instanceof Player pv && (blocked || pv.isBlocking())) {
            pv.getCooldowns().addCooldown(Items.SHIELD.getDefaultInstance(), cfg.shieldDisableTicks);
            pv.stopUsingItem();
            sl(pv).playSound(null, pv.getX(), pv.getY(), pv.getZ(),
                SoundEvents.SHIELD_BREAK.value(), SoundSource.PLAYERS, 1.0f, 1.0f);
        }

        recentHits.put(id, new PendingHit(victim, baseDamage, tick));
        debug(attacker, String.format("melee hit tracked, base damage=%.1f", (double) baseDamage));
    }

    private void cancelLunge(ServerPlayer p) {
        Vec3 pre = lastVel.get(p.getUUID());
        if (pre == null) return;
        Runnable fix = () -> {
            Vec3 now = p.getDeltaMovement();
            p.setDeltaMovement(pre.x, now.y, pre.z);
            p.connection.send(new ClientboundSetEntityMotionPacket(p));
        };
        fix.run();
        tasks.add(new Task(tickNow(p) + 1, fix));
    }

    // ---------------------------------------------------------------- swap handling

    private void onHotbarSwap(ServerPlayer p, int tick) {
        UUID id = p.getUUID();
        ItemStack item = p.getMainHandItem();
        boolean isMace = item.is(Items.MACE);
        boolean isSword = item.is(ItemTags.SWORDS);
        if (!isMace && !isSword) return;

        PendingHit hit = recentHits.get(id);
        ReachHit reach = reachHits.get(id);
        debug(p, "swapped to " + (isMace ? "mace" : "sword") + ": melee hit tracked=" + (hit != null)
            + ", reach hit tracked=" + (reach != null));

        if (isMace && hit != null) {
            int elapsed = tick - hit.tick();
            if (elapsed <= cfg.clampedWindow()) {
                recentHits.remove(id);
                if (valid(hit.target())) { applyMaceSwap(p, hit.target(), hit.baseDamage(), item); return; }
            } else {
                debug(p, "too slow: " + elapsed + " ticks (max " + cfg.clampedWindow() + ")");
            }
        }

        if (reach != null && cfg.reachSwapEnabled) {
            int elapsed = tick - reach.tick();
            if (elapsed <= cfg.clampedReachWindow()) {
                reachHits.remove(id);
                if (valid(reach.target())) applyReachSwap(p, reach, item, isMace);
            } else {
                debug(p, "too slow: " + elapsed + " ticks (max " + cfg.clampedReachWindow() + ")");
            }
        }
    }

    private boolean valid(LivingEntity e) { return e != null && e.isAlive() && !e.isRemoved(); }

    private void applyMaceSwap(ServerPlayer p, LivingEntity target, double baseDamage, ItemStack mace) {
        double maceRaw = maceDamage(p, mace);
        int breach = ench(p, mace, Enchantments.BREACH);
        double extra = breachRawBonus(target, maceRaw, baseDamage, breach);
        debug(p, String.format("fall=%.1f density=%d breach=%d mace dmg=%.1f extra=%.1f",
            fallDistance(p), ench(p, mace, Enchantments.DENSITY), breach, maceRaw, extra));
        if (extra > 0) dealExtra(p, target, extra);
        windBurst(p, mace);
    }

    private void applyReachSwap(ServerPlayer p, ReachHit reach, ItemStack item, boolean isMace) {
        double weaponDmg = isMace ? maceDamage(p, item) : weaponDamage(p, item);
        int breach = isMace ? ench(p, item, Enchantments.BREACH) : 0;
        double extra = breachRawBonus(reach.target(), weaponDmg, reach.spearDamage(), breach);
        debug(p, String.format("reach swap: weapon dmg=%.1f spear dmg=%.1f extra=%.1f", weaponDmg, reach.spearDamage(), extra));
        if (extra > 0) dealExtra(p, reach.target(), extra);
        if (isMace) windBurst(p, item);
    }

    // ---------------------------------------------------------------- damage math

    private double maceDamage(ServerPlayer p, ItemStack mace) {
        double dmg = weaponDamage(p, mace);
        if (cfg.densitySwapEnabled) {
            double fall = fallDistance(p);
            dmg += smashBonus(fall) + densityBonus(ench(p, mace, Enchantments.DENSITY), fall);
        }
        return dmg;
    }

    /** Fist base (1) + item attack-damage modifiers + Sharpness. */
    private double weaponDamage(ServerPlayer p, ItemStack stack) {
        double d = 1.0;
        ItemAttributeModifiers mods = stack.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY);
        for (ItemAttributeModifiers.Entry e : mods.modifiers()) {
            if (e.attribute().is(Attributes.ATTACK_DAMAGE)
                && e.slot() == EquipmentSlotGroup.MAINHAND
                && e.modifier().operation() == AttributeModifier.Operation.ADD_VALUE) {
                d += e.modifier().amount();
            }
        }
        int sharp = ench(p, stack, Enchantments.SHARPNESS);
        if (sharp > 0) d += 0.5 * sharp + 0.5;
        return d;
    }

    private static double smashBonus(double fall) {
        if (fall <= 1.5) return 0;
        if (fall <= 3) return 4.0 * fall;
        if (fall <= 8) return 12.0 + 2.0 * (fall - 3);
        return 22.0 + (fall - 8);
    }

    private static double densityBonus(int level, double fall) {
        return level <= 0 || fall <= 1.5 ? 0 : 0.5 * level * fall;
    }

    private static double armorFactor(double armor, double toughness, double damage) {
        double defense = Math.max(armor * 0.2, Math.min(20.0, armor - damage / (2.0 + toughness / 4.0)));
        return 1.0 - defense / 25.0;
    }

    /**
     * Raw damage to deal on top of the hit already landed so the target ends up taking
     * (breached mace damage) - (damage the first weapon already did). Breach cuts armor by 15%/level.
     */
    private double breachRawBonus(LivingEntity target, double newRaw, double oldRaw, int breachLevel) {
        double armor = target.getAttributeValue(Attributes.ARMOR);
        double tough = target.getAttributeValue(Attributes.ARMOR_TOUGHNESS);
        double breachedArmor = Math.max(0, armor * (1.0 - 0.15 * breachLevel));
        double normalAfter = oldRaw * armorFactor(armor, tough, oldRaw);
        double newAfter = newRaw * armorFactor(breachedArmor, tough, newRaw);
        double desired = newAfter - normalAfter;
        if (desired <= 0) return 0;
        return desired / Math.max(0.2, armorFactor(armor, tough, newRaw));
    }

    private void dealExtra(ServerPlayer p, LivingEntity target, double raw) {
        UUID id = p.getUUID();
        ServerLevel level = sl(target);
        applyingBonus.add(id);
        int prevInvuln = getInvuln(target);
        setInvuln(target, 0);
        try {
            target.hurtServer(level, p.damageSources().playerAttack(p), (float) raw);
        } finally {
            setInvuln(target, prevInvuln);
            applyingBonus.remove(id);
        }
        if (cfg.feedbackEffects) {
            level.sendParticles(ParticleTypes.CRIT, target.getX(), target.getY(0.5), target.getZ(), 15, 0.3, 0.3, 0.3, 0.1);
            level.playSound(null, target.getX(), target.getY(), target.getZ(),
                SoundEvents.MACE_SMASH_GROUND, SoundSource.PLAYERS, 0.6f, 1.2f);
        }
    }

    private void windBurst(ServerPlayer p, ItemStack mace) {
        if (!cfg.windburstEnabled) return;
        int level = ench(p, mace, Enchantments.WIND_BURST);
        if (level <= 0) return;
        double boost = cfg.windburstBase + cfg.windburstPerLevel * level;
        Vec3 v = p.getDeltaMovement();
        p.setDeltaMovement(v.x, boost, v.z);
        p.connection.send(new ClientboundSetEntityMotionPacket(p));
        p.resetFallDistance();
        fallMemory.remove(p.getUUID());
        peakY.put(p.getUUID(), p.getY());
        debug(p, "wind burst " + level + " launch=" + String.format("%.2f", boost));
    }

    // ---------------------------------------------------------------- invulnerableTime (private in 26.3, so reflection)

    private static java.lang.reflect.Field invulnField;
    private static boolean invulnFailed;

    private static int getInvuln(LivingEntity e) {
        try {
            if (invulnField == null) {
                invulnField = Entity.class.getDeclaredField("invulnerableTime");
                invulnField.setAccessible(true);
            }
            return invulnField.getInt(e);
        } catch (Exception ex) {
            if (!invulnFailed) { invulnFailed = true; LOGGER.error("Could not access invulnerableTime", ex); }
            return 0;
        }
    }

    private static void setInvuln(LivingEntity e, int v) {
        try {
            if (invulnField == null) {
                invulnField = Entity.class.getDeclaredField("invulnerableTime");
                invulnField.setAccessible(true);
            }
            invulnField.setInt(e, v);
        } catch (Exception ex) {
            if (!invulnFailed) { invulnFailed = true; LOGGER.error("Could not access invulnerableTime", ex); }
        }
    }
            }

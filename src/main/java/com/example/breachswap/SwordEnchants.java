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
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Density / Wind Burst (and the /swordenchant command) for swords, for allowed players only. */
public class SwordEnchants implements ModInitializer {
    private BreachConfig cfg;
    private final Map<UUID, Double> peakY = new HashMap<>();
    private final Map<UUID, double[]> fallMem = new HashMap<>();   // {distance, tick}
    private final Set<UUID> applying = new HashSet<>();
    private static Field invulnField;

    @Override
    public void onInitialize() {
        cfg = BreachConfig.load();
        ServerTickEvents.END_SERVER_TICK.register(this::onTick);
        ServerLivingEntityEvents.AFTER_DAMAGE.register(this::onDamage);
        ServerPlayConnectionEvents.DISCONNECT.register((h, s) -> {
            UUID id = h.getPlayer().getUUID();
            peakY.remove(id); fallMem.remove(id); applying.remove(id);
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, ctx, env) -> dispatcher.register(
            Commands.literal("swordenchant")
                .then(Commands.argument("enchant", StringArgumentType.word())
                    .suggests((c, b) -> SharedSuggestionProvider.suggest(List.of("density", "breach", "wind_burst"), b))
                    .then(Commands.argument("level", IntegerArgumentType.integer(0, 255))
                        .executes(c -> {
                            ServerPlayer p = c.getSource().getPlayerOrException();
                            if (!FreeLunge.isAllowed(p)) {
                                c.getSource().sendFailure(Component.literal("You can't use this."));
                                return 0;
                            }
                            ItemStack stack = p.getMainHandItem();
                            if (!stack.is(ItemTags.SWORDS)) {
                                c.getSource().sendFailure(Component.literal("Hold a sword in your main hand."));
                                return 0;
                            }
                            ResourceKey<Enchantment> key = keyFor(StringArgumentType.getString(c, "enchant"));
                            if (key == null) {
                                c.getSource().sendFailure(Component.literal("Use density, breach or wind_burst."));
                                return 0;
                            }
                            int level = IntegerArgumentType.getInteger(c, "level");
                            var holder = sl(p).registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(key);
                            EnchantmentHelper.updateEnchantments(stack, m -> m.set(holder, level));
                            p.sendSystemMessage(Component.literal("§aSet " + StringArgumentType.getString(c, "enchant")
                                + " to " + level + " on your sword."));
                            return 1;
                        }))));
    }

    private static ResourceKey<Enchantment> keyFor(String name) {
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "density" -> Enchantments.DENSITY;
            case "breach" -> Enchantments.BREACH;
            case "wind_burst", "windburst" -> Enchantments.WIND_BURST;
            default -> null;
        };
    }

    private static ServerLevel sl(Entity e) { return (ServerLevel) e.level(); }

    private int lvl(ServerPlayer p, ItemStack stack, ResourceKey<Enchantment> key) {
        var holder = sl(p).registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(key);
        return EnchantmentHelper.getItemEnchantmentLevel(holder, stack);
    }

    // ---------------------------------------------------------------- fall tracking

    private void onTick(MinecraftServer server) {
        int tick = server.getTickCount();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (!FreeLunge.isAllowed(p)) continue;
            UUID id = p.getUUID();
            double y = p.getY();
            Double peak = peakY.get(id);
            boolean resetting = p.onGround() || p.isInWater() || p.onClimbable()
                || p.getAbilities().flying || p.isFallFlying();
            if (resetting) {
                if (p.onGround() && peak != null && peak - y > 0.5) fallMem.put(id, new double[]{peak - y, tick});
                peakY.put(id, y);
            } else {
                peakY.put(id, peak == null ? y : Math.max(peak, y));
            }
        }
    }

    private double fallDistance(ServerPlayer p) {
        UUID id = p.getUUID();
        boolean airborne = !(p.onGround() || p.isInWater() || p.onClimbable()
            || p.getAbilities().flying || p.isFallFlying());
        if (airborne) {
            Double peak = peakY.get(id);
            return Math.max(p.fallDistance, peak == null ? 0 : peak - p.getY());
        }
        double[] m = fallMem.get(id);
        if (m != null && sl(p).getServer().getTickCount() - m[1] <= cfg.fallMemoryTicks) return m[0];
        return 0;
    }

    // ---------------------------------------------------------------- hits

    private void onDamage(LivingEntity victim, DamageSource source, float base, float taken, boolean blocked) {
        if (!cfg.swordEnchantsEnabled) return;
        if (!(source.getEntity() instanceof ServerPlayer a) || source.getDirectEntity() != a) return;
        UUID id = a.getUUID();
        if (applying.contains(id) || !FreeLunge.isAllowed(a)) return;

        ItemStack weapon = a.getMainHandItem();
        if (!weapon.is(ItemTags.SWORDS)) return;
        int density = lvl(a, weapon, Enchantments.DENSITY);
        int wind = lvl(a, weapon, Enchantments.WIND_BURST);
        if (density <= 0 && wind <= 0) return;

        double fall = fallDistance(a);
        boolean smash = fall >= 1.5;

        if (density > 0 && smash && victim.isAlive() && victim != a) {
            double extra = 0.5 * density * fall * cfg.swordDensityMultiplier;
            if (extra > 0) {
                applying.add(id);
                int prev = getInvuln(victim);
                setInvuln(victim, 0);
                try {
                    victim.hurtServer(sl(victim), a.damageSources().playerAttack(a), (float) extra);
                } finally {
                    setInvuln(victim, prev);
                    applying.remove(id);
                }
            }
        }

        if (wind > 0 && (smash || !cfg.swordWindBurstNeedsFall)) {
            double boost = cfg.swordWindBurstBase + cfg.swordWindBurstPerLevel * wind;
            Vec3 v = a.getDeltaMovement();
            a.setDeltaMovement(v.x, boost, v.z);
            a.connection.send(new ClientboundSetEntityMotionPacket(a));
            a.resetFallDistance();
            fallMem.remove(id);
            peakY.put(id, a.getY());
        }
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

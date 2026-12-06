package com.example.breachswap.mixin;

import com.example.breachswap.FreeLunge;
import com.example.breachswap.GhostMode;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.enchantment.EnchantedItemInUse;
import net.minecraft.world.item.enchantment.effects.ApplyExhaustion;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ApplyExhaustion.class)
public class ApplyExhaustionMixin {
    @Inject(method = "apply", at = @At("HEAD"), cancellable = true)
    private void freelunge$skipHunger(ServerLevel level, int enchantLevel, EnchantedItemInUse item,
                                      Entity entity, Vec3 pos, CallbackInfo ci) {
        if (FreeLunge.isAllowed(entity)) {
            ci.cancel();                                   // no hunger cost
            if (entity instanceof ServerPlayer p) GhostMode.onJab(p);   // Lunge jab -> ghost mode
        }
    }
}

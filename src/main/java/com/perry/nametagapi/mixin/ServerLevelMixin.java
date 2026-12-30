package com.perry.nametagapi.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.perry.nametagapi.impl.NameTagRegistry;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin {
    // 重复 UUID 会让原版直接返回 false，既没有 setRemoved，也没有卸载事件。
    @ModifyReturnValue(method = "addEntity", at = @At("RETURN"))
    private boolean nametagapi$checkSpawn(boolean added, Entity entity) {
        if (!added) NameTagRegistry.onRejectedSpawn(entity);
        return added;
    }

    @ModifyReturnValue(method = "tryAddFreshEntityWithPassengers", at = @At("RETURN"))
    private boolean nametagapi$checkPassengers(boolean added, Entity entity) {
        if (!added) entity.getSelfAndPassengers().forEach(NameTagRegistry::onRejectedSpawn);
        return added;
    }
}

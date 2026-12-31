package com.perry.nametagapi.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.perry.nametagapi.impl.NameTagRegistry;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerEntity.class)
public abstract class ServerEntityMixin {
    @Shadow @Final private Entity entity;
    @Shadow public abstract Vec3 getPositionBase();

    @WrapMethod(method = "addPairing")
    private void nametagapi$pair(ServerPlayer player, Operation<Void> original) {
        NameTagRegistry.pair(entity, player, getPositionBase(), () -> original.call(player));
    }

    @Inject(method = "addPairing", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;send(Lnet/minecraft/network/protocol/Packet;)V",
            shift = At.Shift.AFTER))
    private void nametagapi$sent(ServerPlayer player, CallbackInfo ci) {
        NameTagRegistry.pairingSent(entity, player);
    }

    @Inject(method = "removePairing", at = @At("HEAD"))
    private void nametagapi$removePairing(ServerPlayer player, CallbackInfo ci) {
        NameTagRegistry.onStopTracking(entity, player);
    }
}

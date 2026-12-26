package com.perry.nametagapi.impl;

import com.perry.nametagapi.api.FollowMode;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityAttachment;
import net.minecraft.world.entity.OminousItemSpawner;
import net.minecraft.world.entity.ItemSteerable;
import net.minecraft.world.entity.PlayerRideable;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;

import net.minecraft.world.entity.vehicle.VehicleEntity;
import net.minecraft.world.phys.Vec3;

/** 每个宿主只选择一种跟随方式，避免同一组成员落在不同的座位上。 */
final class FollowStrategy {
    private FollowStrategy() {
    }

    /** 这两类宿主没有自己的 ChunkMap.TrackedEntity，收不到配对事件。 */
    static boolean needsObserverSync(Entity entity) {
        return entity instanceof EnderDragonPart || entity.getType().clientTrackingRange() == 0;
    }

    static boolean usePosition(Entity entity, FollowMode mode) {
        return switch (mode) {
            case POSITION -> true;
            case PASSENGER -> false;
            // 船会按乘客总数移动真实玩家的座位。即使当前空载，也不要抢占可骑乘实体的座位。
            // OminousItemSpawner 在客户端强制骑乘时也会拒绝乘客。
            case AUTO -> needsObserverSync(entity) || entity.isVehicle()
                    || entity instanceof VehicleEntity || entity instanceof PlayerRideable
                    || entity instanceof ItemSteerable || entity instanceof OminousItemSpawner
                    || entity.getAttachments().getNullable(EntityAttachment.PASSENGER, 1, 0) != null;
        };
    }

    /** 与原版 EntityRenderer 的名字位置使用相同的挂点，行间距由布局统一叠加。 */
    static Vec3 anchorPosition(Entity entity) {
        Vec3 offset = entity.getAttachments().getNullable(EntityAttachment.NAME_TAG, 0, entity.getYRot());
        return offset == null ? entity.position().add(0, entity.getBbHeight(), 0) : entity.position().add(offset);
    }
}

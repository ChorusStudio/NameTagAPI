package com.perry.nametagapi.impl;

import com.perry.nametagapi.api.PlayerFollow;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntityAttachment;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.util.HashMap;
import java.util.Map;

/** 一次结算中同一玩家的所有观察者共享。只保存值，不持有玩家或模板。 */
final class PlayerPose {
    private final Map<PlayerFollow, Transform> transforms = new HashMap<>();

    // 槽内 offset = p - Qp，躯干 offset = J - A。四元数一经发布不再修改。
    record Transform(Quaternionfc rotation, Vec3 offset, float scale, boolean body) {
        static final Transform HIDDEN = new Transform(null, Vec3.ZERO, 0, true);

        Vector3f translate(Vector3fc local, float lift) {
            return rotation.transform(local, new Vector3f()).mul(scale)
                    .add((float) offset.x, (float) offset.y + (body ? 0 : lift), (float) offset.z);
        }
    }

    Transform resolve(ServerPlayer player, Vec3 base, PlayerFollow follow) {
        Transform cached = transforms.get(follow);
        if (cached != null) return cached;
        Transform result = follow.mode() == PlayerFollow.Mode.BODY
                ? body(player, base) : slot(player, follow);
        transforms.put(follow, result);
        return result;
    }

    private static float radians(float degrees) {
        return (float) Math.toRadians(degrees);
    }

    private static Transform slot(ServerPlayer player, PlayerFollow follow) {
        float yaw = follow.mode() == PlayerFollow.Mode.BODY_YAW ? player.yBodyRot : player.getYRot();
        var rotation = new Quaternionf().rotationY(-radians(Mth.wrapDegrees(yaw)));
        Vec3 pivot = follow.pivot();
        if (follow.mode() == PlayerFollow.Mode.HEAD) {
            rotation.rotateX(radians(player.getXRot()));
            if (pivot == null) pivot = new Vec3(0, player.isCrouching() ? -0.76390625 : -0.6928125, 0);
        }
        Vec3 offset = pivot == null ? Vec3.ZERO : pivot.subtract(rotate(rotation, pivot));
        return new Transform(rotation, offset, 1, false);
    }

    private static Vec3 rotate(Quaternionfc rotation, Vec3 point) {
        var v = rotation.transform(point.x, point.y, point.z, new Vector3d());
        return new Vec3(v.x, v.y, v.z);
    }

    // 按 AvatarRenderer 的模型根和 HumanoidModel 的躯干关节计算，忽略挥臂扭腰。
    private static Transform body(ServerPlayer player, Vec3 base) {
        boolean neutral = player.isPassenger() || player.isSleeping() || !player.isAlive() || player.isAutoSpinAttack();
        boolean crouching = !neutral && player.isCrouching();
        float scale = player.getScale();
        var rotation = new Quaternionf().rotationY(-radians(Mth.wrapDegrees(player.yBodyRot)));
        boolean swimming = false;
        float swim = player.getSwimAmount(1);
        if (!neutral && player.isFallFlying()) {
            float ticks = player.getFallFlyingTicks() + 1;
            rotation.rotateX(Math.min(1, ticks * ticks / 100) * radians(90 + player.getXRot()));
            rotation.rotateY(flightYaw(player));
        } else if (!neutral && swim > 0) {
            float pitch = player.isInWater() ? player.getXRot() : 0;
            rotation.rotateX(swim * radians(90 + pitch));
            swimming = player.isVisuallySwimming();
        }

        double height = (1.501 - (crouching ? 3.2 / 16 : 0)) * 15 / 16;
        Vec3 joint = rotate(rotation, new Vec3(0, height - (swimming ? 1 : 0), swimming ? -0.3 : 0))
                .add(0, crouching ? -0.125 : 0, 0).scale(scale);
        // 与 LivingEntity.getPassengerRidingPosition 一致。比例变化时 getAttachments() 的缓存可能还未刷新。
        Vec3 anchor = base == null
                ? player.getDimensions(player.getPose()).attachments().getClamped(EntityAttachment.PASSENGER, 0, player.getYRot())
                : base.subtract(player.position());
        if (crouching) rotation.rotateX(0.5f);
        return new Transform(rotation, joint.subtract(anchor), scale, true);
    }

    private static float flightYaw(ServerPlayer player) {
        Vec3 movement = player.getKnownMovement();
        Vec3 look = player.getViewVector(1);
        if (movement.horizontalDistanceSqr() <= 1e-5 || look.horizontalDistanceSqr() <= 1e-5) return 0;
        double dot = movement.horizontal().normalize().dot(look.horizontal().normalize());
        return (float) (Math.signum(movement.x * look.z - movement.z * look.x) * Math.acos(Math.min(1, Math.abs(dot))));
    }
}

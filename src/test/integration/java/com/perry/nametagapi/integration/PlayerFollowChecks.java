package com.perry.nametagapi.integration;

import com.mojang.authlib.GameProfile;
import com.perry.nametagapi.api.*;
import com.perry.nametagapi.impl.FollowMode;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.integration.IntegrationServer.Probe;
import com.perry.nametagapi.mixin.DisplayAccessor;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket.Rot;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.util.List;
import java.util.UUID;

import static com.perry.nametagapi.integration.IntegrationServer.*;

final class PlayerFollowChecks {
    private static final Identifier GROUP = Identifier.fromNamespaceAndPath("test", "outfit");
    private static final Identifier LABEL = Identifier.fromNamespaceAndPath("other", "label");

    static void run(ServerLevel level) {
        dynamic(level);
        rotation(level);
        interval(level);
        shared(level);
        body(level);
        prone(level);
        templateOwnership(level);
        branches(level);
        invalidHost(level);
    }

    private static int id(ServerPlayer host, Probe observer, String key) {
        return NameTags.visible(host, observer.player).get(GROUP).stream()
                .filter(member -> member.key().equals(key)).findFirst().orElseThrow().entityId();
    }

    private static void near(Vector3fc actual, float x, float y, float z) {
        check(actual.distance(x, y, z) < 1e-5, "expected " + new Vector3f(x, y, z) + ", got " + actual);
    }

    private static boolean has(ClientboundSetEntityDataPacket packet, EntityDataAccessor<?> field) {
        return packet.packedItems().stream().anyMatch(item -> item.id() == field.id());
    }

    private static void dynamic(ServerLevel level) {
        var host = new Probe(level, "Wearer").player;
        host.yBodyRot = 0;
        var full = new Probe(level, "Full");
        var compact = new Probe(level, "Compact");
        var item = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        item.getEntityData().set(DisplayAccessor.translation(), new Vector3f(0, -.3f, -.2f));
        var group = DisplayGroup.builder().part("pack", item).follow(PlayerFollow.HEAD)
                .part("title", item, PlayerFollow.NONE).follow(PlayerFollow.BODY).build();
        var parts = group.parts();
        check(parts.equals(List.of(new DisplayPart("pack", item, PlayerFollow.BODY),
                new DisplayPart("title", item))), "lost resolved defaults");
        NameTags.attach(host, GROUP, group);
        full.pair(host);
        compact.pair(host);
        step(level);
        int pack = id(host, full, "pack");
        int title = id(host, full, "title");
        near(value(full.metadata(pack), DisplayAccessor.translation()), 0, -.6928125f, -.2f);
        near(value(full.metadata(title), DisplayAccessor.translation()), 0, 0, -.2f);
        full.reset();
        compact.reset();
        var subset = List.of(parts.getFirst());
        NameTags.attach(host, GROUP, (DisplayTag) (_, viewer) -> viewer == full.player ? parts : subset);
        step(level);
        check(full.sends == 0 && compact.removedOnly(title) && compact.metadataCount == 0
                && id(host, compact, "pack") == pack, "filtering parts changed the coordinate system");
        compact.reset();
        host.yBodyRot = 90;
        step(level);
        for (var probe : List.of(full, compact)) {
            check(probe.packetCount == 1, "pure rotation rebuilt group");
            near(value(probe.metadata(pack), DisplayAccessor.translation()), .2f, -.6928125f, 0);
            probe.reset();
        }
        NameTags.attach(host, GROUP, (DisplayTag) (_, viewer) -> viewer == full.player ? parts
                : List.of(new DisplayPart("pack", item)));
        step(level);
        check(full.sends == 0 && compact.packetCount == 1, "per-viewer follow change leaked");
        near(value(compact.metadata(pack), DisplayAccessor.translation()), 0, 0, -.2f);
        check(value(compact.metadata(pack), DisplayAccessor.leftRotation()).equals(0, 0, 0, 1), "left not reset");
        near(item.getEntityData().get(DisplayAccessor.translation()), 0, -.3f, -.2f);
        clear(host);
    }

    private static void rotation(ServerLevel level) {
        var owner = new Probe(level, "Hat");
        var host = owner.player;
        var peer = new Probe(level, "Peer");
        host.setYRot(0);
        host.setXRot(0);
        var item = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        item.setTransformationInterpolationDuration(2);
        item.getEntityData().set(DisplayAccessor.translation(), new Vector3f(0, 1, 0));
        var left = new Quaternionf().rotationZ(.4f);
        item.getEntityData().set(DisplayAccessor.leftRotation(), left);
        var head = PlayerFollow.HEAD.around(Vec3.ZERO);
        NameTags.attach(host, GROUP, DisplayGroup.builder().showToSelf().part("hat", item, head)
                .part("halo", item, PlayerFollow.HEAD_YAW).build());
        NameTags.attach(host, LABEL, DisplayGroup.builder().priority(10).part("line", item).height(.5).build());
        peer.pair(host);
        step(level);
        int hat = id(host, owner, "hat");
        var delay = DisplayAccessor.interpolationDelay();
        check(!has(owner.metadata(hat), delay), "initial start");
        owner.reset();
        peer.reset();
        host.setXRot(90);
        step(level);
        for (var probe : List.of(owner, peer)) {
            var data = probe.metadata(hat);
            check(probe.packetCount == 1 && value(data, delay) == 0, "pitch affected yaw-only member");
            near(value(data, DisplayAccessor.translation()), 0, probe == owner ? .3f : .8f, 1);
            var q = value(data, DisplayAccessor.leftRotation());
            check(q.equals(new Quaternionf().rotationX((float) Math.PI / 2).mul(left), 1e-5f), "rotation order");
            probe.reset();
        }
        step(level);
        check(owner.sends == 0 && peer.sends == 0, "static pose resent");
        host.setYRot(90);
        item.setTransformationInterpolationDelay(5);
        step(level);
        var data = owner.metadata(hat);
        near(value(data, DisplayAccessor.translation()), -1, .3f, 0);
        check(value(data, delay) == 5 && data.packedItems().stream().filter(v -> v.id() == delay.id()).count() == 1,
                "explicit delay overwritten or duplicated");
        owner.reset();
        item.setTransformationInterpolationDelay(5);
        NameTags.attach(host, GROUP, DisplayGroup.builder().showToSelf().follow(PlayerFollow.HEAD).part("hat", item).build());
        step(level);
        near(value(owner.metadata(hat), DisplayAccessor.translation()), -1.6928125f, -.3928125f, 0);
        check(value(owner.metadata(hat), delay) == 5, "same-source switch lost event");
        owner.reset();
        item.getEntityData().set(DisplayAccessor.translation(), new Vector3f(0, 2, 0));
        host.setXRot(0);
        step(level);
        data = owner.metadata(hat);
        near(value(data, DisplayAccessor.translation()), 0, 2.3f, 0);
        check(value(data, delay) == 0, "simultaneous pose and template update");
        owner.reset();
        item.setYRot(2);
        step(level);
        check(owner.packetCount == 1 && id(host, owner, "hat") == hat, "entity yaw changed binding");
        checkRotation(owner, hat, 2, 0);
        owner.reset();
        item.setYRot(2.1f);
        step(level);
        check(owner.sends == 0, "same packed yaw resent");
        item.setXRot(-30);
        step(level);
        check(owner.packetCount == 1, "pitch-only update");
        checkRotation(owner, hat, 2.1f, -30);
        owner.reset();
        item.setYRot(0);
        item.setXRot(0);
        step(level);
        check(owner.packetCount == 1, "zero rotation reset");
        checkRotation(owner, hat, 0, 0);
        clear(host);
    }

    private static void checkRotation(Probe probe, int id, float yaw, float pitch) {
        check(probe.packets.getLast() instanceof Rot, "expected entity rotation last");
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Rot.STREAM_CODEC.encode(buffer, (Rot) probe.packets.getLast());
            check(buffer.readVarInt() == id, "rotation targeted wrong virtual entity");
            buffer.readBoolean(); // onGround
            check(buffer.readByte() == Mth.packDegrees(yaw) && buffer.readByte() == Mth.packDegrees(pitch),
                    "incorrect packed yaw or pitch");
        } finally {
            buffer.release();
        }
    }

    private static void interval(ServerLevel level) {
        var slow = PlayerFollow.BODY_YAW.every(4);
        check(slow.every(1).equals(PlayerFollow.BODY_YAW), "default interval");
        check(slow.around(Vec3.ZERO).equals(PlayerFollow.BODY_YAW.around(Vec3.ZERO).every(4)), "lost pivot or interval");
        for (int ticks : new int[]{-1, 0, 2}) {
            try {
                (ticks == 2 ? PlayerFollow.NONE : slow).every(ticks);
                throw new AssertionError("accepted invalid interval " + ticks);
            } catch (IllegalArgumentException expected) {
                // Invalid interval or disabled follow.
            }
        }

        var owner = new Probe(level, "Cadence");
        var peer = new Probe(level, "Late");
        var host = owner.player;
        var wing = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var orbit = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        orbit.setTransformationInterpolationDuration(4);
        var delay = DisplayAccessor.interpolationDelay();
        var left = DisplayAccessor.leftRotation();
        // First show one tick before the next global sample.
        while (step(level) % 4 != 2) {}
        host.yBodyRot = 30;
        NameTags.attach(host, GROUP, DisplayGroup.builder().showToSelf().follow(slow)
                .part("wing", wing, PlayerFollow.BODY).part("orbit", orbit).build());
        step(level);
        int fastId = id(host, owner, "wing");
        int slowId = id(host, owner, "orbit");
        checkYaw(owner.metadata(slowId), 30);
        check(!has(owner.metadata(slowId), delay), "initial interval start");
        for (int i = 0; i <= 4; i++) {
            owner.reset();
            host.yBodyRot = 40 + 10 * i;
            if (i == 1) peer.pair(host);
            if (i == 2) orbit.getEntityData().set(DisplayAccessor.translation(), new Vector3f(0, 0, -1));
            step(level);
            checkYaw(owner.metadata(fastId), host.yBodyRot);
            if (i == 0 || i == 4) {
                var data = owner.metadata(slowId);
                checkYaw(data, host.yBodyRot);
                check(value(data, delay) == 0 && owner.metadataCount == 2, "interval interpolation");
            } else if (i == 2) {
                var data = owner.metadata(slowId);
                double angle = Math.toRadians(40);
                near(value(data, DisplayAccessor.translation()), (float) Math.sin(angle), .3f, (float) -Math.cos(angle));
                check(!has(data, delay) && !has(data, left), "template edit sampled pose");
            } else {
                check(owner.metadataCount == 1, "early follow update");
                if (i == 1) checkYaw(peer.metadata(slowId), 40);
            }
        }
        owner.reset();
        for (int i = 0; i < 4; i++) step(level);
        check(owner.metadataCount == 0, "stationary interval resent");
        host.yBodyRot = 90;
        NameTags.attach(host, GROUP, DisplayGroup.builder().showToSelf()
                .part("wing", wing, PlayerFollow.BODY).part("orbit", orbit, slow.every(2)).build());
        step(level);
        checkYaw(owner.metadata(slowId), 90);
        clear(host);
    }

    private static void checkYaw(ClientboundSetEntityDataPacket data, float yaw) {
        var expected = new Quaternionf().rotationY((float) Math.toRadians(-yaw));
        check(value(data, DisplayAccessor.leftRotation()).equals(expected, 1e-5f), "expected yaw " + yaw);
    }

    private static void shared(ServerLevel level) {
        var a = new Probe(level, "East");
        var b = new Probe(level, "West");
        var tail = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        tail.getEntityData().set(DisplayAccessor.translation(), new Vector3f(0, 0, -1));
        var group = DisplayGroup.builder().showToSelf().part("tail", tail,
                PlayerFollow.BODY_YAW.around(new Vec3(0, 0, -.25))).build();
        a.player.yBodyRot = 90;
        b.player.yBodyRot = -90;
        NameTags.attach(a.player, GROUP, group);
        NameTags.attach(b.player, GROUP, group);
        step(level);
        int first = id(a.player, a, "tail");
        int second = id(b.player, b, "tail");
        near(value(a.metadata(first), DisplayAccessor.translation()), .75f, .3f, -.25f);
        near(value(b.metadata(second), DisplayAccessor.translation()), -.75f, .3f, -.25f);
        a.reset();
        b.reset();
        a.player.yBodyRot = 180;
        step(level);
        check(a.packetCount == 1 && b.sends == 0, "host poses leaked");
        a.reset();
        a.player.yBodyRot = -180;
        tail.getEntityData().set(DisplayAccessor.leftRotation(), new Quaternionf(0, 0, 0, -1));
        step(level);
        check(a.sends == 0 && b.sends == 0, "equivalent rotation resent");
        clear(a.player);
        tail.getEntityData().set(DisplayAccessor.translation(), new Vector3f(0, 0, -2));
        step(level);
        near(value(b.metadata(second), DisplayAccessor.translation()), -1.75f, .3f, -.25f);
        clear(b.player);
    }

    private static void body(ServerLevel level) {
        var owner = new Probe(level, "Body");
        var host = owner.player;
        host.yBodyRot = 0;
        var item = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        item.getEntityData().set(DisplayAccessor.translation(), new Vector3f(0, -.3f, -.2f));
        item.getEntityData().set(DisplayAccessor.scale(), new Vector3f(1, 2, 3));
        NameTags.attach(host, GROUP, DisplayGroup.builder().showToSelf().follow(PlayerFollow.BODY).part("pack", item).build());
        step(level);
        int pack = id(host, owner, "pack");
        owner.reset();
        host.setPose(Pose.CROUCHING);
        step(level);
        near(value(owner.metadata(pack), DisplayAccessor.translation()), 0, -.57270217f, -.31934416f);
        host.setPose(Pose.STANDING);
        host.getAttribute(Attributes.SCALE).setBaseValue(2);
        owner.reset();
        step(level);
        near(value(owner.metadata(pack), DisplayAccessor.translation()), 0, -1.385625f, -.4f);
        near(value(owner.metadata(pack), DisplayAccessor.scale()), 2, 4, 6);
        owner.reset();
        NameTags.attach(host, LABEL, DisplayGroup.builder().showToSelf().priority(1).part("line", item).build());
        step(level);
        check(owner.metadataCount == 1, "lift alone resent BODY");
        owner.reset();
        NameTags.attach(host, GROUP, DisplayGroup.builder().showToSelf().part("pack", item).build());
        step(level);
        near(value(owner.metadata(pack), DisplayAccessor.scale()), 1, 2, 3);
        clear(host);
    }

    // 固定姿态采样输入，仍由真实的服务端同步逻辑生成差分包。
    private static void prone(ServerLevel level) {
        var host = new ServerPlayer(level.getServer(), level, new GameProfile(UUID.randomUUID(), "Glider"),
                ClientInformation.createDefault()) {
            @Override public float getSwimAmount(float partialTick) { return 1; }
            @Override public boolean isFallFlying() { return getPose() == Pose.FALL_FLYING; }
            @Override public int getFallFlyingTicks() { return 10; }
            @Override public Vec3 getKnownMovement() { return Vec3.ZERO; }
        };
        var peer = new Probe(level, "Watcher");
        host.yBodyRot = 0;
        host.setXRot(0);
        host.setPose(Pose.SWIMMING);
        var item = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        NameTags.attach(host, GROUP, DisplayGroup.builder().part("origin", item, PlayerFollow.BODY).build());
        peer.pair(host);
        step(level);
        int origin = id(host, peer, "origin");
        near(value(peer.metadata(origin), DisplayAccessor.translation()), 0, -.3f, .4071875f);
        peer.reset();
        host.setPose(Pose.STANDING);
        step(level);
        near(value(peer.metadata(origin), DisplayAccessor.translation()), 0, -1.8f, 1.4071875f);
        peer.reset();
        host.setPose(Pose.FALL_FLYING);
        NameTagRegistry.setFollowMode(host, FollowMode.POSITION);
        step(level);
        near(value(peer.metadata(origin), DisplayAccessor.translation()), 0, -.6f, 1.4071875f);
        peer.reset();
        host.setXRot(90);
        step(level);
        near(value(peer.metadata(origin), DisplayAccessor.translation()), 0, -2.0071875f, 0);
        clear(host);
    }

    private static void templateOwnership(ServerLevel level) {
        var owner = new Probe(level, "Template");
        var host = owner.player;
        host.yBodyRot = 0;
        var pack = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        pack.setYRot(45);
        pack.setXRot(-22.5f);
        NameTags.attach(host, GROUP, DisplayGroup.builder().showToSelf().part("pack", pack, PlayerFollow.BODY).build());
        step(level);
        int first = id(host, owner, "pack");
        check(owner.count(Rot.class) == 0 && owner.packets.stream().anyMatch(packet ->
                packet instanceof ClientboundAddEntityPacket add && add.getId() == first
                        && add.getYRot() == 45 && add.getXRot() == -22.5f), "initial entity rotation");
        owner.reset();
        pack.setYRot(90);
        pack.setBillboardConstraints(Display.BillboardConstraints.CENTER);
        host.yBodyRot = 90;
        step(level);
        check(id(host, owner, "pack") == first && owner.removed() == 0
                && owner.count(ClientboundSetPassengersPacket.class) == 0, "template settings changed membership");
        var data = owner.metadata(first);
        check(owner.packetCount == 2 && owner.packets.getFirst() == data, "follow metadata must precede rotation");
        checkRotation(owner, first, 90, -22.5f);
        check(has(data, DisplayAccessor.leftRotation()) && value(data, DisplayAccessor.billboardRenderConstraints())
                == Display.BillboardConstraints.CENTER.ordinal(), "template settings suppressed BODY or billboard");
        clear(host);
    }

    private static void branches(ServerLevel level) {
        var owner = new Probe(level, "Layered");
        var host = owner.player;
        var common = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var extra = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var group = DisplayGroup.builder().showToSelf().follow(PlayerFollow.BODY);
        for (int i = 0; i < 64; i++) group.part("tile" + i, common);
        var smaller = group.build();
        var larger = group.part("extra", extra).build();
        NameTags.attach(host, GROUP, larger);
        step(level);
        int tile = id(host, owner, "tile0");
        check(owner.count(ClientboundSetPassengersPacket.class) == 3, "65 members require two branches");
        owner.reset();
        NameTags.attach(host, GROUP, smaller);
        step(level);
        check(owner.removed() == 3 && owner.count(ClientboundSetPassengersPacket.class) == 1
                && NameTags.visible(host, host).get(GROUP).size() == 64, "stale passenger branches");
        owner.reset();
        NameTags.attach(host, GROUP, larger);
        step(level);
        check(owner.count(ClientboundAddEntityPacket.class) == 3 && id(host, owner, "tile0") == tile,
                "restoring branches rebuilt existing members");
        owner.reset();
        host.yBodyRot += 30;
        step(level);
        check(owner.metadataCount == 65 && owner.packetCount == 65, "pure rotation remounted branches");
        clear(host);
    }

    private static void invalidHost(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var item = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var group = DisplayGroup.builder().follow(PlayerFollow.BODY_YAW).part("tail", item).build();
        NameTags.attach(host, GROUP, Component.literal("original"));
        var old = NameTags.tags(host).get(GROUP);
        try {
            NameTags.attach(host, GROUP, group);
            throw new AssertionError("accepted non-player");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().contains(GROUP.toString()) && NameTags.tags(host).get(GROUP) == old,
                    "invalid attach mutated slot");
        }
        var peer = new Probe(level, "Invalid");
        NameTags.attach(host, GROUP, (DisplayTag) (_, _) -> group.parts());
        peer.pair(host);
        step(level);
        check(NameTags.visible(host, peer.player).isEmpty(), "invalid dynamic selection visible");
        clear(host);
    }
}

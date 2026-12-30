package com.perry.nametagapi.integration;

import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.api.DisplayGroup;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.impl.FollowMode;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.integration.IntegrationServer.Probe;
import com.perry.nametagapi.mixin.DisplayAccessor;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import static com.perry.nametagapi.integration.IntegrationServer.check;
import static com.perry.nametagapi.integration.IntegrationServer.clear;
import static com.perry.nametagapi.integration.IntegrationServer.step;
import static com.perry.nametagapi.integration.IntegrationServer.value;

/** Trigger nested sends at the connection boundary and replay packets in transport order. */
final class DeliveryChecks {
    private static final Identifier ID = Identifier.fromNamespaceAndPath("test", "delivery");

    static void run(ServerLevel level) {
        nestedPassenger(level);
        interrupt(level, false);
        interrupt(level, true);
        failedPreparation(level);
    }

    private static void nestedPassenger(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var rider = new ArmorStand(level, 0, 64, 0);
        check(rider.startRiding(host, true, false), "nested passenger setup");
        var probe = new Probe(level, "Nested");
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        NameTags.attach(host, ID, template);
        NameTagRegistry.setFollowMode(host, FollowMode.PASSENGER);
        probe.pair(host);
        Runnable vanilla = () -> {
            check(NameTags.visible(host, probe.player).isEmpty(), "premature snapshot in nested send");
            probe.player.connection.send(new ClientboundSetPassengersPacket(host));
            var packet = (ClientboundSetPassengersPacket) probe.packets.getLast();
            check(Arrays.equals(packet.getPassengers(), new int[]{rider.getId()}), "premature passenger publication");
        };
        probe.beforeSend = vanilla;
        probe.afterSend = vanilla;
        step(level);
        int member = NameTags.visible(host, probe.player).get(ID).getFirst().entityId();
        int[] expected = {rider.getId(), member};
        check(probe.count(ClientboundSetPassengersPacket.class) >= 4
                        && probe.packets.getLast() instanceof ClientboundSetPassengersPacket last
                        && last.getVehicle() == host.getId() && Arrays.equals(last.getPassengers(), expected),
                "ordinary nested packet displaced final mount");
        probe.reset();
        int previous = NameTagConfig.REASSERT_INTERVAL_TICKS;
        try {
            NameTagConfig.REASSERT_INTERVAL_TICKS = 1;
            probe.afterSend = () -> NameTagRegistry.onStopTracking(host, probe.player);
            step(level);
        } finally {
            NameTagConfig.REASSERT_INTERVAL_TICKS = previous;
        }
        check(probe.removed() == 1 && NameTags.visible(host, probe.player).isEmpty(), "reassert resurrected viewer");
        probe.reset();
        probe.player.connection.send(new ClientboundSetPassengersPacket(host));
        var mount = (ClientboundSetPassengersPacket) probe.packets.getLast();
        check(Arrays.equals(mount.getPassengers(), new int[]{rider.getId()}), "stale published passengers");
        rider.stopRiding();
        clear(host);
    }

    private static void interrupt(ServerLevel level, boolean middle) {
        var host = new ArmorStand(level, 0, 64, 0);
        var probe = new Probe(level, "Interrupt");
        var template = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var group = DisplayGroup.builder();
        int count = BundlerInfo.BUNDLE_SIZE_LIMIT + 64;
        for (int i = 0; i < count; i++) group.part("part" + i, template);
        NameTags.attach(host, ID, group.build());
        NameTagRegistry.setFollowMode(host, FollowMode.POSITION);
        probe.pair(host);
        Runnable stop = () -> {
            check(NameTags.visible(host, probe.player).isEmpty(), "partial bundle became visible");
            NameTagRegistry.onStopTracking(host, probe.player);
        };
        probe.afterSend = middle ? () -> probe.afterSend = stop : stop;
        step(level);
        var ids = new HashSet<Integer>();
        int generated = 0;
        for (var packet : probe.packets) {
            if (packet instanceof ClientboundAddEntityPacket add) {
                check(ids.add(add.getId()), "repeated add");
                generated++;
            } else if (packet instanceof ClientboundRemoveEntitiesPacket remove) {
                for (int id : remove.entityIds()) check(ids.remove(id), "unspawned identity removed");
            }
        }
        check(generated > 0 && generated < count && ids.isEmpty() && NameTags.visible(host, probe.player).isEmpty(),
                "stopped bundle continued or leaked virtual entities");
        probe.reset();
        step(level);
        check(probe.sends == 0, "stale work after stop");
        clear(host);
    }

    // Inject failures at vanilla reads during source capture and packet construction.
    private static void failedPreparation(ServerLevel level) {
        var failure = new IllegalStateException("simulated vanilla read failure");
        var host = new ArmorStand(level, 0, 64, 0) {
            boolean failPosition;

            @Override public Vec3 position() {
                if (failPosition) throw failure;
                return super.position();
            }
        };
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level) {
            boolean failRotation;
            int reads;

            @Override public float getYRot() {
                if (failRotation) throw failure;
                reads++;
                return super.getYRot();
            }
        };
        var other = new ArmorStand(level, 0, 64, 0);
        var probe = new Probe(level, "Capture");
        NameTags.attach(host, ID, DisplayGroup.builder().part("one", template).part("two", template).build());
        NameTags.attach(other, ID, template);
        probe.pair(host);
        probe.pair(other);
        template.reads = 0;
        step(level);
        check(template.reads == 1 && probe.metadataCount == 3, "duplicate capture for shared source");
        for (int phase = 1; phase <= 2; phase++) {
            template.getEntityData().set(DisplayAccessor.height(), (float) phase);
            template.failRotation = phase == 1;
            host.failPosition = phase == 2;
            try {
                step(level);
                throw new AssertionError("capture or packet build failure swallowed");
            } catch (IllegalStateException error) {
                check(error == failure, "original read failure lost");
            } finally {
                template.failRotation = host.failPosition = false;
            }
            check(NameTags.visible(host, probe.player).isEmpty() && NameTags.visible(other, probe.player).isEmpty(),
                    "partial baseline after failed round");
            probe.reset();
            step(level);
            check(probe.removed() == 3 && probe.count(ClientboundAddEntityPacket.class) == 3,
                    "failed capture or packet build left stale identities");
            for (var member : NameTags.visible(host, probe.player).get(ID)) {
                check(value(probe.metadata(member.entityId()), DisplayAccessor.height()) == phase,
                        "rebuild did not capture current height");
            }
        }
        clear(host);
        clear(other);
    }

    static void failedSend(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var template = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        var probes = List.of(new Probe(level, "Sent"), new Probe(level, "Failed"), new Probe(level, "Skipped"));
        for (var probe : probes) {
            probe.player.setPos(0, 64, 0);
            probe.join(level);
        }
        try {
            check(level.addFreshEntity(host), "failed-send host setup");
            check(NameTagRegistry.trackedPlayers(host).size() == probes.size(), "missing recovery viewers");
            NameTags.attach(host, ID, template);
            recover(level, host, template, probes);
        } finally {
            clear(host);
            host.discard();
            for (var probe : probes) level.removePlayerImmediately(probe.player, Entity.RemovalReason.DISCARDED);
        }
    }

    private static void recover(ServerLevel level, ArmorStand host, Display template, List<Probe> probes) {
        step(level);
        var failure = new IllegalStateException("simulated connection failure");
        int[] sends = {0};
        for (var probe : probes) {
            probe.reset();
            probe.afterSend = () -> {
                if (++sends[0] == 2) throw failure;
            };
        }
        template.getEntityData().set(DisplayAccessor.height(), 2f);
        try {
            step(level);
            throw new AssertionError("send exception swallowed");
        } catch (RuntimeException error) {
            Throwable cause = error;
            while (cause != null && cause != failure) cause = cause.getCause();
            check(cause == failure && sends[0] == 2, "original failure lost or send continued");
        }
        for (var probe : probes) {
            probe.reset();
            check(NameTags.visible(host, probe.player).isEmpty()
                    && !NameTags.playTotemEffect(host, probe.player, ID, "main"), "uncertain state still exposed");
        }
        step(level);
        for (var probe : probes) {
            int id = NameTags.visible(host, probe.player).get(ID).getFirst().entityId();
            check(probe.removed() == 1 && probe.count(ClientboundAddEntityPacket.class) == 1
                    && probe.packets.getFirst() instanceof ClientboundRemoveEntitiesPacket
                    && value(probe.metadata(id), DisplayAccessor.height()) == 2f, "failed delivery did not rebuild");
            probe.reset();
        }
        step(level);
        for (var probe : probes) check(probe.sends == 0, "residual traffic after recovery");
    }
}

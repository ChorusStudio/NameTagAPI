package com.perry.nametagapi.integration;

import com.perry.nametagapi.api.DisplayGroup;
import com.perry.nametagapi.api.DisplayMember;
import com.perry.nametagapi.api.DisplayPart;
import com.perry.nametagapi.api.DisplayTag;
import com.perry.nametagapi.api.NameTags;
import com.perry.nametagapi.api.SeeThroughStatus;
import com.perry.nametagapi.api.TextTag;
import com.perry.nametagapi.impl.NameTagRegistry;
import com.perry.nametagapi.integration.IntegrationServer.Probe;
import com.perry.nametagapi.mixin.DisplayAccessor;
import com.perry.nametagapi.mixin.EntityAccessor;
import com.perry.nametagapi.mixin.TextDisplayAccessor;
import io.netty.buffer.Unpooled;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

import static com.perry.nametagapi.integration.IntegrationServer.check;
import static com.perry.nametagapi.integration.IntegrationServer.checkInvisible;
import static com.perry.nametagapi.integration.IntegrationServer.clear;
import static com.perry.nametagapi.integration.IntegrationServer.step;
import static com.perry.nametagapi.integration.IntegrationServer.value;

/** Verify committed snapshots, callback isolation and per-viewer source transitions through the public API. */
final class ContractChecks {
    private static final Identifier GROUP = Identifier.fromNamespaceAndPath("first", "title");
    private static final Identifier LABEL = Identifier.fromNamespaceAndPath("second", "title");

    static void run(ServerLevel level) {
        simpleLabels(level);
        replaceEqualText(level);
        borrowedParts(level);
        textDeltas(level);
        displayFlags(level);
        MutationChecks.run(level);
        snapshots(level);
        slotChanges(level);
        rejoinDuringCleanup(level);
        personalText(level);
        selfVisibility(level);
        redraw(level);
        callbackFailure(level);
        interpolation(level);
        translation(level);
        freeze(level);
        DeliveryChecks.run(level);
    }

    private static DisplayMember member(Entity host, Probe probe, Identifier id) {
        return NameTags.visible(host, probe.player).get(id).getFirst();
    }

    private static void simpleLabels(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var a = new Probe(level, "ReaderA");
        var b = new Probe(level, "ReaderB");
        NameTags.attach(host, LABEL, (entity, viewer) ->
                Component.literal(entity == host && viewer == a.player ? "A" : "B"));
        var icon = new Display.ItemDisplay(EntityType.ITEM_DISPLAY, level);
        NameTags.attach(host, GROUP, icon);
        a.pair(host);
        b.pair(host);
        check(!NameTags.playTotemEffect(host, a.player, LABEL) && a.sends == 0, "effect before first display");
        step(level);
        for (var probe : List.of(a, b)) {
            var data = probe.metadata(member(host, probe, LABEL).entityId());
            check(value(data, TextDisplayAccessor.text()).getString().equals(probe == a ? "A" : "B"),
                    "text lambda lost viewer context");
            probe.reset();
        }
        check(NameTags.playTotemEffect(host, a.player, LABEL)
                && NameTags.playTotemEffect(host, a.player, GROUP)
                && a.count(ClientboundEntityEventPacket.class) == 2 && b.sends == 0, "default effect target");
        NameTags.detach(host, LABEL);
        check(!NameTags.playTotemEffect(host, a.player, LABEL), "effect on detached label");
        NameTags.attach(host, GROUP, DisplayGroup.builder().part("icon", icon).build());
        step(level);
        a.reset();
        check(!NameTags.playTotemEffect(host, a.player, GROUP) && a.sends == 0
                && NameTags.playTotemEffect(host, a.player, GROUP, "icon"), "unexpected fallback to first member");
        clear(host);
    }

    private static void borrowedParts(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var p = new Probe(level, "Borrow");
        var first = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var second = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        first.setText(Component.literal("first"));
        second.setText(Component.literal("second"));
        var parts = new ArrayList<>(List.of(new DisplayPart("a", first), new DisplayPart("b", second)));
        NameTags.attach(host, GROUP, (DisplayTag) (ignoredHost, ignoredViewer) -> parts);
        p.pair(host);
        step(level);
        var original = NameTags.visible(host, p.player).get(GROUP);
        p.reset();
        step(level);
        check(p.sends == 0, "stable borrowed list sent updates");
        parts.set(0, new DisplayPart("a", second));
        parts.set(1, new DisplayPart("b", first));
        step(level);
        check(original.equals(NameTags.visible(host, p.player).get(GROUP))
                && value(p.metadata(original.getFirst().entityId()), TextDisplayAccessor.text()).getString().equals("second")
                && value(p.metadata(original.getLast().entityId()), TextDisplayAccessor.text()).getString().equals("first"),
                "borrowed list template swap");
        p.reset();
        parts.removeFirst();
        step(level);
        check(p.removed() == 1 && member(host, p, GROUP).equals(original.getLast()), "borrowed list shrink");
        clear(host);
    }

    private static void textDeltas(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var a = new Probe(level, "DeltaA");
        var b = new Probe(level, "DeltaB");
        class Line implements TextTag {
            int color;
            byte opacity;
            boolean hidden;
            @Override public Component content(Entity entity, ServerPlayer viewer) { return Component.literal("line"); }
            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 0; }
            @Override public Integer backgroundColor(ServerPlayer viewer) { return viewer == a.player ? color : 0; }
            @Override public byte textOpacity(ServerPlayer viewer) { return opacity; }
            @Override public boolean isVisible(Entity entity, ServerPlayer viewer) { return !hidden; }
            @Override public SeeThroughStatus seeThroughStatus(ServerPlayer viewer) { return SeeThroughStatus.VANILLA; }
        }
        var line = new Line();
        NameTags.attach(host, LABEL, line);
        a.pair(host);
        b.pair(host);
        step(level);
        int id = member(host, a, LABEL).entityId();
        checkFullText(a.metadata(id), "incomplete initial text");
        a.reset();
        b.reset();
        line.color = 123;
        step(level);
        check(b.sends == 0 && a.metadata(id).packedItems().size() == 1
                && value(a.metadata(id), TextDisplayAccessor.backgroundColor()) == 123, "background delta");
        a.reset();
        host.setShiftKeyDown(true);
        step(level);
        check(a.metadata(id).packedItems().size() == 1
                && value(a.metadata(id), TextDisplayAccessor.styleFlags()) == 0, "flags delta");
        a.reset();
        line.opacity = 42;
        NameTags.invalidateTag(host, LABEL);
        step(level);
        check(a.metadata(id).packedItems().size() == 2 && value(a.metadata(id), TextDisplayAccessor.textOpacity()) == 42
                && value(a.metadata(id), TextDisplayAccessor.text()).getString().equals("line"), "refresh plus opacity");
        a.reset();
        NameTags.attach(host, GROUP, DisplayGroup.builder().priority(10).height(0.5)
                .part("lower", new Display.TextDisplay(EntityType.TEXT_DISPLAY, level)).build());
        step(level);
        var moved = a.metadata(id);
        check(moved.packedItems().size() == 2 && value(moved, DisplayAccessor.height()) == 0.8f
                && value(moved, DisplayAccessor.translation()).y() == 0.8f, "lift delta");
        line.hidden = true;
        step(level);
        a.reset();
        line.hidden = false;
        step(level);
        checkFullText(a.metadata(member(host, a, LABEL).entityId()), "incomplete restored text");
        a.reset();
        step(level);
        check(a.sends == 0, "stale text delta");
        NameTags.attach(host, LABEL, new Display.TextDisplay(EntityType.TEXT_DISPLAY, level));
        step(level);
        a.reset();
        NameTags.attach(host, LABEL, line);
        step(level);
        checkFullText(a.metadata(member(host, a, LABEL).entityId()), "display to text baseline");
        clear(host);
    }

    private static void checkFullText(ClientboundSetEntityDataPacket data, String reason) {
        checkInvisible(data);
        check(data.packedItems().size() == 8, reason);
    }

    private static void displayFlags(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var probe = new Probe(level, "Flags");
        var template = new Display.ItemDisplay(EntityType.ITEM_DISPLAY, level);
        var flags = EntityAccessor.nametagapi$sharedFlags();
        NameTags.attach(host, GROUP, template);
        probe.pair(host);
        step(level);
        int id = member(host, probe, GROUP).entityId();
        checkInvisible(probe.metadata(id));
        check(!template.isInvisible(), "spawn changed template visibility");

        probe.reset();
        template.setGlowingTag(true);
        step(level);
        var update = probe.metadata(id);
        check(probe.packetCount == 1 && update.packedItems().size() == 1
                && value(update, flags) == 0x60, "glow delta must preserve invisibility");
        check(!template.isInvisible(), "glow update changed template visibility");

        probe.reset();
        template.setInvisible(true);
        step(level);
        check(template.isInvisible() && probe.sends == 0, "redundant invisible update");
        template.setInvisible(false);
        step(level);
        check(!template.isInvisible() && probe.sends == 0, "clearing template invisibility changed virtual flags");

        template.setGlowingTag(false);
        step(level);
        check(probe.packetCount == 1 && value(probe.metadata(id), flags) == 0x20,
                "clearing glow must leave the virtual display invisible");
        clear(host);
    }

    private static void replaceEqualText(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var probe = new Probe(level, "EqualText");
        var original = Component.literal("same");
        NameTags.attach(host, LABEL, original);
        probe.pair(host);
        step(level);
        int id = member(host, probe, LABEL).entityId();
        probe.reset();
        for (int i = 0; i < 10; i++) {
            NameTags.attach(host, LABEL, original);
            step(level);
        }
        check(probe.sends == 0, "identical fixed text resent metadata " + probe.metadataCount + " times");
        var replacement = Component.literal("same");
        NameTags.attach(host, LABEL, replacement);
        step(level);
        check(probe.sends == 0, "equal replacement sent a packet");
        NameTags.invalidateTag(host, LABEL);
        step(level);
        check(probe.metadataCount == 1 && probe.metadata(id).packedItems().size() == 1
                && value(probe.metadata(id), TextDisplayAccessor.text()).getString().equals("same"),
                "explicit refresh did not resend only text");
        probe.reset();
        replacement.append(" changed");
        NameTags.invalidateTag(host, LABEL);
        step(level);
        check(probe.packetCount == 1 && value(probe.metadata(id), TextDisplayAccessor.text())
                .getString().equals("same changed"), "equal replacement retained the old definition");
        probe.reset();
        int[] calls = {0};
        NameTags.attach(host, LABEL, new TextTag() {
            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 0; }
            @Override public Component content(Entity entity, ServerPlayer viewer) {
                calls[0]++;
                return replacement;
            }
            @Override public byte textOpacity(ServerPlayer viewer) { return 42; }
        });
        step(level);
        check(calls[0] == 1 && probe.packetCount == 1 && probe.metadata(id).packedItems().size() == 1
                && value(probe.metadata(id), TextDisplayAccessor.textOpacity()) == 42,
                "replacement skipped interval-zero evaluation or style update");
        probe.reset();
        NameTags.attach(host, LABEL, Component.literal("different"));
        step(level);
        check(probe.packetCount == 1 && probe.metadata(id).packedItems().size() == 2
                && value(probe.metadata(id), TextDisplayAccessor.textOpacity()) == (byte) 255
                && value(probe.metadata(id), TextDisplayAccessor.text()).getString().equals("different"),
                "changed replacement failed to reuse its identity");
        probe.reset();
        NameTags.attach(host, LABEL, Component.literal("next"));
        step(level);
        check(probe.packetCount == 1 && probe.metadata(id).packedItems().size() == 1
                && value(probe.metadata(id), TextDisplayAccessor.text()).getString().equals("next"), "text-only delta");
        clear(host);
    }

    private static void selfVisibility(ServerLevel level) {
        var owner = new Probe(level, "Self");
        var other = new Probe(level, "Peer");
        var host = owner.player;
        boolean[] enabled = {true};
        NameTags.attach(host, LABEL, Component.literal("others"));
        NameTags.attach(host, GROUP, new TextTag() {
            @Override public boolean showToSelf() { return true; }
            @Override public boolean isVisible(Entity entity, ServerPlayer viewer) { return enabled[0]; }
            @Override public Component content(Entity entity, ServerPlayer viewer) {
                return Component.literal(viewer == entity ? "me" : "peer");
            }
        });
        other.pair(host); // 本人没有原版配对事件。
        step(level);
        var id = member(host, owner, GROUP).entityId();
        check(value(owner.metadata(id), TextDisplayAccessor.text()).getString().equals("me")
                && NameTags.visible(host, host).size() == 1
                && NameTags.visible(host, other.player).size() == 2, "self opt-in leaked between slots");
        enabled[0] = false;
        owner.reset();
        step(level);
        check(owner.removedOnly(id) && NameTags.visible(host, host).isEmpty(), "self bypassed isVisible");
        var icon = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        NameTags.attach(host, GROUP, DisplayGroup.builder().part("icon", icon).showToSelf()
                .visibleWhen((entity, viewer) -> entity == viewer).build());
        step(level);
        check(member(host, owner, GROUP).key().equals("icon")
                && !NameTags.visible(host, other.player).containsKey(GROUP), "self-only group");
        NameTags.attach(host, GROUP, icon);
        step(level);
        check(NameTags.visible(host, host).isEmpty() && NameTags.visible(host, other.player).size() == 2,
                "replacement retained self opt-in");
        clear(host);
    }

    // Simulate PlayerNametags preferences without depending on a game mod or modifying its classes.
    private static void personalText(ServerLevel level) {
        var owner = new Probe(level, "Host");
        var host = owner.player;
        var number = new Probe(level, "Number");
        var bar = new Probe(level, "Bar");
        var disabled = new Probe(level, "Disabled");
        var viewers = List.of(number, bar, disabled);
        int[] names = {0}, health = {0};
        NameTags.attach(host, GROUP, new TextTag() {
            @Override public boolean isVisible(Entity entity, ServerPlayer viewer) { return viewer != disabled.player; }
            @Override public Component content(Entity entity, ServerPlayer viewer) {
                health[0]++;
                return Component.literal(viewer == number.player ? "20" : "████");
            }
        });
        NameTags.attach(host, LABEL, new TextTag() {
            @Override public Component content(Entity entity, ServerPlayer viewer) {
                names[0]++;
                return Component.literal("[A] Host");
            }
            @Override public int priority(ServerPlayer viewer) { return 10; }
            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 5; }
            @Override public SeeThroughStatus seeThroughStatus(ServerPlayer viewer) { return SeeThroughStatus.VANILLA; }
            @Override public byte textOpacity(ServerPlayer viewer) { return (byte) 180; }
        });
        owner.pair(host);
        for (var probe : viewers) probe.pair(host);
        step(level);
        check(NameTags.visible(host, owner.player).isEmpty() && !NameTags.visible(host, disabled.player).containsKey(GROUP),
                "self or disabled health visible");
        for (var probe : List.of(number, bar)) {
            var data = probe.metadata(member(host, probe, GROUP).entityId());
            check(value(data, TextDisplayAccessor.text()).getString().equals(probe == number ? "20" : "████"),
                    "observer health preference ignored");
        }
        for (var probe : viewers) {
            var name = member(host, probe, LABEL);
            var data = probe.metadata(name.entityId());
            check(name.lift() == 0.3f && Byte.toUnsignedInt(value(data, TextDisplayAccessor.textOpacity())) == 180
                    && (value(data, TextDisplayAccessor.styleFlags()) & Display.TextDisplay.FLAG_SEE_THROUGH) != 0,
                    "name style or priority");
            probe.reset();
        }
        host.setShiftKeyDown(true);
        for (int i = 0; i < 5; i++) step(level);
        check(names[0] == 6 && health[0] == 12, "name or health callback interval");
        for (var probe : viewers) {
            var data = probe.metadata(member(host, probe, LABEL).entityId());
            check(probe.packetCount == 1 && (value(data, TextDisplayAccessor.styleFlags())
                    & Display.TextDisplay.FLAG_SEE_THROUGH) == 0, "sneaking did not update independently of content");
        }
        NameTags.detach(host, GROUP);
        step(level);
        check(NameTags.visible(host, number.player).containsKey(LABEL), "unrelated tag removed");
        clear(host);
    }

    private static ItemStack stack(ClientboundSetEntityDataPacket packet) {
        for (var item : packet.packedItems()) if (item.value() instanceof ItemStack stack) return stack;
        throw new AssertionError("missing item stack");
    }

    private static void redraw(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var probe = new Probe(level, "Drawing");
        var icon = new Display.ItemDisplay(EntityType.ITEM_DISPLAY, level);
        var title = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var stack = new ItemStack(Items.DIAMOND, 3);
        icon.setItemStack(stack);
        var drawing = new ArrayList<Display>(List.of(icon, title));
        NameTags.attach(host, GROUP, drawing);
        drawing.clear();
        probe.pair(host);
        step(level);
        var parts = NameTags.visible(host, probe.player).get(GROUP);
        var id = parts.getFirst().entityId();
        var original = probe.metadata(id);
        check(parts.size() == 2 && level.getEntity(icon.getId()) == null && level.getEntity(title.getId()) == null,
                "template list not copied or template spawned");
        probe.reset();
        stack.setCount(2);
        NameTags.invalidateTemplate(icon);
        step(level);
        check(stack(original).getCount() == 3 && stack(probe.metadata(id)).getCount() == 2
                && probe.packetCount == 1, "late item encoding or unrelated redraw");
        probe.reset();
        NameTags.attach(host, GROUP, List.of(title, icon));
        step(level);
        check(probe.sends == 0 && NameTags.visible(host, probe.player).get(GROUP).equals(parts.reversed()),
                "redraw order changed identities");
        NameTags.attach(host, GROUP, drawing);
        step(level);
        check(probe.removed() == 2 && NameTags.visible(host, probe.player).isEmpty(), "empty drawing");
        clear(host);
    }

    private static void rejects(Class<? extends RuntimeException> expected, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException error) {
            if (expected.isInstance(error)) return;
            throw error;
        }
        throw new AssertionError("expected " + expected);
    }

    private static void snapshots(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var a = new Probe(level, "SnapshotA");
        var b = new Probe(level, "SnapshotB");
        var title = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var icon = new Display.ItemDisplay(EntityType.ITEM_DISPLAY, level);
        boolean[] enabled = {false};
        var group = DisplayGroup.builder().part("title", title).part("icon", icon)
                .visibleWhen((ignored, player) -> player == a.player || enabled[0]).height(0.4).build();
        int[] calls = {0};
        var label = new TextTag() {
            @Override public Component content(Entity entity, ServerPlayer viewer) {
                ++calls[0];
                return Component.empty();
            }

            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 0; }
        };
        NameTags.attach(host, GROUP, group);
        NameTags.attach(host, LABEL, label);
        rejects(IllegalArgumentException.class, () -> NameTags.attach(host, GROUP, List.of(title, title)));
        rejects(IllegalArgumentException.class, () -> DisplayGroup.builder().height(Double.NaN).build());
        a.pair(host);
        b.pair(host);
        step(level);
        var definitions = NameTags.tags(host);
        var layout = NameTags.visible(host, a.player);
        rejects(UnsupportedOperationException.class, definitions::clear);
        rejects(UnsupportedOperationException.class, layout::clear);
        rejects(UnsupportedOperationException.class, layout.get(GROUP)::clear);
        check(List.copyOf(layout.keySet()).equals(List.of(GROUP, LABEL))
                && layout.get(GROUP).getLast().lift() == 0.3f && member(host, a, LABEL).lift() == 0.7f
                && member(host, b, LABEL).lift() == 0.3f && calls[0] == 2, "empty text/group layout");
        a.reset();
        b.reset();
        enabled[0] = true;
        NameTags.invalidateTag(host, GROUP);
        step(level);
        check(a.packetCount == 0 && b.count(ClientboundAddEntityPacket.class) == 2
                && member(host, b, LABEL).lift() == 0.7f && calls[0] == 2, "fixed visibility leaked to existing user");
        b.reset();
        enabled[0] = false;
        step(level);
        check(b.removed() == 2 && a.sends == 0, "fixed visibility did not clean up");
        check(!NameTags.playTotemEffect(host, a.player, GROUP, "missing")
                && NameTags.playTotemEffect(host, a.player, GROUP, "title") && a.packetCount == 1, "effect dispatch");
        var event = (ClientboundEntityEventPacket) a.packets.getFirst();
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
        try {
            ClientboundEntityEventPacket.STREAM_CODEC.encode(buf, event);
            check(buf.readInt() == member(host, a, GROUP).entityId() && buf.readByte() == 35 && !buf.isReadable(),
                    "effect id or event byte");
        } finally {
            buf.release();
        }
        a.reset();
        NameTags.attach(host, GROUP, title);
        check(NameTags.playTotemEffect(host, a.player, GROUP, "title"), "continuous slot lost committed target");
        a.reset();
        NameTags.detach(host, GROUP);
        NameTags.attach(host, GROUP, group);
        check(!NameTags.playTotemEffect(host, a.player, GROUP, "title") && a.sends == 0
                && List.copyOf(NameTags.tags(host).keySet()).equals(List.of(LABEL, GROUP))
                && NameTags.visible(host, a.player).equals(layout), "uncommitted slot leaked into query/effect");
        a.afterSend = () -> check(NameTags.visible(host, a.player).equals(layout), "early commit during send");
        step(level);
        check(a.removed() == 2 && a.count(ClientboundAddEntityPacket.class) == 2
                && List.copyOf(NameTags.visible(host, a.player).keySet()).equals(List.of(LABEL, GROUP))
                && List.copyOf(definitions.keySet()).equals(List.of(GROUP, LABEL)), "slot order or snapshot changed");
        clear(host);
    }

    private static void slotChanges(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var a = new Probe(level, "SlotsA");
        var b = new Probe(level, "SlotsB");
        var late = new Probe(level, "SlotsLate");
        var icon = new Display.ItemDisplay(EntityType.ITEM_DISPLAY, level);
        NameTags.attach(host, GROUP, icon);
        NameTags.attach(host, LABEL, Component.literal("keep"));
        a.pair(host);
        b.pair(host);
        step(level);
        int keep = member(host, a, LABEL).entityId();
        int old = member(host, a, GROUP).entityId();
        NameTags.detach(host, GROUP);
        NameTags.attach(host, GROUP, icon);
        NameTagRegistry.onStopTracking(host, b.player);
        late.pair(host);
        check(NameTags.playTotemEffect(host, a.player, LABEL, "main")
                && !NameTags.playTotemEffect(host, late.player, LABEL, "main"), "effect before slot rebuild");
        a.reset();
        step(level);
        check(a.removedOnly(old) && member(host, a, GROUP).entityId() != old
                && member(host, a, LABEL).entityId() == keep && member(host, late, LABEL).entityId() == keep,
                "slot rebuild confused retained and replaced members");
        NameTags.detach(host, LABEL);
        NameTags.attach(host, LABEL, Component.literal("new"));
        step(level);
        check(member(host, a, LABEL).entityId() != keep, "reattached text reused retired identity");
        clear(host);
    }

    private static void rejoinDuringCleanup(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var first = new Probe(level, "Expired");
        var second = new Probe(level, "Rejoined");
        NameTags.attach(host, LABEL, Component.literal("tracked"));
        first.pair(host);
        second.pair(host);
        step(level);
        first.reset();
        second.reset();
        first.player.setRemoved(Entity.RemovalReason.DISCARDED);
        first.afterSend = () -> {
            NameTagRegistry.onStopTracking(host, second.player);
            second.pair(host);
        };
        step(level);
        check(first.removed() == 1 && second.removed() == 1 && second.count(ClientboundAddEntityPacket.class) == 0,
                "cleanup did not preserve the original tracking snapshot");
        step(level);
        check(second.count(ClientboundAddEntityPacket.class) == 1, "rejoined viewer lost during cleanup");
        clear(host);
    }

    private static void callbackFailure(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var other = new ArmorStand(level, 0, 64, 0);
        var a = new Probe(level, "ErrorA");
        var b = new Probe(level, "ErrorB");
        var template = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var part = new DisplayPart("icon", template);
        int[] fault = {0};
        NameTags.attach(other, LABEL, Component.literal("other"));
        NameTags.attach(host, GROUP, new DisplayTag() {
            @Override public boolean isVisible(Entity entity, ServerPlayer player) {
                if (player == a.player && fault[0] == 1) throw new IllegalArgumentException("visibility test");
                return true;
            }

            @Override public double lineHeight(ServerPlayer player) {
                return player == a.player && fault[0] == 2 ? Double.NaN : 0.5;
            }

            @Override public List<DisplayPart> parts(Entity entity, ServerPlayer player) {
                if (fault[0] == 3 && player == a.player) {
                    NameTags.detach(other, LABEL);
                    return List.of(part, part);
                }
                return List.of(part);
            }

            @Override public int updateIntervalTicks(ServerPlayer player) { return 0; }
        });
        NameTags.attach(host, LABEL, Component.literal("unaffected"));
        a.pair(host);
        b.pair(host);
        a.pair(other);
        step(level);
        for (int cause = 1; cause <= 3; cause++) {
            a.reset();
            b.reset();
            fault[0] = cause;
            if (cause == 3) NameTags.invalidateTag(host, GROUP);
            step(level);
            check(a.removed() == 1 && !NameTags.visible(host, a.player).containsKey(GROUP)
                    && member(host, a, LABEL).lift() == 0.3f && b.sends == 0
                    && member(host, b, LABEL).lift() == 0.8f, "one bad callback affected another slot or player");
            fault[0] = 0;
            step(level);
            check(member(host, a, LABEL).lift() == 0.8f && NameTags.tags(other).containsKey(LABEL) == (cause != 3),
                    "interval-zero recovery or accepted write before callback failure");
        }
        NameTags.attach(host, GROUP, (TextTag) (ignored, player) -> {
            if (player == a.player) throw new IllegalStateException("content test");
            return Component.literal("visible");
        });
        step(level);
        check(!NameTags.visible(host, a.player).containsKey(GROUP) && NameTags.visible(host, b.player).containsKey(GROUP),
                "text content failure escaped isolation");
        clear(host);
        clear(other);
    }

    private static void interpolation(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var x = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var y = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var a = new Probe(level, "SameSource");
        var b = new Probe(level, "ChangeSource");
        var c = new Probe(level, "NewSource");
        NameTags.attach(host, GROUP, (DisplayTag) (ignored, viewer) ->
                List.of(new DisplayPart("main", viewer == a.player ? x : y)));
        a.pair(host);
        b.pair(host);
        step(level);
        int same = member(host, a, GROUP).entityId();
        int changed = member(host, b, GROUP).entityId();
        a.reset();
        b.reset();
        x.setTransformationInterpolationDelay(2);
        x.setTransformationInterpolationDelay(0);
        x.setTransformationInterpolationDuration(10);
        x.setYRot(90);
        NameTags.attach(host, GROUP, x);
        c.pair(host);
        step(level);
        var start = DisplayAccessor.interpolationDelay();
        check(same == member(host, a, GROUP).entityId() && changed == member(host, b, GROUP).entityId()
                && value(a.metadata(same), start) == 0 && a.metadata(same).packedItems().size() == 2
                && x.getEntityData().isDirty(), "continuing binding lost interpolation start");
        for (var probe : List.of(a, b)) {
            check(probe.packetCount == 2 && probe.packets.getFirst() instanceof ClientboundSetEntityDataPacket
                    && probe.packets.getLast() instanceof ClientboundMoveEntityPacket, "metadata must precede rotation");
        }
        for (var probe : List.of(b, c)) {
            var packet = probe.metadata(member(host, probe, GROUP).entityId());
            check(packet.packedItems().stream().noneMatch(item -> item.id() == start.id()), "replayed start");
        }
        a.reset();
        x.setTransformationInterpolationDelay(0);
        step(level);
        check(a.packetCount == 1 && a.metadata(same).packedItems().size() == 1 && value(a.metadata(same), start) == 0,
                "same-value restart dropped");
        a.reset();
        NameTags.invalidateTemplate(x);
        step(level);
        check(a.packetCount == 1 && a.metadata(same).packedItems().size() == 1
                && value(a.metadata(same), TextDisplayAccessor.text()).getString().isEmpty(), "refresh replayed event");
        clear(host);
    }

    private static void translation(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var template = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var a = new Probe(level, "LiftA");
        var b = new Probe(level, "LiftB");
        double[] height = {0};
        NameTags.attach(host, LABEL, new TextTag() {
            @Override public double lineHeight(ServerPlayer viewer) {
                return height[0] == 0 ? (viewer == a.player ? 0.7 : 0.2) : height[0];
            }
            @Override public Component content(Entity entity, ServerPlayer viewer) { return Component.empty(); }
        });
        template.getEntityData().set(DisplayAccessor.translation(), new Vector3f(1, 1, 3));
        NameTags.attach(host, GROUP, template);
        a.pair(host);
        b.pair(host);
        step(level);
        a.reset();
        b.reset();
        height[0] = 1.7;
        template.getEntityData().set(DisplayAccessor.translation(), new Vector3f(1, 0, 3));
        template.setText(Component.literal("changed"));
        step(level);
        for (var probe : List.of(a, b)) {
            var member = member(host, probe, GROUP);
            var data = probe.metadata(member.entityId());
            check(member.lift() == 2f && data.packedItems().size() == (probe == a ? 1 : 2)
                    && value(data, TextDisplayAccessor.text()).getString().equals("changed"), "lift cancellation");
            if (probe == b) check(value(data, DisplayAccessor.translation()).equals(new Vector3f(1, 2, 3)), "final lift");
            probe.reset();
        }
        height[0] = 0.7;
        step(level);
        for (var probe : List.of(a, b)) {
            var data = probe.metadata(member(host, probe, GROUP).entityId());
            check(data.packedItems().size() == 1 && value(data, DisplayAccessor.translation()).y() == 1f,
                    "stale lift after cancellation");
        }
        clear(host);
    }

    private static void freeze(ServerLevel level) {
        var host = new ArmorStand(level, 0, 64, 0);
        var x = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var y = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
        var a = new Probe(level, "FrozenA");
        var b = new Probe(level, "FrozenB");
        int[] calls = {0};
        Display[] selected = {x};
        NameTags.attach(host, GROUP, new DisplayTag() {
            @Override public List<DisplayPart> parts(Entity entity, ServerPlayer viewer) {
                ++calls[0];
                return List.of(new DisplayPart("main", selected[0]));
            }
            @Override public int updateIntervalTicks(ServerPlayer viewer) { return 0; }
        });
        NameTags.attach(host, LABEL, x);
        a.pair(host);
        b.pair(host);
        step(level);
        var old = Component.literal("frozen");
        x.setText(old);
        boolean[] changed = {false};
        for (var probe : List.of(a, b)) {
            probe.reset();
            probe.afterSend = () -> {
                if (changed[0]) return;
                changed[0] = true;
                old.append(" edited");
                NameTags.invalidateTemplate(x);
                x.setYRot(45);
                selected[0] = y;
                NameTags.invalidateTag(host, GROUP);
                NameTags.invalidateTag(host, GROUP);
            };
        }
        step(level);
        for (var probe : List.of(a, b)) {
            var data = probe.metadata(member(host, probe, GROUP).entityId());
            check(probe.packetCount == 2 && value(data, TextDisplayAccessor.text()).getString().equals("frozen"),
                    "outbound mutation escaped freeze");
            probe.reset();
        }
        step(level);
        check(calls[0] == 4, "refresh did not coalesce");
        for (var probe : List.of(a, b)) {
            var xUpdate = probe.metadata(member(host, probe, LABEL).entityId());
            var yUpdate = probe.metadata(member(host, probe, GROUP).entityId());
            check(probe.packetCount == 4 && value(xUpdate, TextDisplayAccessor.text()).getString().equals("frozen edited")
                    && value(yUpdate, TextDisplayAccessor.text()).getString().isEmpty(), "late writes or source replacement");
            probe.reset();
        }
        step(level);
        check(a.sends == 0 && b.sends == 0 && calls[0] == 4, "stale refresh after dispatch");
        clear(host);
    }
}

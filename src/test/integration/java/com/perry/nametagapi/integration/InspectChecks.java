package com.perry.nametagapi.integration;

import com.perry.nametagapi.api.*;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomModelData;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.List;

import static com.perry.nametagapi.integration.IntegrationServer.*;

final class InspectChecks implements CommandSource {
    private final List<Component> lines = new ArrayList<>();

    @Override public void sendSystemMessage(Component message) { lines.add(message); }
    @Override public boolean acceptsSuccess() { return true; }
    @Override public boolean acceptsFailure() { return true; }
    @Override public boolean shouldInformAdmins() { return false; }

    private String hover(int index) {
        var event = lines.get(index).getStyle().getHoverEvent();
        check(event instanceof HoverEvent.ShowText, "missing inspection hover " + lines);
        return ((HoverEvent.ShowText) event).value().getString();
    }

    void run(ServerLevel level) {
        var host = new Probe(level, "Inspect").player;
        var viewer = new Probe(level, "Guest");
        var server = level.getServer();
        var source = server.createCommandSourceStack().withEntity(host).withSource(this);
        var commands = server.getCommands();
        var id = Identifier.parse("test:parts");
        var item = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        var stack = new ItemStack(Items.PAPER);
        stack.set(DataComponents.ITEM_MODEL, Identifier.parse("test:hat"));
        item.setItemStack(stack);
        var block = new Display.BlockDisplay(EntityTypes.BLOCK_DISPLAY, level);
        block.setBlockState(Blocks.STONE.defaultBlockState());
        var group = DisplayGroup.builder().part("hat", item).part("base", block);
        for (int i = 3; i <= 9; i++) group.part("p" + i, item);
        NameTags.attach(host, id, group.build());
        NameTags.attach(host, Identifier.parse("test:title"), new TextTag() {
            @Override public Component content(Entity entity, ServerPlayer viewer) {
                return Component.literal("Hello").withColor(0x123456);
            }
            @Override public byte textOpacity(ServerPlayer viewer) { return (byte) 180; }
            @Override public Integer backgroundColor(ServerPlayer viewer) { return 0x80445566; }
        });
        String base = "nametagapi inspect @s";
        commands.performPrefixedCommand(source, base + " test:parts 2");
        check(lines.size() == 2 && hover(1).contains("模板 UUID " + item.getUUID()), "template fallback " + lines);
        viewer.pair(host);
        step(level);
        lines.clear();
        commands.performPrefixedCommand(source, base);
        check(lines.size() == 3 && lines.get(1).getString().contains("test:parts × 9")
                && lines.get(1).getStyle().getClickEvent() instanceof ClickEvent.RunCommand
                && lines.get(2).getString().contains("test:title × 1"), "slot overview " + lines);
        lines.clear();
        commands.performPrefixedCommand(source, base + " test:parts");
        var uuid = NameTags.visible(host, viewer.player).get(id).getFirst().uuid();
        check(lines.size() == 9 && lines.getFirst().getString().contains("1/2") && hover(1).contains(uuid.toString())
                && hover(1).contains("minecraft:paper") && hover(1).contains("test:hat")
                && hover(2).contains("minecraft:stone"), "inspection page " + lines);
        lines.clear();
        commands.performPrefixedCommand(source, base + " test:title");
        check(lines.size() == 2 && hover(1).contains("Hello") && hover(1).contains("#123456")
                && hover(1).contains("#80445566") && hover(1).contains("180/255"), "text inspection " + lines);
        int[] calls = {0};
        NameTags.attach(host, id, new DisplayTag() {
            @Override public boolean showToSelf() { return true; }
            @Override public List<DisplayPart> parts(Entity entity, ServerPlayer player) {
                calls[0]++;
                return List.of(new DisplayPart("selected", player == host ? item : block));
            }
        });
        step(level);
        int before = calls[0];
        lines.clear();
        commands.performPrefixedCommand(source, base + " test:parts");
        check(lines.size() == 2 && hover(1).contains("test:hat") && calls[0] == before, "dynamic view " + lines);
        lines.clear();
        commands.performPrefixedCommand(source, base + " test:parts 2");
        check(lines.size() == 1 && lines.getFirst().getString().contains("页码超出范围"), "invalid page " + lines);

        NameTags.attach(host, id, new DisplayTag() {
            @Override public boolean showToSelf() { return true; }
            @Override public List<DisplayPart> parts(Entity entity, ServerPlayer player) {
                return player == host ? List.of() : List.of(new DisplayPart("guest", block));
            }
        });
        step(level);
        lines.clear();
        commands.performPrefixedCommand(source, base);
        check(lines.get(1).getString().contains("test:parts × 1 · 视角 Guest"), "empty view masked guest " + lines);
        lines.clear();
        commands.performPrefixedCommand(source, base + " test:parts");
        check(lines.size() == 2 && hover(1).contains("minecraft:stone"), "missing guest display " + lines);

        var text = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        var title = Component.empty();
        var colors = new ArrayList<Integer>();
        NameTags.attach(host, id, DisplayGroup.builder().part("item", item).part("text", text).build());
        for (int i = 1; i <= 9; i++) {
            colors.add(i);
            title.append(Component.literal("x".repeat(15)).withColor(i));
            if (i < 8) continue;
            stack.set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(List.of(), List.of(), List.of(), List.copyOf(colors)));
            item.setItemStack(stack.copy());
            text.setText(title.copy());
            step(level);
            lines.clear();
            commands.performPrefixedCommand(source, base + " test:parts");
            String model = hover(1);
            String preview = hover(2);
            check(model.contains("#000008") && !model.contains("#000009")
                    && model.contains("前 8 / 9") == (i == 9), "model colors " + model);
            check(preview.contains("#000008") && !preview.contains("#000009")
                    && preview.contains("#000008…") == (i == 9), "text colors " + preview);
            check(preview.contains("x".repeat(120) + (i == 9 ? "…" : "") + "\n"), "text preview " + preview);
        }
        clear(host);
    }
}

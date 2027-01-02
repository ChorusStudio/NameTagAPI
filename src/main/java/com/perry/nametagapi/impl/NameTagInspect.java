package com.perry.nametagapi.impl;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.perry.nametagapi.api.DisplayGroup;
import com.perry.nametagapi.api.DisplayMember;
import com.perry.nametagapi.api.DisplayPart;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;

import java.util.LinkedHashSet;
import java.util.Optional;

import static net.minecraft.world.entity.Display.TextDisplay.*;

/** 管理员按槽查看虚拟实体。只在展开一页时读取对应模板。 */
public final class NameTagInspect {
    private static final int PAGE_SIZE = 8;
    private static final int COLOR_LIMIT = 8;
    private static final int TEXT_LIMIT = 120;

    private NameTagInspect() {}

    public static LiteralArgumentBuilder<CommandSourceStack> command() {
        return Commands.literal("inspect").then(Commands.argument("player", EntityArgument.player())
                .executes(ctx -> inspect(ctx, null, 1))
                .then(Commands.argument("slot", IdentifierArgument.id())
                        .suggests(SuggestionProviders.serverOnly((_, ctx, builder) -> {
                            if (!(ctx.getSource().entity() instanceof ServerPlayer sender)) return builder.buildFuture();
                            var player = ctx.getArgument("player", EntitySelector.class).findSinglePlayer(sender.createCommandSourceStack());
                            var holder = NameTagRegistry.find(player);
                            return holder == null ? builder.buildFuture()
                                    : SuggestionContext.suggestResource(holder.slots.keySet(), builder);
                        }))
                        .executes(ctx -> inspect(ctx, IdentifierArgument.getId(ctx, "slot"), 1))
                        .then(Commands.argument("page", IntegerArgument.integer(1))
                                .executes(ctx -> inspect(ctx, IdentifierArgument.getId(ctx, "slot"),
                                        IntegerArgument.getInteger(ctx, "page"))))));
    }

    private static int inspect(CommandContext<CommandSourceStack> ctx, Identifier id, int page)
            throws CommandSyntaxException {
        var source = ctx.getSource();
        var host = EntityArgument.getPlayer(ctx, "player");
        String name = host.getGameProfile().name();
        var holder = NameTagRegistry.find(host);
        if (holder == null || holder.slots.isEmpty()) {
            source.sendSuccess(() -> Component.literal(name + " 没有挂载标签"), false);
            return 0;
        }
        var views = holder.inspect(source.getPlayer());
        String command = "/nametagapi inspect " + name + " ";
        if (id == null) {
            source.sendSuccess(() -> Component.literal(name + " · " + holder.slots.size() + " 个槽位")
                    .withStyle(ChatFormatting.GOLD), false);
            for (var slot : holder.slots.values()) {
                var view = views.get(slot);
                source.sendSuccess(() -> link(slot.id + " × " + count(slot, view), command + slot.id)
                        .append(Component.literal(origin(view, slot)).withStyle(ChatFormatting.GRAY)), false);
            }
            return holder.slots.size();
        }
        var slot = holder.slots.get(id);
        if (slot == null) {
            source.sendFailure(Component.literal(name + " 未挂载槽位 " + id));
            return 0;
        }
        var selected = views.get(slot);
        int total = count(slot, selected);
        int pages = Math.max(1, Math.ceilDiv(total, PAGE_SIZE));
        if (page > pages) {
            source.sendFailure(Component.literal("页码超出范围，共 " + pages + " 页"));
            return 0;
        }
        String prefix = command + id + " ";
        var header = Component.literal(name + " · " + id + " × " + total + origin(selected, slot))
                .withStyle(ChatFormatting.GOLD);
        if (pages > 1) {
            if (page > 1) header.append(link(" [上一页]", prefix + (page - 1)));
            header.append(" " + page + "/" + pages);
            if (page < pages) header.append(link(" [下一页]", prefix + (page + 1)));
        }
        source.sendSuccess(() -> header, false);
        for (int i = (page - 1) * PAGE_SIZE; i < Math.min(total, page * PAGE_SIZE); i++) {
            var line = row(slot, selected, i);
            source.sendSuccess(() -> line, false);
        }
        return total;
    }

    private static int count(NameTagSlot slot, NameTagHolder.Inspection selected) {
        if (selected == null) return slot.tag instanceof DisplayGroup fixed ? fixed.parts().size() : 0;
        var group = selected.view().committedGroup();
        return group == null ? 1 : group.size();
    }

    private static String origin(NameTagHolder.Inspection selected, NameTagSlot slot) {
        if (selected != null) return " · 视角 " + selected.viewer().getGameProfile().name();
        return slot.tag instanceof DisplayGroup ? " · 仅模板" : " · 暂无可见实例";
    }

    private static MutableComponent link(String label, String command) {
        return Component.literal(label).withStyle(style -> style.withColor(ChatFormatting.AQUA)
                .withClickEvent(new ClickEvent.RunCommand(command)));
    }

    private static Component row(NameTagSlot slot, NameTagHolder.Inspection selected, int index) {
        var view = selected == null ? null : selected.view();
        DisplayMember member = view == null ? null : view.member(index);
        var info = new StringBuilder();
        if (member != null) {
            info.append("UUID ").append(member.uuid()).append("\n实体 ID ").append(member.entityId())
                    .append(" · 槽抬升 ").append(member.lift());
        }
        String key;
        String type;
        if (view != null && view.committedGroup() == null) {
            var text = view.textSnapshot();
            key = member.key();
            type = "text_display";
            textInfo(info, text.text(), text.flags(), text.background(), text.opacity());
        } else {
            DisplayPart part = view == null ? ((DisplayGroup) slot.tag).parts().get(index) : view.committedGroup().part(index);
            var display = part.display();
            key = part.key();
            type = BuiltInRegistries.ENTITY_TYPE.getKey(display.getType()).getPath();
            if (member == null) info.append("模板 UUID ").append(display.getUUID()).append("（未生成）");
            info.append("\n跟随 ").append(part.follow().mode());
            if (part.follow().intervalTicks() > 1) info.append(" / ").append(part.follow().intervalTicks()).append(" tick");
            displayInfo(info, display);
        }
        var hover = new HoverEvent.ShowText(Component.literal(info.toString()));
        return Component.literal((index + 1) + ". " + key.replaceAll("\\R", " ") + " · " + type)
                .withStyle(style -> style.withColor(ChatFormatting.AQUA).withHoverEvent(hover));
    }

    private static void displayInfo(StringBuilder info, Display display) {
        if (display instanceof Display.ItemDisplay item) {
            var stack = item.getItemStack();
            info.append("\n物品 ").append(BuiltInRegistries.ITEM.getKey(stack.getItem())).append(" × ").append(stack.getCount());
            var model = stack.get(DataComponents.ITEM_MODEL);
            if (model != null) info.append("\nItemModel ").append(model);
            var dye = stack.get(DataComponents.DYED_COLOR);
            if (dye != null) info.append("\n染色 ").append(rgb(dye.rgb()));
            var custom = stack.get(DataComponents.CUSTOM_MODEL_DATA);
            if (custom != null && !custom.colors().isEmpty()) {
                var colors = custom.colors();
                info.append("\n模型颜色");
                if (colors.size() > COLOR_LIMIT) {
                    info.append("（前 ").append(COLOR_LIMIT).append(" / ").append(colors.size()).append("）");
                }
                info.append(' ').append(colors.stream().limit(COLOR_LIMIT).map(NameTagInspect::rgb).toList());
            }
            info.append("\n展示方式 ").append(item.getItemTransform());
        } else if (display instanceof Display.BlockDisplay block) {
            info.append("\n方块 ").append(BlockStateParser.serialize(block.getBlockState()));
        } else if (display instanceof Display.TextDisplay text) {
            textInfo(info, text.getText(), text.getFlags(), text.getBackgroundColor(), text.getTextOpacity());
            info.append("\n行宽 ").append(text.getLineWidth());
        }
        int glow = display.getGlowColorOverride();
        var light = display.getBrightnessOverride();
        info.append("\n朝向 ").append(display.getBillboardConstraints()).append(" · 插值 ")
                .append(display.getTransformationInterpolationDuration()).append(" tick")
                .append("\n亮度 ").append(light == null ? "环境" : light)
                .append("\n发光 ").append(display.isCurrentlyGlowing() ? "开" : "关").append(" · 发光色 ")
                .append(glow == -1 ? "默认" : rgb(glow))
                .append("\n视距 ").append(display.getViewRange()).append(" · 裁剪 ")
                .append(display.getWidth()).append(" × ").append(display.getHeight());
    }

    private static String rgb(int color) {
        return "#%06X".formatted(color & 0xffffff);
    }

    private static void textInfo(StringBuilder info, Component text, byte flags, int background, byte opacity) {
        var colors = new LinkedHashSet<String>();
        boolean moreColors = text.visit((style, part) -> {
            if (part.isEmpty()) return Optional.empty();
            String color = style.getColor() == null ? "默认" : rgb(style.getColor().getValue());
            if (colors.size() == COLOR_LIMIT && !colors.contains(color)) return Optional.of(true);
            colors.add(color);
            return Optional.empty();
        }, false, Style.EMPTY).orElse(false);
        String preview = text.getString(TEXT_LIMIT + 1);
        if (preview.length() > TEXT_LIMIT) {
            int end = Character.isHighSurrogate(preview.charAt(TEXT_LIMIT - 1)) ? TEXT_LIMIT - 1 : TEXT_LIMIT;
            preview = preview.substring(0, end) + "…";
        }
        info.append("\n文字 ").append(preview.replaceAll("\\R", " "))
                .append("\n文字颜色 ").append(String.join(", ", colors)).append(moreColors ? "…" : "")
                .append("\n文字不透明度 ").append(Byte.toUnsignedInt(opacity)).append("/255")
                .append("\n背景 ARGB ").append("#%08X".formatted(background)).append(" · Alpha ").append(background >>> 24);
        if ((flags & FLAG_USE_DEFAULT_BACKGROUND) != 0) info.append("（使用客户端默认背景）");
        info.append("\n对齐 ").append(getAlign(flags)).append(" · 阴影 ").append((flags & FLAG_SHADOW) != 0 ? "开" : "关")
                .append(" · 穿透 ").append((flags & FLAG_SEE_THROUGH) != 0 ? "开" : "关");
    }
}

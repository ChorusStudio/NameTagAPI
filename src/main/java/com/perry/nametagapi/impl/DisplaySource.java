package com.perry.nametagapi.impl;

import com.perry.nametagapi.impl.PlayerPose.Transform;
import com.perry.nametagapi.mixin.DisplayAccessor;
import com.perry.nametagapi.mixin.EntityAccessor;
import com.perry.nametagapi.mixin.SynchedEntityDataAccessor;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData.DataItem;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.util.*;

/**
 * 每个活跃模板一份冻结值。写入只排队，所有观察者都在本轮采集后读取相同的值。
 * 生命周期由独立服务端的 NameTagRegistry 驱动，不读取或消费原版 dirty。
 */
public final class DisplaySource {
    public interface Holder {
        DisplaySource nametagapi$source(boolean create);
    }

    enum Change { SPAWN, REPLACE, UPDATE }

    private static final Component EMPTY_TEXT = Component.empty();
    private static final Set<DisplaySource> PENDING = new LinkedHashSet<>();
    private static final List<DisplaySource> CAPTURED = new ArrayList<>();

    private final Display display;
    private final DataItem<?>[] items;
    private Thread owner;
    private IdentityHashMap<Runnable, Boolean> listeners;
    private DataValue<?>[] snapshot;
    private BitSet defaults;
    private BitSet writes;
    private BitSet changes;
    private boolean refresh;
    private float yaw, pitch;
    private boolean rotated;
    private Vector3fc oldTranslation;
    private Quaternionfc oldRotation;
    private Vector3fc oldScale;

    public DisplaySource(Display display) {
        this.display = display;
        this.items = ((SynchedEntityDataAccessor) display.getEntityData()).nametagapi$itemsById();
    }

    public static DisplaySource of(Display display) {
        return ((Holder) display).nametagapi$source(true);
    }

    static void invalidate(Display display) {
        DisplaySource source = ((Holder) display).nametagapi$source(false);
        if (source == null || source.listeners == null) return;
        source.checkThread();
        source.refresh = true;
        PENDING.add(source);
    }

    void subscribe(Runnable member) {
        if (this.listeners == null) {
            this.owner = Thread.currentThread();
            this.listeners = new IdentityHashMap<>(1);
            this.writes = new BitSet(this.items.length);
            this.changes = new BitSet(this.items.length);
            this.defaults = new BitSet(this.items.length);
            PENDING.add(this);
        }
        this.checkThread();
        this.listeners.put(member, Boolean.TRUE);
    }

    void unsubscribe(Runnable member) {
        this.checkThread();
        this.listeners.remove(member);
        if (!this.listeners.isEmpty()) return;
        PENDING.remove(this);
        this.listeners = null;
        this.owner = null;
        this.snapshot = null;
        this.defaults = this.writes = this.changes = null;
        this.refresh = this.rotated = false;
        this.oldTranslation = null;
        this.oldRotation = null;
        this.oldScale = null;
    }

    public void dataChanged(EntityDataAccessor<?> key) {
        if (this.listeners == null) return;
        this.checkThread();
        this.writes.set(key.id());
        PENDING.add(this);
    }

    public void rotationChanged() {
        if (this.listeners == null) return;
        this.checkThread();
        PENDING.add(this);
    }

    private void checkThread() {
        if (Thread.currentThread() != this.owner) {
            throw new IllegalStateException("请在服务端线程修改 NameTag 的 Display");
        }
    }

    static void captureAll() {
        if (PENDING.isEmpty()) return;
        for (DisplaySource source : PENDING) CAPTURED.add(source);
        PENDING.clear();
        for (int i = 0; i < CAPTURED.size(); i++) CAPTURED.get(i).capture();
    }

    static void finishRound() {
        // 分发中发生的写入已在 writes 和 PENDING 中，不能随本轮差分一起清除。
        for (int i = 0; i < CAPTURED.size(); i++) {
            DisplaySource source = CAPTURED.get(i);
            if (source.snapshot == null) continue; // 发送中最后一次退订
            source.snapshot[DisplayAccessor.interpolationDelay().id()] = null;
            source.changes.clear();
            source.rotated = false;
            source.oldTranslation = null;
            source.oldRotation = null;
            source.oldScale = null;
        }
        CAPTURED.clear();
        DisplayGroupState.finishRound();
    }

    static void clear() {
        finishRound();
        PENDING.clear();
    }

    private void capture() {
        boolean first = this.snapshot == null;
        if (first) this.snapshot = new DataValue<?>[this.items.length];
        BitSet spare = this.changes;
        this.changes = this.writes;
        this.writes = spare;
        boolean force = this.refresh;
        this.refresh = false;

        float y = this.display.getYRot(), x = this.display.getXRot();
        this.rotated = !first && (Mth.packDegrees(y) != Mth.packDegrees(this.yaw)
                || Mth.packDegrees(x) != Mth.packDegrees(this.pitch));
        this.yaw = y;
        this.pitch = x;

        int start = DisplayAccessor.interpolationDelay().id();
        if (first) {
            this.changes.set(0, this.items.length);
            this.changes.clear(start);
        } else if (force) {
            // 刷新只覆盖可能被就地改写的字段。相同值的插值启动仅由真实通知触发。
            for (int i = 0; i < this.items.length; i++) {
                Object value = this.items[i].getValue();
                if (mutableTextOrItem(value) || value instanceof Vector3fc || value instanceof Quaternionfc) {
                    this.changes.set(i);
                }
            }
        }

        for (int i = this.changes.nextSetBit(0); i >= 0; i = this.changes.nextSetBit(i + 1)) {
            DataItem<?> item = this.items[i];
            boolean sharedFlags =
                    i == EntityAccessor.nametagapi$sharedFlags().id();
            DataValue<?> next = sharedFlags
                    ? NameTagPackets.invisibleFlags((Byte) item.getValue())
                    : copy(item);
            if (!first && i != start) {
                Object before = this.snapshot[i].value();
                if (!(force && mutableTextOrItem(next.value())) && equalValues(before, next.value())) {
                    this.changes.clear(i);
                    continue;
                }
                if (i == DisplayAccessor.translation().id()) this.oldTranslation = (Vector3fc) before;
                if (i == DisplayAccessor.leftRotation().id()) this.oldRotation = (Quaternionfc) before;
                if (i == DisplayAccessor.scale().id()) this.oldScale = (Vector3fc) before;
            }
            this.snapshot[i] = next;
            this.defaults.set(i, !sharedFlags && isSpawnDefault(item));
        }
        // 新绑定和首次显示由组的结构变化直接处理。持续绑定只遍历本轮确有差分的成员。
        if (!first && (this.rotated || !this.changes.isEmpty())) {
            this.listeners.forEach((member, _) -> member.run());
        }
    }

    private static boolean mutableTextOrItem(Object value) {
        return value instanceof Component || value instanceof ItemStack
                || value instanceof Optional<?> opt && opt.orElse(null) instanceof Component;
    }

    private static boolean equalValues(Object previous, Object next) {
        return previous instanceof ItemStack a && next instanceof ItemStack b
                ? ItemStack.matches(a, b) : Objects.equals(previous, next);
    }

    // 原版默认对象可能与当前字段是同一个可变实例。平移总是显式发送。
    private static boolean isSpawnDefault(DataItem<?> item) {
        return switch (item.getValue()) {
            case Component text -> text.equals(EMPTY_TEXT);
            case Vector3fc scale -> scale.x() == 1 && scale.y() == 1 && scale.z() == 1;
            case Quaternionfc q -> q.x() == 0 && q.y() == 0 && q.z() == 0 && q.w() == 1;
            default -> item.isSetToDefault();
        };
    }

    @SuppressWarnings("unchecked")
    private <T> T value(EntityDataAccessor<T> field) {
        return (T) snapshot[field.id()].value();
    }

    String incompatible() {
        if (value(DisplayAccessor.billboardRenderConstraints()) != Display.BillboardConstraints.FIXED.ordinal()) {
            return "billboard must be FIXED";
        }
        return Mth.packDegrees(yaw) != 0 || Mth.packDegrees(pitch) != 0 ? "nonzero entity rotation" : null;
    }

    void send(List<Packet<? super ClientGamePacketListener>> out, int id, UUID uuid, Vec3 at,
              float lift, float oldLift, Change change, Transform pose, Transform before) {
        if (change == Change.SPAWN) {
            out.add(NameTagPackets.addDisplay(id, uuid, this.display.getType(), at, this.yaw, this.pitch));
        }
        if (change != Change.UPDATE || !this.changes.isEmpty() || lift != oldLift || !Objects.equals(pose, before)) {
            var values = this.metadata(lift, oldLift, change, pose, before);
            if (!values.isEmpty()) out.add(new ClientboundSetEntityDataPacket(id, values));
        }
        if (change == Change.REPLACE || change == Change.UPDATE && this.rotated) {
            out.add(new ClientboundMoveEntityPacket.Rot(id, Mth.packDegrees(this.yaw), Mth.packDegrees(this.pitch), false));
        }
    }

    private List<DataValue<?>> metadata(float lift, float oldLift, Change change, Transform pose, Transform before) {
        int translation = DisplayAccessor.translation().id();
        List<DataValue<?>> values = new ArrayList<>(change == Change.REPLACE ? this.items.length : 4);
        boolean update = change == Change.UPDATE;
        boolean following = pose != null || update && before != null;
        for (int i = update ? changes.nextSetBit(0) : 0; i >= 0 && i < snapshot.length;
             i = update ? changes.nextSetBit(i + 1) : i + 1) {
            if (i == translation) continue;
            if (following && (i == DisplayAccessor.leftRotation().id() || i == DisplayAccessor.scale().id())) continue;
            if (!update && i == DisplayAccessor.interpolationDelay().id()) continue;
            if (change != Change.SPAWN || !defaults.get(i)) values.add(snapshot[i]);
        }
        if (following) {
            appendTransform(values, lift, oldLift, change, pose, before);
        } else {
            Vector3fc local = value(DisplayAccessor.translation());
            Vector3fc old = oldTranslation == null ? local : oldTranslation;
            if (!update || old.x() != local.x() || old.z() != local.z() || old.y() + oldLift != local.y() + lift) {
                values.add(DataValue.create(DisplayAccessor.translation(), new Vector3f(local.x(), local.y() + lift, local.z())));
            }
        }
        return List.copyOf(values);
    }

    private record Output(Vector3fc translation, Quaternionfc rotation, Vector3fc scale) {
        boolean sameRotation(Output other) {
            Quaternionfc q = other.rotation;
            return rotation.equals(q, 0) || rotation.x() == -q.x() && rotation.y() == -q.y()
                    && rotation.z() == -q.z() && rotation.w() == -q.w();
        }

        boolean sameTarget(Output other) {
            return translation.equals(other.translation) && sameRotation(other) && scale.equals(other.scale);
        }
    }

    private Output output(Transform pose, float lift, boolean previous) {
        Vector3fc t = previous && oldTranslation != null ? oldTranslation : value(DisplayAccessor.translation());
        Quaternionfc l = previous && oldRotation != null ? oldRotation : value(DisplayAccessor.leftRotation());
        Vector3fc s = previous && oldScale != null ? oldScale : value(DisplayAccessor.scale());
        if (pose == null) return new Output(new Vector3f(t).add(0, lift, 0), l, s);
        return new Output(pose.translate(t, lift), pose.rotation().mul(l, new Quaternionf()),
                pose.body() ? s.mul(pose.scale(), new Vector3f()) : s);
    }

    private void appendTransform(List<DataValue<?>> values, float lift, float oldLift, Change change,
                                 Transform pose, Transform before) {
        Output next = output(pose, lift, false);
        Output old = change == Change.UPDATE ? output(before, oldLift, true) : null;
        if (old != null && next.sameTarget(old)) return;
        if (old == null || !next.translation.equals(old.translation)) {
            values.add(DataValue.create(DisplayAccessor.translation(), next.translation));
        }
        if ((old == null || !next.sameRotation(old)) && (change != Change.SPAWN || !next.rotation.equals(0, 0, 0, 1))) {
            values.add(DataValue.create(DisplayAccessor.leftRotation(), next.rotation));
        }
        if ((old == null || !next.scale.equals(old.scale)) && (change != Change.SPAWN || !next.scale.equals(1, 1, 1))) {
            values.add(DataValue.create(DisplayAccessor.scale(), next.scale));
        }
        // 同一模板的显式启动优先。固定新模板和新 lift，排除单纯的布局和模板变化。
        var delay = DisplayAccessor.interpolationDelay();
        if (old == null || pose == null || changes.get(delay.id()) || Objects.equals(pose, before)
                || value(DisplayAccessor.interpolationDuration()) <= 0) return;
        boolean localChanged = oldTranslation != null || oldRotation != null || oldScale != null || lift != oldLift;
        if (!localChanged || !next.sameTarget(output(before, lift, false))) values.add(DataValue.create(delay, 0));
    }

    // 原版 serializer 会复制 ItemStack，但把向量、四元数和 Component 当作不可变值。
    // 包可能延后编码，不能把调用方仍在修改的对象直接交给网络线程。
    @SuppressWarnings("unchecked")
    private static <T> DataValue<T> copy(DataItem<T> item) {
        Object copy = switch (item.getValue()) {
            case Vector3fc vector -> new Vector3f(vector);
            case Quaternionfc rotation -> new Quaternionf(rotation);
            case Component text -> copyText(text);
            case Optional<?> opt when opt.orElse(null) instanceof Component text -> Optional.of(copyText(text));
            default -> item.getValue();
        };
        return DataValue.create(item.getAccessor(), (T) copy);
    }

    static Component copyText(Component text) {
        MutableComponent copy;
        if (text.getContents() instanceof TranslatableContents translated) {
            Object[] args = translated.getArgs().clone();
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof Component nested) args[i] = copyText(nested);
            }
            copy = Component.translatableWithFallback(translated.getKey(), translated.getFallback(), args);
        } else {
            copy = text.plainCopy();
        }
        var style = text.getStyle();
        if (style.getHoverEvent() instanceof HoverEvent.ShowText hover) {
            // Style 会复用内容相等的旧事件，先清掉再写入快照。
            style = style.withHoverEvent(null).withHoverEvent(new HoverEvent.ShowText(copyText(hover.value())));
        }
        copy.setStyle(style);
        for (Component sibling : text.getSiblings()) {
            copy.append(copyText(sibling));
        }
        return copy;
    }
}

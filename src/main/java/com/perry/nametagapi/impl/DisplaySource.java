package com.perry.nametagapi.impl;

import com.perry.nametagapi.mixin.DisplayAccessor;
import com.perry.nametagapi.mixin.SynchedEntityDataAccessor;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData.DataItem;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.world.entity.Display;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一个调用方 Display 的数据源，由所有使用它的槽位和观察者共享。仅服务端线程访问。
 * 监听同步字段的写入，不读取或清空原版的 dirty 标记。每个观察者独立记录已发送的 revision。
 */
public final class DisplaySource {
    // 新实体已具备原版默认值。复用旧 id 换源则必须显式重置所有字段。
    static final long NEW_ENTITY = -2;
    static final long REPLACED_SOURCE = -1;
    private static final AtomicLong REFRESH_SEQUENCE = new AtomicLong();
    private static final Component EMPTY_TEXT = Component.empty();

    /** 由 DisplayMixin 实现，避免全局缓存持有 Display 及其所在的世界。 */
    public interface Holder {
        DisplaySource nametagapi$source();
    }

    private Thread owner;
    private final DataItem<?>[] items;
    private IdentityHashMap<Runnable, Integer> listeners;
    private long revision;
    private long invalidatedAt;
    private long lastRefresh;
    private int lastField;
    private long[] changedAt;
    private DataValue<?>[] snapshot;

    // 同一次差分最多缓存两个高度，例如一部分观察者能看到额外的下层标签。
    private ClientboundSetEntityDataPacket lastPacket;
    private ClientboundSetEntityDataPacket alternatePacket;
    private long lastPrevious;
    private float lastLift;
    private float alternateLift;
    private boolean lastLiftChanged;

    /** 仅供 DisplayMixin 在首次使用时创建。 */
    public DisplaySource(Display display) {
        this.items = ((SynchedEntityDataAccessor) display.getEntityData()).nametagapi$itemsById();
    }

    public static DisplaySource of(Display display) {
        return ((Holder) display).nametagapi$source();
    }

    public void subscribe(Runnable listener) {
        if (this.listeners == null) {
            this.owner = Thread.currentThread();
            this.listeners = new IdentityHashMap<>(1);
        }
        this.checkThread();
        this.listeners.merge(listener, 1, Integer::sum);
    }

    public void unsubscribe(Runnable listener) {
        if (this.listeners == null) return;
        this.checkThread();
        this.listeners.computeIfPresent(listener, (ignored, count) -> count == 1 ? null : count - 1);
        if (this.listeners.isEmpty()) {
            this.listeners = null;
            this.owner = null;
            this.changedAt = null;
            this.snapshot = null;
            this.lastPacket = null;
            this.alternatePacket = null;
        }
    }

    /** 同值的强制写入也必须转发，例如再次触发插值的 start_interpolation。 */
    public void dataChanged(EntityDataAccessor<?> key) {
        if (this.listeners == null) return;
        this.checkThread();
        if (this.changedAt == null) {
            this.changedAt = new long[this.items.length];
        }
        this.lastField = key.id();
        this.changedAt[this.lastField] = ++this.revision;
        if (this.snapshot != null) {
            this.snapshot[key.id()] = null;
        }
        this.lastPacket = null;
        this.alternatePacket = null;
        this.notifyListeners();
    }

    /** 旋转走独立的实体包，不需要重发元数据。 */
    public void rotationChanged() {
        if (this.listeners == null) return;
        this.checkThread();
        this.notifyListeners();
    }

    static long nextRefresh() {
        return REFRESH_SEQUENCE.incrementAndGet();
    }

    public void invalidate() {
        this.invalidate(nextRefresh());
    }

    // 同一请求可从多个宿主、槽和观察者到达。只刷新一次，也无需持有所有模板的集合。
    void invalidate(long request) {
        if (request <= this.lastRefresh) return;
        if (this.listeners != null) this.checkThread();
        this.lastRefresh = request;
        if (this.listeners == null) return;
        this.invalidatedAt = ++this.revision;
        this.snapshot = null;
        this.lastPacket = null;
        this.alternatePacket = null;
        this.notifyListeners();
    }

    private void notifyListeners() {
        // 监听器只标记成员待刷新，不能在通知期间增删订阅。
        this.listeners.forEach((listener, count) -> listener.run());
    }

    private void checkThread() {
        if (Thread.currentThread() != this.owner) {
            throw new IllegalStateException("请在服务端线程修改 NameTag 的 Display");
        }
    }

    public long revision() {
        return this.revision;
    }

    /**
     * previousRevision 为 -1 时包含全部字段，包括原版默认值。字段从非默认值恢复时，
     * 也要显式发送这个默认值。仅布局变化时只更新 translation。
     */
    public ClientboundSetEntityDataPacket packet(int id, float lift, long previousRevision, boolean liftChanged) {
        if (previousRevision == this.revision && !liftChanged) {
            return null;
        }
        // 其余字段与观察者高度无关，例如同一图案中的物品、颜色或方块更新。
        int translation = DisplayAccessor.translation().id();
        boolean translated = liftChanged || previousRevision < this.invalidatedAt
                || this.changedAt == null || this.changedAt[translation] > previousRevision;
        if (this.lastPacket != null && this.lastPrevious == previousRevision && this.lastLiftChanged == liftChanged) {
            if (!translated || this.lastLift == lift) return forEntity(this.lastPacket, id);
            if (this.alternatePacket != null && this.alternateLift == lift) return forEntity(this.alternatePacket, id);
            this.alternatePacket = this.lastPacket;
            this.alternateLift = this.lastLift;
        } else {
            this.alternatePacket = null;
        }
        if (this.snapshot == null) {
            this.snapshot = new DataValue<?>[this.items.length];
        }
        List<DataValue<?>> values = this.collect(lift, previousRevision, liftChanged);
        this.lastPrevious = previousRevision;
        this.lastLift = lift;
        this.lastLiftChanged = liftChanged;
        this.lastPacket = new ClientboundSetEntityDataPacket(id, values);
        return this.lastPacket;
    }

    private static ClientboundSetEntityDataPacket forEntity(ClientboundSetEntityDataPacket packet, int id) {
        return packet.id() == id ? packet : new ClientboundSetEntityDataPacket(id, packet.packedItems());
    }

    private List<DataValue<?>> collect(float lift, long previousRevision, boolean liftChanged) {
        int translation = DisplayAccessor.translation().id();
        if (previousRevision == this.revision) {
            return List.of(this.translation(lift));
        }
        if (previousRevision >= this.invalidatedAt && previousRevision + 1 == this.revision
                && (!liftChanged || this.lastField == translation)) {
            return List.of(this.lastField == translation ? this.translation(lift) : this.value(this.lastField));
        }
        boolean full = previousRevision < this.invalidatedAt || this.changedAt == null;
        boolean spawn = previousRevision == NEW_ENTITY;
        List<DataValue<?>> values = new ArrayList<>(full && !spawn ? this.items.length : 4);
        for (int i = 0; i < this.items.length; i++) {
            if (spawn && i != translation && isSpawnDefault(this.items[i])) continue;
            if (full || this.changedAt[i] > previousRevision || (liftChanged && i == translation)) {
                values.add(i == translation ? this.translation(lift) : this.value(i));
            }
        }
        return List.copyOf(values);
    }

    // DataItem 的默认值和当前值可能引用同一可变对象。就地修改后用原版初始值判断。
    // translation 总会下发，Display 剩下的同步向量是 scale，两个四元数的初始值都是单位旋转。
    private static boolean isSpawnDefault(DataItem<?> item) {
        if (!item.isSetToDefault()) return false;
        return switch (item.getValue()) {
            case Component text -> text.equals(EMPTY_TEXT);
            case Vector3fc scale -> scale.x() == 1 && scale.y() == 1 && scale.z() == 1;
            case Quaternionfc q -> q.x() == 0 && q.y() == 0 && q.z() == 0 && q.w() == 1;
            default -> true;
        };
    }

    private DataValue<?> translation(float lift) {
        EntityDataAccessor<Vector3fc> key = DisplayAccessor.translation();
        Vector3fc local = (Vector3fc) this.value(key.id()).value();
        return DataValue.create(key, new Vector3f(local.x(), local.y() + lift, local.z()));
    }

    private DataValue<?> value(int index) {
        if (this.snapshot[index] == null) {
            this.snapshot[index] = copy(this.items[index]);
        }
        return this.snapshot[index];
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

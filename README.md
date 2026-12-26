# NameTagAPI

Fabric 服务端模组，支持给实体挂文本、单个 Display，或由多个 Display 组成的标签。客户端使用原版渲染。以下示例使用 Minecraft 1.21.11、Fabric API 和 `com.perry.nametagapi.api`。请在服务端线程调用 API 和修改模板。

## 给实体挂标签

`host` 是服务端的 `Entity`。每个宿主上的一个 `Identifier` 对应一个槽。旧文本接口和 lambda 写法保持可用。

```java
var id = Identifier.fromNamespaceAndPath("example", "badge");
NameTags.attach(host, NameTag.simple(Component.literal("商人")), id);
```

要完全控制样式，可以自己创建 Display。1.21.11 的部分原版 setter 是私有方法，本模组通过 Fabric 的 transitive access widener 开放与 26.4.1 一致的 20 个显示配置方法，包括变换、插值、光照、阴影、文字样式以及物品和方块设置。使用 Loom 时请将 NameTagAPI 声明为 `modImplementation` 依赖。重复使用同一个槽 ID 会替换之前的内容。

```java
var title = new Display.TextDisplay(EntityType.TEXT_DISPLAY, host.level());
title.setText(Component.literal("商人"));
title.setBillboardConstraints(Display.BillboardConstraints.CENTER);
NameTags.attach(host, title, id);
```

建议先确认宿主已成功加入世界再调用 attach。若在生成前挂载，放弃生成时需主动调用 `NameTags.clear(host)`。模板无需加入世界，客户端需要认识其实体类型和同步字段。若用已生成的 Display 作模板，它仍由原版独立管理。移除标签只会撤下虚拟实体。使用模板的 transformation 设置槽内偏移，宿主决定跟随位置。

## 混合多种 Display

下面把一个物品放到文字左边。两者共用一个槽，排序和高度只计算一次。每个成员使用自己的平移、缩放和旋转。

```java
var icon = new Display.ItemDisplay(EntityType.ITEM_DISPLAY, host.level());
icon.setItemStack(new ItemStack(Items.EMERALD));
icon.setItemTransform(ItemDisplayContext.GUI);
icon.setBillboardConstraints(Display.BillboardConstraints.CENTER);
icon.setTransformation(new Transformation(
        new Vector3f(-0.65F, 0.12F, 0), null, new Vector3f(0.25F), null));

var badge = DisplayTag.builder()
        .part("title", title)
        .part("icon", icon)
        .height(0.35)
        .priority(10)
        .build();
NameTags.attach(host, badge, id);
```

- 高优先级的槽靠近宿主。同优先级按挂载顺序排列。高度为上方的下一槽留出空间，非空槽最小为 0.05 格，空组不占高度。
- 组内 key 必须唯一。成员增删、重排或更换模板时，保持同一逻辑成员的 key 稳定。同 key 改变实体类型时需要创建新的虚拟实体。
- 也可以直接调用 `NameTags.attach(host, List.of(title, icon), id)`。此重载复制列表，并用源实体的 UUID 字符串作 key。同一模板要在组内复用时，请用 builder 指定不同 key。

## 更新和查询

固定组保留模板引用。使用同步字段的 setter 更新内容，无需反复挂载。

```java
icon.setItemStack(new ItemStack(Items.DIAMOND));
title.setText(Component.literal("珠宝商"));
```

直接修改已有 `MutableComponent` 等嵌套对象时，原版可能不会触发变更通知。此时可调用一次 `NameTags.invalidate(host, id)`。共享同一模板的其他槽也会收到该模板的更新。大量成员优先使用固定组，避免每 tick 刷新整组。

同一宿主上同一槽的固定组只建立一份成员索引和模板订阅。成员和布局不变时只处理收到变更通知的成员，各观察者独立记录同步进度和抬升量。最后一名观察者离开后会释放组的订阅和虚拟身份。按观察者选择成员的动态组需要分别维护成员列表，成本随观察者数量增加。

超过 64 个虚拟乘客时，框架会用空的 TextDisplay 分层挂载，限制客户端查找座位时遍历的列表长度。首次配对超过 1024 个成员时，框架将首发推迟到服务端 tick。超过协议包数上限时会在同一个 tick 内拆成多个 bundle。每个可见成员仍有生成、网络和渲染成本。组内成员需要从不同角度保持相对位置时，建议统一 Billboard 模式。

要让不同玩家看到不同组合，可以实现 `DisplayTag`。建议复用已创建的 Display 和成员列表。`updateIntervalTicks` 控制逐观察者重新选择成员的间隔，默认每 tick 求值，设为 0 时只在首次显示、重新显示或主动刷新时求值。

```java
var full = badge.parts();
var compact = List.of(full.getFirst());
DisplayTag personalized = new DisplayTag() {
    @Override
    public List<DisplayPart> parts(Entity host, ServerPlayer viewer) {
        return viewer.isSpectator() ? compact : full;
    }

    @Override
    public int updateIntervalTicks(ServerPlayer viewer) {
        return 10;
    }
};
NameTags.attach(host, personalized, id);
```

`NameTags.of(host)` 按挂载顺序返回槽快照。`NameTags.displayGroups(host, viewer)` 按从下到上的顺序返回已发给该玩家的成员快照。要给虚拟实体发自定义包，使用成员的 `entityId()` 和 `uuid()`。刚挂载的成员要等同步后才可查到。旧的 `displays` 只返回每槽首个成员。

用 `NameTags.detach(host, id)` 摘除自己的槽。`NameTags.clear(host)` 会移除该宿主上所有模组的标签。玩家重生和实体跨维度时迁移标签。玩家死亡或播放末地字幕、等待客户端请求重生期间，框架会保留槽定义和跟随模式，释放已移除宿主的观察者、订阅及虚拟身份。区块卸载、普通实体移除或玩家断线重连后需要重新挂载。

## 游戏内预览

用有管理员命令权限的玩家在空地上平视前方，输入 `/nametagapi demo`。无需预先召唤实体。预览固定在玩家前方 3.5 格，走到侧面可以观察它随视角转向。每名玩家同时只能创建一个预览，重复执行会重新放置。

- 固定槽由「星辉守卫」标题、两枚浮动紫水晶、一块底板和 12 格能量条组成。每 4 tick 改变一格，每 12 tick 调整两枚水晶的插值目标。
- 按住潜行键，额外显示末影之眼和实时能量读数。松开后收起。附近的其他玩家仍看到主图案，各自独立控制详情。
- `/nametagapi demo off` 只关闭自己创建的预览。临时 Marker 不保存到世界，也不会跟随跨维度传送命令离开当前世界。预览在 2400 tick 后自动关闭。离线或切换维度也会清理。

示例源码见 [NameTagDemo.java](src/main/java/com/perry/nametagapi/NameTagDemo.java)。下方的 `group`、`dynamic`、`batch` 可以用来观察标签跟随实际实体的效果。

## 跟随与调试

默认使用 `FollowMode.AUTO`。普通宿主可以通过虚拟乘客跟随，载具、已有乘客的宿主和部分特殊实体采用位置同步。需要手动指定时，请在挂载后调用 `NameTags.setFollowMode(host, FollowMode.POSITION)`。同一宿主的所有槽共用这个选项。强制 `PASSENGER` 可能影响真实乘客的座位，也要求客户端能追踪宿主。

以下命令可以在附近的牛身上叠加演示。最后一条会移除该牛的所有标签。

```mcfunction
/nametagapi group @e[type=cow,sort=nearest,limit=1]
/nametagapi dynamic @e[type=cow,sort=nearest,limit=1]
/nametagapi batch @e[type=cow,sort=nearest,limit=1] 64
/nametagapi follow @e[type=cow,sort=nearest,limit=1] position
/nametagapi clear @e[type=cow,sort=nearest,limit=1]
```

`group` 在一个槽内混合文字、物品和方块。`dynamic` 每 20 tick 切换一次图标。`batch` 在单个宿主上生成 1 到 256 个静态方块组成的方阵，此范围仅用于演示命令。`follow` 接受 `auto`、`position` 和 `passenger`。

## 验证

使用 JDK 25 运行 Gradle，执行 `bash gradlew build` 生成适用于 Java 21 的服务端 JAR。运行集成测试还需要本机安装 JDK 21。已有接受 Minecraft EULA 的 `run/eula.txt` 时，可另外运行 `bash gradlew runIntegrationServer`。在 Windows PowerShell 中请将 `bash gradlew` 换成 `.\gradlew.bat`。测试服仅监听本机，使用 `build/integration-server` 下的独立世界，完成后自动退出。

测试通过模拟观察者检查发包、元数据编解码、槽位增删、真实乘客、Marker 追踪及迁移逻辑。日志中的 `NAMETAG_BENCH` 记录单观察者结果。`NAMETAG_MULTI` 对 2048 个固定成员分别模拟 1 人和 16 人，记录首次配对及每 tick 更新 0、1、64、2048 个成员的结果。其中 `phase=twoLifts` 让 16 名观察者交错使用两种槽高度，每 tick 移动全部 2048 个成员。每种更新预热 100 tick，再统计 200 tick 的服务端线程分配字节、耗时、逻辑包数和订阅数，未计入网络编码、传输和客户端渲染。

测试在离开、断线、重生和清空后检查注册表与订阅。`NAMETAG_GC` 额外记录请求 GC 后仍可访问的宿主、holder、模拟玩家和模板数量。JVM 可以忽略显式 GC 请求，因此该行仅供诊断。

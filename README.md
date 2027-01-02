# NameTagAPI 2.2.0

给 Minecraft 实体挂文字、物品或方块。仅支持 Fabric 独立服务端，客户端无需安装本模组。

## 第一个名牌

先按[接入](#接入)添加依赖。以下示例在服务端线程调用，`host` 是已入世的实体，`viewer` 是观察它的玩家。只需从本模组导入 `com.perry.nametagapi.api.NameTags`。

**Java**

```java
var id = Identifier.fromNamespaceAndPath("example", "title");
NameTags.attach(host, id, Component.literal("商人"));
```

**Kotlin**

```kotlin
val id = Identifier.fromNamespaceAndPath("example", "title")
NameTags.attach(host, id, Component.literal("商人"))
```

使用自己模组的命名空间。对同一实体再次使用相同 ID，会替换原来的名牌。新建和修改在 tick 末显示。业务结束时用 `NameTags.detach(host, id)` 摘除自己的名牌。

### 让不同玩家看到不同文字

将上面示例的第二行换成下面的调用。默认每 tick 为每位追踪该实体的其他玩家求值一次。返回一个 `Component`，不能返回 `null`。

```java
NameTags.attach(host, id, (entity, player) ->
        Component.literal(player.isSpectator() ? "商人（旁观）" : "商人"));
```

```kotlin
NameTags.attach(host, id) { _, player ->
    Component.literal(if (player.isSpectator) "商人（旁观）" else "商人")
}
```

需要按隐身、队伍或权限隐藏整行时，见[控制可见性和更新频率](#控制可见性和更新频率)。空文字仍占一行。

### 在名牌上播放图腾效果

先检查当前业务权限。下面的写法适用于文字和单个 Display。成功提交发送时返回 `true`，目标还没显示、已隐藏或已摘除时返回 `false`，不会补播。

```java
if (!host.isInvisibleTo(viewer)) {
    NameTags.playTotemEffect(host, viewer, id);
}
```

```kotlin
if (!host.isInvisibleTo(viewer)) {
    NameTags.playTotemEffect(host, viewer, id)
}
```

## 接入

下游只依赖 `com.perry.nametagapi.api` 包。在宿主所属的服务端线程调用 API、查询快照和修改模板。同步和回收由框架驱动，无需自行调用 `tick`。包外的注册表、发包工具和配置即使声明为 `public`，也不承诺兼容。

本分支面向 Minecraft 26.4.1 和 Java 25。服务端安装匹配版本的 Fabric Loader、Fabric API 和 NameTagAPI。开发时可在本仓库执行 `./gradlew publishToMavenLocal`，再在使用 Fabric Loom 的下游项目中声明本地依赖。Windows 下将 `./gradlew` 换成 `.\gradlew.bat`。

```kotlin
repositories { mavenLocal() }

dependencies {
    minecraft("com.mojang:minecraft:26.4.1")
    implementation("net.fabricmc:fabric-loader:0.20.1")
    implementation("net.fabricmc.fabric-api:fabric-api:0.170.0+26.4.1")
    implementation("com.perry:NameTagAPI:2.2.0+26.4.1")
}
```

在服务端模组的 `fabric.mod.json` 的 `depends` 中加入 `"nametagapi": ">=2.2.0 <3.0.0"`。自定义跟随间隔需要 2.2.0。只使用原有玩家跟随接口的模组可保留 2.1.0 下限，只使用 2.0.0 接口的模组可保留 2.0.0 下限。尚未迁移的 1.x 调用者应限制在 1.x。

2.2.0 为 `PlayerFollow` 增加了第三个 record 分量 `intervalTicks`，保留两参数构造器。使用 Java record 模式解构的源码需要补上第三个分量。

<details>
<summary>1.21.11 移植版的目标配置（Java 21）</summary>

当前 1.21.11 移植版为 2.0.0，运行时依赖用 `"nametagapi": ">=2.0.0 <3.0.0"`，不含下文的玩家跟随功能。

此配置要求从对应的 1.21.11 移植源码发布本地制品，不能直接使用本分支的 26.4.1 JAR。下游使用 Fabric Loom Remap 和 Mojang 映射，保留传递访问加宽以调用 Display 的 setter。示例中的实体常量类改为 `EntityType`。

```kotlin
repositories { mavenLocal() }

dependencies {
    minecraft("com.mojang:minecraft:1.21.11")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.20.1")
    modImplementation("net.fabricmc.fabric-api:fabric-api:0.141.7+1.21.11")
    modImplementation("com.perry:NameTagAPI:2.0.0+1.21.11")
}
```

</details>

## 控制可见性和更新频率

回调默认对所有追踪宿主的其他玩家生效。队伍、隐身、权限等条件由业务在 `isVisible` 中判断。下例用 Kotlin 每 5 tick 更新一次名字，每 tick 检查隐身和潜行状态。

```kotlin
val name = object : TextTag {
    override fun content(host: Entity, viewer: ServerPlayer): Component = host.displayName
    override fun isVisible(host: Entity, viewer: ServerPlayer) = !host.isInvisibleTo(viewer)
    override fun seeThroughStatus(viewer: ServerPlayer) = SeeThroughStatus.VANILLA
    override fun updateIntervalTicks(viewer: ServerPlayer) = 5
}
NameTags.attach(host, id, name)
```

### 让玩家看到自己的名牌

玩家默认看不到自己的槽。实现 `TextTag` 或 `DisplayTag` 时重写 `showToSelf()`，即可让本人也参与该定义的 `isVisible` 判断。其他槽保持原来的行为。

```kotlin
val hp = object : TextTag {
    override fun showToSelf() = true
    override fun isVisible(host: Entity, viewer: ServerPlayer) = host === viewer
    override fun content(host: Entity, viewer: ServerPlayer) =
        Component.literal("HP ${viewer.health.toInt()}")
}
NameTags.attach(player, id, hp)
```

上例只给本人显示血量。要让追踪者也看到，请按业务需要调整 `isVisible`。固定 Display 组可直接在构建时开启，以下假设 `icon` 是已配置的模板。

```kotlin
val waypoint = DisplayGroup.builder()
    .part("icon", icon)
    .showToSelf()
    .visibleWhen { _, viewer -> viewer.uuid in viewerIds }
    .build()
NameTags.attach(player, id, waypoint)
```

本人仍须在 `viewerIds` 中。若按追踪关系准备每位观察者的模板，记得单独处理宿主本人，原版不会把自己列为自己的追踪者。显示位置仍在头顶，可切换到第三人称查看。用同一 ID 替换定义后，以新定义的设置为准。

## 显示物品、文字或方块

把原版 Display 当作模板，无需将它加入世界。用普通 setter 更新模板时，名牌会自动同步。若模板已入世，原版仍独立管理它。

为了让玩家开启碰撞箱显示（F3+B）时看不到名牌额外的蓝色朝向箭头，NameTagAPI 会给发往客户端的虚拟实体设置隐形标志。原版 26.4.1 客户端仍会绘制文字、物品和方块，但不会绘制它们在地面的投影。文字自身的阴影不受影响。

这个标志只作用于虚拟实体，模板本身保持不变。调用模板的 `setInvisible(false)` 不会清除虚拟实体的隐形标志。要按玩家隐藏名牌，请使用 [`isVisible`](#控制可见性和更新频率)。

```java
var icon = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, host.level());
icon.setItemStack(new ItemStack(Items.EMERALD));
NameTags.attach(host, id, icon);
// 之后换成钻石
icon.setItemStack(new ItemStack(Items.DIAMOND));
```

要一起显示多个模板，传入 `List.of(title, icon)`（Kotlin 用 `listOf(title, icon)`）。每个模板的位置和样式由调用方设置。

## 组合 Display 与逐玩家成员

一个实体上的每个 ID 占一个排列位置，称为槽。要给一组模板指定成员名、整组可见性或高度，用 `DisplayGroup.builder()`。下面是独立示例，文字和物品共用一个槽。

```java
var title = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, host.level());
title.setText(Component.literal("商人"));
title.setBillboardConstraints(Display.BillboardConstraints.CENTER);

var icon = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, host.level());
icon.setItemStack(new ItemStack(Items.EMERALD));
icon.setItemTransform(ItemDisplayContext.GUI);
icon.setBillboardConstraints(Display.BillboardConstraints.CENTER);
icon.setTransformation(new Transformation(
        new Vector3f(-0.65F, 0.12F, 0), null, new Vector3f(0.25F), null));

var badge = DisplayGroup.builder()
        .part("title", title)
        .part("icon", icon)
        .visibleWhen((entity, player) -> !entity.isInvisibleTo(player))
        .height(0.40)
        .priority(10)
        .build();
NameTags.attach(host, id, badge);
```

- 高优先级的槽靠近宿主，同优先级按挂载顺序排列。上例两个成员共享 0.30 格抬升量，下一槽从 0.70 格起算。每个非空槽至少留 0.05 格，默认 0.275 格。空组不占高度，空文字仍占一行。
- 文字槽和单个 Display 的成员 key 为 `"main"`。组内 key 非空白、区分大小写、不能重复。持续可见的同一槽内，保持内容类别、成员 key 和实体类型可以保留虚拟身份。切换文字槽和原生 TextDisplay 会重建身份。
- 三参数 `playTotemEffect` 只查找 `"main"`，不会改选第一项。对上例中的图标播放效果时，检查权限后调用 `NameTags.playTotemEffect(host, viewer, id, "icon")`。
- `NameTags.attach(host, id, List.of(title, icon))` 复制列表，按模板 UUID 字符串生成 key。模板要重复使用或替换后保持 key 时，用 builder 指定。
- 仅接收条件不同可用固定组的 `visibleWhen`，共享成员和模板订阅。不同玩家需要不同组合时，改用 `DisplayTag` 并尽量复用已创建的模板和列表。

```java
var full = badge.parts();
var compact = List.of(full.getFirst());
DisplayTag personalized = new DisplayTag() {
    @Override
    public boolean isVisible(Entity host, ServerPlayer viewer) {
        return badge.isVisible(host, viewer);
    }

    @Override
    public List<DisplayPart> parts(Entity host, ServerPlayer viewer) {
        return viewer.isSpectator() ? compact : full;
    }

    @Override
    public int updateIntervalTicks(ServerPlayer viewer) {
        return 10;
    }
};
NameTags.attach(host, id, personalized);
```

`parts()` 保留每个成员的 key、模板和最终跟随设置。上例显式保留整组可见性，采用默认优先级和行高。成员一旦选中，模板和跟随更新无需等待下一次选择。

## 让装饰跟随玩家

下面的 `player` 是 `ServerPlayer`。给帽檐和帽尖设置同一轴心，背包使用躯干局部坐标，文字保留自己的 Billboard。

```java
var outfit = DisplayGroup.builder()
        .follow(PlayerFollow.HEAD)
        .part("brim", brim)
        .part("top", top)
        .part("pack", pack, PlayerFollow.BODY)
        .part("orbit", orbit, PlayerFollow.BODY_YAW.every(4))
        .part("title", title, PlayerFollow.NONE)
        .build();
NameTags.attach(player, id, outfit);
```

两参 `part` 继承最后一次 `follow` 设置，默认 `NONE`。三参 `part` 始终覆盖它。动态 `DisplayTag` 可直接过滤 `outfit.parts()`，也可返回 `new DisplayPart("pack", pack, PlayerFollow.BODY)`。同一模板可用于不同玩家和模式，框架只修改虚拟实体的输出。

上例中背包每 tick 跟随身体，环绕饰品首次立即采样，此后在 `server.getTickCount() % 4 == 0` 时采样身体朝向（20 TPS 下每秒 5 次）。新观察者加入已有固定组时使用组内上次采样的姿态。低频 `BODY` 也会延迟潜行、倾斜和缩放变化，贴身部件建议保持默认间隔。

`every(n)` 只控制姿态采样。`DisplayTag.updateIntervalTicks()` 控制成员重选，模板和布局变化仍可在采样间隔内同步。要减少动画发包，可让局部动画在同一批服务器 tick、框架采样前提交，避免两个周期错开发包。

例如，环绕饰品使用 `every(4)` 时，首次绘制立即提交完整模型，之后在服务器 tick 4、8、12… 提交动画帧，中间沿用上一帧。动画时间仍按实际经过的 tick 推进，否则动作会慢到原来的四分之一。如果改用从佩戴时开始计数的局部时钟，动画可能在 tick 5、9、13… 更新，持续转身时每 4 tick 就可能发两轮变换包。

| 模式 | 模板平移的原点 | 跟随方式 |
|---|---|---|
| `NONE` | 名牌槽 | 保持原有变换 |
| `HEAD_YAW` | 名牌槽 | 视线水平角 |
| `HEAD` | 名牌槽 | 视线水平角和俯仰角 |
| `BODY_YAW` | 名牌槽 | 服务端身体水平角 |
| `BODY` | 躯干顶面中心 | 身体朝向、姿态倾斜和玩家比例 |

- 槽内旋转可用 `PlayerFollow.HEAD.around(Vec3.ZERO)` 指定轴心。两个纯水平模式默认绕槽原点，`HEAD` 默认绕标准玩家首槽的颈部参考点。轴心随槽抬升。帽子佩戴高度、潜行时的贴合和模型尺寸由模板决定。
- `BODY` 以格为单位，零朝向时 +X 朝东、+Y 向上、+Z 向前。背包可从平移 `(0, -0.30, -0.20)` 开始。无需减去挂点或叠加玩家比例。槽仍参与排序和占高，前序槽不会推高背包。切换坐标系时需自行换算模板。身体角取服务端 `yBodyRot`，飞行转弯取运动估算，骑乘、睡眠、死亡和激流自旋按中立躯干近似。客户端预测和挥臂扭腰可能造成偏差。
- 调用方负责模板朝向。要按上述坐标系显示，建议使用 `FIXED`、零实体 yaw 和 pitch，把模型自身旋转写入模板变换。框架照常转发 Billboard 和实体角度，客户端会将它们与跟随变换叠加。修改这些设置不会关闭跟随或隐藏成员。
- 非玩家宿主只能使用 `NONE`。固定组在挂载前拒绝非法配置，动态列表按回调失败处理，仅隐藏该观察者本轮的这个槽。

**升级注意**　两参 `DisplayPart` 构造仍默认使用 `NONE`。记录的相等性和哈希包含 `follow`，Java 记录模式需匹配三个分量。Kotlin 无目标类型的 `val add = builder::part` 需改为带类型的 `val add: (String, Display) -> DisplayGroup.Builder = builder::part`。

## 进阶参考

### 更新、查询与回收

配对只登记追踪关系，首次显示和后续修改统一在服务端 tick 末结算。玩家可能先看到宿主。可以在服务端线程直接调用 API，包括标签回调和发包回调，无需自行安排延迟任务。

挂载、摘除和按槽刷新通常立即应用。正在结算时，这三类调用按顺序在本轮结束后应用，跨宿主也一样。例如在 `content` 中摘除自己，本轮其他玩家仍会看到这一行，下一轮才撤下。回调会逐玩家执行，注意避免重复触发一次性业务。只想对某个玩家隐藏时，请用 `isVisible`。

在应用排队请求时再次触发的写入留到下一批，在下次正常写入或下轮结算开始时处理。回调抛出普通异常、`content` 返回 `null` 或 `parts` 返回重复成员 key 时，该槽本轮对该玩家隐藏，已接受的请求仍保留。若框架结算失败，未应用的队列会清空。

`updateIntervalTicks` 控制内容或成员的求值，默认 1，正数按服务器 tick 取模。0 表示只在初显、恢复、替换或主动刷新时求值。间隔设置的变化最多延迟 20 tick 生效。固定文字间隔为 0。可见性、布局和文字样式逐轮判断。

| 场景 | 调用 |
|---|---|
| 正常修改模板 | `title.setText(Component.literal("珠宝商"))` 等触发原版通知的 setter 自动同步 |
| 原地修改模板文字、物品栈数量或变换向量 | `NameTags.invalidateTemplate(title)` 通知所有活跃绑定 |
| 原地修改文字槽的文字或请求动态组重新选择成员 | `NameTags.invalidateTag(host, id)`，固定组无操作 |
| 查询当前定义 | `NameTags.tags(host)` 按挂载顺序返回已应用定义的只读快照，保留定义引用，不包含排队中的修改 |
| 查询上次完整提交的成员 | `NameTags.visible(host, viewer)` 按布局和组内顺序返回只读快照，首发前或失去追踪时为空 |
| 结束业务 | `NameTags.detach(host, id)` 摘除定义，在下一轮显示更新时撤下 |

用同一 ID 替换文字定义时会重新求值。对持续可见的观察者，文字、样式和抬升量都没变化时不会重复发包。`invalidateTag` 仍会强制重发文字，同一槽的重复刷新只重算一次。

模板在所有标签回调结束后统一采集。回调里的 setter 和 `invalidateTemplate` 可以赶上本轮，采集后改动留到下一轮。共享同一个 Display 的玩家看到同一份最终模板内容。要显示不同内容，请分别使用独立模板或逐玩家文字。

图腾效果只发给上次完整提交的成员。正在为该玩家发送此宿主的布局，或在图腾发包中递归调用时，返回 `false`。排队中的摘除尚未生效，摘除应用后即使用同一 ID 重挂也需等新成员显示。虚拟 ID 与模板 ID 不同。不要跨隐藏、重生或跨维度缓存身份。尚未提交的挂载或摘除不会改变 `visible` 的上次提交结果。枚举成本随可见成员数量增长。

预挂载后若自行放弃生成，应主动摘除自己的槽。重生和跨维度迁移定义，原模板仍引用原世界。临时世界关闭前，应摘除槽或换用新世界的模板并释放旧引用。宿主销毁、区块卸载或玩家断线后需要重新挂载。

### 哪些文字可以原地修改

调用方负责提供合法的 `Component`，包括所有嵌套节点。框架为普通文字及其样式保留快照，并递归复制追加的文字、翻译参数中的文字和 `ShowText` 的内容。原地修改后，文字槽用 `NameTags.invalidateTag(host, id)`，`TextDisplay` 模板用 `NameTags.invalidateTemplate(title)`。

其他嵌套对象可能仍与已提交的包共享引用，包括选择器和 NBT 文字的分隔符（`separator`）、`ShowEntity` 的内嵌名称、`ShowItem` 和物品组件内部的可变对象。请保留旧对象不变，构造新值后替换外层。例如，固定文字用 `NameTags.attach(host, id, newText)`，模板用 `title.setText(newText)`。先修改旧对象再刷新，仍可能改变等待编码的旧包。

### 启动 Display 变换插值

以已经显示的物品模板 `icon` 为例。插值时长可以只设一次。每次希望客户端从新的起点计时，都要调用 `setTransformationInterpolationDelay`，即使延迟仍为 0。

```java
icon.setTransformationInterpolationDuration(12);

// 每次开始一段动画时，通知客户端重新计时并设置目标变换
icon.setTransformationInterpolationDelay(0);
icon.setTransformation(new Transformation(
        new Vector3f(-0.65F, 0.35F, 0), null, new Vector3f(0.25F), null));
```

同一轮多次设置延迟只发送最后一个值。只有持续显示同一成员且仍绑定同一模板的观察者会收到启动通知。首次显示、隐藏后恢复或换用另一个模板时，客户端收到当前目标，框架不会补播启动通知或恢复动画进度。单独调用 `invalidateTemplate` 也不会重启动画。

`every(4)` 不会修改模板的插值时长。希望客户端在两次周期采样之间平滑过渡时，可在模板上设置 `display.setTransformationInterpolationDuration(4)`。

持续绑定的跟随姿态和最终变换同时改变、插值时长大于零时，框架自动发送一次延迟 0 的启动通知。模板同轮变化也按此规则处理，显式延迟优先。后续转身仍可能重启文字淡出等共享时钟的动画。原版对各部件的平移独立做线性插值，快速转身时中间帧可能收拢。需要保持刚性时可将变换插值时长设为 0。

## 从 1.x 或 Display 开发版升级

2.0 需要重新编译调用者。请先看[迁移指南](MIGRATION.md)，其中包含依赖配置、HGWar 与 MiniWar 的 Kotlin 改法、图腾效果替换和双人验收步骤。

| 旧用法 | 2.0 |
|---|---|
| `NameTag`、`NameTag.simple(text)` | 直接传文字 lambda 或固定 `Component`，需要更多控制时实现 `TextTag`，混合定义表使用 `Tag` |
| `attach(host, tag, id)` | `attach(host, id, tag)` |
| `DisplayTag.builder()` | `DisplayGroup.builder()` |
| `of`、`displays`、`displayGroups`、`ofHolder` | 使用 `tags` 和 `visible`，移除自行驱动同步及查询未生成身份的逻辑 |
| `invalidate` | 按用途选 `invalidateTag` 或 `invalidateTemplate`，批量操作遍历自有 ID |
| `clear`、`setFollowMode` | 按 ID 摘除自己的槽，跟随由框架自动选择 |
| 自行构造图腾事件包 | 文字和单个 Display 用 `playTotemEffect(host, viewer, id)`，组合可额外指定成员名 |

## 游戏内预览

用有管理员命令权限的玩家在空地上平视前方，输入 `/nametagapi demo`。无需预先召唤实体。预览固定在玩家前方 3.5 格，走到侧面可以观察它随视角转向。每名玩家同时只能创建一个预览，重复执行会重新放置。

- 固定槽由「星辉守卫」标题、两枚浮动紫水晶、一块底板和 12 格能量条组成。每 4 tick 改变一格，每 12 tick 调整两枚水晶的插值目标。
- 按住潜行键，额外显示末影之眼和实时能量读数。松开后收起。附近的其他玩家仍看到主图案，各自独立控制详情。
- `/nametagapi demo off` 只关闭自己创建的预览。临时 Marker 不保存到世界，也不会跟随跨维度传送命令离开当前世界。预览在 2400 tick 后自动关闭。离线或切换维度也会清理。

示例源码见 [NameTagDemo.java](src/main/java/com/perry/nametagapi/NameTagDemo.java)。下方的 `group`、`dynamic`、`batch` 可以用来观察标签跟随实际实体的效果。

## 跟随与调试

### 命令权限

未安装 LuckPerms 时，`/nametagapi` 沿用原版权限等级 2（游戏管理员）。安装 LuckPerms 后，按一级子命令检查 `nametagapi.command.<子命令>`。显式允许或拒绝优先，未设置的节点回退到原版权限等级 2。无需额外安装权限桥接模组。

例如，只让审核组查看标签，禁止该组清除标签，并给管理组开放全部子命令。

```mcfunction
/lp group moderator permission set nametagapi.command.inspect true
/lp group moderator permission set nametagapi.command.clear false
/lp group admin permission set nametagapi.command.* true
```

可用节点后缀为 `inspect`、`add`、`demo`、`demo1` 至 `demo4`、`group`、`dynamic`、`batch`、`follow`、`clear`。`demo off` 沿用 `demo`，所有跟随模式共用 `follow`。只需查看详情时单独授予 `inspect`，该权限允许查看其他观察者看到的标签。原版选择器仍受各自权限限制，普通玩家可直接输入在线玩家名。

### 查看标签

管理员可以分两步查看在线玩家的标签。先列出槽位 ID 和 Display 数量，再点击槽位展开成员。槽位 ID 支持 Tab 补全，每页最多 8 个成员，可点击翻页。

```mcfunction
/nametagapi inspect @s
/nametagapi inspect @s nametagapi:command/group
/nametagapi inspect @s nametagapi:command/batch 2
```

将鼠标悬停在成员上可查看虚拟 UUID、实体 ID、槽抬升和显示属性。物品显示物品 ID、数量、ItemModel 和染色，方块显示完整方块状态，文字显示内容预览、颜色、不透明度、背景 ARGB、对齐、阴影和穿透设置。模板属性取查询时的值，可能与客户端插值中的画面不同。

每个槽优先使用执行者的已提交视图，否则显示另一位可见观察者的视图，并标明观察者。无人可见时，固定组显示模板数量和模板 UUID，动态槽与文字槽显示 0 个可见实例。查询不会触发业务回调。

普通宿主优先用虚拟乘客跟随，载具、已有乘客的宿主和部分特殊实体采用位置同步。超过 64 个虚拟乘客时分层挂载。超过协议包数上限时在同一轮拆成多个 Bundle。每个可见成员都有生成、网络和渲染成本。

以下管理员命令在附近的牛身上叠加演示。最后两条会影响该宿主上所有模组的标签。

```mcfunction
/nametagapi group @e[type=cow,sort=nearest,limit=1]
/nametagapi dynamic @e[type=cow,sort=nearest,limit=1]
/nametagapi batch @e[type=cow,sort=nearest,limit=1] 64
/nametagapi demo4 @e[type=cow,sort=nearest,limit=1]
/nametagapi follow @e[type=cow,sort=nearest,limit=1] position
/nametagapi clear @e[type=cow,sort=nearest,limit=1]
```

`group` 混合文字、物品和方块。`dynamic` 每 20 tick 切换图标。`batch` 生成 1 到 256 个方块组成的方阵。`demo4` 在已显示的命令标签上向执行者播放图腾效果。`follow` 接受 `auto`、`position` 和 `passenger`，强制骑乘可能影响真实乘客的座位。`clear` 移除全部槽。

## 验证

使用 JDK 25，执行 `./gradlew build` 生成服务端 JAR。已有接受 Minecraft EULA 的 `run/eula.txt` 时，可另行执行 `./gradlew runIntegrationServer`。测试服仅监听本机，使用 `build/integration-server` 下的独立世界，完成后自动退出。模拟连接的发包检查不能验证实际客户端的动画、裁剪和座位显示。

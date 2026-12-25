# AerReport

## 跨子服举报和直接处罚

| 命令 | 用途 | 权限 |
| --- | --- | --- |
| `/report <玩家名>` 或 `/r <玩家名>` | 选择举报理由并提交 | `aerreport.use` 默认开启，跨服另需 `aerreport.staff` |
| `/vtn` | 打开本服选人列表 | `aerreport.staff` 或 `aerreport.staff.main` |
| `/vtn <玩家名>` | 跳过选人列表，直接打开指定玩家的处罚页。点击处罚按钮才执行处罚 | `aerreport.staff` 可跨服，只有 `aerreport.staff.main` 时限本服 |
| `/vt` | 管理举报、追踪和巡查状态 | `aerreport.staff.main` |
| `/aerreport notify <玩家名>` | 仅发送封禁播报，支持控制台和其他插件调用 | `aerreport.admin` |

请填写完整玩家名，大小写不限。跨服查询不会给普通玩家提供全服名单。按名查询会排除巡查中的玩家，本服还会检查 Bukkit 可见性。

### 追踪举报

- 在 `/vt` 列表中，左键打开普通处罚页，右键追踪并打开 `admin_track`。每位志愿者同时只能追踪一组。相同被举报人、相同举报类型的记录合并处理，言论和行为分开。
- 追踪期间，其他志愿者看到红石和“处理中”提示。已打开的列表每 3 秒更新一次状态。即使有人提前打开了处罚页，执行处罚或判假前也会检查整组归属。追踪期间新增的同组举报也受保护。
- 按 ESC 或 E 关窗保留追踪。再用 `/vt` 或 VexView 的 P 键继续处理。点击“取消追踪”会把记录退回待处理列表。“判定为虚假举报”会结案。处罚成功或判假后停止跟服。
- 自动跟服默认关闭。在追踪页先进入巡查模式，再点击染料开关。开启时会核对目标所在子服，转服后自动重新订阅。自动跟服只切换子服，要前往玩家坐标请使用“传送至玩家处”。关闭自动跟服或退出巡查会保留举报追踪。
- 同代理下，AerServerMonitor 会在目标成功换服时推送通知。目标离开志愿者当前子服时也会触发定位。另有每 3 秒一次的位置复查，覆盖跨代理及推送丢失的情况。目标不在线、UUID 不符或正在巡查时不会自动传送。
- 正常切换子服保留追踪。志愿者从 Bungee 断开时，系统取消其追踪和自动跟服，工单退回待处理列表。巡查模式独立保留。追踪仍每 15 秒续期，若代理异常退出、未能发出断线通知，最后一次续期 60 秒后可由定时任务回收。
- 普通处罚、追踪处罚和 `/vtn` 都已移除 `admin_confirm`。点击封禁按钮或自定义处罚理由会直接进入校验和执行流程。请先看清玩家名和处罚期限。

### Bungee 离线处理

- 被举报人断开 Bungee 时，系统将断线时针对该 UUID 的全部待处理和处理中举报判为虚假。言论、行为等各类型分别合并，操作日志的处理人为「系统」，动作为 `fake`，原因为 `bungee_disconnect`。同一玩家兼具志愿者和被举报人身份时，两条规则均生效。
- 保留已结案、已封禁、已解封及直接处罚关窗记录。已经开始执行的处罚先等待结果，执行失败回滚时重新核对离线时间。其他子服在下一轮面板刷新时移除对应记录、关闭失效的处理页并停止跟服。
- 更新代理的 AerServerMonitor 和各子服的 AerReport，保持各机器时钟同步。沿用 `aermonitor:main`，子服提交数据库后才确认。代理 3 秒未收到确认会重试。暂无可用玩家连接时，代理等待连接恢复后补发，按离线时刻保护重连后的新举报和新追踪。队列最多保留 8192 个 UUID、24 小时，代理正常关闭时保存，异常崩溃可能丢失未确认的通知。

### 手动跨服传送

- 巡查中点击“传送至玩家处”会先切换至目标子服。进服时立即异步领取本次请求，回到主线程后按目标 UUID 获取实时位置并尝试一次传送。请求不再等待举报提醒的 40 tick，跨服实时传送的 `teleport_commands` 仅在目标服执行。
- 同一志愿者只使用最近一次点击，请求超过 30 秒失效。传送被取消、目标已离服或本次未能到达时不会自动补传，可重新打开面板点一次。自动跟服仍只负责切换子服。
- BedwarsRel 的 Redis 多房间模式还需更新配套的 BedwarsRel。只有这次跨服实时传送带有临时标记 `aerreport:direct-teleport`，切房成功后直接使用本次传送的落点，免去另等 20 tick。普通 TP 和手动前往历史坐标不使用此标记。

### 巡查可见性

- 开启巡查后，普通玩家以及未开启巡查的志愿者都看不到巡查者。正在巡查的志愿者互相可见。退出巡查后，其他巡查者对你重新隐藏。
- 任意玩家进入或离开子服时都会刷新在线玩家对巡查者的可见性。随后会检查其他插件是否改写了显示状态，只修正与巡查规则不符的关系。普通玩家之间的可见性保持原状。
- 此规则只影响游戏内的玩家显示。举报和直接处罚的目标筛选仍会排除巡查中的玩家。

### Bukkit 事件

在调用方的 `plugin.yml` 声明 `depend: [AerReport]`，编译时引用 AerReport JAR（Maven 使用 `provided`，Gradle 使用 `compileOnly`）。事件类由 AerReport 提供，请勿打入调用方的 JAR。可选联动可使用 `softdepend`，在确认 AerReport 已启用后再加载监听器。

全部事件位于 `com.aermini.report.events`，在触发事件的子服主线程同步分发。跨服操作可能在不同子服上触发不同阶段的事件。需要覆盖全网时，在各相关子服注册监听器。只有 `ReportPunishEvent` 可取消，只有 `BanBroadcastEvent` 可修改公告。

#### 巡查模式

以下两个事件继承 `PlayerEvent`，可通过 `getPlayer()` 取得本服玩家，通过 `getCause()` 区分触发原因。

| 事件 | 原因 | 本服发生的变化 |
| --- | --- | --- |
| `PatrolStartEvent` | `MANUAL` | 志愿者主动开启巡查 |
| `PatrolStartEvent` | `RESTORE` | 进服、换服或插件启用时恢复巡查 |
| `PatrolEndEvent` | `MANUAL` | 志愿者主动退出巡查 |
| `PatrolEndEvent` | `QUIT` | 离开本子服，包括正常切服，保留持久化巡查状态 |
| `PatrolEndEvent` | `RESTORE_REJECTED` | 进服后复核发现权限不足或巡查已关闭，撤销预先设置的标记 |
| `PatrolEndEvent` | `PLUGIN_DISABLE` | AerReport 停用时清理本服巡查状态 |

事件触发时，`AerReport.getInstance().isPatrolling(UUID)` 的查询结果与 `aerreport:patrol` 元数据均已更新。开始事件优先通知巡查身份，旁观模式切换及数据库写入可能稍后完成。进服预标记和异步恢复只通知一次，换世界、反复应用隐身和飞行状态不会重复触发。只关心志愿者主动开关时，可在两个监听方法中分别筛选 `Cause.MANUAL`。

```java
import com.aermini.report.events.PatrolStartEvent;
import com.aermini.report.events.PatrolEndEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public final class PatrolListener implements Listener {
    private final Set<UUID> patrolling = new HashSet<>();

    @EventHandler
    public void onStart(PatrolStartEvent event) {
        patrolling.add(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onEnd(PatrolEndEvent event) {
        // 记录本服状态时，各种退出原因都要清理。
        patrolling.remove(event.getPlayer().getUniqueId());
    }
}
```

在调用方插件的 `onEnable()` 中执行 `getServer().getPluginManager().registerEvents(new PatrolListener(), this);`。后注册的监听器可以通过 `AerReport.getInstance().isPatrolling(player.getUniqueId())` 查询当前状态。

#### 举报、追踪与处罚

| 事件 | 触发时机 | 可读取或修改的内容 |
| --- | --- | --- |
| `ReportSubmitEvent` | 玩家举报成功入库后，在提交服触发 | 举报人和目标的 UUID、名字，目标子服 `getServer()`、时间 `getReportTime()`、理由 ID 和名称 |
| `ReportTrackingStartEvent` | 成功领取一组合并举报 | 追踪者和该组主记录。转服恢复、续期和重复打开菜单均不触发 |
| `AutoFollowToggleEvent` | 自动跟服开关实际改变 | `isEnabled()` 为新状态。已开启时结束追踪会先发关闭事件 |
| `ReportTrackingEndEvent` | 追踪关系解除 | `getCause()` 区分主动释放 `RELEASED`、过期 `EXPIRED`、志愿者断线 `DISCONNECTED`、结案 `RESOLVED`、管理员重置 `RESET` |
| `ReportPunishEvent` | 志愿者取得处理权并复核目标后，播报和所有处罚命令之前 | `getPlayer()` 为志愿者。`isDirect()` 表示从 `/vtn` 发起，`isBan()` 表示本次含可执行的封禁动作。一组动作仅触发一次 |
| `BanBroadcastEvent` | 在目标所在子服核对身份后，尝试发送公告前 | `getPlayer()` 为目标。`getSource()` 区分处罚 `PUNISHMENT` 与独立通知 `NOTIFY`。后者的 `getReportId()` 为 `null`。可用 `setMessage()` 设置非空多行消息 |
| `ReportResolveEvent` | 处罚结案、人工判假或离线自动判假成功提交后 | `getResult()` 分别为 `PUNISHED`、`FAKE`、`OFFLINE_FAKE`。每组一次，`getReportCount()` 包含主记录，`getBanId()` 可能为 `null` |
| `PatrolTeleportEvent` | 在落地子服完成手动巡查传送后 | `getPlayer()` 为巡查者，`getTargetUuid()` 为目标，`getDestination()` 为实际落点副本。`getCause()` 区分实时位置 `CURRENT` 和举报时位置 `REPORT_TIME`。只换服或传送失败均不触发 |

- 监听具体事件类。继承 `ReportEvent` 的六个事件提供 `getReportId()`、`getReportedUuid()` 和 `getReportType()`。其中提交事件提供 `getReporterUuid()`，其余五个继承 `ReportStaffEvent`，提供 `getStaffUuid()`。系统自动判假时志愿者 UUID 为 `null`，结束追踪事件仍包含原追踪者的 UUID。
- 追踪、跟服和结案事件由实际提交事务的子服发出。跨服处理时，志愿者和目标均可能不在该子服。一次事务中依次通知关闭跟服、结束追踪、结案，跳过未发生的变化。处理权临时锁定、失败后恢复原追踪、数据库回滚和重复离线通知均不会产生额外的结案事件。
- 在 `ReportPunishEvent` 中执行 `setCancelled(true)` 会撤销本次处理权，跳过播报和全部处罚动作。已有举报恢复原状态，仍有效的追踪和跟服保留。`/vtn` 为本次直接处罚临时创建的记录只保留未处罚审计，不产生玩家举报提交或处罚结案事件。
- `broadcast: false` 时不触发 `BanBroadcastEvent`。公告内容已替换玩家名及颜色代码。独立通知只触发公告事件。需要判断是否成功结案时请监听 `ReportResolveEvent`，公告发出后处罚命令仍可能失败。

下面的监听器示例拦截从 `/vtn` 发起的封禁，并为独立通知加上前缀。

```java
import com.aermini.report.events.BanBroadcastEvent;
import com.aermini.report.events.ReportPunishEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

public final class ReportListener implements Listener {
    @EventHandler(ignoreCancelled = true)
    public void onPunish(ReportPunishEvent event) {
        if (event.isDirect() && event.isBan()) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onBroadcast(BanBroadcastEvent event) {
        if (event.getSource() == BanBroadcastEvent.Source.NOTIFY) {
            event.setMessage("§6[公告] §r" + event.getMessage());
        }
    }
}
```

### 其他插件调用封禁播报

在玩家所在子服的控制台执行 `aerreport notify Alex`，或在 Bukkit 主线程调用以下代码。

```java
Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "aerreport notify " + player.getName());
```

- 请在踢出或封禁玩家之前调用。目标在本服时，命令返回前就会按当前 BedwarsRel 房间或所在子服发送 `broadcast.ban`。命令沿用 `broadcast` 开关，只发公告，不执行处罚、不创建或变更举报。
- 目标在其他子服时，AerReport 通过 AerServerMonitor 核对完整玩家名，复用跨服播报队列。如果发起服没有在线玩家，控制台会尝试从共享玩家表查找唯一在线匹配。目标服会核对 UUID 和实际玩家名，再按当前对局播报。找不到玩家时不会向发起服全服播报。
- 跨服发送为异步操作，命令返回不代表已经送达。如果其他插件紧接着就要踢出玩家，建议直接在目标所在子服调用，避免公告送达前玩家已经离线。已有的 AerReport 封禁流程会自行播报，无需重复调用。

### 封禁前播报

在 `config.yml` 顶层配置开关，修改后可执行 `/ar reload` 生效。旧配置缺少此项时默认开启。

```yaml
broadcast: true
```

改为 `false` 只会关闭封禁播报，处罚照常执行。跨服时，发起服关闭会直接跳过播报请求。若仅目标服关闭，该服核对玩家身份后会回执并跳过播报。两端都开启时按以下规则执行。

- 从普通处罚页、追踪页或 `/vtn` 给予封禁时，插件会先取得举报处理权，核对目标，再发送 `message.yml` 中的 `broadcast.ban`。消息中的 `%player%` 替换为被封禁玩家的名字，保留颜色和换行。旧消息文件缺少该项时使用插件内置模板。
- 玩家在 BedwarsRel 房间内时，仅该房间的在线玩家收到播报，包括旁观者。没有启用 BedwarsRel 或玩家没有房间时，播报给目标子服的全体在线玩家。对局接口出错时会停止操作，避免误发到其他房间。
- 跨服时，目标当前所在子服每秒检查一次待播报请求，发送完消息后写回确认。发起服收到确认才派发封禁命令。等待期限为 5 秒。若没有子服领取，只有普通或追踪举报且 AerServerMonitor 明确确认玩家离线时，才可按离线工单继续处理。直接处罚、播报失败或在线状态不明时会撤回本次处理。
- 仅自带封禁按钮和自定义理由中针对 `{reported}` 的 `ban`、`tempban` 命令触发播报。判假、关窗、禁言等操作不会触发。一组处罚仅播报一次。播报在命令之前发出，后续命令执行失败时已经送达的公告无法撤回。
- 原 3650 天按钮已改为 `ban14`，处理结果记录为“封禁14天”。旧配置中的 `ban3650` 及针对被举报人的 `3650d` 封禁命令启动时在内存中按 14 天处理，原文件、历史封禁及其他期限不变。

### BedwarsRel 可选联动

- 安装并启用 BedwarsRel 后，`/report` 或 `/r` 的选人菜单只显示本人所在对局的在线参赛者。淘汰者、旁观者、其他对局的玩家和巡查中或不可见的玩家不会出现在列表里。普通死亡等待重生仍算参赛。
- 等待开局时显示同一房间的在线玩家，排除已选择旁观的人。未加入房间时列表为空。旁观者可以从菜单举报所在对局的参赛者。
- 没有安装或启用 BedwarsRel 的子服仍显示本服可见玩家。按名举报、命令补全和 `/vtn` 维持原有范围。无需增加配置或替换 BedwarsRel。

### 安装与权限

1. 在代理端更新 AerServerMonitor，同时更新所有共用举报表的子服上的 AerReport 并重启。旧版子服不检查追踪归属，混用可能导致重复处理。两个插件通过已有的 `aermonitor:main` 通道通信。
2. 在子服权限系统中给允许跨服操作的人员授予 `aerreport.staff`。这个节点也允许直接处罚。原有的 `aerreport.staff.main` 和 `aerreport.staff.alert` 分别控制管理面板和提醒。
3. 同一代理上的玩家直接从代理连接查询。多个代理之间需启用 AerServerMonitor 的 `redis.enabled` 和 `redis.features.presence`，共用 Redis 数据库与 `redis.key-prefix`，各代理的 `redis.instance-id` 需互不相同。Redis 需允许执行 `EVAL`。在线记录每 30 秒续期一次，代理异常退出后可能保留至多约 90 秒。
4. 各子服的 AerReport 应共用举报数据库和表前缀，以便读取巡查状态、聊天记录和工单。跨服处罚在操作者所在子服的控制台派发，需要该服的封禁插件能按玩家名对全群组生效。确认上线前请用测试账号验证封禁同步。
5. 首次更新时，AerReport 自动为 `<table_prefix>reports` 表补齐 `auto_follow`、`processing_since` 列，创建 `<table_prefix>disconnects` 表保存每个 UUID 最后一次断线时间，旧库需要 ALTER 和 CREATE 权限。已有举报无需手动迁移。各子服应保持系统时钟同步。跨服封禁播报还会自动创建 `<table_prefix>ban_notices` 表，旧表会将 `report_id` 改为允许 NULL，保留已有关联工单的唯一索引。所有可能接收播报的子服均需安装相同版本的 AerReport 并共用表前缀，无需另配 Redis 播报通道。
6. 如果旧配置没有 `menu.admin_track`，插件会沿用 `menu.admin` 布局，在空位补上取消追踪、巡查和自动跟服按钮，无需覆盖本地配置。自定义 54 格菜单请预留三个空位，或单独配置 `menu.admin_track`。开关配置使用带引号的 `'on'` 和 `'off'`，旧配置中的布尔键也能识别。

### 操作细节

- 提交举报和执行 `/vtn` 直接处罚时会重新核对目标 UUID。若玩家正常换服，举报记录和通知使用提交时的目标子服。查询超时、目标下线或身份不匹配时停止操作。
- 跨服举报没有可靠的同服历史坐标。需要前往现场时，请在巡查模式下使用实时传送。
- `/vtn` 选人后，按 ESC 或 E 关闭处罚页，直接处罚记录会标为 `processed`，处理结果为“关闭面板，未执行处罚”（`vtn_closed`）。该记录不关联封禁，也不计入被举报次数。
- 遇到旧版遗留的 `volunteer/other` 待处理记录时，关窗仅更新本次打开的那一条。若 `/vtn` 复用了玩家提交的言论或行为举报，直接关闭会保留原举报的状态。
- 跨服可用自带的封禁按钮和全部由 `[CONSOLE]` 构成的处罚配置。需要目标玩家在本服执行的操作会提示先前往其所在子服。控制台成功接收命令并不能保证第三方封禁插件已实际写入处罚。

# 配置

配置按功能模块拆分，每个文件独立，改一个模块无需触碰其它文件。

| 文件 | 作用 |
|---|---|
| `config.yml` | 本服系统设置（不含 `server-id`，已移至 `server.yml`） |
| `database.yml` | 数据库（SQLite / MySQL） |
| `cross-server.yml` | 跨服 Redis、传送、心跳 |
| `warehouse.yml` | 工会空间、逐级容量、收费货币、永久/临时解锁、过期与解散保留 |
| `guild.yml` | 工会玩法、权限、银行、图标费用 |
| `war.yml` | 工会战全局开关与**所有模式的默认值** |
| `war-modes.yml` | 各工会战模式（匹配 / 赛季 / 自定义） |
| `buffs.yml` | 公共工会资金购买的限时增益、等级槽位、费用与时长 |
| `arena.yml` | 竞技场（承办服 + 世界 + 坐标） |
| `kit.yml` | 统一装备（可多套 + 玩家装备快照） |
| `gui.yml` | GUI 菜单布局 |
| `icons.yml` | 工会图标定义 |
| `messages.yml` | 多语言消息 |
| `server.yml` | **每服独立**，设置唯一 `server-id`、`webhook` / `qqbot` 外部通知，并可覆盖 `language` / `debug` / `auto-reload-config` / 任意键（`overrides`）（不随共享配置同步） |

## 共享配置目录

在 **本服** 的 `plugins/LiuGuild/config.yml`：

```yaml
settings:
  shared-config-path: "/srv/liuguild-config"
  auto-reload-config: true
```

多台子服指向同一目录，改一处全服生效（插件每 5 秒检测 mtime 自动热重载）。
`server.yml` 始终从各服自己的插件目录读取，用于区分 `server-id`。

> **重要：`server-id` 必须与该服在代理（BungeeCord / Velocity）`[servers]` 里登记的
> 名字完全一致**（例如 `zy`、`99`）。跨服传送、工会战承办服判断、跨服工会主页/商店
> 都以此为标识。若留空，插件会**自动生成**一个 `server-xxxxxxxx` 随机 id，它与代理名
> 不一致，会导致「A 服无法传送去承办服 B」「承办服不认领工会战」等问题。
> 插件会在玩家进入时通过 `GetServer` 子通道探测代理名并在日志中给出警告，但仍建议
> 手动把 `server-id` 写成代理登记名。`arena.yml` 的 `server`
> 填的同样是**代理登记名**。

> 共享目录下哪些文件共享、哪些必须每服独立，以及多服定时任务如何避免重复执行、
> 游戏内编辑如何不破坏带注释的基础文件，详见 **[shared-config.md](shared-config.md)**。

## config.yml

```yaml
settings:
  shared-config-path: ""
  auto-reload-config: true
  language: zh_CN
  debug: false
# server-id 不在此文件，见 server.yml
```

## database.yml

```yaml
type: sqlite            # sqlite | mysql
host: 127.0.0.1
port: 3306
database: minecraft
user: root
password: ""
params: "useSSL=false&characterEncoding=utf8&serverTimezone=Asia/Shanghai&rewriteBatchedStatements=true"
sqlite-file: plugins/LiuGuild/data.db
table-prefix: liuguild
pool-size: 5
connection-timeout-ms: 5000
auto-create-database: true   # MySQL 自动 CREATE DATABASE
auto-create-tables: true     # 自动建表
```

## cross-server.yml

```yaml
enabled: true
redis: { host: 127.0.0.1, port: 6379, password: "", database: 0, pool-size: 8, timeout-ms: 2000, channel: liuguild }
transfer: { enabled: true }
heartbeat-seconds: 5
# Redis 不可用时固定降级为单服；没有关闭开关
```

## guild.yml

工会名称/标签长度、创建费、成员上限与每级增长、邀请有效期与冷却、银行开关与税率、
升级所需点数与成长系数、最高等级、新工会的成员 PvP 默认值（`friendly-fire`）、官员权限（邀请/踢人/宣战/公告/驻地/群发邮件）、默认图标与图标更换费用、工会邮件群发开关/冷却/长度/保留天数。已有工会可在 GUI「工会设置」中单独开关成员 PvP。

工会名与标签（`guild.name` / `guild.tag`）：

- `guild.name.allow-colors: true`：工会名允许旧版颜色代码（`&a`、`&l`、`&#FF0000`，也接受 `§`）。
  开启后消息、GUI、列表、PAPI 与 PlayerTitle 称号都会按颜色渲染；长度与重名判断按**去掉颜色代码后的纯文本**计算。
  玩家还需要权限 `liuguild.name.color`（默认 `false`）才能实际使用颜色代码；`/guildadmin rename` 视为管理员操作、不受该权限限制。
  名称中的 `<`、`>`、`\` 与控制字符始终禁止（避免经 PAPI 注入到 MiniMessage 渲染的插件）。
- `guild.tag.show: false`：是否在玩家可见界面展示工会标签。标签**始终按名称自动生成**、无需玩家填写；
  默认关闭展示，仅内部用于唯一性与旧数据兼容。`/guild create`、`/guild rename` 已不再接收标签参数。
  内置 `messages.yml` / `gui.yml` 默认模板已去掉标签（避免留下空 `[]`）；需要恢复展示时，把
  `{tag}` 加回对应模板即可。

## war.yml

全局开关与 `war.defaults`（所有模式的公共默认值）。也可以在这里与 `defaults` 同级直接写模式规则（或放进 `war.modes:`），未写的项继承 `defaults`；同名模式以 `war-modes.yml` 为准。详见 [war.md](war.md)。

## war-modes.yml

各模式的独立配置，未写的项继承 `war.defaults` 以及 `war.yml` 中的同名模式覆盖。匹配奖励配置在 `rewards`，混战按名次分别读取 `season.rank-rewards`（公共资金）和 `season.rank-commands`（参赛者个人命令）。详见 [工会战](war.md) 与 [赛季发奖](season-melee.md#排名奖励)。

## arena.yml

每个竞技场直接写「承办服 + 世界 + 坐标」。详见 [arena.md](arena.md)。

## kit.yml

多套装备 `kits.<key>`，可现场保存玩家装备快照。详见 [kit.md](kit.md)。

## gui.yml / icons.yml / messages.yml

- `gui.yml`：所有菜单标题、行数、按钮槽位、材质、名称、Lore。
- `icons.yml`：工会图标定义（支持 `CE:命名空间:id`）。
## 可选插件钩子（config.yml）

```yaml
hooks:
  mcmmo:
    block-in-war: true               # 工会战期间拦截 mcMMO 技能、经验和提示，临时关闭子技能权限
  pets:
    block-in-war: true               # 工会战期间屏蔽 mcPets/LiuPets 与 MyPet
  liupass:
    enabled: true                    # 向 liupass 上报工会玩法任务进度（需 Liupass 1.6.3+）
    join: true                       # liuguild:join
    create: true                     # liuguild:create
    war: true                        # liuguild:war（target = 模式 ID）
    war-win: true                    # liuguild:war-win
    war-kill: true                   # liuguild:war-kill
    checkin: true                    # liuguild:checkin
    donate: true                     # liuguild:donate（进度 = 金额）
    bank-deposit: false              # liuguild:bank-deposit（可循环刷进度，默认关闭）
    legacy-task-ids: true            # 兼容旧版 tasks.yml 的任务 ID 绑定
  player-title:
    guild-title:
      enabled: false                 # 用 PlayerTitle 展示玩家工会名（需 PAPI，详见 hooks.md）
      title-id: 0                    # PlayerTitle 里预先创建的工会名称号 ID；0 = 跳过
      name: "%liuguild_name_title%"   # 称号显示文本（启用时自动同步）：工会名 + 头衔/职位，如「星辰 会长」
      recheck-seconds: 60            # 在线玩家称号对账间隔（秒），0 = 关闭
      force: true                    # true 始终占展示槽；false 仅在玩家没有展示称号时佩戴
```

`hooks.liupass` 只控制任务进度；工会战通行证经验由 `war-modes.yml` 配置，完整用法见 [tasks.md](tasks.md)。
PlayerTitle 工会名称号的创建与启用步骤见 [hooks.md](hooks.md)。

- `webhook`：Discord / 通用 JSON webhook，配置在每服 `server.yml`，见 [webhook.md](webhook.md)。
- `qqbot`：QQ 官方机器人 WebSocket + 指令 + 主动推送，配置在每服 `server.yml`，见 [qqbot.md](qqbot.md)。

- `messages.yml`：按语言段组织（内置 `zh_CN`），占位符用 `{name}`，同时支持 MiniMessage 与 `&` legacy 颜色代码（含 `&#RRGGBB`）。占位符值默认按纯文本插入以防注入。升级后新增的消息键会自动回退到内置默认，不会显示为键名。

## 热重载

- 自动：文件 mtime 变化后自动重载。
- 手动：`/guildadmin reload`。
- QQ 机器人连接参数（app-id/secret/intents/push）修改后建议重启服务器，`/guildadmin reload` 不会重建 WebSocket。
- 跨服参数（`server-id`、`cross-server.*`、`transfer.enabled`）在启动时固化到 Redis/代理连接，
  热重载会继续使用旧连接并记录警告；修改后必须重启服务器。


## 工会玩法（`guild.yml`）

头衔、商店、签到、活跃度、驻地、改名与清理都在这里。工会空间（仓库）已独立到 `warehouse.yml`，`guild.yml` 中不再包含 `warehouse` 节点。

```yaml
guild:
  # 玩家在线活跃 → 工会资金
  activity:
    enabled: true
    interval-seconds: 300
    points-per-player: 2
    daily-cap: 1000
    afk-seconds: 180
    min-online: 1

  # 会长/官员向本会全员群发工会邮件（官员需 officer.send-mail: true）
  mail:
    enabled: true
    cooldown-seconds: 60
    max-title-length: 32
    max-body-length: 256
    ttl-days: 30

  titles:
    enabled: true
    auto-rank:
      enabled: true                  # 未装备固定头衔时自动显示职位（成员/副会长/会长）
      texts:
        member: "<white>成员"
        officer: "<aqua>副会长"
        leader: "<gold>会长"
    presets:
      member:
        display: "<white>工会成员"
        min-rank: MEMBER
      leader:
        display: "<gold>工会会长"
        min-rank: LEADER

  warehouse:
    enabled: true
    require-rent: true   # 必须先购买使用时间才能打开
    base-slots: 27
    slots-per-level: 9
    max-slots: 54
    manage-rank: OFFICER
    rent:
      price-per-day: 200 # 每 24 小时消耗的工会资金（点数）
      options: [1, 7, 30]
      max-days: 90
    upgrade:
      max-level: 3
      base-cost: 1000
      cost-growth: 2.0

  shop:
    enabled: true
    max-listings: 10
    max-stack-per-listing: 2304
    max-per-purchase: 2304
    max-supply: 2304
    tax-percent: 5.0
    manage-rank: OFFICER
```

- [titles.md](titles.md) —— 工会头衔
- [activity.md](activity.md) —— 玩家在线活跃发工会资金（活跃判定 + 每日上限）
- [warehouse.md](warehouse.md) —— 工会仓库（跨服独占锁；用工会资金购买时长 / 升级容量）
- [shop.md](shop.md) —— 工会商店（按工会隔离；个人工会资金购买，税后货款入工会点数）
- [mail.md](mail.md) —— 工会系统邮件（离线通知 + 会长/官员群发；LiuChat MailApi 优先）

### 签到流水核对

涉及金币的签到会在数据库创建带前缀的 `checkin_payments` 表和玩家日期索引。同一玩家当天有未决流水时，再申请金币签到会提示原流水号并停止，跨服、换会或重启后仍生效。先逐笔核对再处理，勿盲目修改状态或补发。所有节点都升级后才有完整保护。工会点数与个人建设资金在同一事务内结算。Vault 仍由主线程调用，金币奖励只有确认入账后才会显示。若出现“交易未确认”，请用流水号 `op_id` 查表，并按玩家、时间、金额对照经济日志。

- `PREPARED` 可能尚未扣费，也可能在扣费后中断。检查 cost 对应流水及个人签到日。
- `REWARD_REVIEW` 表示个人签到成功，需核对 reward 对应入账。 `REFUND_REVIEW` 表示签到未完成，需核对 cost 对应退款。
- `DONE`、`DECLINED` 和 `REFUNDED` 分别表示已完成、拒绝、已退款。外部入账和回写之间可能停服，因此系统不会自动重发结果不明确的交易。各服升级时请先备份数据库并确保有建表权限。

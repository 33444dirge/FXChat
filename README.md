# FXChat

FXChat is a small, standalone chat plugin split into a Paper/Folia backend and a Velocity bridge. It does not depend on TrChat or TabooLib.

## Features

- Paper 1.21.x and Folia support through one scheduler facade.
- Cross-server chat through the modern `fxchat:main` plugin-message channel.
- MiniMessage formats and permission-gated MiniMessage player input.
- Optional PlaceholderAPI expansion in both formats and player messages.
- Legacy and MiniMessage color parsing for player input requires an explicit `fxchat.color=true` grant, including `&x&F&F&0&0&0&0` and `&#RRGGBB`.
- TrChat-compatible standard chat functions: player mentions, `@all`, item sharing, inventory sharing, and ender-chest sharing.
- TrChat-compatible custom functions for URL, QQ, and Bilibili `BV` sharing.
- Private-message spy mode with cross-server delivery through Velocity.
- Configurable channels, aliases, ranges, cross-server forwarding, cooldowns, and literal word filters.
- Bukkit event API: `com.dirges.fxchat.bukkit.api.event.FXChatSendEvent`.
- Optional Lands chat compatibility: switching to an FXChat channel clears Lands land/nation chat mode.
- Optional CustomNameplates compatibility: public FXChat channels can show bubbles, while private messages never create bubbles.
- Split configuration files: `proxy.yml`, `database.yml`, `private.yml`, `channels/*.yml`, `filters.yml`, `functions.yml`, `custom-functions.yml`, and `scripts/*.js`; chat settings are in `config.yml`.
- Language files: `lang/zh_CN.yml` and `lang/en_US.yml`.

## Build

```text
gradlew.bat build
```

Artifacts:

- `bukkit/build/libs/FXChat-Bukkit-1.0.0-SNAPSHOT.jar`
- `velocity/build/libs/FXChat-Velocity-1.0.0-SNAPSHOT.jar`

The common protocol also has a standard-library self-check:

```text
gradlew.bat :common:protocolCheck
```

## Install

1. Put the Bukkit jar on every Paper/Folia backend.
2. Put the Velocity jar in the proxy `plugins` directory.
3. Keep `fxchat:main` enabled on the proxy and backends.
4. Set a different `server-name` in every backend `proxy.yml`. The value must exactly match the corresponding Velocity server name.
5. Install PlaceholderAPI only when its placeholders are needed. FXChat remains functional without it.
6. Install Lands only when its land/nation chat is used. FXChat clears the Lands chat mode when a player switches to an FXChat or private channel.
7. Install CustomNameplates only when its nameplates/bubbles are used. FXChat takes over its chat provider so private messages are excluded from bubbles.

Keep the same `channels/*.yml` files on every backend so a remote channel is accepted and rendered consistently. The default channel files are `channels/公开.yml`, `channels/附近.yml` (80 blocks), and `channels/私聊.yml`; each file's `id` field is the channel id. Every value in `aliases` is registered as a channel command, so `aliases: [g]` enables `/g message` and `aliases: [f]` enables `/f message`. Private command names and aliases are configured under the separate top-level `private.yml -> commands` file and are registered at startup. These configurable commands are intentionally absent from `plugin.yml`. Set `language` in `config.yml` to `zh_CN` or `en_US`.

A channel may add an optional `dynamic-formats` list to vary its format by world and permission. Each rule is evaluated top-to-bottom and the first matching rule wins. A rule's `world` and `permission` conditions must all hold for it to match (`world` and `permission` each accept a single value or a list; an omitted condition is unrestricted, and a list of permissions requires every entry). When a rule matches, its `format` replaces the channel `format` entirely, or — if only `prefix`/`suffix` are given — they wrap the channel `format`. The prefix/suffix/format strings support the same MiniMessage, PlaceholderAPI, and `{player}`/`{message}` placeholders as `format`. The world is the sender's current world at send time, so cross-server messages carry the already-rendered prefix. For example, adding `dynamic-formats: [{world: xingyu, prefix: "<gold>[xingyu]</gold> "}]` to `channels/公开.yml` prepends `[xingyu]` for players chatting in the `xingyu` world.

Server-defined chat formats can wrap a segment with `<if-not-empty:%placeholder%>…</if-not-empty>`. With comma-separated placeholders, every value must resolve to visible text. Put punctuation and spacing inside the block. For PlayerTitle, test both `%playertitle_use_id%` and `%playertitle_raw_text_use%` to account for the default text returned when no title is equipped.

Private messages use `channels/<private-channel>.yml -> sender-format` for the sender, `receiver-format` for the target, and `spy-format` for listeners, including cross-server messages. In those formats, `<player>` / `<sender>` is the sender and `<target>` is the recipient. The old `format` key remains the fallback for existing configurations.

Commands:

- `/fxchat help`
- `/fxchat channel [name] [player]` (`私聊` requires a player)
- `/fxchat reload`
- `/fxchat version`
- `/fxchat spy [on|off]` (requires `fxchat.spy`)
- `/mute <player> <reason> <duration>` (requires `fxchat.mute`; duration examples: `30s`, `10m`, `2h`, `1d`, `永久`)
- `/g [message]` for the public channel, `/f [message]` for the nearby channel
- `/msg <player> [message]`, `/tell`, `/w`; omit `[message]` to enter a private chat channel
- `/reply <message>`, `/r`
- `/view-item <token>`
- `/view-inventory <token>`
- `/view-enderchest <token>`
- `/view-container <token>`

Use `/fxchat channel 公开` or `/g message` for the public channel. Use `/fxchat channel 附近` or `/f message` for the 80-block nearby channel. MiniMessage is always enabled for player chat. Use `/fxchat reload` after changing configuration.

启动及 `/fxchat reload` 时会将插件内置 YAML 配置中缺失的键自动补全并保存，保留已有值、自定义键、列表和注释。已删除的默认频道或语言文件不会重新生成；自建频道、语言文件和脚本不套用默认模板。YAML 语法错误时停止更新该文件，避免覆盖原内容。

`config.yml` 中的 `debug` 默认为 `false`。设为 `true` 并执行 `/fxchat reload` 后启用聊天诊断日志：每条聊天都会记录接收时间、调度等待与处理耗时，公共聊天还会记录本服投递耗时和接收人数，不记录聊天内容。启动及重载时会输出此开关的实际状态。`local-send` 表示插件已调用发送接口，不代表客户端已显示消息。

### 违禁词仅本人可见

Bukkit 1.2.0 在 `plugins/FXChat/filters.yml` 增加了 `chat-action`。升级时自动补入 `replace`，保持原有打码方式。要让命中的聊天仅本人可见，请在每个发言子服设置以下字段，保留已有词库及其他配置，再执行 `/fxchat reload`。

```yaml
enabled: true
chat-action: self-only
targets:
  chat: true
```

命中时只在发送者的正常频道或私聊模板内显示一条原文。正文中的占位符、颜色标签、点名和物品展示均按字面显示。FXChat 跳过脚本、气泡、监听、接收方投递和跨服转发，保留双方原先的 `/r` 联系人、发言冷却与防重复记录。命中不产生禁言。全服禁言、传统禁言和数据库待确认限制仍然优先，管理员影子禁言继续独立生效。告示牌、铁砧和物品展示名称沿用原有替换接口。

发送服用 `[WordFilter]` 记录打码正文。原文命中时跳过 `FXChatSendEvent`，普通聊天事件在 HIGHEST 取消。第三方插件修改普通发送事件的正文后会再次检查，之前的监听器仍可能已经读取事件。更早处理聊天、忽略取消、独立拦截命令的插件和服务端命令日志可能保留原文。

过滤由发言子服执行。共享数据库不会同步规则。各服要统一聊天开关、普通词、本地文件、正则、云端词库和忽略项，并检查自定义功能的保护范围。云端词异步加载，启动后先尝试读取已有缓存，再更新网络词库。仅存在于云端的词在加载成功前可能暂时无法匹配，重要规则请放在本地。关闭总开关或聊天目标会直接放行原文。无效的 `chat-action` 会告警并使用 `replace`。

### 个人影子禁言

从 Bukkit 1.1.0 起，`config.yml` 的 `mute.shadow-mute` 默认开启，适用于已有和新增的个人禁言。管理员照常使用 `/mute 玩家 原因 时长`。设为 `false` 并执行 `/fxchat reload` 可恢复原来的个人禁言提示。`/muteall` 始终优先并保留原提示。请保持各子服的开关一致。

玩家仍能收到其他人的消息。其通过 FXChat 发送的频道消息和私聊经正常过滤后只显示给本人，保留发送音效。FXChat 不向其他玩家、私聊监听者、气泡插件或代理转发，也不发送点名提醒、不触发 `FXChatSendEvent`。发送脚本中的玩家和控制台命令会跳过。FXChat 在 HIGHEST 优先级取消影子发言的 `AsyncChatEvent`。更早读取聊天、忽略取消状态或独立处理命令的第三方插件需要单独检查。

无论 `debug` 是否开启，发送子服都会用 `[ShadowMute]` 记录发送者、频道或私聊对象和过滤后的正文。请限制日志访问权限。

### 跨服个人禁言

Bukkit 1.1.1 要求参与个人禁言同步的 MySQL 子服共用同一张 `fxchat_mutes` 表。玩家进入子服、插件重新加载或执行 `/fxchat reload` 时，子服会异步核对在线玩家的禁言记录。收到 Velocity 禁言通知时，子服会重新查询对应的在线玩家，避免旧通知覆盖数据库里较新的记录。即使禁言时目标子服无人在线，玩家切服后仍会按数据库记录处理。各服独立存储时无法保证这一点。

进服、重载或收到禁言通知后，FXChat 会在核对完成前暂停该玩家的公屏、频道发言和私聊，提示稍后重试。数据库连接失败会自动重试，先前未发送的消息不会补发。

从 Bukkit 1.1.2 起，有玩家在线的 MySQL 子服每 20 tick（正常约 1 秒）在后台核对所有在线玩家的个人禁言，每批最多 128 人。即使发起禁言的子服无人在线，其他子服也能读到新增的禁言。手动删除记录后，在线玩家也能自动恢复聊天。后台核对期间继续使用上次确认的状态，不会每秒暂停所有人的聊天。若跨服通知未送达，新状态将在下一次成功核对后生效，期间发出的消息无法撤回。服务器卡顿或数据库异常会延长这段时间。

升级时请停服替换各子服的 Bukkit JAR，再启动子服。Velocity 1.0.5-SNAPSHOT 和原有共享 MySQL 配置可继续使用。PlugManX 完全卸载 FXChat 期间，原版聊天不受 FXChat 管理。

### 其他聊天设置

MiniMessage tags use the Adventure version provided by the server. Sprite and head tags require Minecraft 1.21.9+ with Adventure 4.25.0+. The notation `<sprite[:atlas]:sprite>` describes an optional atlas; use `<sprite:block/stone>` or `<sprite:'minecraft:blocks':'minecraft:block/stone'>` in messages. Quote namespaced IDs so their colons are not treated as argument separators. Player sprite input uses the `fxchat.color.chat.minimessages.sprite` permission (or the MiniMessage parent permission).

阴影使用 MiniMessage 标准标签，例如 `<shadow:#00000080>文字</shadow>`；`<!shadow>文字</!shadow>` 可关闭阴影。玩家输入沿用 `fxchat.color.chat.minimessages.shadow-color` 权限（或对应 MiniMessage 父权限）。`<shadow>` 需要颜色参数。

按键标签使用 `<key:key.jump>`（权限后缀 `minimessages.keybind`），Shift 点击插入文本使用 `<insert:'文本'>显示内容</insert>`（权限后缀 `minimessages.insertion`）。单项权限可独立授权，无需额外授予 MiniMessage 父权限；聊天、告示牌和铁砧使用各自的权限前缀。

Mute data is stored in `database.yml`. The default is file-based H2 at `data/fxchat`; set `type: mysql` and fill in the `mysql` section when all servers should share one database. Mute durations accept seconds (`60` or `60s`), minutes, hours, days, weeks, or `永久`.

With the default function settings, send `[container]` while aiming at a container within six blocks to create a read-only container showcase. `[chest]` and `[barrel]` are aliases; the keys and range are configurable under `functions.yml -> container-show`.

With the default function settings, mention a local player with `@Name`. `@all` requires `fxchat.function.mentionall`. The `[item]`, `[inv]`, and `[ender]` tokens create short-lived, read-only showcase snapshots; their tokens are forwarded with cross-server chat packets.

FXChat reads SuperVanish status when the plugin is installed. Hidden players are omitted from chat completions, and a typed personal mention of a hidden player stays plain text without a personal alert or cooldown. Global mention alerts still follow the `mention-all` settings.

For cross-server personal mentions, install the matching Bukkit and Velocity builds so the current backend can confirm each target's status. Until confirmation arrives, a remote name stays plain text. Velocity sends the extended directory only to backends that report mention status. Other peers using protocol version 5 can still exchange ordinary chat and private messages.

`custom-functions.yml` keeps TrChat's `Custom:` layout. Each rule supports `enabled`, `priority`, `pattern`, optional `text-filter`, and `display.text`. Put all MiniMessage formatting, hover, click, and copy tags directly in the single `display.text` value. Display text accepts PlaceholderAPI variables, `{0}`, MiniMessage, legacy `&` codes, `&x` hex codes, and `&#RRGGBB`. Run `/fxchat reload` after editing this file.

Chat scripts are JavaScript files in `scripts/`. Each file can define `onChat(event)`, `onPrivateSent(event)`, `onPrivateReceived(event)`, or `onChannelSwitch(event)`. Private events add `target` / `sender` and `direction`; channel switches add `fromChannel` and `toChannel`. The event exposes `player`, `message`, `channel`, `server`, `uuid`, and `world`, plus `contains(text)`, `matches(regex)`, `hasPermission(permission)`, `send(text)`, `actionbar(text)`, `sound(name, volume, pitch, category)`, `title(title, subtitle, fadeIn, stay, fadeOut)`, `language(key)`, `command(command, "player")`, and `consoleCommand(command)`. Files ending in `.disabled.js` are ignored. `scripts/message-pickup.js` plays `ENTITY_ITEM_PICKUP` after each local chat message, `scripts/private-message.js` plays separate private send/receive sounds, and `scripts/channel-switch.js` plays separate exit/enter sounds. Run `/fxchat reload` after editing scripts.

## Threading boundary

Network decoding and configuration parsing only carry immutable snapshots. Live Bukkit objects are accessed from their entity or region scheduler callback. Shared session, cooldown, and deduplication maps are concurrent and cleared on shutdown. The proxy never receives or stores Bukkit objects.


### Bukkit 自定义频道 API

其他插件可通过 Bukkit ServicesManager 获取 `com.dirges.fxchat.bukkit.api.FXChatApi`，并在 plugin.yml 声明 `depend: [FXChat]`。API 包在 Bukkit JAR 内，依赖方只需 compileOnly，不能把这些类打包进自己的 JAR。

```java
FXChatApi api = Bukkit.getServicesManager().load(FXChatApi.class);
FXChatApi.Registration registration = api.registerChannel(this,
    new CustomChannel("island", List.of("ic", "islandchat"), "starry.player",
        "<aqua>[岛屿]</aqua> {player} » {message}", playerId -> findIslandId(playerId)));
api.enterChannel(player, "island"); // 重复调用仍停留在该频道
api.leaveChannel(player);           // 回到当前配置的默认频道
registration.close();
```

`groupResolver` 返回稳定的分组 ID（例如岛屿 UUID），无权参与时返回 null。仅同组玩家能收到消息；发送者和接收者身份会在实际投递时复核。回调必须线程安全，不得访问其他玩家的实体/世界状态。注册、注销在全局线程执行；玩家操作在该玩家实体线程执行。

只把 `commands` 注册为命令，频道 ID 不会抢占同名插件命令。命令名称不带 `/` 或参数，已有命令冲突会拒绝注册。频道与已有频道 ID/别名也不能重名。注册会保留到显式关闭或所属插件禁用，并跨 FXChat 配置重载保留；配置文件若与注册频道冲突，重载会失败并保留旧频道配置。

此 API 的频道仅限当前服务器，沿用 FXChat 禁言、过滤、冷却、防重复、发送事件、格式化与屏蔽规则，不跨服发送，也不产生 CustomNameplates 公共气泡。`/ic` 进入频道，再次输入 `/ic` 返回默认公共频道；`/ic 内容` 仅向该频道发送一次，不切换当前频道。

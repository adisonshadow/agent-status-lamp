# 三色流光灯 (VibeLight lamp)

本插件是 VibeLight 系统的 **PC 端**：在 DSH 里运行一个 TCP 服务器（默认 `0.0.0.0:8791`），
手机 App 作为客户端连接上来，把手机屏幕变成随 Harness 状态变化的三色流光灯。

协议见 `docs/PROTOCOL.md`（换行分隔 JSON，一条一行的 UTF-8 JSON 对象）。

## 状态与颜色

| 状态 | 含义 | 手机显示 |
| --- | --- | --- |
| `idle` | 没有在跑的任务 | 绿色流动光 |
| `working` | Agent 正在执行一轮 | 蓝色流动光 |
| `attention` | 需要用户确认或选择 | 红色流动光（脉动） |

`auto` 打开（默认）时，插件监听 Harness 的 `agent/status` 事件：有 Agent 进入 `running`
就推送 `working`；从 `running` 回到 `idle` 时推送 `idle` 并额外推送一条
`notify/task_done`，手机据此振动并闪屏。多个 Agent 并发时按运行中的数量计数，
只要还有 Agent 在跑就保持 `working`。初次加载时的 `idle` 不会触发通知。

## 配对

两种方式，服务器都支持，插件也会自动尝试 USB：

1. **局域网 + 二维码**。手机与电脑在同一局域网时，在 DSH 的
   **设置 → 三色流光灯** 页面显示二维码，二维码内容是
   `vibelight://pair?v=1&host=<ipv4>&port=8791&token=<token>&name=<hostname>`。
   手机 App 用「设置 → 添加 PC → 扫码」扫描后保存地址与令牌，随后带令牌发送 `hello`。
   16 位令牌首次运行时生成并持久化，之后不再变化。
2. **USB + adb reverse**。插件启动时会找 `adb`（依次尝试配置项 `adbPath`、
   `ANDROID_HOME` / `ANDROID_SDK_ROOT` 下的 platform-tools、常见安装路径），
   确认 `adb devices` 里恰好有一台设备后执行 `adb reverse tcp:8791 tcp:8791`。
   这样手机连它的 `127.0.0.1:8791` 就会经 USB 隧道到电脑；服务器看到对端是
   loopback，因此 **loopback 对端免令牌**，插上数据线即可，无需扫码。
   adb 不存在或没有设备时只记录日志，不影响局域网路径。

`lamp_status` 的返回里带 `pairing.url`（配对 URI）和 `adb` 状态，
传 `console: true` 时还会附上二维码的 SVG 文本，便于在对话里直接查看。

## 给 Agent 的工具

| 工具 | 作用 |
| --- | --- |
| `lamp_state` | 设置灯的状态（`idle` / `working` / `attention`）和灯下短文案，返回是否送到手机 |
| `lamp_ask` | 通过手机向用户提问（红灯 + 选项），等待 `answer`；最长 120 秒，返回 `answered/option/dismissed/reason` |
| `lamp_notify` | 让手机振动 + 闪屏（`kind: task_done`） |
| `lamp_status` | 返回连接状态、传输方式（`usb`/`lan`）、灯状态、手机信息、配对 URI 与 USB 状态 |

`lamp_ask` 的 `reason` 为 `timeout`、`offline`（没有手机连接）或 `aborted`
（调用被取消）。问完之后灯会回到 `working`（还有 Agent 在跑）或 `idle`。

## 设置页

在 **设置 → 三色流光灯** 里可以看到：连接状态（未连接 / USB 已连接 / 局域网已连接）
与手机名称、当前灯效、配对二维码、局域网地址（可选中复制）、以及一行操作提示。
页面每 6 秒刷新一次。数据来自插件在 `127.0.0.1:8792` 上提供的只读面板接口
`GET /v1/panel`（仅监听 loopback，因此令牌不会被局域网读到）。

## 配置项

行配置（`cordis.patch.yml`）支持：

| 字段 | 默认值 | 说明 |
| --- | --- | --- |
| `port` | `8791` | 手机连接的 TCP 端口 |
| `panelPort` | `8792` | 设置页读取数据用的 loopback HTTP 端口；改动后设置页也会跟着改 |
| `auto` | `true` | 是否跟随 `agent/status` 自动变色 |
| `adbPath` | `""` | 显式指定 adb 路径 |
| `lanHost` | `""` | 强制配对 URI 里的局域网地址（默认自动挑选非虚拟网卡的 IPv4） |
| `token` | `""` | 配对令牌；留空则首次运行生成并持久化 |
| `askTimeoutMs` | `120000` | `lamp_ask` 等待时长 |
| `pingIntervalMs` | `5000` | `ping` 周期 |
| `idleTimeoutMs` | `20000` | 多久收不到数据就断开对端 |

## 局限性

- 手机必须与电脑在同一局域网，或用 USB 连上并允许 adb；否则连不上。
- 令牌与灯状态保存在 DSH 的 HOME 目录下的 `vibelight-lamp/state.json`
  （优先 `$DSH_PROFILE_DIR`，其次 `$DSH_HOME`，都没有时 `~/.dsh`；
  没有确认可用的 storage 服务，因此用文件持久化）。
- 设置页依赖本机 `127.0.0.1:8792`：如果通过 HTTPS 或另一台机器的网页访问 DSH，
  浏览器会拦截这个请求，面板只显示「未读取到插件状态」，但灯本身照常工作。
- 手机端需要保持亮屏（App 自己的设置），插件不控制屏幕。
- 同一时间只接受一个手机连接：USB 连接优先于局域网连接，避免手机在两条路径间反复切换。

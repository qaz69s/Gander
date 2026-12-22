# Gander：honk 引擎的 root TUN 模块 + App（Magisk / KernelSU / APatch）

把 honk 引擎（[Glassyiris/honk](https://github.com/Glassyiris/honk) 的 embed 引擎）用 root 直接跑在内核 TUN 上，不走 Android VpnService；控制 App 是 **Gander**。

- 不需要 6.12 内核（不用 eBPF），只要有 /dev/tun，arm64 + Android 12+
- 不占 VPN 槽位、没有钥匙图标，可以和别的 VPN 共存
- 支持分应用（黑/白名单，含应用分身）、热点共享流量、IPv6
- 配置就是 honk/dae 语法，和 doona App 通用

> ⚠️ Gander 只在 CI 里编译通过，还没有在真机上跑过。honk 本身也是 early alpha。

## 目录
| 路径 | 作用 |
|---|---|
| `daemon/` | Rust 守护进程 gander-tund：开 TUN、跑引擎、SO_MARK 防回环、/proc/net 查应用 UID、在 127.0.0.1:9090 提供 honk 原生 API |
| `module/` | 模块本体：安装脚本、开机启动、「操作」按钮开关、路由脚本 |
| `module/scripts/gander.sh` | start / stop / restart / status [--json] / log，负责 ip rule、路由表、守护进程崩溃自动重启 |
| `module/config/` | 默认 config.dae（国内直连模板）和 settings.conf |
| `app-android/` | **Gander** 控制 App（Jetpack Compose，包名 `dev.gander.app`），APK 里自带模块 |
| `.github/workflows/build.yml` | 先编译模块 zip，再编译内置这个 zip 的 Gander；推到 main 时发布 `gander-b<构建号>` |

## 下载 / 编译
- 每次推送到 `main`，Actions 会发布一个 `gander-b<构建号>` Release（不标记为 latest），附件：
  - `Gander.apk`：App，**APK 里内置同一次编译出的模块**（`assets/module.zip`），装 App 就够了
  - `gander-module.zip`：单独的模块 zip，想在 Magisk / KernelSU 里手动刷时用
- 其他分支和 PR 只编译，产物在该次运行的 Artifacts（`Gander`、`gander-module-arm64`）里。
- Gander 里「设置 → 通用设置 → App 版本 / Gander 模块」读这些 Release 检查更新，一键下载安装（App 用 `pm install`，模块用 root 管理器安装，重启生效）。

本地编译守护进程需要：Rust 1.100.0 + aarch64-linux-android target、NDK 30、cargo-ndk 4.1.2、cmake、libclang：
```
cd daemon
cargo ndk -t arm64-v8a --platform 31 build --release --bin gander-tund
```

### 签名
没有配置签名时 CI 用 runner 的临时 debug key 签名，**每次构建的签名都不一样**，App 内更新（覆盖安装）会失败。要能一直覆盖更新，在仓库 Secrets 里放：
`GANDER_KEYSTORE_B64`（`base64 -w0 your.jks`）、`GANDER_KEYSTORE_PASSWORD`、`GANDER_KEY_ALIAS`、`GANDER_KEY_PASSWORD`。

## 怎么用
1. 装 Gander，授予 Root；没装模块时启动就会提示「安装 Gander 模块」（自动识别 KernelSU → APatch → Magisk），装完**重启手机**
2. 设置 → 订阅管理 → ＋，填一个能下载**完整 dae 配置**的链接（不是节点订阅）；第一个订阅会直接下载、覆写、校验并使用
3. 概览页点中间的开关启动；或在模块列表点「操作」、或快捷设置里加 Gander 磁贴
4. 节点订阅（配置里的 `subscription { }`）在 设置 → 订阅管理 下面的「节点订阅」里更新 / 测速 / 改链接，或在「编辑配置」里直接改

路径与 id：模块 `gander`（`/data/adb/modules/gander`）、数据目录 `/data/adb/gander`、控制脚本 `scripts/gander.sh` / `scripts/smart.sh`、守护进程 `bin/gander-tund`、App 包名 `dev.gander.app`。

从旧版（模块 `honk_tun`、数据 `/data/adb/honk`、App `dev.honktun.gander` / Honk Box）升级：装新模块时 customize.sh 会停掉旧模块、把 `/data/adb/honk` 整个搬到 `/data/adb/gander`（`/data/adb/gander` 已存在时不搬）、把旧模块标记为卸载，重启后生效。新 App 包名不同，旧 App 请手动卸载。

## Gander 功能
| 页面 | 内容 | 后端 |
|---|---|---|
| 概览 | 大开关 + 运行环、运行时长、当前出口（策略组路径、延迟、地区旗）、出口 IP 质量（住宅/机房、原生/广播）、下行 / 上行 / 本次流量、连接数、内存、规则 / 全局 / 直连 | `gander.sh start/stop/status --json`、`/api/v1/runtime`、`/api/v1/runtime/memory`、`/api/v1/x-honk/runtime/mode` |
| 节点 | 策略组卡片 + 浮层（GroupPopover）、切换节点、测速（批量 / 静默自动）、排序、隐藏超时、全局模式目标 | `/api/v1/nodes`、`/api/v1/groups`、`PUT …/selection`、`POST /api/v1/probes` |
| 连接 | 活动连接、应用图标和名称（owner uid）、实时速率、断开单条 / 全部 | `/api/v1/connections?detail=full`、`DELETE …` |
| 订阅管理 | 多个完整配置链接（一个在用）、流量 / 到期（`subscription-userinfo`）、自动更新（WorkManager）；节点订阅卡片：更新 / 测速 / 改链接 | App 内（ConfigSubStore）+ `/api/v1/providers`、`…/refresh` |
| 编辑配置 | 等宽编辑你的 dae 配置、校验（行号对回你的文件）、保存并应用（热导入，不行就重启重新导入）、仅保存、备份 / 回滚、插入节点订阅 | `/api/v1/config/validate`、`/api/v1/x-honk/config/import`、gander-tund `--reseed` |
| 代理模式 | TUN、回退 DNS、MTU、API SECRET、IPv6、热点共享、分应用（黑/白名单）、fwmark、路由表、规则优先级、覆写内容、连通性自检 | `settings.conf` + 重启 |
| Wi‑Fi 智能启停 | 按 SSID 名单（支持 前缀* / *后缀）启停代理；移动数据 / 无网络时的动作、切换防抖 | `smart.sh`、`ssid.list` |
| 日志与诊断 | 运行日志（run/gander.log）、引擎日志（`/api/v1/logs` SSE）、诊断报告（版本、状态、ip rule/route、节点路径，已脱敏）、导出到 /sdcard/Download | |
| 通用设置 | 主题 / 强调色 / 动画、开机自启、启动延迟、重启、更新 GeoData、App / 模块在线更新 | `/api/v1/geodata/update`、GitHub Releases |

配置的「覆写」：你的文件原样保存在 `/data/adb/gander/config.source.dae`，App 生成能在手机上跑的 `config.dae`（关 nfqueue、固定 data_dir、去掉路由器专用项、注释掉 pname()/mac() 规则等），校验错误的行号对回你的文件。

## 路由原理
- 守护进程给自己的出站 socket 打 `fwmark 0x40020000`（低 16 位留给 netd），带这个标记的包直连
- 其余流量：`ip rule pref 8910 lookup 2024` → `default dev gander0`
- 局域网/保留地址、黑名单应用用 `goto 8920`（nop）跳过，交回 Android 原本的路由
- 规则优先级 8900–8920，排在 netd（10000+）前面

## 引擎版本
`daemon/Cargo.toml` 固定 honk 的一个 commit（目前是 main 的 `319adcd`）。从更早的 side-branch 构建升级时，gander-tund 会把 v5 的状态库降回 main 能读的 v4（备份在 `data/state.v5-bak`，配置修订记录清空后重新导入 config.dae，节点选择、订阅缓存、DNS 缓存保留）。

## 已知待办
- 真机验证
- 切换 Wi-Fi/移动数据时还没调用 `network_changed` 刷新兜底 DNS
- 私人 DNS（DoT）建议关掉，交给 honk 的 DNS 规则

## 许可证
基于 doona-android（AGPL-3.0）和 honk（GPL-3.0），本模块按 AGPL-3.0 发布；分发 zip 时请附上源码。

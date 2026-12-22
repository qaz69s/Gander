# Gander

用 root 把 [honk](https://github.com/Glassyiris/honk) 引擎直接跑在内核 TUN 上的透明代理，附带控制 App。支持 Magisk / KernelSU / APatch。

- 不走 VpnService：不占 VPN 槽位、没有钥匙图标
- 不需要 eBPF，arm64 + Android 12+，有 `/dev/tun` 即可
- 分应用代理（黑/白名单，含分身）、热点共享、IPv6、Wi‑Fi 智能启停
- 配置为 dae 语法

> ⚠️ 早期版本，尚未充分真机测试。

## 安装
1. 从 [Releases](../../releases) 下载 `Gander.apk` 安装（内置模块），授予 Root
2. 按提示安装模块，重启
3. 设置 → 订阅管理 → 添加完整 dae 配置链接
4. 概览页打开开关（也可用快捷设置磁贴或模块「操作」按钮）

单独的模块包 `gander-module.zip` 也在 Release 里，可手动刷入。App 每 6 小时后台检查新版并通知，在设置里一键更新。

## 目录
| 路径 | 内容 |
|---|---|
| `daemon/` | 守护进程 `gander-tund`（Rust） |
| `module/` | 模块：安装、开机启动、路由脚本 `gander.sh`、默认配置 |
| `app-android/` | 控制 App（Compose，`dev.gander.app`） |

运行时路径：模块 `/data/adb/modules/gander`，数据 `/data/adb/gander`。

## 构建
推送到 `main` 时 Actions 自动编译并发布 `gander-b<构建号>`，其他分支只产出 Artifacts。

`honk-bump` 每天 04:00（北京时间）检查 honk main：有新提交就同步 rev、`[patch]`、profile、rusqlite 和工具链（`.github/scripts/bump-honk.py`），编译通过才提交到 `main` 并发布。

固定签名需在仓库 Secrets 配置 `GANDER_KEYSTORE_B64`、`GANDER_KEYSTORE_PASSWORD`、`GANDER_KEY_ALIAS`、`GANDER_KEY_PASSWORD`，否则每次签名不同，无法覆盖更新。

## 路由
- 引擎自身出站带 `fwmark 0x40020000`，直连
- 其余流量经 `ip rule`（pref 8900–8920）进路由表 2024 → `gander0`
- 保留地址、黑名单应用跳过 TUN；局域网由「局域网直连」开关决定

## 许可证
AGPL-3.0（基于 doona-android 与 honk）。

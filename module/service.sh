#!/system/bin/sh
MODDIR=${0%/*}
# 等开机完成、网络起来
until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
[ -f "$MODDIR/disable" ] && exit 0
rm -f /data/adb/gander/run/smart.paused /data/adb/gander/run/smart.pid
# 启动延迟（settings.conf 的 BOOT_DELAY，秒；Gander 通用设置里可改）
BOOT_DELAY=$(sed -n 's/^BOOT_DELAY=["'"'"']*\([0-9]*\).*/\1/p' /data/adb/gander/settings.conf 2>/dev/null | tail -n 1)
sleep "${BOOT_DELAY:-5}"
# Gander 的「开机自启」关掉时会创建这个文件
[ -f /data/adb/gander/no_autostart ] || "$MODDIR/scripts/gander.sh" start
# Wi-Fi 自动启停（SMART=1 时）：独立于开机自启，按当前网络接管启停
sh "$MODDIR/scripts/smart.sh" ensure

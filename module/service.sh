#!/system/bin/sh
MODDIR=${0%/*}
# 等开机完成、网络起来
until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
[ -f "$MODDIR/disable" ] && exit 0
# Gander / Honk Box 的「开机自启」关掉时会创建这个文件
[ -f /data/adb/honk/no_autostart ] && exit 0
# 启动延迟（settings.conf 的 BOOT_DELAY，秒；Gander 通用设置里可改）
BOOT_DELAY=$(sed -n 's/^BOOT_DELAY=["'"'"']*\([0-9]*\).*/\1/p' /data/adb/honk/settings.conf 2>/dev/null | tail -n 1)
sleep "${BOOT_DELAY:-5}"
"$MODDIR/scripts/honk.sh" start

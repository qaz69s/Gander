#!/system/bin/sh
SKIPUNZIP=0
HONK_DIR=/data/adb/honk

[ "$ARCH" = "arm64" ] || abort "! 只支持 arm64 设备 (当前: $ARCH)"
[ "$API" -ge 31 ] || ui_print "! 建议 Android 12+，当前 API $API"
[ -e /dev/net/tun ] || [ -e /dev/tun ] || abort "! 内核没有 TUN 设备"

ui_print "- 数据目录: $HONK_DIR"
mkdir -p "$HONK_DIR/data" "$HONK_DIR/run"
# 升级时保留用户配置
[ -f "$HONK_DIR/config.dae" ]    || cp "$MODPATH/config/config.dae"    "$HONK_DIR/config.dae"
for g in geoip.dat geosite.dat; do
  [ -f "$HONK_DIR/data/$g" ] || cp "$MODPATH/geo/$g" "$HONK_DIR/data/$g" 2>/dev/null
done
[ -f "$HONK_DIR/settings.conf" ] || cp "$MODPATH/config/settings.conf" "$HONK_DIR/settings.conf"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/bin/honk-tund" 0 0 0755
set_perm "$MODPATH/scripts/honk.sh" 0 0 0755
set_perm "$MODPATH/scripts/smart.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm_recursive "$HONK_DIR" 0 0 0755 0600

ui_print "- 安装完成。在 Gander 的 设置 → 订阅管理 里添加配置链接，或编辑 $HONK_DIR/config.dae。"

#!/system/bin/sh
SKIPUNZIP=0
GANDER_DIR=/data/adb/gander

[ "$ARCH" = "arm64" ] || abort "! 只支持 arm64 设备 (当前: $ARCH)"
[ "$API" -ge 31 ] || ui_print "! 建议 Android 12+，当前 API $API"
[ -e /dev/net/tun ] || [ -e /dev/tun ] || abort "! 内核没有 TUN 设备"

# ---- 一次性迁移：旧模块 honk_tun（数据 /data/adb/honk）→ gander ----
OLD_DIR=/data/adb/honk
OLD_MOD=/data/adb/modules/honk_tun
if [ -d "$OLD_MOD" ] || [ -d "$OLD_DIR" ]; then
  ui_print "- 发现旧模块 honk_tun，停止它"
  pkill -f "honk_tun/scripts/smart.sh" 2>/dev/null
  [ -f "$OLD_MOD/scripts/honk.sh" ] && sh "$OLD_MOD/scripts/honk.sh" stop >/dev/null 2>&1
  # supervisor 还活着会在数据目录搬走后（找不到 stop 标记）把 honk-tund 重新拉起来、占住 API 端口
  pkill -f "honk_tun/scripts/honk.sh" 2>/dev/null
  p=$(pidof honk-tund 2>/dev/null); [ -n "$p" ] && { kill $p 2>/dev/null; sleep 1; kill -9 $p 2>/dev/null; }
fi
if [ -d "$OLD_DIR" ] && [ ! -e "$GANDER_DIR" ]; then
  ui_print "- 迁移数据 $OLD_DIR → $GANDER_DIR"
  if mv "$OLD_DIR" "$GANDER_DIR" 2>/dev/null || { cp -a "$OLD_DIR" "$GANDER_DIR" && rm -rf "$OLD_DIR"; }; then
    # 文件里写死的旧路径（config.dae 的 data_dir 等）；config.dae 一变，首次启动 gander-tund --reseed 重新导入
    for f in "$GANDER_DIR"/*.dae "$GANDER_DIR"/*.dae.bak "$GANDER_DIR"/*.conf; do
      [ -f "$f" ] && sed -i 's#/data/adb/honk/#/data/adb/gander/#g; s#/data/adb/modules/honk_tun/scripts/honk\.sh#/data/adb/modules/gander/scripts/gander.sh#g' "$f"
    done
    # 旧日志 / 旧错误属于旧模块：不带过来（否则 Gander 未运行时会把旧的 honk-tund 报错当成自己的）
    rm -f "$GANDER_DIR"/run/honk.log "$GANDER_DIR"/reseed.err "$GANDER_DIR"/run/*.pid "$GANDER_DIR"/run/stop \
      "$GANDER_DIR"/run/smart.* "$GANDER_DIR"/run/start.err "$GANDER_DIR"/run/attempt 2>/dev/null
  else
    ui_print "! 迁移失败，旧数据留在 $OLD_DIR"
  fi
elif [ -d "$OLD_DIR" ]; then
  ui_print "- $GANDER_DIR 已存在，旧数据留在 $OLD_DIR（未迁移）"
fi
if [ -d "$OLD_MOD" ]; then
  # 旧模块的 uninstall.sh 会 rm -rf /data/adb/honk：换成只停进程
  printf '#!/system/bin/sh\npkill -f "honk_tun/scripts/smart.sh" 2>/dev/null\npkill -f "honk_tun/scripts/honk.sh" 2>/dev/null\np=$(pidof honk-tund 2>/dev/null); [ -n "$p" ] && kill $p 2>/dev/null\n' > "$OLD_MOD/uninstall.sh"
  touch "$OLD_MOD/remove"
  ui_print "- 旧模块 honk_tun 已标记为卸载（重启后移除）"
fi

ui_print "- 数据目录: $GANDER_DIR"
mkdir -p "$GANDER_DIR/data" "$GANDER_DIR/run"
# 升级时保留用户配置
[ -f "$GANDER_DIR/config.dae" ]    || cp "$MODPATH/config/config.dae"    "$GANDER_DIR/config.dae"
for g in geoip.dat geosite.dat; do
  [ -f "$GANDER_DIR/data/$g" ] || cp "$MODPATH/geo/$g" "$GANDER_DIR/data/$g" 2>/dev/null
done
[ -f "$GANDER_DIR/settings.conf" ] || cp "$MODPATH/config/settings.conf" "$GANDER_DIR/settings.conf"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/bin/gander-tund" 0 0 0755
set_perm "$MODPATH/scripts/gander.sh" 0 0 0755
set_perm "$MODPATH/scripts/smart.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm_recursive "$GANDER_DIR" 0 0 0755 0600

ui_print "- 安装完成。在 Gander 的 设置 → 订阅管理 里添加配置链接，或编辑 $GANDER_DIR/config.dae。"

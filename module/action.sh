#!/system/bin/sh
# Magisk / KernelSU 模块「操作」按钮：一键开关
MODDIR=${0%/*}
if "$MODDIR/scripts/gander.sh" status >/dev/null 2>&1; then
  "$MODDIR/scripts/gander.sh" stop && echo "Gander 已停止"
else
  "$MODDIR/scripts/gander.sh" start && echo "Gander 已启动  API: http://127.0.0.1:9090"
fi

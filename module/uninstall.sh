#!/system/bin/sh
pkill -f "smart.sh daemon" 2>/dev/null
/data/adb/modules/gander/scripts/gander.sh stop 2>/dev/null
# 想保留订阅和配置就注释掉下一行
rm -rf /data/adb/gander

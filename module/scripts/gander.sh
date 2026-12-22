#!/system/bin/sh
# Gander 模块控制脚本: start | stop | restart | status [--json] | log
MODDIR=/data/adb/modules/gander
GANDER_DIR=/data/adb/gander
RUN=$GANDER_DIR/run
BIN=$MODDIR/bin/gander-tund
# 守护进程依赖的 libc++_shared.so 随模块放在 bin/
export LD_LIBRARY_PATH=$MODDIR/bin${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}
LOG=$RUN/gander.log
PIDF=$RUN/supervisor.pid
STOPF=$RUN/stop

. "$GANDER_DIR/settings.conf"
P_BYPASS=$PREF
P_MARK=$((PREF + 5))
P_APP=$((PREF + 6))
P_TUN=$((PREF + 10))
P_END=$((PREF + 20))

log() { echo "[$(date '+%m-%d %H:%M:%S')] $*" >> "$LOG"; }

ipx() { # ipx 4|6 args... ；忽略「已存在/不存在」错误
  if [ "$1" = 6 ]; then shift; ip -6 "$@" 2>/dev/null; else shift; ip "$@" 2>/dev/null; fi
}

# 包名 -> 所有用户下的 uid（含分身/应用双开）
pkg_uids() {
  base=$(awk -v p="$1" '$1==p{print $2}' /data/system/packages.list)
  [ -n "$base" ] || return
  for u in $(ls /data/user 2>/dev/null); do
    echo $((u * 100000 + base % 100000))
  done
}

net_up() {
  ip link set "$TUN" up mtu "$MTU"
  ip addr add "$TUN4" dev "$TUN" 2>/dev/null
  echo 0 > /proc/sys/net/ipv4/conf/"$TUN"/rp_filter 2>/dev/null
  fams=4
  if [ "$IPV6" = 1 ]; then
    fams="4 6"
    echo 0 > /proc/sys/net/ipv6/conf/"$TUN"/disable_ipv6 2>/dev/null
    ip -6 addr add "$TUN6" dev "$TUN" 2>/dev/null
  fi

  for f in $fams; do
    ipx $f route replace default dev "$TUN" table "$TABLE"
    # 跳转终点：什么都不做，继续交给 Android netd 自己的规则
    ipx $f rule add pref $P_END nop
    # gander-tund 自己的出站连接（带 MARK）直连
    ipx $f rule add fwmark $MARK/$MARK pref $P_MARK goto $P_END
    # 局域网/保留地址直连
    if [ $f = 4 ]; then list=$BYPASS4; else list=$BYPASS6; fi
    for net in $list; do ipx $f rule add to "$net" pref $P_BYPASS goto $P_END; done

    case "$APP_MODE" in
      whitelist)
        for p in $APP_LIST; do for u in $(pkg_uids "$p"); do
          ipx $f rule add uidrange $u-$u pref $P_TUN lookup "$TABLE"
        done; done
        ;;
      *)
        if [ "$APP_MODE" = blacklist ]; then
          for p in $APP_LIST; do for u in $(pkg_uids "$p"); do
            ipx $f rule add uidrange $u-$u pref $P_APP goto $P_END
          done; done
        fi
        if [ "$TETHER" = 1 ]; then
          ipx $f rule add pref $P_TUN lookup "$TABLE"
        else
          ipx $f rule add iif lo pref $P_TUN lookup "$TABLE"
        fi
        ;;
    esac
  done

  if [ "$TETHER" = 1 ]; then
    iptables -I FORWARD -i "$TUN" -j ACCEPT 2>/dev/null
    iptables -I FORWARD -o "$TUN" -j ACCEPT 2>/dev/null
    [ "$IPV6" = 1 ] && ip6tables -I FORWARD -i "$TUN" -j ACCEPT 2>/dev/null
    [ "$IPV6" = 1 ] && ip6tables -I FORWARD -o "$TUN" -j ACCEPT 2>/dev/null
  fi
  log "routing up ($APP_MODE, ipv6=$IPV6, tether=$TETHER)"
}

# global.bootstrap_resolver of config.dae as an ip:port list for --dns (only resolves node server hostnames);
# settings.conf DNS= when the config has none usable.
boot_dns() {
  awk -v q="'" '
    { line = $0; sub(/#.*/, "", line) }
    depth == 0 && line ~ /^[ \t]*global[ \t]*\{/ { g = 1 }
    g && depth == 1 && line ~ /^[ \t]*bootstrap_resolver[ \t]*:/ {
      v = line; sub(/^[^:]*:/, "", v); gsub(q, "", v); gsub(/["} \t]/, "", v); print v; exit
    }
    { o = gsub(/\{/, "{", line); c = gsub(/\}/, "}", line); depth += o - c; if (depth <= 0) { depth = 0; g = 0 } }
  ' "$GANDER_DIR/config.dae" 2>/dev/null
}

dns_arg() {
  out=""
  for r in $(boot_dns | tr ',' ' '); do
    r=${r#*://}; r=${r%%/*}
    case "$r" in
      \[*\]:*|[0-9]*.*.*.*:*) ;;
      [0-9]*.*.*.*) r="$r:53" ;;
      *) continue ;;
    esac
    out="${out:+$out,}$r"
  done
  echo "${out:-$DNS}"
}

net_down() {
  for f in 4 6; do
    for p in $P_BYPASS $P_MARK $P_APP $P_TUN $P_END; do
      while ipx $f rule del pref $p; do :; done
    done
    ipx $f route flush table "$TABLE"
  done
  for t in iptables ip6tables; do
    while $t -D FORWARD -i "$TUN" -j ACCEPT 2>/dev/null; do :; done
    while $t -D FORWARD -o "$TUN" -j ACCEPT 2>/dev/null; do :; done
  done
}

# honk 只在配置数据库为空时导入 config.dae；之后每次启动都跑库里的修订。
# App 热更新成功后把 config.dae 的 sha256 写进 applied.sha；两者不一致（停机时改了配置、
# 改了需要重启才生效的设置、旧版本遗留）就让 gander-tund --reseed 清掉修订记录重新导入，
# 节点选择等其他状态保留；新配置导入失败时 gander-tund 自动回滚到旧配置并写 reseed.err。
APPLIED=$GANDER_DIR/applied.sha
reseed_arg() {
  want=$(sha256sum "$GANDER_DIR/config.dae" 2>/dev/null | cut -d' ' -f1)
  have=$(cat "$APPLIED" 2>/dev/null | tr -d ' \n')
  [ -n "$want" ] && [ "$want" != "$have" ] && echo "--reseed $want"
}

supervise() {
  rm -f "$STOPF"
  while [ ! -f "$STOPF" ]; do
    dns=$(dns_arg)
    reseed=$(reseed_arg)
    log "starting gander-tund (dns $dns)${reseed:+, config.dae changed: re-importing}"
    # shellcheck disable=SC2086
    "$BIN" --config "$GANDER_DIR/config.dae" --data-dir "$GANDER_DIR/data" \
      --tun "$TUN" --mtu "$MTU" --mark "$MARK" --api "$API" --secret "$SECRET" \
      --dns "$dns" --applied "$APPLIED" $reseed >> "$LOG" 2>&1 &
    dpid=$!
    echo $dpid > "$RUN/daemon.pid"
    date +%s > "$RUN/start.ts"
    i=0
    while [ $i -lt 30 ] && ! ip link show "$TUN" >/dev/null 2>&1; do
      kill -0 $dpid 2>/dev/null || break
      sleep 0.5; i=$((i + 1))
    done
    if ip link show "$TUN" >/dev/null 2>&1; then net_up; fi
    wait $dpid
    log "gander-tund exited ($?)"
    net_down
    [ -f "$STOPF" ] || sleep 3
  done
  rm -f "$PIDF" "$RUN/daemon.pid"
}

running() { [ -f "$PIDF" ] && kill -0 "$(cat "$PIDF")" 2>/dev/null; }

# 杀掉所有 gander-tund（包括脚本不知道的残留进程：旧版本、丢了 pid 文件的），
# 残留的 supervisor 看到 $STOPF 后会自己退出。
kill_all() {
  touch "$STOPF"
  pids=$(pidof gander-tund 2>/dev/null)
  [ -n "$pids" ] || return 0
  log "stopping gander-tund ($pids)"
  kill $pids 2>/dev/null
  i=0; while [ -n "$(pidof gander-tund 2>/dev/null)" ] && [ $i -lt 10 ]; do sleep 0.5; i=$((i + 1)); done
  pids=$(pidof gander-tund 2>/dev/null)
  [ -n "$pids" ] && kill -9 $pids 2>/dev/null
  sleep 1
}

case "$1" in
  start)
    running && { echo "already running"; exit 0; }
    mkdir -p "$RUN"
    # 手动 / 开机 / 自动启停的启动都解除「自动启停暂停」
    rm -f "$RUN/smart.paused"
    kill_all
    : > "$LOG"
    net_down
    ( supervise ) < /dev/null > /dev/null 2>&1 &
    echo $! > "$PIDF"
    sleep 2
    tail -n 5 "$LOG"
    ;;
  stop)
    touch "$STOPF"
    [ -f "$RUN/daemon.pid" ] && kill "$(cat "$RUN/daemon.pid")" 2>/dev/null
    i=0; while running && [ $i -lt 20 ]; do sleep 0.5; i=$((i + 1)); done
    running && kill -9 "$(cat "$PIDF")" 2>/dev/null
    kill_all
    net_down
    rm -f "$PIDF"
    echo "stopped"
    ;;
  restart) "$0" stop; sleep 1; "$0" start ;;
  status)
    if [ "$2" = "--json" ]; then
      # Gander App / 快捷设置磁贴读这一行：running、pid、运行秒数、RSS（KB）、API 地址、最近的错误
      r=false; pid=0; up=0; rss=0
      if running; then
        r=true
        pid=$(cat "$RUN/daemon.pid" 2>/dev/null); pid=${pid:-0}
        st=$(cat "$RUN/start.ts" 2>/dev/null)
        [ -n "$st" ] && up=$(( $(date +%s) - st ))
        [ "$pid" -gt 0 ] 2>/dev/null && rss=$(awk '/^VmRSS:/{print $2; exit}' "/proc/$pid/status" 2>/dev/null)
      fi
      err=$(head -c 300 "$GANDER_DIR/reseed.err" 2>/dev/null)
      if [ -z "$err" ] && [ "$r" = false ]; then
        err=$(grep -iE 'error|failed|cannot' "$LOG" 2>/dev/null | tail -n 1 | cut -c1-300)
      fi
      err=$(printf '%s' "$err" | tr -d '"\\' | tr '\n\r\t' '   ')
      printf '{"running":%s,"pid":%s,"uptime":%s,"rss":%s,"api":"%s","last_error":"%s"}\n' \
        "$r" "${pid:-0}" "${up:-0}" "${rss:-0}" "$API" "$err"
      $r && exit 0 || exit 1
    fi
    if running; then echo "running (pid $(cat "$RUN/daemon.pid" 2>/dev/null))"; ip rule | grep -E "^(${P_BYPASS}|${P_TUN}):" | head -3; exit 0
    else echo "stopped"; exit 1; fi
    ;;
  log) tail -n 50 "$LOG" ;;
  *) echo "usage: $0 start|stop|restart|status [--json]|log"; exit 1 ;;
esac

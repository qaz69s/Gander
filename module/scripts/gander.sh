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
# 本次启动失败的原因（脚本检测到的，如端口被占）；stop 时清掉
ERRF=$RUN/start.err
# 存在 = 用户要它运行（start 建、stop 删）；status 只在它存在时报引擎的错误
ATTEMPT=$RUN/attempt

. "$GANDER_DIR/settings.conf"
P_BYPASS=$PREF
P_FWD=$((PREF + 1))
P_LAN=$((PREF + 2))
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

# 私有网段（局域网）：LAN_PROXY=1 时进 TUN、按 config.dae 规则走；否则（默认 / 没写）直连。
# 回环、链路本地、组播、广播始终直连。
is_lan() {
  case "$1" in 10.*|100.64.*|172.16.*|192.168.*|fc00::*) return 0 ;; *) return 1 ;; esac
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
    ipx $f rule add pref $P_LAN nop
    # gander-tund 自己的出站连接（带 MARK）直连
    ipx $f rule add fwmark $MARK/$MARK pref $P_MARK goto $P_END
    # 局域网/保留地址直连
    if [ $f = 4 ]; then list=$BYPASS4; else list=$BYPASS6; fi
    for net in $list; do
      if [ "${LAN_PROXY:-0}" = 1 ] && is_lan "$net"; then
        # 局域网走 TUN：只有应用自己发出的连接进 TUN；系统进程（热点 DHCP/DNS 等）和转发/回包仍直连
        # （不能用 not iif lo：ip rule 的 not 取反的是整条规则，会让所有非局域网流量都 goto 直连）
        ipx $f rule add iif lo uidrange 0-9999 to "$net" pref $P_BYPASS goto $P_END
        ipx $f rule add iif lo to "$net" pref $P_BYPASS goto $P_LAN
        ipx $f rule add to "$net" pref $P_FWD goto $P_END
      else
        ipx $f rule add to "$net" pref $P_BYPASS goto $P_END
      fi
    done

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
  log "routing up ($APP_MODE, ipv6=$IPV6, tether=$TETHER, lan_proxy=${LAN_PROXY:-0})"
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
    for p in $P_BYPASS $P_FWD $P_LAN $P_MARK $P_APP $P_TUN $P_END; do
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
    # 重启前端口被别的程序抢了：不再空转重启，停下来报错
    api_port_free || { touch "$STOPF"; break; }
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
# 以及改名前旧模块 honk_tun 的 honk-tund 和它的 supervisor / smart.sh（迁移后可能还活着、占着 API 端口）。
# 残留的 gander supervisor 看到 $STOPF 后会自己退出。
DAEMONS="gander-tund honk-tund"
kill_all() {
  touch "$STOPF"
  pkill -f "honk_tun/scripts/honk.sh" 2>/dev/null
  pkill -f "honk_tun/scripts/smart.sh" 2>/dev/null
  pids=$(pidof $DAEMONS 2>/dev/null)
  [ -n "$pids" ] || return 0
  log "stopping $DAEMONS ($pids)"
  kill $pids 2>/dev/null
  i=0; while [ -n "$(pidof $DAEMONS 2>/dev/null)" ] && [ $i -lt 10 ]; do sleep 0.5; i=$((i + 1)); done
  pids=$(pidof $DAEMONS 2>/dev/null)
  [ -n "$pids" ] && kill -9 $pids 2>/dev/null
  sleep 1
}

# 正在监听 TCP 端口 $1 的进程：输出 "pid 名字"，没人监听时返回 1
port_holder() {
  hex=$(printf '%04X' "$1")
  inodes=$(awk -v h=":$hex" '$2 ~ (h "$") && $4 == "0A" { print $10 }' /proc/net/tcp /proc/net/tcp6 2>/dev/null)
  [ -n "$inodes" ] || return 1
  pid=$(ls -l /proc/[0-9]*/fd 2>/dev/null | awk -v ino="$inodes" '
    BEGIN { n = split(ino, a, " "); for (i = 1; i <= n; i++) want["socket:[" a[i] "]"] = 1 }
    /^\/proc\/[0-9]+\/fd:$/ { p = $0; sub(/^\/proc\//, "", p); sub(/\/fd:$/, "", p); next }
    ($NF in want) { print p; exit }')
  name=""
  if [ -n "$pid" ]; then
    name=$(tr '\0' '\n' < "/proc/$pid/cmdline" 2>/dev/null | head -n 1)
    name=${name##*/}
    [ -n "$name" ] || name=$(cat "/proc/$pid/comm" 2>/dev/null)
  fi
  echo "${pid:-0} ${name:-未知进程}"
}

# 启动前确保 API 端口空闲：残留的 gander-tund / honk-tund 直接杀掉；别的程序（如 Clarity 的 mihomo）占着就报错
api_port_free() {
  [ "$API" = off ] && return 0
  port=${API##*:}
  case "$port" in ''|*[!0-9]*) return 0 ;; esac
  h=$(port_holder "$port") || return 0
  hpid=${h%% *}; hname=${h#* }
  case "$hname" in
    gander-tund|honk-tund)
      log "port $port held by stray $hname ($hpid): killing it"
      kill -9 "$hpid" 2>/dev/null; sleep 1
      h=$(port_holder "$port") || return 0
      hname=${h#* }
      ;;
  esac
  msg="端口 $port 被 $hname 占用，请到 代理模式 → API 地址 换个端口"
  log "cannot start: API port $port is held by $hname (pid ${h%% *})"
  echo "$msg" > "$ERRF"
  return 1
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
    # 上一次的错误只属于上一次：清掉，本次失败时重新写
    rm -f "$ERRF" "$GANDER_DIR/reseed.err"
    if ! api_port_free; then
      rm -f "$ATTEMPT"
      cat "$ERRF"
      exit 1
    fi
    touch "$ATTEMPT"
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
    # 用户主动停止：不留错误
    rm -f "$PIDF" "$ATTEMPT" "$ERRF"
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
      # 只报本次启动（最近一次 start 之后、最后一轮 starting 之后）的错误；用户停止后不报
      err=$(head -c 300 "$ERRF" 2>/dev/null)
      if [ -z "$err" ] && [ -f "$ATTEMPT" ]; then
        err=$(head -c 300 "$GANDER_DIR/reseed.err" 2>/dev/null)
        if [ -z "$err" ]; then
          cur=$(awk '/starting gander-tund/ { buf = "" } { buf = buf $0 "\n" } END { printf "%s", buf }' "$LOG" 2>/dev/null)
          if [ "$r" = true ]; then pat='cannot bind API'; else pat='error|failed|cannot'; fi
          err=$(printf '%s' "$cur" | grep -iE "$pat" | tail -n 1 | cut -c1-300)
          case "$err" in *"cannot bind API"*"in use"*) err="端口 ${API##*:} 被占用，请到 代理模式 → API 地址 换个端口" ;; esac
        fi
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

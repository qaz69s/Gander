#!/system/bin/sh
# smart.sh — 按 Wi-Fi 自动启停（移植自 Clarity 的 smart.sh）
#   smart.sh daemon                 守护循环（service.sh / App 拉起）
#   smart.sh ensure | kill          拉起 / 结束守护（kill 会解除它造成的暂停）
#   smart.sh status [--json]        当前网络、规则判定、上次动作
#   smart.sh diag                   读网络状态的原始输出（排查用）
#   smart.sh ssid list|add [name]|remove <name> [--json]
# settings.conf:
#   SMART=1                         开启（0 关闭）
#   SMART_MODE=stop_on_match        stop_on_match=名单内 Wi-Fi 暂停 | start_on_match=只在名单内 Wi-Fi 启动
#   SMART_ON_CELLULAR=start         移动数据时 start | stop | keep
#   SMART_ON_NO_NET=keep            无网络时 start | stop | keep
#   SMART_DEBOUNCE=3                网络稳定几秒后才动作
# 只在网络变化时动作：手动启停一直保持到下次网络变化；读不到网络状态时不动作。
MODDIR=/data/adb/modules/gander
DATA=/data/adb/gander
RUN=$DATA/run
CTL="$MODDIR/scripts/gander.sh"
SETTINGS=$DATA/settings.conf
LIST=$DATA/ssid.list
STATE=$RUN/smart.state
PIDF=$RUN/smart.pid
PAUSED=$RUN/smart.paused
LOG=$RUN/gander.log
mkdir -p "$RUN" 2>/dev/null
[ -f "$LIST" ] || : > "$LIST"

JSON=0
for a in "$@"; do [ "$a" = "--json" ] && JSON=1; done

# get KEY DEFAULT —— settings.conf 里的值（去掉引号、行尾注释）
get() {
  _v=$(sed -n "s/^[[:space:]]*$1=//p" "$SETTINGS" 2>/dev/null | tail -n1 | sed -e 's/[[:space:]]*#.*$//' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' | tr -d '"'"'"'\r')
  printf '%s' "${_v:-$2}"
}
enabled() { case "$(get SMART 0)" in 1|on|true) return 0 ;; esac; return 1; }
log() { echo "[$(date '+%m-%d %H:%M:%S')] smart: $*" >> "$LOG"; }

_NL='
'
json_esc() {
  case "$1" in *[\\\"]*|*"$_NL"*) ;; *) printf '%s' "$1"; return ;; esac
  printf '%s' "$1" | awk 'BEGIN{ORS=""} {gsub(/\r/,""); gsub(/\\/,"\\\\"); gsub(/"/,"\\\""); gsub(/\t/,"\\t"); if (NR>1) printf "\\n"; print}'
}
jkv() { printf '"%s":"' "$1"; json_esc "$2"; printf '"'; }

# ---- SSID ----
# \xNN 转义 -> UTF-8（iw / wpa_cli 把非 ASCII 字节打印成 \xNN；只喂 printf 八进制转义）
unescape() {
  case "$1" in *'\'*) ;; *) printf '%s' "$1"; return ;; esac
  _fmt=$(printf '%s' "$1" | awk 'BEGIN{h="0123456789abcdef"} {
    s=$0; o=""; n=length(s); i=1
    while (i<=n) {
      c=substr(s,i,1)
      if (c=="%") { o=o "%%"; i++; continue }
      if (c=="\\") {
        d=substr(s,i+1,1); hx=tolower(substr(s,i+2,2))
        if ((d=="x"||d=="X") && hx ~ /^[0-9a-f][0-9a-f]$/) {
          o=o sprintf("\\%03o",(index(h,substr(hx,1,1))-1)*16+index(h,substr(hx,2,1))-1); i+=4; continue
        }
        if (d=="\\") { o=o "\\134"; i+=2; continue }
        if (d=="\"") { o=o "\\042"; i+=2; continue }
        o=o "\\134"; i++; continue
      }
      o=o c; i++
    }
    printf "%s", o }' 2>/dev/null)
  if [ -n "$_fmt" ]; then printf "$_fmt" 2>/dev/null; else printf '%s' "$1"; fi
}

# 去引号、解转义、0x 十六进制 SSID 转 UTF-8
clean_ssid() {
  _s=$(printf '%s' "$1" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e 's/^"//' -e 's/"$//')
  _s=$(unescape "$_s")
  case "$_s" in
    0x*)
      _hex=${_s#0x}
      if printf '%s' "$_hex" | grep -qE '^([0-9A-Fa-f]{2})+$'; then
        _oct=$(printf '%s' "$_hex" | sed 's/../& /g' | awk '{h="0123456789abcdef"; for(i=1;i<=NF;i++){b=tolower($i); printf "\\%03o", (index(h,substr(b,1,1))-1)*16+index(h,substr(b,2,1))-1}}' 2>/dev/null)
        [ -n "$_oct" ] && _s=$(printf "$_oct" 2>/dev/null)
      fi
      ;;
  esac
  printf '%s' "$_s"
}

valid() { case "$1" in ''|'<unknown ssid>'|'unknown ssid'|'<none>'|null|0x) return 1 ;; esac; return 0; }
wifi_if() { _i=$(ip -o link show 2>/dev/null | sed -nE 's/^[0-9]+:[[:space:]]+(wlan[0-9]+)[:@].*/\1/p' | head -n1); printf '%s' "${_i:-wlan0}"; }

# 三态：rc 0 + 文本=已连这个 SSID；rc 0 空=确定没连 Wi-Fi；rc 1=这个方法读不出，换下一个。
# 权威的「没连」不能再落到 dumpsys：断开后 mWifiInfo 可能还留着上一个 SSID。
via_iw() {
  command -v iw >/dev/null 2>&1 || return 1
  _o=$(iw dev "$(wifi_if)" link 2>/dev/null)
  [ -n "$_o" ] || return 1
  case "$_o" in
    *"Not connected"*) return 0 ;;
    *"SSID:"*) _s=$(printf '%s\n' "$_o" | sed -n 's/^[[:space:]]*SSID:[[:space:]]*//p' | head -n1 | tr -d '\r'); valid "$_s" && printf '%s' "$_s"; return 0 ;;
  esac
  return 1
}
via_cmd() {
  command -v cmd >/dev/null 2>&1 || return 1
  _o=$(cmd wifi status 2>/dev/null)
  [ -n "$_o" ] || return 1
  _s=$(printf '%s\n' "$_o" | sed -nE 's/^Wifi is connected to "(.*)"[[:space:]]*$/\1/p' | head -n1)
  valid "$_s" || _s=$(printf '%s\n' "$_o" | sed -nE 's/^WifiInfo: SSID: "([^"]*)".*/\1/p' | head -n1)
  _s=$(printf '%s' "$_s" | tr -d '\r')
  if valid "$_s"; then printf '%s' "$_s"; return 0; fi
  case "$_o" in *"Wifi is disabled"*|*"Wifi is enabled"*|*"not connected"*) return 0 ;; esac
  return 1
}
via_dumpsys() {
  _l=$(dumpsys wifi 2>/dev/null | grep -m1 -E 'mWifiInfo[[:space:]]+SSID:')
  [ -n "$_l" ] || return 1
  if printf '%s' "$_l" | grep -q 'Supplicant state:'; then
    printf '%s' "$_l" | grep -q 'Supplicant state: COMPLETED' || return 0
  fi
  _s=$(printf '%s' "$_l" | sed -nE 's/.*SSID:[[:space:]]*"([^"]*)".*/\1/p' | head -n1)
  [ -z "$_s" ] && _s=$(printf '%s' "$_l" | sed -nE 's/.*SSID:[[:space:]]*([^,]*),.*/\1/p' | head -n1)
  valid "$_s" && printf '%s' "$_s"
  return 0
}
via_wpa() {
  command -v wpa_cli >/dev/null 2>&1 || return 1
  _o=$(wpa_cli -i "$(wifi_if)" status 2>/dev/null) || return 1
  printf '%s\n' "$_o" | grep -q '^wpa_state=COMPLETED' || return 0
  _s=$(printf '%s\n' "$_o" | sed -nE 's/^ssid=(.*)$/\1/p' | head -n1)
  valid "$_s" && printf '%s' "$_s"
  return 0
}
# 输出 SSID，没连 Wi-Fi 时为空；rc 1=都读不出（调用方不能动作）
get_ssid() {
  for _m in iw cmd dumpsys wpa; do
    if _r=$(via_$_m); then [ -n "$_r" ] && clean_ssid "$_r"; return 0; fi
  done
  return 1
}

# Android 默认网络规则（"from all fwmark 0x0/0xffff iif lo lookup wlan0"）写着系统正在用的网卡
default_if() { ip rule show 2>/dev/null | sed -nE 's/.*from all fwmark 0x0\/0xffff iif lo lookup ([^ ]+).*/\1/p' | head -n1; }
if_class() {
  case "$1" in
    wlan[0-9]*) printf wifi ;;
    rmnet*|ccmni*|seth*|pdp*|v4-rmnet*|r_rmnet*) printf cellular ;;
    *) return 1 ;;
  esac
}
net_class() {
  _di=$(default_if)
  if [ -n "$_di" ] && if_class "$_di"; then return; fi
  _a=$(ip -o addr show 2>/dev/null)
  # 只认 wlanN（swlan/ap/softap 是热点）
  if printf '%s\n' "$_a" | grep -E '^[0-9]+:[[:space:]]+wlan[0-9]+[[:space:]]' | grep -qE ' inet |inet6 .* scope global'; then printf wifi; return; fi
  if printf '%s\n' "$_a" | grep -E '^[0-9]+:[[:space:]]+(rmnet|ccmni|seth|pdp|v4-rmnet|r_rmnet)' | grep -qE ' inet |inet6 .* scope global'; then printf cellular; return; fi
  printf none
}
# 设置 SSID / NET（wifi | cellular | none | unknown）
detect() {
  if ! SSID=$(get_ssid); then SSID=""; NET=unknown; return; fi
  if [ -n "$SSID" ]; then NET=wifi; return; fi
  NET=$(net_class)
  # Wi-Fi 都说没连：残留的 wlan 地址不算 Wi-Fi
  if [ "$NET" = wifi ]; then
    _di=$(default_if)
    case "$_di" in wlan*) NET=wifi ;; "") NET=none ;; *) NET=$(if_class "$_di" || echo none) ;; esac
  fi
}

# 名单匹配：精确 / 前缀* / *后缀 / *
in_list() {
  [ -s "$LIST" ] || return 1
  while IFS= read -r p || [ -n "$p" ]; do
    p=$(printf '%s' "$p" | tr -d '\r' | sed -e 's/^"//' -e 's/"$//'); [ -z "$p" ] && continue
    case "$p" in
      '*') return 0 ;;
      *'*') case "$1" in "${p%\*}"*) return 0 ;; esac ;;
      '*'*) case "$1" in *"${p#\*}") return 0 ;; esac ;;
      *) [ "$1" = "$p" ] && return 0 ;;
    esac
  done < "$LIST"
  return 1
}

decide() { # -> start | stop | keep
  case "$NET" in
    unknown) printf keep; return ;;
    none) get SMART_ON_NO_NET keep; return ;;
    cellular) get SMART_ON_CELLULAR start; return ;;
  esac
  [ -z "$SSID" ] && { printf keep; return; }   # Wi-Fi 但读不到 SSID：不动作
  _mode=$(get SMART_MODE stop_on_match)
  if in_list "$SSID"; then [ "$_mode" = stop_on_match ] && printf stop || printf start
  else [ "$_mode" = stop_on_match ] && printf start || printf stop; fi
}

running() { sh "$CTL" status >/dev/null 2>&1; }

write_state() { printf 'ssid=%s\nnet=%s\ndecision=%s\nreason=%s\nat=%s\n' "$SSID" "$NET" "$1" "$2" "$(date '+%m-%d %H:%M:%S')" > "$STATE"; }

act() { # start | stop | keep
  if [ -f "$MODDIR/disable" ]; then write_state keep "模块已禁用"; return; fi
  case "$1" in
    start)
      if running; then rm -f "$PAUSED"; write_state start "已在运行"; return; fi
      log "net=$NET ssid='$SSID' -> start"
      sh "$CTL" start >/dev/null 2>&1
      if running; then rm -f "$PAUSED"; write_state start "已启动"
      else touch "$PAUSED"; write_state start "启动失败，见日志"; fi
      ;;
    stop)
      if running; then
        log "net=$NET ssid='$SSID' -> stop"
        sh "$CTL" stop >/dev/null 2>&1
        write_state stop "已暂停"
      else write_state stop "已停止"; fi
      touch "$PAUSED"   # gander.sh start 会清掉
      ;;
    *) write_state keep "保持" ;;
  esac
}

daemon_pid() {
  _p=$(cat "$PIDF" 2>/dev/null)
  [ -n "$_p" ] && [ -d "/proc/$_p" ] || return 1
  tr '\0' ' ' < "/proc/$_p/cmdline" 2>/dev/null | grep -q 'smart.sh daemon' || return 1
  printf '%s' "$_p"
}

daemon() {
  if _o=$(daemon_pid) && [ "$_o" != "$$" ]; then exit 0; fi
  printf '%s' "$$" > "$PIDF"
  trap 'rm -f "$PIDF"; exit 0' INT TERM
  log "daemon start pid=$$ (mode=$(get SMART_MODE stop_on_match))"
  pending=""; since=0; last=""; tick=0; burst=0; lastfp=x; fails=0; next_try=0
  while enabled; do
    [ "$(cat "$PIDF" 2>/dev/null)" = "$$" ] || exit 0
    # 每秒便宜检查：默认网卡 + Wi-Fi/移动数据地址；变化后连查 4 次，平时 10 秒查一次
    fp="$(default_if) $(ip -o addr show 2>/dev/null | grep -E '^[0-9]+:[[:space:]]+(wlan[0-9]+|rmnet|ccmni|seth|pdp|v4-rmnet|r_rmnet)' | awk '{print $2,$4}' | tr '\n' ' ')"
    tick=$((tick + 1))
    [ "$fp" != "$lastfp" ] && { lastfp=$fp; burst=4; }
    if [ $burst -gt 0 ] || [ $tick -ge 10 ] || [ -z "$pending" ]; then
      [ $burst -gt 0 ] && burst=$((burst - 1)); tick=0
      detect
    fi
    dec=$(decide); key="$NET|$SSID|$dec"; now=$(date +%s)
    deb=$(get SMART_DEBOUNCE 3); case "$deb" in ''|*[!0-9]*) deb=3 ;; esac
    if [ "$key" != "$pending" ]; then pending=$key; since=$now
    elif [ $((now - since)) -ge "$deb" ]; then
      if [ "$key" != "$last" ]; then
        last=$key; fails=0; next_try=0
        act "$dec"
      elif [ "$dec" = start ] && [ -f "$PAUSED" ] && [ ! -f "$MODDIR/disable" ] && [ "$now" -ge "$next_try" ] && ! running; then
        # 规则要启动但上次没起来：退避重试 5/15/30/60/120 秒
        log "still paused while rule says start -> retry"
        act start
        if running; then fails=0; next_try=0; else
          fails=$((fails + 1))
          case $fails in 1) d=5 ;; 2) d=15 ;; 3) d=30 ;; 4) d=60 ;; *) d=120 ;; esac
          next_try=$((now + d))
          write_state start "启动失败，${d}s 后重试"
        fi
      fi
    fi
    sleep 1
  done
  log "disabled, daemon exit"
  rm -f "$PIDF"
}

case "$1" in
  daemon) daemon ;;
  ensure)
    enabled || exit 0
    daemon_pid >/dev/null && exit 0
    setsid nohup sh "$0" daemon >/dev/null 2>&1 < /dev/null &
    n=0; while [ $n -lt 10 ]; do sleep 0.1 2>/dev/null || sleep 1; daemon_pid >/dev/null && exit 0; n=$((n + 1)); done
    daemon_pid >/dev/null
    ;;
  kill)
    _p=$(daemon_pid) && kill "$_p" 2>/dev/null
    pkill -f "smart.sh daemon" 2>/dev/null
    rm -f "$PIDF" "$STATE"
    # 关掉自动启停：解除它造成的暂停
    if [ -f "$PAUSED" ]; then
      rm -f "$PAUSED"
      [ -f "$MODDIR/disable" ] || running || { log "disabled -> lifting pause, starting"; sh "$CTL" start >/dev/null 2>&1; }
    fi
    exit 0
    ;;
  status)
    detect
    dec=$(decide)
    inl=false; [ -n "$SSID" ] && in_list "$SSID" && inl=true
    dr=false; daemon_pid >/dev/null && dr=true
    ps=false; [ -f "$PAUSED" ] && ps=true
    sv() { sed -n "s/^$1=//p" "$STATE" 2>/dev/null | head -n1; }
    if [ "$JSON" = 1 ]; then
      printf '{%s,%s,%s,%s,%s,"in_list":%s,"daemon":%s,"paused":%s,%s,%s,%s}\n' \
        "$(jkv ssid "$SSID")" "$(jkv net "$NET")" "$(jkv mode "$(get SMART_MODE stop_on_match)")" \
        "$(jkv would "$dec")" "$(jkv enabled "$(enabled && echo 1 || echo 0)")" "$inl" "$dr" "$ps" \
        "$(jkv last "$(sv decision)")" "$(jkv reason "$(sv reason)")" "$(jkv at "$(sv at)")"
    else
      echo "ssid=$SSID"; echo "net=$NET"; echo "would=$dec"; echo "in_list=$inl"; echo "daemon=$dr"; echo "paused=$ps"
      [ -f "$STATE" ] && { echo "--- last ---"; cat "$STATE"; }
    fi
    ;;
  diag)
    echo "default iface : $(default_if)"
    echo "net_class     : $(net_class)"
    echo "--- ip rule (default network) ---"; ip rule show 2>/dev/null | grep -E 'iif lo lookup' | head -n5
    echo "--- addresses ---"; ip -o addr show 2>/dev/null | grep -E '^[0-9]+:[[:space:]]+(wlan|rmnet|ccmni|seth|pdp|v4-)' | awk '{print $2,$3,$4}'
    echo "--- iw link ---"; iw dev "$(wifi_if)" link 2>&1 | head -n 4
    echo "--- cmd wifi status ---"; cmd wifi status 2>&1 | head -n 8
    echo "--- detected ---"; detect; echo "net=$NET ssid=$SSID decision=$(decide)"
    echo "daemon: $(daemon_pid >/dev/null && echo yes || echo no)"
    echo "--- smart.state ---"; cat "$STATE" 2>/dev/null
    ;;
  ssid)
    case "$2" in
      list)
        if [ "$JSON" = 1 ]; then
          printf '['; f=1
          while IFS= read -r l || [ -n "$l" ]; do l=$(printf '%s' "$l" | tr -d '\r'); [ -z "$l" ] && continue
            [ $f = 1 ] || printf ','; printf '"%s"' "$(json_esc "$l")"; f=0
          done < "$LIST"; printf ']\n'
        else cat "$LIST"; fi
        ;;
      add)
        n="$3"; [ "$n" = "--json" ] && n=""
        [ -z "$n" ] && n=$(get_ssid)
        if [ -z "$n" ]; then
          [ "$JSON" = 1 ] && printf '{%s,%s}\n' "$(jkv status error)" "$(jkv message "未连接 Wi-Fi")" || echo "未连接 Wi-Fi"
          exit 1
        fi
        [ -s "$LIST" ] && [ -n "$(tail -c1 "$LIST")" ] && echo >> "$LIST"
        grep -qxF -- "$n" "$LIST" || printf '%s\n' "$n" >> "$LIST"
        [ "$JSON" = 1 ] && printf '{%s,%s}\n' "$(jkv status ok)" "$(jkv added "$n")" || echo "$n"
        ;;
      remove)
        grep -vxF -- "$3" "$LIST" > "$LIST.tmp" 2>/dev/null
        mv -f "$LIST.tmp" "$LIST"
        [ "$JSON" = 1 ] && printf '{%s,%s}\n' "$(jkv status ok)" "$(jkv removed "$3")"
        exit 0
        ;;
      *) echo "usage: smart.sh ssid list|add [name]|remove <name>"; exit 2 ;;
    esac
    ;;
  *) echo "usage: smart.sh daemon|ensure|kill|status [--json]|diag|ssid ..."; exit 2 ;;
esac

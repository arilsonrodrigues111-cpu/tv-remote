#!/bin/sh
# Assume OLD_IP só se ninguém estiver usando; devolve se outro aparelho aparecer com ele ou ao parar o container.
OLD_IP="${OLD_IP:?}"; MINE=""; LAST=""
say() { [ "$1" = "$LAST" ] || echo "$(date '+%F %T') $1"; LAST="$1"; }
drop() { [ -n "$MINE" ] && ip addr del "$OLD_IP/32" dev "$IF" 2>/dev/null; MINE=""; }
trap 'drop; exit 0' TERM INT
while true; do
  IF=$(ip route show default | awk '{for(i=1;i<NF;i++) if($i=="dev"){print $(i+1); exit}}')
  if ! arping -D -q -c 3 -w 4 -I "$IF" "$OLD_IP"; then
    drop; say "$OLD_IP está em uso por outro aparelho: não assumi"
  else
    if ! ip -4 -o addr show dev "$IF" | grep -q " $OLD_IP/"; then
      ip addr add "$OLD_IP/32" dev "$IF" && arping -U -q -c 3 -I "$IF" "$OLD_IP"
    fi
    MINE=1
    ip -4 -o addr show dev "$IF" | grep -q " $OLD_IP/" && say "ok: servidor responde também em $OLD_IP ($IF)" || say "não consegui assumir $OLD_IP"
  fi
  sleep 60 & wait $!
done

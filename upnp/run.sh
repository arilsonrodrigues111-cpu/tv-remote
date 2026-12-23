#!/bin/sh
# Pede ao roteador: UDP WG_PORT -> este servidor. Só cria a regra se ela não existir; nunca apaga regra de outro aparelho.
PORT="${WG_PORT:-51820}"
LAST=""
while true; do
  IF=$(ip route show default | awk '{for(i=1;i<NF;i++) if($i=="dev"){print $(i+1); exit}}')
  IP=$(ip -4 -o addr show dev "$IF" | awk '{sub(/\/.*/,"",$4); print $4; exit}')
  LIST=$(upnpc -m "$IF" -l 2>&1)
  CUR=$(echo "$LIST" | sed -n "s/^ *[0-9]* *UDP *$PORT->\([0-9.]*\):.*/\1/p" | head -1)
  if [ -n "$CUR" ] && [ "$CUR" = "$IP" ]; then MSG="ok: UDP $PORT -> $IP"
  elif [ -n "$CUR" ]; then MSG="a porta UDP $PORT já está com $CUR (este servidor é $IP): troque a regra no roteador"
  else
    OUT=$(upnpc -m "$IF" -e "TechSolutions VPN" -a "$IP" "$PORT" "$PORT" UDP 2>&1)
    if echo "$OUT" | grep -q "is redirected to"; then MSG="ok: UDP $PORT -> $IP (criada agora)"
    else MSG="não abriu (servidor $IP em $IF): $(printf '%s\n%s' "$LIST" "$OUT" | grep -iE 'fail|error|no igd|no valid|conflict|not found|external' | sort -u | tr '\n' ';')"; fi
  fi
  [ "$MSG" = "$LAST" ] || echo "$(date '+%F %T') UPnP $MSG"
  LAST="$MSG"
  sleep 300
done

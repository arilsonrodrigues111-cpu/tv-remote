#!/bin/sh
# Variáveis: SYNC_URL (ex.: https://suporte.arilsondev.com), VPN_SECRET (o mesmo mostrado no painel), WG_PORT (51820)
set -u
SYNC_URL="${SYNC_URL:-https://suporte.arilsondev.com}"
WG_PORT="${WG_PORT:-51820}"
NET=10.77.0
# No docker-compose.yml da raiz a senha vem do volume do painel (nada para copiar)
SECRET_FILE="${SECRET_FILE:-}"
if [ -z "${VPN_SECRET:-}" ] && [ -n "$SECRET_FILE" ]; then
  for _ in $(seq 60); do
    VPN_SECRET=$(sed -n 's/^ *"secret": *"\([^"]*\)".*/\1/p' "$SECRET_FILE" 2>/dev/null | head -1)
    [ -n "$VPN_SECRET" ] && break
    sleep 2
  done
fi
[ -n "${VPN_SECRET:-}" ] || { echo "Falta VPN_SECRET (copie do painel: Mais > VPN)"; sleep 60; exit 1; }
mkdir -p /data; umask 077
[ -s /data/server.key ] || wg genkey > /data/server.key
PUB=$(wg pubkey < /data/server.key)

if ! ip link add wg0 type wireguard 2>/dev/null; then
  echo "Kernel sem WireGuard: usando wireguard-go"
  command -v wireguard-go >/dev/null || { echo "wireguard-go não instalado"; sleep 60; exit 1; }
  mkdir -p /dev/net; [ -c /dev/net/tun ] || mknod /dev/net/tun c 10 200
  wireguard-go wg0 || { sleep 60; exit 1; }
fi
wg set wg0 listen-port "$WG_PORT" private-key /data/server.key
ip addr add $NET.1/24 dev wg0 2>/dev/null
ip link set wg0 mtu 1420 up
sysctl -qw net.ipv4.ip_forward=1 2>/dev/null
OUT=$(ip route show default | awk '{print $5; exit}')
iptables -t nat -C POSTROUTING -s $NET.0/24 -o "$OUT" -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -s $NET.0/24 -o "$OUT" -j MASQUERADE
iptables -C FORWARD -i wg0 -j ACCEPT 2>/dev/null || iptables -A FORWARD -i wg0 -j ACCEPT
iptables -C FORWARD -o wg0 -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || iptables -A FORWARD -o wg0 -m state --state RELATED,ESTABLISHED -j ACCEPT
# TVs não conversam entre si nem com a rede de casa
for N in 10.0.0.0/8 172.16.0.0/12 192.168.0.0/16; do iptables -C FORWARD -i wg0 -d $N -j DROP 2>/dev/null || iptables -I FORWARD -i wg0 -d $N -j DROP; done
# MSS (vídeo/HTTPS sem travar por MTU)
iptables -t mangle -C FORWARD -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null || iptables -t mangle -A FORWARD -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu
echo "WireGuard pronto: chave $PUB porta $WG_PORT saída $OUT"

rm -f /tmp/peers.cur # apos reiniciar, a wg0 volta vazia: recarregar as TVs
IP=""; N=0
while true; do
  [ $((N % 20)) -eq 0 ] && IP=$(curl -4 -s -m 8 https://api.ipify.org || curl -4 -s -m 8 https://ifconfig.me/ip || echo "$IP")
  N=$((N + 1))
  wg show wg0 dump | tail -n +2 > /tmp/dump
  if curl -sf -m 15 -X POST -H "x-vpn-secret: $VPN_SECRET" --data-binary @/tmp/dump \
      "$SYNC_URL/vpn/sync?pub=$(printf %s "$PUB" | sed 's/+/%2B/g; s/\//%2F/g; s/=/%3D/g')&ip=$IP&port=$WG_PORT" -o /tmp/peers.new; then
    if ! cmp -s /tmp/peers.new /tmp/peers.cur 2>/dev/null; then
      { printf '[Interface]\nListenPort = %s\nPrivateKey = %s\n' "$WG_PORT" "$(cat /data/server.key)"
        while read -r K A; do [ -n "$K" ] && printf '\n[Peer]\nPublicKey = %s\nAllowedIPs = %s/32\n' "$K" "$A"; done < /tmp/peers.new
      } > /tmp/wg0.conf
      if wg syncconf wg0 /tmp/wg0.conf; then mv /tmp/peers.new /tmp/peers.cur; echo "$(date '+%F %T') TVs liberadas: $(grep -c . /tmp/peers.cur)"; fi
    fi
  else
    echo "$(date '+%F %T') sem resposta de $SYNC_URL (VPN_SECRET certo?)"
  fi
  sleep 15
done

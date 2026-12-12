# Servidor WireGuard da VPN por app do TechSolutions.
# Não tem painel próprio: puxa do tv-suporte (a cada 15 s) quais TVs estão liberadas.
FROM alpine:3.20
RUN apk add --no-cache wireguard-tools-wg iptables ip6tables iproute2 curl wireguard-go 2>/dev/null \
 || apk add --no-cache wireguard-tools-wg iptables ip6tables iproute2 curl
COPY run.sh /run.sh
RUN chmod +x /run.sh
VOLUME /data
EXPOSE 51820/udp
CMD ["/run.sh"]

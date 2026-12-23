# Mantém a porta da VPN aberta no roteador (UPnP). Precisa de network_mode: host.
FROM alpine:3.20
RUN apk add --no-cache miniupnpc iproute2
COPY run.sh /run.sh
RUN chmod +x /run.sh
CMD ["/run.sh"]

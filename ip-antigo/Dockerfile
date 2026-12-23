# Servidor responde também no IP da máquina antiga, para a regra do roteador (UDP 51820) continuar valendo.
FROM alpine:3.20
RUN apk add --no-cache iproute2 iputils-arping
COPY run.sh /run.sh
RUN chmod +x /run.sh
CMD ["/run.sh"]

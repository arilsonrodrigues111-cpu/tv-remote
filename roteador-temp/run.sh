#!/bin/sh
R="${ROUTER:-192.168.3.1}"
case "${ALLOW_CIDR:-}" in */*) ;; *) echo "Falta ALLOW_CIDR"; exit 1;; esac
cat > /etc/nginx/conf.d/default.conf <<C
geo \$http_cf_connecting_ip \$liberado { default 0; $ALLOW_CIDR 1; }
server {
  listen 80;
  access_log off;
  location / {
    if (\$liberado = 0) { return 403; }
    proxy_pass http://$R;
    proxy_http_version 1.1;
    proxy_set_header Host $R;
    proxy_set_header Origin http://$R;
    proxy_set_header Referer http://$R/html/index.html;
    proxy_set_header Connection "";
    proxy_set_header X-Forwarded-For "";
    proxy_set_header X-Real-IP "";
  }
}
C
nginx -t || exit 1
echo "aberto por 1 h"
timeout 3600 nginx -g 'daemon off;'
echo "encerrado"

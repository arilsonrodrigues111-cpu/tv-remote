# TV Remote – assistência remota para Android TV / TV Box

- `server/` relay WebSocket + painel web (Node.js). Deploy via Dockerfile (Easypanel). Variáveis: `TOKEN` (obrigatório), `PORT` (8080), `DATA_DIR` (/data).
- `agent/` app Android (minSdk 24). Build: `SERVER=https://dominio TOKEN=... APP_NAME="Nome" ./agent/build.sh` (requer aapt, dalvik-exchange, zipalign, apksigner, JDK).
- O APK pronto fica em `server/public/agent.apk` e é servido em `https://dominio/agent.apk`.

## Na TV do cliente
1. Instalar o APK (app Downloader: `dominio/app`).
2. Abrir o app e ativar: Acessibilidade, Instalar apps desconhecidos, Ver a tela.
3. Pronto: aparece no painel `https://dominio`.

## Servidor novo (Easypanel)
Serviço **Compose** com fonte neste repositório, caminho `/` (`docker-compose.yml` da raiz): sobe o painel (`tv-suporte`, porta 80) e a VPN (`tv-vpn`, UDP 51820) juntos, sem senha para copiar. O domínio aponta para `tv-suporte`, porta 80.
Se os dados se perderem, as TVs devolvem o número do cliente ao conectar; nome e apps da VPN voltam quando o app chega na 2.5.37.

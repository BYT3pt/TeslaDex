# DeXLink — Samsung DeX 2K 60 FPS para Tesla Model 3 (GitHub Pages + MQTT WSS + WebRTC P2P)

Sistema **GitHub Pages (HTTPS porta 443)** + **MQTT over WebSocket (`wss://broker.emqx.io:8084/mqtt`)** + **WebRTC P2P (STUN público gratuito)** para transmitir o ecrã secundário **Samsung DeX** de um **Samsung Galaxy S26 Ultra** para o browser do **Tesla Model 3** a **2K @ 60 FPS** — zero contas, zero servidores externos pagos e zero bloqueios da firewall do Tesla.

## Arquitetura do Repositório

```text
.
├── docs/                                  # Cliente Web publicado no GitHub Pages (HTTPS 443)
│   ├── .nojekyll                          # Desativa Jekyll para publicação estática direta
│   ├── index.html                         # <video> oculto + <canvas> 100vw×100vh (#000000) + cache-busting
│   ├── app.js                             # MQTT.js WSS + WebRTC STUN P2P + Canvas rAF 60fps + Auto-Reconnect
│   └── styles.css
├── app/                                   # App Android Nativa (Kotlin + Jetpack Compose + WebRTC)
│   └── src/main/java/com/example/
│       ├── MainActivity.kt
│       ├── data/
│       │   ├── DisplayMonitor.kt          # Deteção DisplayManager (DeX secundário)
│       │   └── StreamSettingsRepository.kt
│       ├── shizuku/
│       │   ├── ShizukuDisplayManager.kt   # Modo One-Click DeX (overlay_display_devices 1080p/2K)
│       │   └── ShizukuTouchpadInjector.kt # Injeção de cursor/cliques/scroll no Display ID do DeX
│       ├── touchpad/
│       │   └── DexCursorOverlayManager.kt # Cursor visual sobre o ecrã secundário DeX
│       ├── webrtc/
│       │   ├── DexScreenCapturer.kt       # MediaProjection + VirtualDisplay -> OpenGL Surface
│       │   ├── MqttPacketCodec.kt         # Codificador/descodificador binário MQTT 3.1.1
│       │   ├── MqttSignalingClient.kt     # Sinalização MQTT WSS (broker.emqx.io:8084/mqtt, keep-alive 10s)
│       │   ├── SdpCodecHelper.kt          # Priorização H.264 / VP8
│       │   └── DexWebRtcPublisher.kt      # WebRTC Hardware VideoTrack (2K 60fps, STUN P2P, auto-reconnect)
│       ├── service/
│       │   └── ScreenCaptureService.kt    # ForegroundService mediaProjection (isolado da UI)
│       └── ui/
│           ├── DexStreamViewModel.kt
│           ├── DexStreamScreen.kt
│           ├── IceDiagnosticsStrip.kt
│           └── DexTouchpadScreen.kt
└── .github/workflows/
    ├── build-apk.yml                      # Testes + APK DeXLink-debug-apk (JDK 21) a cada push em main
    └── deploy-pages.yml                   # Publica /docs com cache-busting SHA no GitHub Pages em main
```

## Tópicos MQTT (`wss://broker.emqx.io:8084/mqtt`)

Isolados pelo PIN de 4 dígitos configurado na app e no browser:
- `tesladex/<PIN>/status` — `"online"` / `"offline"` (`retain: true` + LWT automático)
- `tesladex/<PIN>/viewer-ready` — pedido de ligação enviado pelo browser do Tesla
- `tesladex/<PIN>/offer` — SDP Offer enviado pelo Galaxy S26 Ultra
- `tesladex/<PIN>/answer` — SDP Answer enviado pelo browser do Tesla
- `tesladex/<PIN>/ice-sender` / `tesladex/<PIN>/ice-viewer` — troca Trickle ICE com fila `pendingIceCandidates`

## Como Usar no Carro

1. **GitHub Pages:** Em **Settings → Pages → Build and deployment → Source**, selecione **GitHub Actions**. Cada push em `main` atualiza automaticamente o site e gera o artefacto **`DeXLink-debug-apk`**.
2. **No Galaxy S26 Ultra:** Instale o APK, autorize o **Shizuku** no topo da app, confirme o PIN (`1234`) e carregue em **Iniciar Transmissão DeX** (modo One-Click cria automaticamente o ecrã virtual DeX e limpa ao parar; use **Touchpad DeX** para controlar o cursor).
3. **Áudio Bluetooth:** Emparelhe o S26 Ultra ao Tesla por Bluetooth e selecione o carro na saída de áudio do Samsung DeX.
4. **No Browser do Tesla Model 3:** Abra a sua página GitHub Pages, introduza o mesmo PIN (`1234`) e toque em **Conectar Monitor**.

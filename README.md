# DeXLink — Samsung DeX 2K 60 FPS para Tesla Model 3 (GitHub Pages + WebRTC P2P)

Sistema **GitHub Pages (HTTPS porta 443)** + **WebRTC Peer-to-Peer (PeerJS)** para transmitir o ecrã secundário **Samsung DeX** de um **Samsung Galaxy S26 Ultra** para o browser do **Tesla Model 3** a **2K @ 60 FPS**, contornando o bloqueio da firewall do Tesla a IPs privados (`10.x.x.x` / `192.168.x.x`) e portas não-padrão (`8080`/`8443`), com o vídeo a viajar diretamente em **P2P pelo Wi-Fi local** (ICE/STUN local).

## Arquitetura do Repositório

```text
.
├── docs/                                  # Cliente Web publicado no GitHub Pages (HTTPS 443)
│   ├── index.html                         # <video> oculto + <canvas> 100vw×100vh (#000000)
│   ├── app.js                             # PeerJS 1.5.4 + Canvas rAF 60fps + WakeLock + HUD 5s
│   └── styles.css
├── app/                                   # App Android Nativa (Kotlin + Jetpack Compose + WebRTC)
│   └── src/main/java/com/example/
│       ├── MainActivity.kt
│       ├── data/
│       │   ├── DisplayMonitor.kt          # Deteção DisplayManager (DeX secundário)
│       │   └── StreamSettingsRepository.kt
│       ├── webrtc/
│       │   ├── DexScreenCapturer.kt       # MediaProjection + VirtualDisplay -> OpenGL Surface
│       │   ├── PeerJsSignalingClient.kt   # Sinalização WSS nativa (0.peerjs.com:443)
│       │   └── DexWebRtcPublisher.kt      # WebRTC Hardware VideoTrack (2K 60fps, sem áudio)
│       ├── service/
│       │   └── ScreenCaptureService.kt    # ForegroundService mediaProjection
│       └── ui/
│           ├── DexStreamViewModel.kt
│           └── DexStreamScreen.kt
└── .github/workflows/
    ├── build-apk.yml                      # Compila DeXLink-debug-apk (JDK 21)
    └── deploy-pages.yml                   # Publica /docs no GitHub Pages automaticamente
```

---

## 1. Ativar GitHub Pages e Obter o APK

1. Faça push do repositório para a branch `main` no GitHub.
2. **GitHub Pages:** No repositório, abra **Settings → Pages → Build and deployment → Source** e escolha **GitHub Actions**. O workflow `deploy-pages.yml` publica automaticamente `/docs` em:
   `https://<teu-utilizador>.github.io/<teu-repo>/`
3. **APK Android:** Abra o separador **Actions → Build DeXLink Debug APK** e descarregue o artefacto **`DeXLink-debug-apk`** (`app-debug.apk`) diretamente no Galaxy S26 Ultra.

---

## 2. Como Usar no Carro (Galaxy S26 Ultra + Tesla Model 3)

1. **Hotspot CGNAT + TURN Dinâmico (Metered.ca):** Na app Android **DeXLink**, cole a sua URL gratuita da API do Metered.ca (`https://<app>.metered.live/api/v1/turn/credentials?apiKey=<KEY>`) ou configure um servidor TURN manual e carregue em **Testar TURN**. Os servidores TURN são sincronizados automaticamente com o browser do Tesla no handshake PeerJS (sem editar código), mantendo `stun.l.google.com`, `stun1.l.google.com` e `stun.cloudflare.com` como fallback STUN.
2. **Modo One-Click com Shizuku:** Autorize o badge **Shizuku** no topo da app para que **Iniciar Transmissão DeX** crie automaticamente o ecrã virtual `2560×1440` ou `1920×1080`, selecione o `Display ID` do DeX e limpe tudo ao carregar em **Parar Transmissão** (mantendo seleção manual para adaptadores USB-C / HDMI Dummy Plug).
3. **Áudio Bluetooth:** Emparelhe o S26 Ultra ao Tesla por Bluetooth e selecione **Tesla Model 3** em **Definições do Samsung DeX → Saída de áudio**.
4. **No Browser do Tesla Model 3:** Abra `https://<teu-utilizador>.github.io/<teu-repo>/`, introduza o PIN (`1234`) e toque em **Conectar Monitor**. Verifique na app Android os contadores `host`, `srflx` e `relay` para confirmar imediatamente a autenticação TURN.

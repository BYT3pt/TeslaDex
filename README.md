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

1. **Wi-Fi P2P Local:** Ligue o Wi-Fi do Tesla ao Hotspot do Galaxy S26 Ultra (com dados móveis ativos no telemóvel apenas para abrir a página HTTPS do GitHub Pages e fazer o handshake inicial de ~2 KB no `0.peerjs.com`). Assim que o WebRTC negocia, os candidatos ICE locais (`Wi-Fi P2P`) assumem o transporte do vídeo 2K 60 FPS diretamente pelo Wi-Fi sem gastar dados móveis.
2. **Áudio Bluetooth:** Emparelhe o S26 Ultra ao Tesla por Bluetooth e selecione **Tesla Model 3** em **Definições do Samsung DeX → Saída de áudio** (ou **Saída de multimédia**).
3. **Ecrã Secundário DeX 2K:** Ative o ecrã virtual `2560×1440` via **SecondScreen + Shizuku** (ou ligue um **HDMI Dummy Plug** USB-C).
4. **Na App DeXLink (S26 Ultra):**
   - Defina o PIN de 4 dígitos (default `1234` → `dexlink-sender-1234`).
   - Selecione o **Display ID secundário**, escolha **2K (2560×1440)** e toque em **Iniciar Transmissão DeX** (escolha sempre **«Ecrã inteiro»** no diálogo do Android 14/15/16).
5. **No Browser do Tesla Model 3:**
   - Abra `https://<teu-utilizador>.github.io/<teu-repo>/`, introduza o PIN (`1234`) e toque em **Conectar Monitor**.
   - O vídeo WebRTC é descodificado num `<video>` oculto e desenhado em `<canvas>` a 60 FPS para não ser bloqueado em movimento (`Drive`), com Fullscreen, WakeLock e HUD auto-ocultável em 5 segundos.

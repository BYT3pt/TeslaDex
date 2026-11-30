# DeXLink — Samsung DeX 2K 60 FPS Local para Tesla Model 3

Sistema **100% local** (sem servidor externo e sem consumo de internet) para projetar o ecrã secundário **Samsung DeX** de um **Samsung Galaxy S26 Ultra** diretamente para o browser do **Tesla Model 3** através do **Hotspot Wi-Fi** do telemóvel.

## Arquitetura 100% Local (App Android Tudo-em-Um)

```text
.
├── app/
│   └── src/main/
│       ├── assets/web/                    # Cliente Web do Tesla servido pela própria app
│       │   ├── index.html                 # Zero <video>, Canvas 100vw×100vh (#000000)
│       │   ├── app.js                     # createImageBitmap + rAF + bitmap.close() + ping 15s
│       │   └── styles.css
│       └── java/com/example/
│           ├── MainActivity.kt            # UI Cockpit + MediaProjectionConfig (Android 14–16)
│           ├── data/
│           │   ├── DisplayMonitor.kt      # Deteção DisplayManager (DeX secundário)
│           │   ├── HotspotNetworkMonitor.kt # Deteção automática IPv4 do Hotspot Wi-Fi
│           │   └── StreamSettingsRepository.kt
│           ├── server/
│           │   ├── LocalStreamServer.kt   # Ktor Netty HTTP/WS (:8080) + HTTPS/WSS (:8443)
│           │   └── LocalKeyStoreManager.kt # Keystore PKCS12 local
│           ├── service/
│           │   └── ScreenCaptureService.kt # ForegroundService + 2K 60fps Drop-Frame JPEG
│           └── ui/
│               ├── DexStreamViewModel.kt
│               └── DexStreamScreen.kt
└── .github/workflows/build-apk.yml        # Compilação automática do APK (JDK 21)
```

---

## 1. Obter o APK (`DeXLink-debug-apk`)

### Opção A — GitHub Actions (Automático, sem Android Studio)
1. Faça push do repositório para o GitHub.
2. Abra o separador **Actions → Build DeXLink Debug APK**.
3. Descarregue o artefacto **`DeXLink-debug-apk`** (`app-debug.apk`) diretamente no Galaxy S26 Ultra e instale.

### Opção B — Android Studio
1. Abra a pasta raiz deste repositório no **Android Studio**.
2. Execute **Build → Build Bundle(s) / APK(s) → Build APK(s)** (`app/build/outputs/apk/debug/app-debug.apk`).

---

## 2. Como Usar no Carro (Zero Internet · Hotspot Wi-Fi)

1. **Hotspot Wi-Fi 5 GHz:** Ative o **Ponto de Acesso Móvel (Hotspot Wi-Fi)** no Samsung Galaxy S26 Ultra e ligue o Wi-Fi do **Tesla Model 3** a essa rede.
2. **Áudio Bluetooth no DeX:** Emparelhe o S26 Ultra ao Tesla por Bluetooth e selecione **Tesla Model 3** em **Definições do Samsung DeX → Saída de áudio** (ou barra de notificações → **Saída de multimédia**).
3. **Ecrã Secundário DeX 2K:** Ative o ecrã virtual `2560×1440` via **SecondScreen + Shizuku** (ou ligue um **HDMI Dummy Plug** USB-C).
4. **Na App DeXLink (S26 Ultra):**
   - Confirme o **Endereço para abrir no Tesla** detetado automaticamente (ex: `http://192.168.43.1:8080`).
   - Selecione o **Display ID secundário**, **2K (2560×1440)** e a qualidade JPEG (default **75%**).
   - Deixe o PIN vazio para ligação imediata (ou defina um PIN de 4–8 dígitos).
   - Toque em **Iniciar Servidor & Transmissão DeX** e escolha **«Ecrã inteiro»** no diálogo do Android 14/15/16.
5. **No Browser do Tesla Model 3:**
   - Abra o endereço local exibido na app (ex: `http://192.168.43.1:8080` — o WebSocket liga-se automaticamente ao mesmo protocolo e host sem bloqueio de Mixed Content).
   - O cliente web liga-se imediatamente em `<canvas>` 2K a ecrã inteiro (sem `<video>`), com HUD discreto (auto-hide em 5s), Fullscreen, WakeLock e `ping/pong` a cada 15 segundos.

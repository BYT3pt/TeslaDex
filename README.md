# DeXLink — Samsung DeX 2K 60 FPS para Tesla Model 3

Sistema monorepo completo de baixíssima latência para projetar o ecrã secundário **Samsung DeX** de um **Samsung Galaxy S26 Ultra** para o browser do **Tesla Model 3** — sem tags `<video>`, compatível em andamento, com TLS/WSS nativo e zero filas de latência.

## Estrutura do Repositório

```text
.
├── relay-server/          # Módulo 1: Servidor Relay Node.js + Express + ws (HTTPS/WSS)
│   ├── package.json
│   ├── server.js          # Encaminhamento binário com drop de backpressure (bufferedAmount > 0)
│   └── public/            # Módulo 2: Cliente Web Tesla (Zero <video>, Canvas + createImageBitmap)
│       ├── index.html
│       ├── app.js
│       └── styles.css
├── app/                   # Módulo 3: App Android Nativa em Kotlin + Jetpack Compose
│   └── src/main/
│       ├── AndroidManifest.xml
│       └── java/com/example/
│           ├── MainActivity.kt
│           ├── model/StreamConfig.kt
│           ├── data/DisplayMonitor.kt
│           ├── data/StreamSettingsRepository.kt
│           ├── service/ScreenCaptureService.kt
│           └── ui/
│               ├── DexStreamViewModel.kt
│               └── DexStreamScreen.kt
└── render.yaml            # Deploy automático (Blueprint) no Render
```

---

## 1. Subir o Servidor Relay no Render (HTTPS / WSS)

1. Faça push deste repositório para a sua conta GitHub.
2. Aceda a [render.com](https://render.com), clique em **New + → Web Service** (ou **Blueprint** para usar o `render.yaml` automaticamente).
3. Se escolher **Web Service** manualmente:
   - **Root Directory:** `relay-server`
   - **Build Command:** `npm install`
   - **Start Command:** `npm start`
   - **Health Check Path:** `/health`
4. Após o deploy, o Render gera um URL HTTPS automático, por exemplo:
   - **Browser do Tesla:** `https://meu-dex.onrender.com`
   - **App Android (WSS):** `wss://meu-dex.onrender.com`

---

## 2. Obter o APK (GitHub Actions ou Android Studio)

### Opção A — Compilação Automática no GitHub (sem Android Studio)
1. Após fazer push para o GitHub, abra o separador **Actions → Build DeXLink Debug APK**.
2. Abra a execução concluída e descarregue o artefacto **`DeXLink-debug-apk`** (`app-debug.apk`) diretamente no Galaxy S26 Ultra.

### Opção B — Compilar localmente no Android Studio
1. Abra a pasta raiz deste repositório diretamente no **Android Studio** (o módulo `:app` já está configurado com Gradle Kotlin DSL).
2. Aguarde a sincronização do Gradle (`Gradle Sync`).
3. Ligue o Samsung Galaxy S26 Ultra por USB (com Depuração USB ativa) ou gere o APK em **Build → Build Bundle(s) / APK(s) → Build APK(s)** (`app/build/outputs/apk/debug/app-debug.apk`).

---

## 3. Como Usar no Carro (S26 Ultra + Tesla Model 3)

1. **Áudio Bluetooth no DeX:** Emparelhe o Galaxy S26 Ultra ao Tesla por **Bluetooth nativo**. No telemóvel, abra **Definições do Samsung DeX → Saída de áudio** (ou deslize a barra de notificações → **Saída de multimédia**) e selecione **Tesla Model 3** para o áudio tocar nas colunas do carro.
2. **Ativar Samsung DeX 2K sem HDMI físico:** Ative o ecrã virtual `2560×1440` via **SecondScreen + Shizuku** (ou ligue um **HDMI Dummy Plug** com adaptador USB-C) para o `DisplayManager` expor o `Display ID` secundário.
3. **Na App DeXLink (S26 Ultra):**
   - Cole o URL WSS do Render (ex: `wss://meu-dex.onrender.com`) e escolha um PIN numérico (ex: `1234`).
   - Selecione o **Display ID secundário** na lista, escolha **2K (2560×1440)** e ajuste a qualidade JPEG (default **80%**).
   - Toque em **Iniciar Transmissão DeX**. No diálogo de permissão do Android 14/15/16, selecione sempre **«Ecrã inteiro»** (nunca «Uma única aplicação») para evitar ecrã preto no DeX.
4. **No Browser do Tesla Model 3:**
   - Abra `https://meu-dex.onrender.com`, introduza o mesmo PIN (`1234`) e toque em **Conectar Monitor**.
   - Pode abrir o browser do Tesla antes de iniciar o stream no telemóvel: o servidor envia `ws.ping()` a cada **25 segundos** para impedir o Render de fechar a ligação ociosa.
   - Toque em **Fullscreen** e **WakeLock**; o HUD no canto superior direito desaparece automaticamente ao fim de 5 segundos.

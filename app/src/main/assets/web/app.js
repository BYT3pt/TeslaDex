'use strict';

(() => {
  const HUD_HIDE_DELAY_MS = 5000;
  const PING_INTERVAL_MS = 15000; // 15s keep-alive ping/pong for Tesla browser
  const RECONNECT_BASE_MS = 500;
  const RECONNECT_MAX_MS = 3500;
  const STORAGE_PIN_KEY = 'dexlink_local_pin';

  const canvas = document.getElementById('dexCanvas');
  const ctx = canvas.getContext('2d', {
    alpha: false,
    desynchronized: true
  });

  const connectOverlay = document.getElementById('connectOverlay');
  const connectDesc = document.getElementById('connectDesc');
  const connectForm = document.getElementById('connectForm');
  const pinFieldGroup = document.getElementById('pinFieldGroup');
  const roomPinInput = document.getElementById('roomPinInput');
  const connectError = document.getElementById('connectError');
  const preFullscreenBtn = document.getElementById('preFullscreenBtn');
  const preWakeLockBtn = document.getElementById('preWakeLockBtn');

  const waitingOverlay = document.getElementById('waitingOverlay');
  const waitingSubtext = document.getElementById('waitingSubtext');

  const hud = document.getElementById('hud');
  const hudStatusDot = document.getElementById('hudStatusDot');
  const hudStatusText = document.getElementById('hudStatusText');
  const hudFps = document.getElementById('hudFps');
  const hudLatency = document.getElementById('hudLatency');
  const hudResWrap = document.getElementById('hudResWrap');
  const hudResolution = document.getElementById('hudResolution');
  const hudFullscreenBtn = document.getElementById('hudFullscreenBtn');
  const hudWakeLockBtn = document.getElementById('hudWakeLockBtn');
  const hudDisconnectBtn = document.getElementById('hudDisconnectBtn');

  let ws = null;
  let pinRequired = false;
  let activePin = '';
  let intentionallyDisconnected = true;
  let reconnectAttempts = 0;
  let reconnectTimer = null;
  let pingTimer = null;
  let hudHideTimer = null;
  let wakeLockSentinel = null;

  // High-performance GPU decode / rAF pipeline (latest-frame-wins, zero queue)
  let latestRawBuffer = null;
  let isDecoding = false;
  let readyBitmap = null;
  let hasDrawnFrame = false;
  let lastBitmapWidth = 0;
  let lastBitmapHeight = 0;

  // Real rendered FPS & latency metrics
  let renderedFramesThisSec = 0;
  let lastFpsTick = performance.now();
  let lastRttMs = null;
  let lastDecodeMs = 0;

  function syncCanvasSize() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const targetW = Math.max(1, Math.floor(window.innerWidth * dpr));
    const targetH = Math.max(1, Math.floor(window.innerHeight * dpr));
    if (canvas.width !== targetW || canvas.height !== targetH) {
      canvas.width = targetW;
      canvas.height = targetH;
      ctx.fillStyle = '#000000';
      ctx.fillRect(0, 0, canvas.width, canvas.height);
    }
  }

  function clearCanvas() {
    ctx.fillStyle = '#000000';
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    hasDrawnFrame = false;
  }

  async function pumpDecodeQueue() {
    if (isDecoding || !latestRawBuffer) return;

    isDecoding = true;
    const bufferToDecode = latestRawBuffer;
    latestRawBuffer = null;

    const t0 = performance.now();
    try {
      const blob = new Blob([bufferToDecode], { type: 'image/jpeg' });
      const bitmap = await createImageBitmap(blob);
      lastDecodeMs = Math.round(performance.now() - t0);

      if (readyBitmap) {
        readyBitmap.close();
      }
      readyBitmap = bitmap;
    } catch (_) {
      // Ignore corrupted partial frame
    } finally {
      isDecoding = false;
      if (latestRawBuffer) {
        pumpDecodeQueue();
      }
    }
  }

  function renderLoop(now) {
    if (readyBitmap) {
      const bitmap = readyBitmap;
      readyBitmap = null;

      try {
        const cw = canvas.width;
        const ch = canvas.height;
        const bw = bitmap.width;
        const bh = bitmap.height;

        if (bw !== lastBitmapWidth || bh !== lastBitmapHeight) {
          lastBitmapWidth = bw;
          lastBitmapHeight = bh;
          hudResolution.textContent = `${bw}×${bh}`;
          hudResWrap.classList.remove('hidden');
          ctx.fillStyle = '#000000';
          ctx.fillRect(0, 0, cw, ch);
        }

        const scale = Math.min(cw / bw, ch / bh);
        const drawW = Math.round(bw * scale);
        const drawH = Math.round(bh * scale);
        const offsetX = Math.floor((cw - drawW) * 0.5);
        const offsetY = Math.floor((ch - drawH) * 0.5);

        ctx.imageSmoothingEnabled = true;
        ctx.imageSmoothingQuality = 'high';
        ctx.drawImage(bitmap, offsetX, offsetY, drawW, drawH);

        renderedFramesThisSec += 1;

        if (!hasDrawnFrame) {
          hasDrawnFrame = true;
          waitingOverlay.classList.add('hidden');
          setHudState('live', 'LOCAL 2K');
          scheduleHudAutoHide();
        }
      } finally {
        // Mandatory GPU bitmap release to prevent memory leaks in Tesla Chromium
        bitmap.close();
      }
    }

    if (now - lastFpsTick >= 1000) {
      const elapsedSec = (now - lastFpsTick) / 1000;
      const realFps = Math.round(renderedFramesThisSec / elapsedSec);
      hudFps.textContent = `${realFps} FPS`;
      renderedFramesThisSec = 0;
      lastFpsTick = now;

      if (lastRttMs !== null) {
        const estimatedLatency = Math.max(1, Math.round(lastRttMs / 2) + lastDecodeMs);
        hudLatency.textContent = `${estimatedLatency} ms`;
      } else if (hasDrawnFrame) {
        hudLatency.textContent = `${Math.max(1, lastDecodeMs)} ms`;
      }
    }

    requestAnimationFrame(renderLoop);
  }

  function setHudState(mode, label) {
    hudStatusText.textContent = label;
    hudStatusDot.classList.remove('status-live', 'status-wait', 'status-offline');
    if (mode === 'live') {
      hudStatusDot.classList.add('status-live');
    } else if (mode === 'wait') {
      hudStatusDot.classList.add('status-wait');
    } else {
      hudStatusDot.classList.add('status-offline');
    }
  }

  function revealHud() {
    if (intentionallyDisconnected) return;
    hud.classList.remove('hidden');
    hud.classList.remove('hud-faded');
    scheduleHudAutoHide();
  }

  function scheduleHudAutoHide() {
    clearTimeout(hudHideTimer);
    if (intentionallyDisconnected) return;
    hudHideTimer = setTimeout(() => {
      if (hasDrawnFrame) {
        hud.classList.add('hud-faded');
      }
    }, HUD_HIDE_DELAY_MS);
  }

  async function toggleFullscreen() {
    try {
      if (!document.fullscreenElement) {
        await document.documentElement.requestFullscreen();
      } else {
        await document.exitFullscreen();
      }
    } catch (_) {
      // Ignore if unsupported
    }
    updateToolButtonStates();
  }

  async function requestWakeLock() {
    if (!('wakeLock' in navigator)) return false;
    try {
      wakeLockSentinel = await navigator.wakeLock.request('screen');
      wakeLockSentinel.addEventListener('release', () => {
        wakeLockSentinel = null;
        updateToolButtonStates();
      });
      updateToolButtonStates();
      return true;
    } catch (_) {
      updateToolButtonStates();
      return false;
    }
  }

  async function toggleWakeLock() {
    if (wakeLockSentinel) {
      try {
        await wakeLockSentinel.release();
      } catch (_) {
        // Ignore
      }
      wakeLockSentinel = null;
      updateToolButtonStates();
    } else {
      await requestWakeLock();
    }
  }

  function updateToolButtonStates() {
    const isFs = Boolean(document.fullscreenElement);
    const isWl = Boolean(wakeLockSentinel);
    const wlSupported = 'wakeLock' in navigator;

    preFullscreenBtn.classList.toggle('active', isFs);
    hudFullscreenBtn.classList.toggle('active', isFs);
    preWakeLockBtn.classList.toggle('active', isWl);
    hudWakeLockBtn.classList.toggle('active', isWl);

    if (!wlSupported) {
      preWakeLockBtn.textContent = 'WakeLock Indisponível';
      hudWakeLockBtn.textContent = 'WakeLock N/D';
    } else {
      preWakeLockBtn.textContent = isWl ? 'Ecrã Ativo: ON' : 'Manter Ecrã Ativo';
      hudWakeLockBtn.textContent = isWl ? 'WakeLock ON' : 'WakeLock';
    }
  }

  // Always match current page protocol (http -> ws, https -> wss) & host automatically
  function buildLocalWebSocketUrl(pin) {
    const wsProtocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const query = pin ? `?pin=${encodeURIComponent(pin)}` : '';
    return `${wsProtocol}//${window.location.host}/ws${query}`;
  }

  function stopTimers() {
    clearInterval(pingTimer);
    pingTimer = null;
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }

  function sendPing(socket) {
    if (socket && socket.readyState === WebSocket.OPEN) {
      try {
        socket.send(JSON.stringify({ type: 'ping', ts: performance.now() }));
      } catch (_) {
        // Ignore
      }
    }
  }

  function connectSocket() {
    if (intentionallyDisconnected) return;

    stopTimers();
    setHudState('wait', reconnectAttempts > 0 ? 'A RECONECTAR' : 'A LIGAR');

    const socket = new WebSocket(buildLocalWebSocketUrl(activePin));
    socket.binaryType = 'arraybuffer';
    ws = socket;

    socket.addEventListener('open', () => {
      reconnectAttempts = 0;
      setHudState(hasDrawnFrame ? 'live' : 'wait', hasDrawnFrame ? 'LOCAL 2K' : 'LIGADO');
      waitingSubtext.textContent = 'Ligado ao Hotspot do Galaxy S26 Ultra. A aguardar imagem do DeX…';

      // Measure initial RTT right away, then keep-alive ping/pong every 15 seconds
      setTimeout(() => sendPing(socket), 600);
      pingTimer = setInterval(() => sendPing(socket), PING_INTERVAL_MS);
    });

    socket.addEventListener('message', (event) => {
      if (event.data instanceof ArrayBuffer) {
        latestRawBuffer = event.data;
        pumpDecodeQueue();
        return;
      }

      if (typeof event.data === 'string') {
        try {
          const msg = JSON.parse(event.data);
          if (msg.type === 'pong' && typeof msg.ts === 'number') {
            lastRttMs = Math.max(1, Math.round(performance.now() - msg.ts));
          } else if (msg.type === 'server_meta' && msg.width > 0 && msg.height > 0) {
            hudResolution.textContent = `${msg.width}×${msg.height}`;
            hudResWrap.classList.remove('hidden');
          }
        } catch (_) {
          // Ignore malformed control payload
        }
      }
    });

    socket.addEventListener('close', (event) => {
      if (ws !== socket) return;
      stopTimers();

      if (intentionallyDisconnected) return;

      if (event.code === 4001) {
        disconnectToOverlay('PIN incorreto. Verifique o PIN na app DeXLink do telemóvel.');
        return;
      }

      // Silent auto-reconnect on local Wi-Fi hiccups
      setHudState('offline', 'A RECONECTAR');
      const delay = Math.min(RECONNECT_BASE_MS * Math.pow(1.6, reconnectAttempts), RECONNECT_MAX_MS);
      reconnectAttempts += 1;
      reconnectTimer = setTimeout(connectSocket, delay);
    });

    socket.addEventListener('error', () => {
      try {
        socket.close();
      } catch (_) {
        // Ignore
      }
    });
  }

  function startSession(pin) {
    activePin = (pin || '').replace(/\D/g, '').trim();
    intentionallyDisconnected = false;
    reconnectAttempts = 0;
    lastRttMs = null;
    lastBitmapWidth = 0;
    lastBitmapHeight = 0;

    if (activePin) {
      try {
        localStorage.setItem(STORAGE_PIN_KEY, activePin);
      } catch (_) {
        // Ignore
      }
    }

    connectError.classList.add('hidden');
    connectOverlay.classList.add('hidden');
    waitingOverlay.classList.remove('hidden');
    hud.classList.remove('hidden');
    hud.classList.remove('hud-faded');
    clearCanvas();

    requestWakeLock();
    connectSocket();
    scheduleHudAutoHide();
  }

  function disconnectToOverlay(errorMessage) {
    intentionallyDisconnected = true;
    stopTimers();
    clearTimeout(hudHideTimer);

    if (ws) {
      try {
        ws.close(1000, 'Viewer disconnected');
      } catch (_) {
        // Ignore
      }
      ws = null;
    }

    latestRawBuffer = null;
    if (readyBitmap) {
      readyBitmap.close();
      readyBitmap = null;
    }

    clearCanvas();
    waitingOverlay.classList.add('hidden');
    hud.classList.add('hidden');
    hudResWrap.classList.add('hidden');
    connectOverlay.classList.remove('hidden');

    if (errorMessage) {
      connectError.textContent = errorMessage;
      connectError.classList.remove('hidden');
    } else {
      connectError.classList.add('hidden');
    }
  }

  connectForm.addEventListener('submit', (event) => {
    event.preventDefault();
    const cleaned = roomPinInput.value.replace(/\D/g, '').trim();
    roomPinInput.value = cleaned;

    if (pinRequired && cleaned.length < 4) {
      connectError.textContent = 'Introduza o PIN numérico definido no telemóvel.';
      connectError.classList.remove('hidden');
      return;
    }

    startSession(cleaned);
  });

  roomPinInput.addEventListener('input', () => {
    roomPinInput.value = roomPinInput.value.replace(/\D/g, '');
  });

  preFullscreenBtn.addEventListener('click', toggleFullscreen);
  hudFullscreenBtn.addEventListener('click', () => {
    toggleFullscreen();
    scheduleHudAutoHide();
  });

  preWakeLockBtn.addEventListener('click', toggleWakeLock);
  hudWakeLockBtn.addEventListener('click', () => {
    toggleWakeLock();
    scheduleHudAutoHide();
  });

  hudDisconnectBtn.addEventListener('click', () => disconnectToOverlay(''));

  ['pointerdown', 'touchstart', 'mousemove'].forEach((evt) => {
    window.addEventListener(evt, revealHud, { passive: true });
  });

  document.addEventListener('fullscreenchange', updateToolButtonStates);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible' && !intentionallyDisconnected && !wakeLockSentinel) {
      requestWakeLock();
    }
  });

  window.addEventListener('resize', syncCanvasSize);

  async function bootstrap() {
    syncCanvasSize();
    updateToolButtonStates();
    requestAnimationFrame(renderLoop);

    try {
      const savedPin = localStorage.getItem(STORAGE_PIN_KEY);
      if (savedPin) roomPinInput.value = savedPin;
    } catch (_) {
      // Ignore
    }

    // Query local Ktor server to know if PIN is required or direct immediate connection is enabled
    try {
      const res = await fetch('/api/info', { cache: 'no-store' });
      if (res.ok) {
        const info = await res.json();
        pinRequired = Boolean(info.pinRequired);
        if (!pinRequired) {
          pinFieldGroup.classList.add('hidden');
          connectDesc.textContent = 'Ligação direta ativa na rede local do Galaxy S26 Ultra.';
          // Immediate zero-friction connection when no PIN is configured
          startSession('');
          return;
        }
      }
    } catch (_) {
      // Fallback to showing connect overlay
    }

    connectOverlay.classList.remove('hidden');
  }

  bootstrap();
})();

'use strict';

(() => {
  const PIN_REGEX = /^[0-9]{4,8}$/;
  const HUD_HIDE_DELAY_MS = 5000;
  const PING_INTERVAL_MS = 2000;
  const RECONNECT_BASE_MS = 500;
  const RECONNECT_MAX_MS = 4000;
  const STORAGE_PIN_KEY = 'dexlink_last_room_pin';

  // DOM Elements
  const canvas = document.getElementById('dexCanvas');
  const ctx = canvas.getContext('2d', {
    alpha: false,
    desynchronized: true
  });

  const connectOverlay = document.getElementById('connectOverlay');
  const connectForm = document.getElementById('connectForm');
  const roomPinInput = document.getElementById('roomPinInput');
  const connectError = document.getElementById('connectError');
  const preFullscreenBtn = document.getElementById('preFullscreenBtn');
  const preWakeLockBtn = document.getElementById('preWakeLockBtn');

  const waitingOverlay = document.getElementById('waitingOverlay');
  const waitingRoomPin = document.getElementById('waitingRoomPin');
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

  // Stream & rendering state
  let ws = null;
  let activeRoomPin = '';
  let intentionallyDisconnected = true;
  let reconnectAttempts = 0;
  let reconnectTimer = null;
  let pingTimer = null;
  let hudHideTimer = null;
  let wakeLockSentinel = null;

  // High-performance GPU decode / rAF pipeline state
  let latestRawBuffer = null;
  let isDecoding = false;
  let readyBitmap = null;
  let hasDrawnFrame = false;
  let lastBitmapWidth = 0;
  let lastBitmapHeight = 0;

  // Real FPS & latency telemetry
  let renderedFramesThisSec = 0;
  let lastFpsTick = performance.now();
  let lastRttMs = null;
  let lastDecodeMs = 0;

  // Resize canvas backing buffer cleanly to match viewport crispness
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

  // Async GPU decode pipeline: always decode only the newest frame, never queue stale frames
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

      // If an older decoded bitmap was never presented by rAF, close it immediately to prevent leaks
      if (readyBitmap) {
        readyBitmap.close();
      }
      readyBitmap = bitmap;
    } catch (_) {
      // Malformed or truncated frame dropped silently
    } finally {
      isDecoding = false;
      if (latestRawBuffer) {
        pumpDecodeQueue();
      }
    }
  }

  // Main 60Hz+ render loop bound to display VSync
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
          // Clear letterbox bars when source resolution changes
          ctx.fillStyle = '#000000';
          ctx.fillRect(0, 0, cw, ch);
        }

        // Aspect-ratio-preserving crisp fit (no stretch on Tesla screen)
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
          setHudState('live', 'EM DIRETO');
          scheduleHudAutoHide();
        }
      } finally {
        // MANDATORY: release GPU texture memory immediately after drawImage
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

  // Fullscreen management
  async function toggleFullscreen() {
    try {
      if (!document.fullscreenElement) {
        await document.documentElement.requestFullscreen();
      } else {
        await document.exitFullscreen();
      }
    } catch (_) {
      // Some car browser builds handle fullscreen natively via theatre/URL bar
    }
    updateToolButtonStates();
  }

  // Screen Wake Lock API (keeps Tesla display awake if supported)
  async function requestWakeLock() {
    if (!('wakeLock' in navigator)) {
      return false;
    }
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

  function buildWebSocketUrl(roomPin) {
    const wsProtocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    return `${wsProtocol}//${window.location.host}/?role=viewer&room=${encodeURIComponent(roomPin)}`;
  }

  function stopTimers() {
    clearInterval(pingTimer);
    pingTimer = null;
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }

  function connectSocket() {
    if (intentionallyDisconnected || !activeRoomPin) return;

    stopTimers();
    setHudState('wait', reconnectAttempts > 0 ? 'A RECONECTAR' : 'A LIGAR');

    const url = buildWebSocketUrl(activeRoomPin);
    const socket = new WebSocket(url);
    socket.binaryType = 'arraybuffer';
    ws = socket;

    socket.addEventListener('open', () => {
      reconnectAttempts = 0;
      setHudState(hasDrawnFrame ? 'live' : 'wait', hasDrawnFrame ? 'EM DIRETO' : 'AGUARDAR DEX');
      waitingSubtext.textContent = 'A aguardar sinal 2K do Samsung DeX no Galaxy S26 Ultra…';

      pingTimer = setInterval(() => {
        if (socket.readyState === WebSocket.OPEN) {
          socket.send(JSON.stringify({ type: 'ping', ts: performance.now() }));
        }
      }, PING_INTERVAL_MS);
    });

    socket.addEventListener('message', (event) => {
      if (event.data instanceof ArrayBuffer) {
        // Keep only the newest frame buffer; previous unread buffer is dropped immediately
        latestRawBuffer = event.data;
        pumpDecodeQueue();
        return;
      }

      if (typeof event.data === 'string') {
        try {
          const msg = JSON.parse(event.data);
          if (msg.type === 'pong' && typeof msg.ts === 'number') {
            lastRttMs = Math.max(1, Math.round(performance.now() - msg.ts));
          } else if (msg.type === 'room_status') {
            if (!msg.senderOnline) {
              hasDrawnFrame = false;
              waitingOverlay.classList.remove('hidden');
              waitingSubtext.textContent = 'A aguardar transmissão da app DeXLink no telemóvel…';
              setHudState('wait', 'AGUARDAR DEX');
              hudFps.textContent = '0 FPS';
              revealHud();
            } else if (msg.senderMeta && msg.senderMeta.width > 0) {
              hudResolution.textContent = `${msg.senderMeta.width}×${msg.senderMeta.height}`;
              hudResWrap.classList.remove('hidden');
            }
          }
        } catch (_) {
          // Ignore invalid JSON
        }
      }
    });

    socket.addEventListener('close', (event) => {
      if (ws !== socket) return;
      stopTimers();

      if (intentionallyDisconnected) return;

      if (event.code === 4001) {
        disconnectToPinScreen('PIN da sala rejeitado pelo servidor.');
        return;
      }

      // Silent auto-reconnect for cellular/LTE fluctuations in Tesla Model 3
      setHudState('offline', 'A RECONECTAR');
      const delay = Math.min(RECONNECT_BASE_MS * Math.pow(1.7, reconnectAttempts), RECONNECT_MAX_MS);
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

  function startSession(roomPin) {
    activeRoomPin = roomPin;
    intentionallyDisconnected = false;
    reconnectAttempts = 0;
    lastRttMs = null;
    lastBitmapWidth = 0;
    lastBitmapHeight = 0;

    try {
      localStorage.setItem(STORAGE_PIN_KEY, roomPin);
    } catch (_) {
      // Ignore storage restriction
    }

    connectError.classList.add('hidden');
    connectOverlay.classList.add('hidden');
    waitingRoomPin.textContent = roomPin;
    waitingOverlay.classList.remove('hidden');
    hud.classList.remove('hidden');
    hud.classList.remove('hud-faded');
    clearCanvas();

    requestWakeLock();
    connectSocket();
    scheduleHudAutoHide();
  }

  function disconnectToPinScreen(errorMessage) {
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

  // Form submit
  connectForm.addEventListener('submit', (event) => {
    event.preventDefault();
    const cleanedPin = roomPinInput.value.replace(/\D/g, '').trim();
    roomPinInput.value = cleanedPin;

    if (!PIN_REGEX.test(cleanedPin)) {
      connectError.textContent = 'Introduza um PIN numérico entre 4 e 8 dígitos.';
      connectError.classList.remove('hidden');
      return;
    }

    startSession(cleanedPin);
  });

  // Restrict PIN input to digits only
  roomPinInput.addEventListener('input', () => {
    roomPinInput.value = roomPinInput.value.replace(/\D/g, '');
  });

  // Button listeners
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

  hudDisconnectBtn.addEventListener('click', () => disconnectToPinScreen(''));

  // Tap/pointer reveals HUD for 5s without sending any touch events upstream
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

  // Restore saved PIN & initialize render loop
  try {
    const savedPin = localStorage.getItem(STORAGE_PIN_KEY);
    if (savedPin && PIN_REGEX.test(savedPin)) {
      roomPinInput.value = savedPin;
    }
  } catch (_) {
    // Ignore
  }

  syncCanvasSize();
  updateToolButtonStates();
  requestAnimationFrame(renderLoop);
})();

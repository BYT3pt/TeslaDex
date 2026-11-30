'use strict';

(() => {
  const MQTT_BROKER_URL = 'wss://broker.emqx.io:8084/mqtt';
  const PIN_REGEX = /^[0-9]{4}$/;
  const HUD_HIDE_DELAY_MS = 5000;
  const RECONNECT_INTERVAL_MS = 3000;
  const MQTT_KEEPALIVE_SEC = 10;
  const STORAGE_PIN_KEY = 'dexlink_webrtc_pin';

  // Free public STUN servers only (zero accounts, direct WebRTC P2P)
  const FREE_STUN_SERVERS = [
    { urls: 'stun:stun.l.google.com:19302' },
    { urls: 'stun:stun1.l.google.com:19302' },
    { urls: 'stun:stun.cloudflare.com:3478' }
  ];

  const hiddenVideo = document.getElementById('hiddenStreamVideo');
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
  const waitingPinText = document.getElementById('waitingPinText');
  const waitingSubtext = document.getElementById('waitingSubtext');
  const waitingIceDiag = document.getElementById('waitingIceDiag');

  const hud = document.getElementById('hud');
  const hudStatusDot = document.getElementById('hudStatusDot');
  const hudStatusText = document.getElementById('hudStatusText');
  const hudIceState = document.getElementById('hudIceState');
  const hudFps = document.getElementById('hudFps');
  const hudResWrap = document.getElementById('hudResWrap');
  const hudResolution = document.getElementById('hudResolution');
  const hudFullscreenBtn = document.getElementById('hudFullscreenBtn');
  const hudWakeLockBtn = document.getElementById('hudWakeLockBtn');
  const hudDisconnectBtn = document.getElementById('hudDisconnectBtn');

  let mqttClient = null;
  let viewerClientId = '';
  let mediaPc = null;
  let activePin = '';
  let activeSessionId = '';
  let senderStatus = 'unknown';
  let lastHandledOfferSeq = 0;
  let remoteDescSet = false;
  let pendingIceCandidates = [];
  let seenRemoteCandidates = new Set();

  let localCandidateCounts = { host: 0, srflx: 0 };
  let lastIceState = 'new';
  let lastIceDetail = 'STUN P2P';

  let intentionallyDisconnected = true;
  let retryTimer = null;
  let disconnectGraceTimer = null;
  let libraryWaitTimer = null;
  let hudHideTimer = null;
  let wakeLockSentinel = null;

  // Canvas render & real decoded FPS tracking
  let hasLiveVideo = false;
  let lastVideoWidth = 0;
  let lastVideoHeight = 0;
  let lastDecodedTotalFrames = 0;
  let lastVideoTime = -1;
  let fallbackFramesThisSec = 0;
  let lastFpsTick = performance.now();

  function topicsForPin(pin) {
    const base = `tesladex/${pin}`;
    return {
      base,
      status: `${base}/status`,
      viewerReady: `${base}/viewer-ready`,
      offer: `${base}/offer`,
      answer: `${base}/answer`,
      iceSender: `${base}/ice-sender`,
      iceViewer: `${base}/ice-viewer`
    };
  }

  function safeJsonParse(raw) {
    try {
      return JSON.parse(raw);
    } catch (_) {
      return null;
    }
  }

  function extractCandidateType(candidateSdp) {
    if (!candidateSdp || typeof candidateSdp !== 'string') return '';
    const tokens = candidateSdp.trim().split(/\s+/);
    const idx = tokens.indexOf('typ');
    return idx >= 0 && idx + 1 < tokens.length ? tokens[idx + 1].toLowerCase() : '';
  }

  function formatCandidateSummary() {
    const { host, srflx } = localCandidateCounts;
    if (host + srflx === 0) return '';
    return `H:${host} S:${srflx}`;
  }

  function updateIceDiag(iceState, detail) {
    lastIceState = iceState || lastIceState;
    if (typeof detail === 'string') {
      lastIceDetail = detail;
    }
    const candSummary = formatCandidateSummary();
    const parts = [`ICE: ${lastIceState}`];
    if (lastIceDetail) parts.push(lastIceDetail);
    if (candSummary) parts.push(candSummary);
    const text = parts.join(' · ');
    hudIceState.textContent = text;
    waitingIceDiag.textContent = text;
  }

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
    hasLiveVideo = false;
    lastVideoWidth = 0;
    lastVideoHeight = 0;
  }

  function renderLoop(now) {
    if (
      !intentionallyDisconnected &&
      hiddenVideo.srcObject &&
      hiddenVideo.readyState >= 2 &&
      hiddenVideo.videoWidth > 0 &&
      hiddenVideo.videoHeight > 0
    ) {
      const vw = hiddenVideo.videoWidth;
      const vh = hiddenVideo.videoHeight;
      const cw = canvas.width;
      const ch = canvas.height;

      if (vw !== lastVideoWidth || vh !== lastVideoHeight) {
        lastVideoWidth = vw;
        lastVideoHeight = vh;
        hudResolution.textContent = `${vw}×${vh}`;
        hudResWrap.classList.remove('hidden');
        ctx.fillStyle = '#000000';
        ctx.fillRect(0, 0, cw, ch);
      }

      const scale = Math.min(cw / vw, ch / vh);
      const drawW = Math.round(vw * scale);
      const drawH = Math.round(vh * scale);
      const offsetX = Math.floor((cw - drawW) * 0.5);
      const offsetY = Math.floor((ch - drawH) * 0.5);

      ctx.imageSmoothingEnabled = true;
      ctx.imageSmoothingQuality = 'high';
      ctx.drawImage(hiddenVideo, offsetX, offsetY, drawW, drawH);

      if (hiddenVideo.currentTime !== lastVideoTime) {
        lastVideoTime = hiddenVideo.currentTime;
        fallbackFramesThisSec += 1;
      }

      if (!hasLiveVideo) {
        hasLiveVideo = true;
        waitingOverlay.classList.add('hidden');
        setHudState('live', 'EM DIRETO');
        scheduleHudAutoHide();
      }
    }

    if (now - lastFpsTick >= 1000) {
      const elapsedSec = (now - lastFpsTick) / 1000;
      let realFps = 0;
      if (hasLiveVideo && typeof hiddenVideo.getVideoPlaybackQuality === 'function') {
        const quality = hiddenVideo.getVideoPlaybackQuality();
        const delta = Math.max(0, quality.totalVideoFrames - lastDecodedTotalFrames);
        lastDecodedTotalFrames = quality.totalVideoFrames;
        realFps = Math.round(delta / elapsedSec);
      } else if (hasLiveVideo) {
        realFps = Math.round(fallbackFramesThisSec / elapsedSec);
      }
      fallbackFramesThisSec = 0;
      lastFpsTick = now;
      hudFps.textContent = `${realFps} FPS`;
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
      if (hasLiveVideo) {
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

  function clearTimers() {
    clearTimeout(retryTimer);
    retryTimer = null;
    clearTimeout(disconnectGraceTimer);
    disconnectGraceTimer = null;
    clearTimeout(libraryWaitTimer);
    libraryWaitTimer = null;
  }

  function createSessionId() {
    return `s_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`;
  }

  function closeMediaPeerConnection() {
    remoteDescSet = false;
    pendingIceCandidates = [];
    seenRemoteCandidates = new Set();
    lastHandledOfferSeq = 0;
    localCandidateCounts = { host: 0, srflx: 0 };

    if (mediaPc) {
      try {
        mediaPc.ontrack = null;
        mediaPc.onicecandidate = null;
        mediaPc.oniceconnectionstatechange = null;
        mediaPc.close();
      } catch (_) {
        // Ignore
      }
      mediaPc = null;
    }
    if (hiddenVideo.srcObject) {
      hiddenVideo.srcObject.getTracks().forEach((t) => t.stop());
      hiddenVideo.srcObject = null;
    }
    hasLiveVideo = false;
    lastDecodedTotalFrames = 0;
  }

  function publishMqttJson(topic, payloadObj) {
    if (intentionallyDisconnected || !mqttClient || !mqttClient.connected) return false;
    try {
      mqttClient.publish(topic, JSON.stringify(payloadObj), { qos: 0, retain: false });
      return true;
    } catch (_) {
      return false;
    }
  }

  function isStreamHealthy() {
    return Boolean(
      hasLiveVideo &&
      mediaPc &&
      (mediaPc.iceConnectionState === 'connected' || mediaPc.iceConnectionState === 'completed')
    );
  }

  async function detectActiveIceRoute(pc) {
    try {
      const stats = await pc.getStats();
      let selectedPair = null;
      const locals = new Map();

      stats.forEach((stat) => {
        if (stat.type === 'candidate-pair' && stat.state === 'succeeded' && stat.nominated) {
          selectedPair = stat;
        } else if (stat.type === 'local-candidate') {
          locals.set(stat.id, stat.candidateType);
        }
      });

      if (selectedPair) {
        const localType = locals.get(selectedPair.localCandidateId);
        if (localType === 'host') return 'Wi-Fi P2P';
        if (localType === 'srflx' || localType === 'prflx') return 'STUN P2P';
      }
    } catch (_) {
      // Ignore
    }
    return '';
  }

  function createMediaPeerConnection(sessionId) {
    closeMediaPeerConnection();
    const topics = topicsForPin(activePin);

    const pc = new RTCPeerConnection({
      iceServers: FREE_STUN_SERVERS,
      iceTransportPolicy: 'all',
      iceCandidatePoolSize: 4
    });
    mediaPc = pc;
    remoteDescSet = false;
    pendingIceCandidates = [];
    seenRemoteCandidates = new Set();
    localCandidateCounts = { host: 0, srflx: 0 };

    updateIceDiag('new', 'STUN P2P');

    pc.ontrack = (event) => {
      if (mediaPc !== pc || intentionallyDisconnected) return;
      const stream = (event.streams && event.streams[0]) || new MediaStream([event.track]);
      hiddenVideo.srcObject = stream;
      const playPromise = hiddenVideo.play();
      if (playPromise && typeof playPromise.catch === 'function') {
        playPromise.catch(() => {
          // Muted autoplay resumes automatically
        });
      }
      clearTimeout(retryTimer);
    };

    pc.onicecandidate = (event) => {
      if (mediaPc !== pc || intentionallyDisconnected || !event.candidate) return;
      const c = event.candidate;
      const candType = extractCandidateType(c.candidate);
      if (candType === 'host') localCandidateCounts.host += 1;
      else if (candType === 'srflx' || candType === 'prflx') localCandidateCounts.srflx += 1;
      updateIceDiag(pc.iceConnectionState || lastIceState, lastIceDetail);

      publishMqttJson(topics.iceViewer, {
        sessionId,
        candidate: c.candidate,
        sdpMid: c.sdpMid != null ? c.sdpMid : '0',
        sdpMLineIndex: typeof c.sdpMLineIndex === 'number' ? c.sdpMLineIndex : 0
      });
    };

    pc.oniceconnectionstatechange = async () => {
      if (mediaPc !== pc || intentionallyDisconnected) return;
      const iceState = pc.iceConnectionState;

      if (iceState === 'connected' || iceState === 'completed') {
        clearTimeout(disconnectGraceTimer);
        disconnectGraceTimer = null;
        clearTimeout(retryTimer);
        const route = await detectActiveIceRoute(pc);
        updateIceDiag(iceState, route || 'STUN P2P');
        setHudState('live', route ? `EM DIRETO · ${route}` : 'EM DIRETO');
      } else if (iceState === 'checking' || iceState === 'new') {
        updateIceDiag(iceState, 'STUN P2P');
        setHudState('wait', 'ICE CHECKING');
      } else if (iceState === 'failed') {
        clearTimeout(disconnectGraceTimer);
        updateIceDiag('failed', 'STUN P2P');
        handleStreamLost(`ICE falhou. A reconectar automaticamente à sala ${activePin}…`);
      } else if (iceState === 'disconnected') {
        updateIceDiag('disconnected', 'STUN P2P');
        setHudState('wait', 'A RECONECTAR');
        clearTimeout(disconnectGraceTimer);
        disconnectGraceTimer = setTimeout(() => {
          if (!intentionallyDisconnected && mediaPc === pc && pc.iceConnectionState === 'disconnected') {
            handleStreamLost(`ICE desconectado. A reconectar à sala ${activePin}…`);
          }
        }, RECONNECT_INTERVAL_MS);
      } else if (iceState === 'closed') {
        clearTimeout(disconnectGraceTimer);
        updateIceDiag('closed', 'STUN P2P');
        handleStreamLost(`Ligação encerrada. A reconectar à sala ${activePin}…`);
      }
    };
  }

  function startHandshakeToSender() {
    if (intentionallyDisconnected || isStreamHealthy()) return;
    if (!mqttClient || !mqttClient.connected) return;

    const topics = topicsForPin(activePin);
    activeSessionId = createSessionId();
    lastHandledOfferSeq = 0;

    createMediaPeerConnection(activeSessionId);

    waitingSubtext.textContent =
      senderStatus === 'online'
        ? `Galaxy S26 Ultra online (${topics.base}). A pedir oferta 2K…`
        : `A aguardar Galaxy S26 Ultra em ${topics.base}…`;
    setHudState('wait', 'A LIGAR DEX');
    updateIceDiag('new', 'STUN P2P');

    publishMqttJson(topics.viewerReady, {
      viewerId: viewerClientId,
      sessionId: activeSessionId
    });

    scheduleHandshakeRetry();
  }

  function scheduleHandshakeRetry(delayMs = RECONNECT_INTERVAL_MS) {
    clearTimeout(retryTimer);
    if (intentionallyDisconnected || isStreamHealthy()) return;

    retryTimer = setTimeout(() => {
      if (intentionallyDisconnected || isStreamHealthy()) return;
      if (!mqttClient || !mqttClient.connected) {
        scheduleHandshakeRetry(RECONNECT_INTERVAL_MS);
        return;
      }
      // Give active ICE checking one extra cycle before forcing a new handshake
      if (mediaPc && mediaPc.iceConnectionState === 'checking' && lastHandledOfferSeq > 0) {
        scheduleHandshakeRetry(RECONNECT_INTERVAL_MS);
        return;
      }
      startHandshakeToSender();
    }, delayMs);
  }

  /**
   * Handles both initial SDP Offers and in-place ICE-restart SDP Offers from Android,
   * flushing queued `pendingIceCandidates` strictly AFTER `setRemoteDescription` resolves.
   */
  async function handleIncomingOffer(msg) {
    if (intentionallyDisconnected || !msg || !msg.sdp) return;
    const sessionId = msg.sessionId || activeSessionId;
    if (activeSessionId && sessionId !== activeSessionId) return;

    const offerSeq = Number(msg.offerSeq || 1);
    const isIceRestart = Boolean(msg.iceRestart);
    if (offerSeq <= lastHandledOfferSeq) return;
    lastHandledOfferSeq = offerSeq;

    if (!mediaPc) {
      activeSessionId = sessionId || createSessionId();
      createMediaPeerConnection(activeSessionId);
    }
    const pc = mediaPc;
    if (!pc) return;

    if (isIceRestart) {
      clearTimeout(disconnectGraceTimer);
      setHudState('wait', 'ICE RESTART');
      updateIceDiag('checking', 'restart');
    } else {
      waitingSubtext.textContent = 'Oferta 2K recebida. A negociar candidatos ICE…';
      updateIceDiag('checking', 'STUN P2P');
    }

    const topics = topicsForPin(activePin);

    try {
      await pc.setRemoteDescription({ type: 'offer', sdp: msg.sdp });
      remoteDescSet = true;

      const queued = pendingIceCandidates.slice();
      pendingIceCandidates = [];
      for (const candidateInit of queued) {
        try {
          await pc.addIceCandidate(candidateInit);
        } catch (_) {
          // Ignore stale candidate
        }
      }

      const answer = await pc.createAnswer();
      await pc.setLocalDescription(answer);

      publishMqttJson(topics.answer, {
        sessionId: activeSessionId,
        offerSeq,
        sdp: answer.sdp
      });
    } catch (_) {
      handleStreamLost(`Erro SDP. A reconectar à sala ${activePin}…`);
    }
  }

  async function handleIncomingRemoteIceCandidate(msg) {
    if (intentionallyDisconnected || !msg) return;
    const sessionId = msg.sessionId || activeSessionId;
    if (activeSessionId && sessionId !== activeSessionId) return;

    const candidateStr = typeof msg.candidate === 'string'
      ? msg.candidate
      : (msg.candidate && msg.candidate.candidate) || '';
    if (!candidateStr) return;

    const sdpMid = msg.sdpMid != null
      ? msg.sdpMid
      : (msg.candidate && msg.candidate.sdpMid != null ? msg.candidate.sdpMid : '0');
    const sdpMLineIndex = typeof msg.sdpMLineIndex === 'number'
      ? msg.sdpMLineIndex
      : (msg.candidate && typeof msg.candidate.sdpMLineIndex === 'number' ? msg.candidate.sdpMLineIndex : 0);

    const candInit = { candidate: candidateStr, sdpMid, sdpMLineIndex };
    const key = `${sessionId}|${candInit.sdpMid}|${candInit.sdpMLineIndex}|${candInit.candidate}`;
    if (seenRemoteCandidates.has(key)) return;
    seenRemoteCandidates.add(key);

    if (mediaPc && remoteDescSet && mediaPc.remoteDescription) {
      try {
        await mediaPc.addIceCandidate(candInit);
      } catch (_) {
        // Ignore invalid/late candidate
      }
    } else {
      pendingIceCandidates.push(candInit);
    }
  }

  function handleStatusMessage(rawStatus) {
    const normalized = String(rawStatus || '').trim().toLowerCase();
    senderStatus = normalized;
    const topics = topicsForPin(activePin);

    if (normalized === 'online') {
      if (!isStreamHealthy()) {
        waitingSubtext.textContent = `Galaxy S26 Ultra online em ${topics.base}. A ligar…`;
        startHandshakeToSender();
      }
    } else if (normalized === 'offline') {
      if (mediaPc || hasLiveVideo) {
        handleStreamLost(`Galaxy S26 Ultra offline (${topics.base}). A aguardar retoma automática…`);
      } else {
        waitingSubtext.textContent = `Galaxy S26 Ultra offline em ${topics.base}. A aguardar início da transmissão…`;
        setHudState('wait', 'AGUARDAR DEX');
        updateIceDiag('waiting', 'offline');
      }
    }
  }

  function handleStreamLost(message) {
    if (intentionallyDisconnected) return;
    closeMediaPeerConnection();
    clearCanvas();
    waitingOverlay.classList.remove('hidden');
    waitingSubtext.textContent = message;
    setHudState('wait', 'A RECONECTAR');
    hudFps.textContent = '0 FPS';
    revealHud();
    scheduleHandshakeRetry(RECONNECT_INTERVAL_MS);
  }

  function closeMqttClient() {
    if (mqttClient) {
      try {
        mqttClient.removeAllListeners();
        mqttClient.end(true);
      } catch (_) {
        // Ignore
      }
      mqttClient = null;
    }
  }

  function initMqttSession() {
    if (intentionallyDisconnected) return;
    clearTimers();
    closeMediaPeerConnection();
    closeMqttClient();

    if (!window.mqtt || typeof window.mqtt.connect !== 'function') {
      waitingOverlay.classList.remove('hidden');
      waitingSubtext.textContent = 'A aguardar ligação à internet para carregar MQTT WSS…';
      setHudState('offline', 'OFFLINE');
      libraryWaitTimer = setTimeout(initMqttSession, RECONNECT_INTERVAL_MS);
      return;
    }

    const topics = topicsForPin(activePin);
    senderStatus = 'unknown';
    viewerClientId = `dexlink-tesla-${activePin}-${Math.random().toString(36).slice(2, 8)}`;

    setHudState('wait', 'A LIGAR MQTT');
    waitingSubtext.textContent = `A ligar a ${topics.base} via EMQX WSS…`;
    updateIceDiag('new', 'MQTT WSS');

    const client = window.mqtt.connect(MQTT_BROKER_URL, {
      clientId: viewerClientId,
      clean: true,
      keepalive: MQTT_KEEPALIVE_SEC,
      reconnectPeriod: RECONNECT_INTERVAL_MS,
      connectTimeout: 8000,
      protocolVersion: 4
    });
    mqttClient = client;

    client.on('connect', () => {
      if (intentionallyDisconnected || mqttClient !== client) return;
      client.subscribe([topics.status, topics.offer, topics.iceSender], { qos: 0 }, () => {
        if (intentionallyDisconnected || mqttClient !== client) return;
        if (!isStreamHealthy()) {
          startHandshakeToSender();
        }
      });
    });

    client.on('message', (topic, payloadBuffer) => {
      if (intentionallyDisconnected || mqttClient !== client) return;
      const text = payloadBuffer ? payloadBuffer.toString() : '';
      if (topic === topics.status) {
        handleStatusMessage(text);
      } else if (topic === topics.offer) {
        const msg = safeJsonParse(text);
        if (msg) handleIncomingOffer(msg);
      } else if (topic === topics.iceSender) {
        const msg = safeJsonParse(text);
        if (msg) handleIncomingRemoteIceCandidate(msg);
      }
    });

    client.on('reconnect', () => {
      if (intentionallyDisconnected || mqttClient !== client) return;
      if (!isStreamHealthy()) {
        setHudState('offline', 'A RECONECTAR');
        waitingSubtext.textContent = `MQTT a reconectar à sala ${activePin}…`;
        updateIceDiag('reconnecting', 'MQTT WSS');
      }
    });

    client.on('offline', () => {
      if (intentionallyDisconnected || mqttClient !== client) return;
      if (!isStreamHealthy()) {
        setHudState('offline', 'MQTT OFFLINE');
        updateIceDiag('offline', 'MQTT WSS');
      }
    });

    client.on('error', () => {
      if (intentionallyDisconnected || mqttClient !== client) return;
      if (!isStreamHealthy()) {
        setHudState('offline', 'ERRO MQTT');
      }
    });
  }

  function startSession(pin) {
    activePin = pin;
    intentionallyDisconnected = false;

    try {
      localStorage.setItem(STORAGE_PIN_KEY, pin);
    } catch (_) {
      // Ignore
    }

    connectError.classList.add('hidden');
    connectOverlay.classList.add('hidden');
    waitingPinText.textContent = pin;
    waitingOverlay.classList.remove('hidden');
    hud.classList.remove('hidden');
    hud.classList.remove('hud-faded');
    clearCanvas();

    requestWakeLock();
    initMqttSession();
    scheduleHudAutoHide();
  }

  function disconnectToPinScreen(errorMessage) {
    intentionallyDisconnected = true;
    clearTimers();
    clearTimeout(hudHideTimer);
    closeMediaPeerConnection();
    closeMqttClient();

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
    const cleaned = roomPinInput.value.replace(/\D/g, '').slice(0, 4);
    roomPinInput.value = cleaned;

    if (!PIN_REGEX.test(cleaned)) {
      connectError.textContent = 'Introduza exatamente 4 dígitos numéricos (ex: 1234).';
      connectError.classList.remove('hidden');
      return;
    }

    startSession(cleaned);
  });

  roomPinInput.addEventListener('input', () => {
    roomPinInput.value = roomPinInput.value.replace(/\D/g, '').slice(0, 4);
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

  hudDisconnectBtn.addEventListener('click', () => disconnectToPinScreen(''));

  ['pointerdown', 'touchstart', 'mousemove'].forEach((evt) => {
    window.addEventListener(evt, revealHud, { passive: true });
  });

  document.addEventListener('fullscreenchange', updateToolButtonStates);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible' && !intentionallyDisconnected) {
      if (!wakeLockSentinel) {
        requestWakeLock();
      }
      if (!mqttClient) {
        initMqttSession();
      } else if (mqttClient.connected && !isStreamHealthy()) {
        startHandshakeToSender();
      }
    }
  });

  window.addEventListener('online', () => {
    if (!intentionallyDisconnected) {
      if (!mqttClient) {
        initMqttSession();
      } else if (mqttClient.connected && !isStreamHealthy()) {
        startHandshakeToSender();
      }
    }
  });

  window.addEventListener('resize', syncCanvasSize);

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

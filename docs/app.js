'use strict';

(() => {
  const PIN_REGEX = /^[0-9]{4}$/;
  const HUD_HIDE_DELAY_MS = 5000;
  const HANDSHAKE_RETRY_MS = 9000;
  const ICE_DISCONNECT_GRACE_MS = 5000;
  const STORAGE_PIN_KEY = 'dexlink_webrtc_pin';
  const DEXLINK_SIGNAL_TYPE = 'dexlink-signal';
  const DEXLINK_SIGNAL_CONN_ID = 'dexlink-sig';

  // Multi-STUN defaults (expired static openrelayproject TURN removed; dynamic TURN synced live from Android sender-config)
  const DEFAULT_STUN_SERVERS = [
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

  let peer = null;
  let dataConn = null;
  let mediaPc = null;
  let activePin = '';
  let activeSessionId = '';
  let syncedIceServers = DEFAULT_STUN_SERVERS;
  let configSyncedForSession = false;
  let offerHandledForSession = false;
  let remoteDescSet = false;
  let pendingIceCandidates = [];
  let seenRemoteCandidates = new Set();

  let localCandidateCounts = { host: 0, srflx: 0, relay: 0 };
  let lastIceState = 'new';
  let lastIceDetail = '';

  let intentionallyDisconnected = true;
  let retryTimer = null;
  let reconnectTimer = null;
  let disconnectGraceTimer = null;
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
    const { host, srflx, relay } = localCandidateCounts;
    if (host + srflx + relay === 0) return '';
    return `H:${host} S:${srflx} R:${relay}`;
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

  // Continuous 60fps Canvas draw loop reading from offscreen hidden <video>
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
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
    clearTimeout(disconnectGraceTimer);
    disconnectGraceTimer = null;
  }

  function closeMediaPeerConnection() {
    remoteDescSet = false;
    pendingIceCandidates = [];
    seenRemoteCandidates = new Set();
    offerHandledForSession = false;
    localCandidateCounts = { host: 0, srflx: 0, relay: 0 };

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

  function cleanupConnections() {
    if (dataConn) {
      try {
        dataConn.close();
      } catch (_) {
        // Ignore
      }
      dataConn = null;
    }
    closeMediaPeerConnection();
    configSyncedForSession = false;
  }

  function senderPeerId() {
    return `dexlink-sender-${activePin}`;
  }

  function createSessionId() {
    return `s_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`;
  }

  /**
   * Sends a JSON control/WebRTC signal to Android via BOTH:
   * 1) Open PeerJS DataConnection (`dataConn.send`) when available
   * 2) PeerJS WSS TCP 443 socket (`peer.socket.send`) so signaling & TURN config sync survive CGNAT
   */
  function sendSignalToSender(signal) {
    if (intentionallyDisconnected || !peer || peer.destroyed) return;

    if (dataConn && dataConn.open) {
      try {
        dataConn.send(signal);
      } catch (_) {
        // Mirror over WSS below
      }
    }

    if (peer.socket && typeof peer.socket.send === 'function') {
      try {
        peer.socket.send({
          type: 'CANDIDATE',
          dst: senderPeerId(),
          payload: {
            type: DEXLINK_SIGNAL_TYPE,
            connectionId: DEXLINK_SIGNAL_CONN_ID,
            signal
          }
        });
      } catch (_) {
        // Ignore socket send error
      }
    }
  }

  function startHandshakeToSender() {
    if (intentionallyDisconnected || !peer || peer.destroyed || peer.disconnected) return;
    if (hasLiveVideo) return;

    closeMediaPeerConnection();
    activeSessionId = createSessionId();
    configSyncedForSession = false;
    offerHandledForSession = false;

    const targetId = senderPeerId();
    waitingSubtext.textContent = `A sincronizar TURN e vídeo com ${targetId}…`;
    setHudState('wait', 'A LIGAR DEX');
    updateIceDiag('new', 'handshake');

    // Path 1: Immediate viewer-ready over PeerJS WSS TCP 443 (works even under strict CGNAT)
    sendSignalToSender({
      type: 'viewer-ready',
      viewerId: peer.id,
      sessionId: activeSessionId
    });

    // Path 2: Also open PeerJS DataConnection for direct low-latency JSON data signaling
    try {
      if (dataConn) {
        dataConn.close();
      }
      const conn = peer.connect(targetId, {
        serialization: 'json',
        reliable: true
      });
      dataConn = conn;

      conn.on('open', () => {
        if (intentionallyDisconnected || dataConn !== conn || hasLiveVideo) return;
        if (!configSyncedForSession) {
          conn.send({
            type: 'viewer-ready',
            viewerId: peer.id,
            sessionId: activeSessionId
          });
        }
      });

      conn.on('data', (raw) => {
        if (intentionallyDisconnected) return;
        const msg = typeof raw === 'string' ? safeJsonParse(raw) : raw;
        if (msg && msg.type) {
          handleIncomingSignal(msg);
        }
      });
    } catch (_) {
      // WSS TCP 443 path remains active
    }

    scheduleRetry();
  }

  function scheduleRetry() {
    clearTimeout(retryTimer);
    if (intentionallyDisconnected || hasLiveVideo) return;
    retryTimer = setTimeout(() => {
      if (!intentionallyDisconnected && !hasLiveVideo) {
        startHandshakeToSender();
      }
    }, HANDSHAKE_RETRY_MS);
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
        if (localType === 'relay') return 'TURN Relay';
        if (localType === 'srflx' || localType === 'prflx') return 'STUN P2P';
      }
    } catch (_) {
      // Ignore
    }
    return '';
  }

  /**
   * Step 2: Receive `sender-config` with Android's live STUN + Metered/Manual TURN iceServers,
   * create our native RTCPeerConnection with those exact credentials, and acknowledge readiness.
   */
  function handleSenderConfig(msg) {
    const sessionId = msg.sessionId || activeSessionId;
    if (sessionId !== activeSessionId) return;
    if (configSyncedForSession) return;
    configSyncedForSession = true;

    const incomingServers = Array.isArray(msg.iceServers) && msg.iceServers.length > 0
      ? msg.iceServers
      : DEFAULT_STUN_SERVERS;
    syncedIceServers = incomingServers;

    const turnCount = Number(msg.turnCount || 0);
    const turnNote = turnCount > 0 ? `${turnCount} TURN` : 'STUN P2P';
    waitingSubtext.textContent = `Configuração recebida (${turnNote}). A aguardar oferta 2K…`;
    setHudState('wait', 'A NEGOCIAR');

    createMediaPeerConnection(sessionId, incomingServers, turnNote);

    sendSignalToSender({
      type: 'viewer-config-ack',
      viewerId: peer.id,
      sessionId
    });
  }

  function createMediaPeerConnection(sessionId, iceServers, turnNote) {
    closeMediaPeerConnection();

    const pc = new RTCPeerConnection({
      iceServers,
      iceCandidatePoolSize: 4
    });
    mediaPc = pc;
    remoteDescSet = false;
    pendingIceCandidates = [];
    seenRemoteCandidates = new Set();
    localCandidateCounts = { host: 0, srflx: 0, relay: 0 };

    updateIceDiag('new', turnNote);

    pc.ontrack = (event) => {
      if (mediaPc !== pc || intentionallyDisconnected) return;
      const stream = (event.streams && event.streams[0]) || new MediaStream([event.track]);
      hiddenVideo.srcObject = stream;
      const playPromise = hiddenVideo.play();
      if (playPromise && typeof playPromise.catch === 'function') {
        playPromise.catch(() => {
          // Muted autoplay is allowed; resumes automatically on interaction if needed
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
      else if (candType === 'relay') localCandidateCounts.relay += 1;
      updateIceDiag(pc.iceConnectionState || lastIceState, lastIceDetail);

      sendSignalToSender({
        type: 'ice-candidate',
        sessionId,
        candidate: {
          candidate: c.candidate,
          sdpMid: c.sdpMid != null ? c.sdpMid : '0',
          sdpMLineIndex: typeof c.sdpMLineIndex === 'number' ? c.sdpMLineIndex : 0
        }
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
        updateIceDiag(iceState, route || turnNote);
        setHudState('live', route ? `EM DIRETO · ${route}` : 'EM DIRETO');
      } else if (iceState === 'checking' || iceState === 'new') {
        updateIceDiag(iceState, turnNote);
        setHudState('wait', 'ICE CHECKING');
      } else if (iceState === 'failed') {
        clearTimeout(disconnectGraceTimer);
        updateIceDiag('failed', turnNote);
        handleStreamLost('Falha ICE (failed). Verifique credenciais TURN na app Android. A tentar novamente…');
      } else if (iceState === 'disconnected') {
        updateIceDiag('disconnected', turnNote);
        setHudState('wait', 'A RECUPERAR');
        clearTimeout(disconnectGraceTimer);
        disconnectGraceTimer = setTimeout(() => {
          if (!intentionallyDisconnected && mediaPc === pc && pc.iceConnectionState === 'disconnected') {
            handleStreamLost('Ligação WebRTC interrompida. A reconectar…');
          }
        }, ICE_DISCONNECT_GRACE_MS);
      } else if (iceState === 'closed') {
        clearTimeout(disconnectGraceTimer);
        updateIceDiag('closed', turnNote);
        handleStreamLost('Transmissão encerrada. A reconectar…');
      }
    };
  }

  /**
   * Step 3: Apply Android's SDP Offer, flush queued `pendingIceCandidates` strictly AFTER
   * `setRemoteDescription` resolves, and send SDP Answer back to Android.
   */
  async function handleIncomingOffer(msg) {
    const sessionId = msg.sessionId || activeSessionId;
    if (sessionId !== activeSessionId || !msg.sdp) return;
    if (offerHandledForSession) return;
    offerHandledForSession = true;

    if (!mediaPc) {
      createMediaPeerConnection(sessionId, syncedIceServers, 'WebRTC');
    }
    const pc = mediaPc;
    if (!pc) return;

    waitingSubtext.textContent = 'Oferta 2K recebida. A negociar candidatos ICE…';
    updateIceDiag('checking', lastIceDetail);

    try {
      await pc.setRemoteDescription({ type: 'offer', sdp: msg.sdp });
      remoteDescSet = true;

      // Flush any Trickle ICE candidates queued while remoteDescription was null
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

      sendSignalToSender({
        type: 'sdp-answer',
        sessionId,
        sdp: answer.sdp
      });
    } catch (_) {
      handleStreamLost('Erro ao negociar SDP com o telemóvel. A tentar novamente…');
    }
  }

  /**
   * Queues incoming remote Trickle ICE candidates while `remoteDescription == null`
   * and applies them strictly after `setRemoteDescription` completes.
   */
  async function handleIncomingRemoteIceCandidate(msg) {
    const sessionId = msg.sessionId || activeSessionId;
    if (sessionId !== activeSessionId || !msg.candidate || !msg.candidate.candidate) return;

    const candInit = {
      candidate: msg.candidate.candidate,
      sdpMid: msg.candidate.sdpMid != null ? msg.candidate.sdpMid : '0',
      sdpMLineIndex: typeof msg.candidate.sdpMLineIndex === 'number' ? msg.candidate.sdpMLineIndex : 0
    };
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

  function handleIncomingSignal(msg) {
    if (intentionallyDisconnected || !msg || !msg.type) return;
    switch (msg.type) {
      case 'sender-config':
        handleSenderConfig(msg);
        break;
      case 'sdp-offer':
        handleIncomingOffer(msg);
        break;
      case 'ice-candidate':
        handleIncomingRemoteIceCandidate(msg);
        break;
      default:
        break;
    }
  }

  function handleStreamLost(message) {
    cleanupConnections();
    clearCanvas();
    waitingOverlay.classList.remove('hidden');
    waitingSubtext.textContent = message;
    setHudState('wait', 'A RECONECTAR');
    hudFps.textContent = '0 FPS';
    revealHud();
    scheduleRetry();
  }

  function initPeerSession() {
    if (intentionallyDisconnected) return;
    clearTimers();
    cleanupConnections();

    if (peer) {
      try {
        peer.destroy();
      } catch (_) {
        // Ignore
      }
      peer = null;
    }

    if (typeof window.Peer !== 'function') {
      disconnectToPinScreen('PeerJS não carregou. Verifique a ligação inicial à internet.');
      return;
    }

    const suffix = Math.random().toString(36).slice(2, 6);
    const viewerId = `dexlink-viewer-${activePin}-${suffix}`;

    setHudState('wait', 'A LIGAR PEERJS');
    waitingSubtext.textContent = 'A registar no servidor PeerJS (0.peerjs.com)…';
    updateIceDiag('new', '');

    peer = new window.Peer(viewerId, {
      host: '0.peerjs.com',
      port: 443,
      path: '/',
      secure: true,
      debug: 0,
      config: {
        iceServers: DEFAULT_STUN_SERVERS,
        iceCandidatePoolSize: 4
      }
    });

    // Listen directly to PeerJS WSS TCP 443 for CGNAT-proof DeXLink signaling & TURN config sync
    if (peer.socket && typeof peer.socket.on === 'function') {
      peer.socket.on('message', (rawMsg) => {
        if (
          rawMsg &&
          rawMsg.type === 'CANDIDATE' &&
          rawMsg.payload &&
          rawMsg.payload.type === DEXLINK_SIGNAL_TYPE &&
          rawMsg.payload.signal
        ) {
          handleIncomingSignal(rawMsg.payload.signal);
        }
      });
    }

    peer.on('open', () => {
      if (intentionallyDisconnected) return;
      startHandshakeToSender();
    });

    peer.on('disconnected', () => {
      if (intentionallyDisconnected || !peer || peer.destroyed) return;
      setHudState('offline', 'A RECONECTAR');
      updateIceDiag('disconnected', 'peerjs');
      clearTimeout(reconnectTimer);
      reconnectTimer = setTimeout(() => {
        if (!intentionallyDisconnected && peer && !peer.destroyed) {
          try {
            peer.reconnect();
          } catch (_) {
            initPeerSession();
          }
        }
      }, 2000);
    });

    peer.on('error', (err) => {
      if (intentionallyDisconnected) return;
      if (err && err.type === 'peer-unavailable') {
        waitingSubtext.textContent = `A aguardar início na app DeXLink (${senderPeerId()})…`;
        setHudState('wait', 'AGUARDAR DEX');
        updateIceDiag('waiting', 'sender offline');
        scheduleRetry();
        return;
      }
      updateIceDiag('failed', err && err.type ? err.type : 'peerjs');
      setHudState('offline', 'A RECONECTAR');
      clearTimeout(reconnectTimer);
      reconnectTimer = setTimeout(initPeerSession, 3000);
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
    initPeerSession();
    scheduleHudAutoHide();
  }

  function disconnectToPinScreen(errorMessage) {
    intentionallyDisconnected = true;
    clearTimers();
    clearTimeout(hudHideTimer);
    cleanupConnections();

    if (peer) {
      try {
        peer.destroy();
      } catch (_) {
        // Ignore
      }
      peer = null;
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
    if (document.visibilityState === 'visible' && !intentionallyDisconnected && !wakeLockSentinel) {
      requestWakeLock();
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

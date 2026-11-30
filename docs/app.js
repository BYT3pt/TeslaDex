'use strict';

(() => {
  const PIN_REGEX = /^[0-9]{4}$/;
  const HUD_HIDE_DELAY_MS = 5000;
  const CONNECT_RETRY_MS = 10000;
  const ICE_DISCONNECT_GRACE_MS = 5000;
  const STORAGE_PIN_KEY = 'dexlink_webrtc_pin';

  // STUN + Free OpenRelay / Metered TURN (UDP + TCP 80/443 + TLS 443) for Hotspot CGNAT traversal
  const ICE_SERVERS = [
    { urls: 'stun:stun.l.google.com:19302' },
    { urls: 'stun:stun.relay.metered.ca:80' },
    {
      urls: 'turn:global.relay.metered.ca:80',
      username: 'openrelayproject',
      credential: 'openrelayproject'
    },
    {
      urls: 'turn:global.relay.metered.ca:80?transport=tcp',
      username: 'openrelayproject',
      credential: 'openrelayproject'
    },
    {
      urls: 'turn:global.relay.metered.ca:443',
      username: 'openrelayproject',
      credential: 'openrelayproject'
    },
    {
      urls: 'turns:global.relay.metered.ca:443?transport=tcp',
      username: 'openrelayproject',
      credential: 'openrelayproject'
    }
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
  let activeCall = null;
  let activePin = '';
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

  function updateIceDiag(iceState, detail) {
    const text = detail ? `ICE: ${iceState} (${detail})` : `ICE: ${iceState}`;
    hudIceState.textContent = text;
    waitingIceDiag.textContent = text;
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

  function cleanupConnections() {
    if (dataConn) {
      try {
        dataConn.close();
      } catch (_) {
        // Ignore
      }
      dataConn = null;
    }
    if (activeCall) {
      try {
        activeCall.close();
      } catch (_) {
        // Ignore
      }
      activeCall = null;
    }
    if (hiddenVideo.srcObject) {
      hiddenVideo.srcObject.getTracks().forEach((t) => t.stop());
      hiddenVideo.srcObject = null;
    }
    hasLiveVideo = false;
    lastDecodedTotalFrames = 0;
  }

  function senderPeerId() {
    return `dexlink-sender-${activePin}`;
  }

  // Step 1 (Reversed Flow): Tesla ONLY opens a DataConnection and sends { type: 'viewer-ready', viewerId }
  // Android S26 Ultra then initiates the WebRTC media Offer carrying the Samsung DeX VideoTrack.
  function connectDataChannelToSender() {
    if (intentionallyDisconnected || !peer || peer.destroyed || peer.disconnected) return;
    if (activeCall && hasLiveVideo) return;

    const targetId = senderPeerId();
    waitingSubtext.textContent = `A abrir canal de controlo com ${targetId}…`;
    setHudState('wait', 'A LIGAR DEX');
    updateIceDiag('checking', 'controlo');

    try {
      if (dataConn) {
        dataConn.close();
      }
      const conn = peer.connect(targetId, {
        serialization: 'json',
        reliable: true
      });
      dataConn = conn;

      if (conn.peerConnection) {
        conn.peerConnection.addEventListener('iceconnectionstatechange', () => {
          if (!activeCall && conn.peerConnection) {
            updateIceDiag(conn.peerConnection.iceConnectionState, 'controlo');
          }
        });
      }

      conn.on('open', () => {
        if (intentionallyDisconnected || dataConn !== conn) return;
        waitingSubtext.textContent = 'Galaxy S26 Ultra pronto! A pedir stream 2K…';
        updateIceDiag('connected', 'controlo');
        conn.send({
          type: 'viewer-ready',
          viewerId: peer.id
        });
      });

      conn.on('error', () => {
        if (intentionallyDisconnected || dataConn !== conn) return;
        updateIceDiag('failed', 'controlo');
        scheduleRetry();
      });

      conn.on('close', () => {
        if (!intentionallyDisconnected && !activeCall && dataConn === conn) {
          scheduleRetry();
        }
      });
    } catch (_) {
      scheduleRetry();
    }

    scheduleRetry();
  }

  function scheduleRetry() {
    clearTimeout(retryTimer);
    if (intentionallyDisconnected || (activeCall && hasLiveVideo)) return;
    retryTimer = setTimeout(() => {
      if (!intentionallyDisconnected && !(activeCall && hasLiveVideo)) {
        connectDataChannelToSender();
      }
    }, CONNECT_RETRY_MS);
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
        if (localType === 'relay') return 'TURN 443';
        if (localType === 'srflx' || localType === 'prflx') return 'STUN P2P';
      }
    } catch (_) {
      // Ignore
    }
    return '';
  }

  // Step 2: Receive media Offer initiated by Android S26 Ultra and answer recvonly (zero camera/mic)
  function attachIncomingCall(call) {
    if (intentionallyDisconnected) {
      call.close();
      return;
    }

    clearTimeout(retryTimer);
    if (activeCall && activeCall !== call) {
      try {
        activeCall.close();
      } catch (_) {
        // Ignore
      }
    }

    activeCall = call;
    setHudState('wait', 'A NEGOCIAR VÍDEO');
    waitingSubtext.textContent = 'Oferta 2K recebida do S26 Ultra. A estabelecer WebRTC…';
    updateIceDiag('checking', 'vídeo');

    // Answer without local media stream (recvonly)
    call.answer();

    call.on('stream', (remoteStream) => {
      if (activeCall !== call || intentionallyDisconnected) return;
      hiddenVideo.srcObject = remoteStream;
      const playPromise = hiddenVideo.play();
      if (playPromise && typeof playPromise.catch === 'function') {
        playPromise.catch(() => {
          // Muted autoplay is allowed; retries on interaction if paused
        });
      }
      clearTimeout(retryTimer);
    });

    if (call.peerConnection) {
      const pc = call.peerConnection;
      pc.addEventListener('iceconnectionstatechange', async () => {
        const iceState = pc.iceConnectionState;
        if (iceState === 'connected' || iceState === 'completed') {
          clearTimeout(disconnectGraceTimer);
          disconnectGraceTimer = null;
          const route = await detectActiveIceRoute(pc);
          updateIceDiag(iceState, route || 'vídeo');
          setHudState('live', route ? `EM DIRETO · ${route}` : 'EM DIRETO');
        } else if (iceState === 'checking' || iceState === 'new') {
          updateIceDiag(iceState, 'vídeo');
          setHudState('wait', 'ICE CHECKING');
        } else if (iceState === 'failed') {
          clearTimeout(disconnectGraceTimer);
          updateIceDiag('failed', 'vídeo');
          if (!intentionallyDisconnected && activeCall === call) {
            handleStreamLost('Falha ICE (failed). A tentar novamente via TURN 443…');
          }
        } else if (iceState === 'disconnected') {
          updateIceDiag('disconnected', 'vídeo');
          setHudState('wait', 'A RECUPERAR');
          clearTimeout(disconnectGraceTimer);
          disconnectGraceTimer = setTimeout(() => {
            if (!intentionallyDisconnected && activeCall === call && pc.iceConnectionState === 'disconnected') {
              handleStreamLost('Ligação WebRTC interrompida. A reconectar…');
            }
          }, ICE_DISCONNECT_GRACE_MS);
        } else if (iceState === 'closed') {
          clearTimeout(disconnectGraceTimer);
          updateIceDiag('closed', 'vídeo');
          if (!intentionallyDisconnected && activeCall === call) {
            handleStreamLost('Ligação WebRTC encerrada. A reconectar…');
          }
        }
      });
    }

    call.on('close', () => {
      if (!intentionallyDisconnected && activeCall === call) {
        handleStreamLost('Transmissão encerrada no telemóvel. A aguardar retoma…');
      }
    });

    call.on('error', (err) => {
      if (!intentionallyDisconnected && activeCall === call) {
        updateIceDiag('failed', err && err.type ? err.type : 'erro');
        handleStreamLost('Erro WebRTC. A reconectar automaticamente…');
      }
    });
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
        iceServers: ICE_SERVERS,
        iceCandidatePoolSize: 4
      }
    });

    peer.on('open', () => {
      if (intentionallyDisconnected) return;
      connectDataChannelToSender();
    });

    peer.on('call', (incomingCall) => {
      attachIncomingCall(incomingCall);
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

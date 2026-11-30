'use strict';

(() => {
  const PIN_REGEX = /^[0-9]{4}$/;
  const HUD_HIDE_DELAY_MS = 5000;
  const KNOCK_RETRY_MS = 3000;
  const STORAGE_PIN_KEY = 'dexlink_webrtc_pin';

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

  const hud = document.getElementById('hud');
  const hudStatusDot = document.getElementById('hudStatusDot');
  const hudStatusText = document.getElementById('hudStatusText');
  const hudFps = document.getElementById('hudFps');
  const hudResWrap = document.getElementById('hudResWrap');
  const hudResolution = document.getElementById('hudResolution');
  const hudFullscreenBtn = document.getElementById('hudFullscreenBtn');
  const hudWakeLockBtn = document.getElementById('hudWakeLockBtn');
  const hudDisconnectBtn = document.getElementById('hudDisconnectBtn');

  let peer = null;
  let activeCall = null;
  let knockConn = null;
  let activePin = '';
  let intentionallyDisconnected = true;
  let knockTimer = null;
  let reconnectTimer = null;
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
        setHudState('live', 'P2P EM DIRETO');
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
    clearTimeout(knockTimer);
    knockTimer = null;
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }

  function cleanupCall() {
    if (knockConn) {
      try {
        knockConn.close();
      } catch (_) {
        // Ignore
      }
      knockConn = null;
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

  function knockSender() {
    if (intentionallyDisconnected || !peer || peer.destroyed || peer.disconnected) return;
    if (activeCall && hasLiveVideo) return;

    const targetId = senderPeerId();
    waitingSubtext.textContent = `A ligar a ${targetId}…`;
    setHudState('wait', 'A PROCURAR DEX');

    // Send a lightweight PeerJS data knock so Android S26 Ultra immediately calls us with its 2K VideoTrack
    try {
      if (knockConn) {
        knockConn.close();
      }
      knockConn = peer.connect(targetId, { reliable: false });
      knockConn.on('error', () => {
        scheduleKnockRetry();
      });
    } catch (_) {
      // Ignore transient signaling race
    }

    scheduleKnockRetry();
  }

  function scheduleKnockRetry() {
    clearTimeout(knockTimer);
    if (intentionallyDisconnected || (activeCall && hasLiveVideo)) return;
    knockTimer = setTimeout(() => {
      if (!intentionallyDisconnected && !(activeCall && hasLiveVideo)) {
        knockSender();
      }
    }, KNOCK_RETRY_MS);
  }

  function attachIncomingCall(call) {
    if (intentionallyDisconnected) {
      call.close();
      return;
    }

    clearTimeout(knockTimer);
    if (activeCall && activeCall !== call) {
      try {
        activeCall.close();
      } catch (_) {
        // Ignore
      }
    }
    if (knockConn) {
      try {
        knockConn.close();
      } catch (_) {
        // Ignore
      }
      knockConn = null;
    }

    activeCall = call;
    setHudState('wait', 'A NEGOCIAR P2P');
    waitingSubtext.textContent = 'Galaxy S26 Ultra encontrado! A estabelecer WebRTC P2P…';

    // Answer recvonly (no local camera/mic needed in Tesla browser)
    call.answer();

    call.on('stream', (remoteStream) => {
      if (activeCall !== call || intentionallyDisconnected) return;
      hiddenVideo.srcObject = remoteStream;
      const playPromise = hiddenVideo.play();
      if (playPromise && typeof playPromise.catch === 'function') {
        playPromise.catch(() => {
          // Autoplay is permitted because video is muted; retry silently on next interaction
        });
      }
      clearTimeout(knockTimer);
    });

    if (call.peerConnection) {
      call.peerConnection.addEventListener('iceconnectionstatechange', () => {
        const iceState = call.peerConnection ? call.peerConnection.iceConnectionState : 'closed';
        if (iceState === 'connected' || iceState === 'completed') {
          setHudState('live', 'P2P EM DIRETO');
        } else if (iceState === 'disconnected' || iceState === 'failed' || iceState === 'closed') {
          if (!intentionallyDisconnected && activeCall === call) {
            handleStreamLost('Ligação P2P interrompida. A reconectar…');
          }
        }
      });
    }

    call.on('close', () => {
      if (!intentionallyDisconnected && activeCall === call) {
        handleStreamLost('Transmissão parada no telemóvel. A aguardar retoma…');
      }
    });

    call.on('error', () => {
      if (!intentionallyDisconnected && activeCall === call) {
        handleStreamLost('Erro WebRTC. A reconectar automaticamente…');
      }
    });
  }

  function handleStreamLost(message) {
    cleanupCall();
    clearCanvas();
    waitingOverlay.classList.remove('hidden');
    waitingSubtext.textContent = message;
    setHudState('wait', 'A RECONECTAR');
    hudFps.textContent = '0 FPS';
    revealHud();
    scheduleKnockRetry();
  }

  function initPeerSession() {
    if (intentionallyDisconnected) return;
    clearTimers();
    cleanupCall();

    if (peer) {
      try {
        peer.destroy();
      } catch (_) {
        // Ignore
      }
      peer = null;
    }

    if (typeof window.Peer !== 'function') {
      disconnectToPinScreen('PeerJS não carregou. Verifique a ligação à internet inicial.');
      return;
    }

    const suffix = Math.random().toString(36).slice(2, 6);
    const viewerId = `dexlink-viewer-${activePin}-${suffix}`;

    setHudState('wait', 'A LIGAR PEERJS');
    waitingSubtext.textContent = 'A registar no servidor de sinalização PeerJS…';

    peer = new window.Peer(viewerId, {
      host: '0.peerjs.com',
      port: 443,
      path: '/',
      secure: true,
      debug: 0,
      config: {
        iceServers: [
          { urls: 'stun:stun.l.google.com:19302' },
          { urls: 'stun:stun1.l.google.com:19302' }
        ]
      }
    });

    peer.on('open', () => {
      if (intentionallyDisconnected) return;
      knockSender();
    });

    peer.on('call', (incomingCall) => {
      attachIncomingCall(incomingCall);
    });

    peer.on('disconnected', () => {
      if (intentionallyDisconnected || !peer || peer.destroyed) return;
      setHudState('offline', 'A RECONECTAR');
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
        scheduleKnockRetry();
        return;
      }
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
    cleanupCall();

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

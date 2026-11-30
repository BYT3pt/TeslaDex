'use strict';

const http = require('http');
const path = require('path');
const express = require('express');
const { WebSocketServer, WebSocket } = require('ws');

const PORT = Number(process.env.PORT) || 3000;
// Strict zero-queue backpressure threshold (bytes).
// Default 0 drops any incoming frame immediately if a viewer still has unsent TCP data buffered.
const MAX_BACKPRESSURE_BYTES = Number(process.env.MAX_BACKPRESSURE_BYTES ?? 0);
const MAX_FRAME_BYTES = 8 * 1024 * 1024; // 8 MB ceiling for ultra-sharp 2K JPEG frames
// Render closes idle WebSockets after 30-60s; 25s ping/pong keeps waiting Tesla viewers alive
const HEARTBEAT_INTERVAL_MS = 25000;
const PIN_REGEX = /^[0-9]{4,8}$/;

const app = express();
app.disable('x-powered-by');

// Security & cache headers optimized for Tesla Chromium browser
app.use((req, res, next) => {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Cache-Control', 'no-store');
  next();
});

// Serve Tesla Web Client from /public
const publicDir = path.join(__dirname, 'public');
app.use(express.static(publicDir, { index: 'index.html' }));

// Health check endpoint for Render
app.get('/health', (_req, res) => {
  let activeRooms = 0;
  let totalViewers = 0;
  for (const room of rooms.values()) {
    if (room.sender || room.viewers.size > 0) {
      activeRooms += 1;
      totalViewers += room.viewers.size;
    }
  }
  res.status(200).json({
    ok: true,
    uptimeSec: Math.floor(process.uptime()),
    activeRooms,
    totalViewers,
    maxBackpressureBytes: MAX_BACKPRESSURE_BYTES
  });
});

// Fallback to index.html for root
app.get('*', (_req, res) => {
  res.sendFile(path.join(publicDir, 'index.html'));
});

const server = http.createServer(app);

// Disable perMessageDeflate: JPEG frames are already compressed; zlib adds CPU overhead and latency.
const wss = new WebSocketServer({
  server,
  perMessageDeflate: false,
  maxPayload: MAX_FRAME_BYTES
});

/**
 * Room state map: roomPin -> {
 *   sender: WebSocket | null,
 *   viewers: Set<WebSocket>,
 *   senderMeta: { width: number, height: number, quality: number } | null,
 *   droppedByServer: number,
 *   forwardedFrames: number
 * }
 */
const rooms = new Map();

function getOrCreateRoom(roomPin) {
  let room = rooms.get(roomPin);
  if (!room) {
    room = {
      sender: null,
      viewers: new Set(),
      senderMeta: null,
      droppedByServer: 0,
      forwardedFrames: 0
    };
    rooms.set(roomPin, room);
  }
  return room;
}

function cleanupRoomIfEmpty(roomPin) {
  const room = rooms.get(roomPin);
  if (room && !room.sender && room.viewers.size === 0) {
    rooms.delete(roomPin);
  }
}

function safeSendJson(ws, payload) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    try {
      ws.send(JSON.stringify(payload), { binary: false, compress: false });
    } catch (_) {
      // Ignore closed socket race
    }
  }
}

function broadcastRoomStatus(roomPin) {
  const room = rooms.get(roomPin);
  if (!room) return;

  const statusPayload = {
    type: 'room_status',
    room: roomPin,
    senderOnline: Boolean(room.sender && room.sender.readyState === WebSocket.OPEN),
    viewerCount: room.viewers.size,
    droppedByServer: room.droppedByServer,
    senderMeta: room.senderMeta
  };

  if (room.sender) {
    safeSendJson(room.sender, statusPayload);
  }
  for (const viewer of room.viewers) {
    safeSendJson(viewer, statusPayload);
  }
}

function isValidRole(role) {
  return role === 'sender' || role === 'viewer';
}

function isValidRoom(room) {
  return typeof room === 'string' && PIN_REGEX.test(room.trim());
}

function registerClient(ws, role, rawRoom) {
  const roomPin = String(rawRoom || '').trim();
  if (!isValidRole(role) || !isValidRoom(roomPin)) {
    safeSendJson(ws, {
      type: 'error',
      code: 'INVALID_HANDSHAKE',
      message: 'Parâmetros inválidos. Use role=sender|viewer e PIN numérico de 4 a 8 dígitos.'
    });
    ws.close(4001, 'Invalid role or room PIN');
    return false;
  }

  // Detach from previous room if re-registering
  if (ws.meta && ws.meta.registered) {
    unregisterClient(ws);
  }

  const room = getOrCreateRoom(roomPin);
  ws.meta = {
    role,
    roomPin,
    registered: true
  };

  if (role === 'sender') {
    // Supersede any stale sender cleanly so quick reconnects from S26 Ultra never stall
    if (room.sender && room.sender !== ws) {
      try {
        room.sender.meta.registered = false;
        room.sender.close(4002, 'Replaced by new sender');
      } catch (_) {
        // Ignore
      }
    }
    room.sender = ws;
    room.droppedByServer = 0;
    room.forwardedFrames = 0;
  } else {
    room.viewers.add(ws);
  }

  safeSendJson(ws, {
    type: 'welcome',
    role,
    room: roomPin,
    serverTime: Date.now()
  });

  broadcastRoomStatus(roomPin);
  return true;
}

function unregisterClient(ws) {
  if (!ws.meta || !ws.meta.registered) return;
  const { role, roomPin } = ws.meta;
  ws.meta.registered = false;

  const room = rooms.get(roomPin);
  if (!room) return;

  if (role === 'sender' && room.sender === ws) {
    room.sender = null;
    room.senderMeta = null;
  } else if (role === 'viewer') {
    room.viewers.delete(ws);
  }

  broadcastRoomStatus(roomPin);
  cleanupRoomIfEmpty(roomPin);
}

wss.on('connection', (ws, req) => {
  ws.isAlive = true;
  ws.meta = { role: null, roomPin: null, registered: false };

  // Enable TCP_NODELAY on the underlying socket to eliminate Nagle latency spikes
  if (req.socket && typeof req.socket.setNoDelay === 'function') {
    req.socket.setNoDelay(true);
  }

  ws.on('pong', () => {
    ws.isAlive = true;
  });

  // Attempt query-string registration (?role=sender&room=1234 or ?role=viewer&room=1234)
  try {
    const parsedUrl = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
    const queryRole = parsedUrl.searchParams.get('role');
    const queryRoom = parsedUrl.searchParams.get('room');

    if (queryRole || queryRoom) {
      if (!registerClient(ws, queryRole, queryRoom)) {
        return;
      }
    }
  } catch (_) {
    ws.close(4000, 'Malformed URL');
    return;
  }

  // Timeout unregistered sockets waiting for JSON handshake
  const handshakeTimer = setTimeout(() => {
    if (!ws.meta.registered && ws.readyState === WebSocket.OPEN) {
      ws.close(4003, 'Handshake timeout');
    }
  }, 8000);

  ws.on('message', (data, isBinary) => {
    // FAST PATH: Binary JPEG frames from Samsung DeX sender -> Tesla viewers
    if (isBinary) {
      if (!ws.meta.registered || ws.meta.role !== 'sender') {
        return;
      }

      const room = rooms.get(ws.meta.roomPin);
      if (!room || room.viewers.size === 0) {
        return;
      }

      for (const viewer of room.viewers) {
        if (viewer.readyState !== WebSocket.OPEN) {
          continue;
        }

        // CRITICAL BACKPRESSURE GATE FOR ZERO-LATENCY 60 FPS:
        // Never build up a send queue; immediately drop this frame for slow viewers.
        if (viewer.bufferedAmount > MAX_BACKPRESSURE_BYTES) {
          room.droppedByServer += 1;
          continue;
        }

        try {
          viewer.send(data, { binary: true, compress: false });
          room.forwardedFrames += 1;
        } catch (_) {
          room.droppedByServer += 1;
        }
      }
      return;
    }

    // CONTROL PATH: Lightweight JSON handshake, metadata, and latency ping/pong
    let msg;
    try {
      msg = JSON.parse(data.toString('utf8'));
    } catch (_) {
      return;
    }

    if (!msg || typeof msg.type !== 'string') {
      return;
    }

    if (msg.type === 'hello' || msg.type === 'auth') {
      clearTimeout(handshakeTimer);
      registerClient(ws, msg.role, msg.room);
      return;
    }

    if (!ws.meta.registered) {
      return;
    }

    if (msg.type === 'ping') {
      safeSendJson(ws, {
        type: 'pong',
        ts: msg.ts,
        serverTime: Date.now()
      });
      return;
    }

    if (msg.type === 'sender_meta' && ws.meta.role === 'sender') {
      const room = rooms.get(ws.meta.roomPin);
      if (room) {
        room.senderMeta = {
          width: Number(msg.width) || 0,
          height: Number(msg.height) || 0,
          quality: Number(msg.quality) || 80
        };
        broadcastRoomStatus(ws.meta.roomPin);
      }
    }
  });

  ws.on('close', () => {
    clearTimeout(handshakeTimer);
    unregisterClient(ws);
  });

  ws.on('error', () => {
    clearTimeout(handshakeTimer);
    unregisterClient(ws);
  });
});

// Keep Render WebSocket connections alive every 25s and prune dead mobile/car sockets promptly
const heartbeatTimer = setInterval(() => {
  for (const client of wss.clients) {
    if (client.readyState !== WebSocket.OPEN) {
      continue;
    }
    if (client.isAlive === false) {
      client.terminate();
      continue;
    }
    client.isAlive = false;
    try {
      client.ping();
    } catch (_) {
      client.terminate();
    }
  }
}, HEARTBEAT_INTERVAL_MS);

wss.on('close', () => {
  clearInterval(heartbeatTimer);
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`[DeXLink Relay] Listening on port ${PORT} (backpressure limit: ${MAX_BACKPRESSURE_BYTES} bytes)`);
});

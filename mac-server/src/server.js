import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import express from 'express';
import multer from 'multer';
import QRCode from 'qrcode';
import { Bonjour } from 'bonjour-service';
import { WebSocketServer } from 'ws';
import { loadConfig } from './config.js';
import { createMacOsBridge, getLocalIp } from './macos.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PUBLIC_DIR = path.resolve(__dirname, '..', 'public');

function isLoopbackAddress(remoteAddress = '') {
  return (
    remoteAddress === '127.0.0.1' ||
    remoteAddress === '::1' ||
    remoteAddress === '::ffff:127.0.0.1'
  );
}

function sanitizeFilename(rawName) {
  const base = path.basename(String(rawName || 'file')).replace(/[^\w.\- ()]/g, '_');
  return base || `file_${Date.now()}`;
}

export async function createAirBridgeServer(overrides = {}) {
  const config = loadConfig(overrides);
  const macos = createMacOsBridge({ enabled: config.enableMacOsNative });
  await fs.mkdir(config.uploadDir, { recursive: true });

  const app = express();
  app.use(express.json({ limit: '2mb' }));
  app.use(express.static(PUBLIC_DIR));

  const validTokens = new Set();
  const connectedDevices = new Map();
  const recentEvents = [];
  let lastClipboardText = '';
  let suppressNextClipboardBroadcast = false;

  function pushEvent(event) {
    const entry = {
      id: crypto.randomUUID(),
      timestamp: new Date().toISOString(),
      ...event,
    };
    recentEvents.unshift(entry);
    if (recentEvents.length > 50) recentEvents.length = 50;
    broadcastToRole('dashboard', { type: 'event', event: entry });
    return entry;
  }

  function isAuthorizedRequest(req) {
    const pin = req.headers['x-airbridge-pin'] || req.query.pin;
    const token = req.headers['x-airbridge-token'] || req.query.token;
    if (pin && String(pin) === config.pin) return true;
    if (token && validTokens.has(String(token))) return true;
    return false;
  }

  function requireAuth(req, res, next) {
    if (isAuthorizedRequest(req) || isLoopbackAddress(req.socket.remoteAddress)) {
      return next();
    }
    return res.status(401).json({ error: 'Unauthorized: invalid pairing PIN or token' });
  }

  const storage = multer.diskStorage({
    destination: (_req, _file, cb) => cb(null, config.uploadDir),
    filename: async (_req, file, cb) => {
      const safe = sanitizeFilename(file.originalname);
      const target = path.join(config.uploadDir, safe);
      try {
        await fs.access(target);
        const ext = path.extname(safe);
        const stem = path.basename(safe, ext);
        cb(null, `${stem}_${Date.now()}${ext}`);
      } catch {
        cb(null, safe);
      }
    },
  });

  const upload = multer({
    storage,
    limits: { fileSize: config.maxFileSizeBytes },
  });

  // Public discovery metadata (does not expose PIN)
  app.get('/api/info', (_req, res) => {
    const address = server.address();
    const activePort = typeof address === 'object' && address ? address.port : config.port;
    res.json({
      app: 'AirBridge',
      deviceName: config.deviceName,
      ip: getLocalIp(),
      port: activePort,
    });
  });

  // Localhost-only pairing info & QR code for Mac Dashboard
  app.get('/api/dashboard/info', async (req, res) => {
    if (!isLoopbackAddress(req.socket.remoteAddress) && !isAuthorizedRequest(req)) {
      return res.status(403).json({ error: 'Dashboard info is only available locally on Mac' });
    }
    const address = server.address();
    const activePort = typeof address === 'object' && address ? address.port : config.port;
    const ip = getLocalIp();
    const payload = JSON.stringify({
      ip,
      port: activePort,
      pin: config.pin,
      deviceName: config.deviceName,
    });
    const qrDataUrl = await QRCode.toDataURL(payload, { width: 220, margin: 1 });

    res.json({
      deviceName: config.deviceName,
      ip,
      port: activePort,
      pin: config.pin,
      uploadDir: config.uploadDir,
      qrDataUrl,
      devices: Array.from(connectedDevices.values()),
      recentEvents,
    });
  });

  // Pair Android device with 6-digit PIN
  app.post('/api/pair', (req, res) => {
    const { pin, deviceName } = req.body || {};
    if (String(pin || '') !== config.pin) {
      return res.status(401).json({ error: 'Invalid pairing PIN' });
    }
    const token = crypto.randomBytes(24).toString('hex');
    validTokens.add(token);
    pushEvent({
      kind: 'pair',
      title: 'Device Paired',
      message: `${deviceName || 'Android Device'} paired over local Wi-Fi`,
    });
    return res.json({
      ok: true,
      token,
      deviceName: config.deviceName,
    });
  });

  // Receive file from Android (AirDrop-style)
  app.post('/api/files/upload', requireAuth, upload.single('file'), async (req, res) => {
    if (!req.file) {
      return res.status(400).json({ error: 'No file provided' });
    }
    const event = pushEvent({
      kind: 'file_received',
      title: 'File Received',
      message: `${req.file.filename} (${req.file.size} bytes)`,
      filename: req.file.filename,
      size: req.file.size,
    });
    await macos.showNotification('AirBridge: File Received', req.file.filename);
    res.json({ ok: true, filename: req.file.filename, size: req.file.size, event });
  });

  // List shared files
  app.get('/api/files', requireAuth, async (_req, res) => {
    const entries = await fs.readdir(config.uploadDir, { withFileTypes: true });
    const files = [];
    for (const entry of entries) {
      if (!entry.isFile()) continue;
      const fullPath = path.join(config.uploadDir, entry.name);
      const stat = await fs.stat(fullPath);
      files.push({
        name: entry.name,
        size: stat.size,
        mtime: stat.mtime.toISOString(),
      });
    }
    files.sort((a, b) => b.mtime.localeCompare(a.mtime));
    res.json({ files });
  });

  // Download file to Android or Mac
  app.get('/api/files/:name', requireAuth, async (req, res) => {
    const safeName = path.basename(req.params.name);
    const fullPath = path.resolve(config.uploadDir, safeName);
    if (!fullPath.startsWith(path.resolve(config.uploadDir) + path.sep)) {
      return res.status(400).json({ error: 'Invalid filename' });
    }
    try {
      await fs.access(fullPath);
      return res.download(fullPath, safeName);
    } catch {
      return res.status(404).json({ error: 'File not found' });
    }
  });

  // Open URL on Mac (Handoff from Android)
  app.post('/api/handoff/url', requireAuth, async (req, res) => {
    try {
      const opened = await macos.openUrl(req.body?.url);
      pushEvent({ kind: 'handoff', title: 'Opened URL on Mac', message: opened });
      res.json({ ok: true, url: opened });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  // Dashboard actions: Mac -> Android
  app.post('/api/dashboard/send-clipboard', requireAuth, async (req, res) => {
    const text = String(req.body?.text ?? '');
    suppressNextClipboardBroadcast = true;
    lastClipboardText = text;
    await macos.writeClipboard(text);
    broadcastToRole('android', { type: 'clipboard', text });
    pushEvent({
      kind: 'clipboard_sent',
      title: 'Clipboard Sent to Android',
      message: text.slice(0, 120),
    });
    res.json({ ok: true });
  });

  app.post('/api/dashboard/send-url', requireAuth, (req, res) => {
    let parsed;
    try {
      parsed = new URL(req.body?.url);
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
        throw new Error('Only http and https URLs are allowed');
      }
    } catch (err) {
      return res.status(400).json({ error: err.message || 'Invalid URL' });
    }
    broadcastToRole('android', { type: 'open_url', url: parsed.toString() });
    pushEvent({
      kind: 'handoff_sent',
      title: 'Sent URL to Android',
      message: parsed.toString(),
    });
    return res.json({ ok: true, url: parsed.toString() });
  });

  app.post('/api/dashboard/ring', requireAuth, (_req, res) => {
    broadcastToRole('android', { type: 'ring_phone' });
    pushEvent({
      kind: 'ring',
      title: 'Find My Phone',
      message: 'Sent ring alert to Android',
    });
    res.json({ ok: true });
  });

  app.post('/api/dashboard/send-sms', requireAuth, (req, res) => {
    const to = String(req.body?.to ?? '').trim();
    const body = String(req.body?.body ?? '').trim();
    if (!to || !body) {
      return res.status(400).json({ error: 'Phone number and message body are required' });
    }
    broadcastToRole('android', { type: 'send_sms', to, body });
    pushEvent({
      kind: 'sms_sent',
      title: `SMS to ${to}`,
      message: body,
      sender: to,
    });
    return res.json({ ok: true });
  });

  app.post('/api/dashboard/call-action', requireAuth, (req, res) => {
    const action = String(req.body?.action ?? '');
    const number = String(req.body?.number ?? '').trim();
    const replyText = String(req.body?.replyText ?? '').trim();
    if (!['answer', 'reject', 'quick_reply'].includes(action)) {
      return res.status(400).json({ error: 'Invalid call action' });
    }
    broadcastToRole('android', { type: 'call_action', action, number, replyText });
    pushEvent({
      kind: 'call_action',
      title: action === 'quick_reply' ? `Quick Reply to ${number}` : `Call: ${action}`,
      message: replyText || number || action,
    });
    return res.json({ ok: true });
  });

  app.post('/api/dashboard/make-call', requireAuth, (req, res) => {
    const number = String(req.body?.number ?? '').trim();
    if (!number) {
      return res.status(400).json({ error: 'Phone number is required' });
    }
    broadcastToRole('android', { type: 'make_call', number });
    pushEvent({
      kind: 'make_call',
      title: `Calling ${number}`,
      message: 'Dialing on Android phone',
      number,
    });
    return res.json({ ok: true, number });
  });

  // Dashboard upload to share a file FROM Mac TO Android
  app.post('/api/dashboard/share-file', requireAuth, upload.single('file'), (req, res) => {
    if (!req.file) {
      return res.status(400).json({ error: 'No file provided' });
    }
    broadcastToRole('android', {
      type: 'file_available',
      filename: req.file.filename,
      size: req.file.size,
      downloadPath: `/api/files/${encodeURIComponent(req.file.filename)}`,
    });
    pushEvent({
      kind: 'file_shared',
      title: 'File Ready for Android',
      message: `${req.file.filename} (${req.file.size} bytes)`,
      filename: req.file.filename,
    });
    return res.json({ ok: true, filename: req.file.filename });
  });

  const server = http.createServer(app);
  const wss = new WebSocketServer({ server, path: '/ws' });

  function broadcastToRole(role, payload) {
    const serialized = JSON.stringify(payload);
    for (const client of wss.clients) {
      if (client.readyState === 1 && client.airbridgeRole === role) {
        client.send(serialized);
      }
    }
  }

  wss.on('connection', (ws, req) => {
    const url = new URL(req.url || '/ws', 'http://localhost');
    const role = url.searchParams.get('role') === 'dashboard' ? 'dashboard' : 'android';
    const pin = url.searchParams.get('pin');
    const token = url.searchParams.get('token');
    const deviceName = url.searchParams.get('deviceName') || 'Android Phone';
    const isLocal = isLoopbackAddress(req.socket.remoteAddress);

    if (role === 'android' && pin !== config.pin && !validTokens.has(token || '')) {
      ws.close(4001, 'Unauthorized');
      return;
    }
    if (role === 'dashboard' && !isLocal && pin !== config.pin) {
      ws.close(4001, 'Unauthorized');
      return;
    }

    ws.airbridgeRole = role;
    ws.deviceId = crypto.randomUUID();

    if (role === 'android') {
      connectedDevices.set(ws.deviceId, {
        id: ws.deviceId,
        name: deviceName,
        connectedAt: new Date().toISOString(),
        battery: null,
        charging: null,
      });
      broadcastToRole('dashboard', {
        type: 'devices',
        devices: Array.from(connectedDevices.values()),
      });
      pushEvent({
        kind: 'connected',
        title: 'Android Connected',
        message: `${deviceName} is online`,
      });
    }

    ws.on('message', async (raw) => {
      let msg;
      try {
        msg = JSON.parse(raw.toString('utf8'));
      } catch {
        return;
      }

      if (msg.type === 'clipboard' && typeof msg.text === 'string') {
        suppressNextClipboardBroadcast = true;
        lastClipboardText = msg.text;
        await macos.writeClipboard(msg.text);
        pushEvent({
          kind: 'clipboard_received',
          title: 'Clipboard from Android',
          message: msg.text.slice(0, 120),
        });
      } else if (msg.type === 'notification') {
        const title = `${msg.app || 'Android'}: ${msg.title || 'Notification'}`;
        const body = String(msg.text || '');
        await macos.showNotification(title, body);
        pushEvent({ kind: 'notification', title, message: body });
      } else if (msg.type === 'call') {
        const caller = msg.name || msg.number || 'Unknown Caller';
        const state = msg.state || 'ringing';
        await macos.showNotification(`Incoming Call (${state})`, caller, {
          sound: state === 'ringing',
        });
        pushEvent({
          kind: 'call',
          title: `Call (${state})`,
          message: caller,
          number: msg.number || '',
          state,
        });
      } else if (msg.type === 'sms_received') {
        const sender = String(msg.sender || 'Unknown');
        const body = String(msg.body || '');
        await macos.showNotification(`SMS from ${sender}`, body);
        pushEvent({
          kind: 'sms_received',
          title: `SMS from ${sender}`,
          message: body,
          sender,
        });
      } else if (msg.type === 'open_url' && typeof msg.url === 'string') {
        try {
          const opened = await macos.openUrl(msg.url);
          pushEvent({ kind: 'handoff', title: 'Opened URL on Mac', message: opened });
        } catch {
          // ignore invalid url
        }
      } else if (msg.type === 'battery' && connectedDevices.has(ws.deviceId)) {
        const device = connectedDevices.get(ws.deviceId);
        device.battery = msg.level;
        device.charging = Boolean(msg.charging);
        broadcastToRole('dashboard', {
          type: 'devices',
          devices: Array.from(connectedDevices.values()),
        });
      } else if (
        msg.type === 'voice_start' ||
        msg.type === 'voice_stop' ||
        msg.type === 'voice_audio'
      ) {
        const targetRole = role === 'dashboard' ? 'android' : 'dashboard';
        broadcastToRole(targetRole, msg);
        if (msg.type === 'voice_start') {
          pushEvent({
            kind: 'voice',
            title: 'Wi-Fi Voice Call',
            message: role === 'dashboard' ? 'Started from Mac' : 'Started from Android',
          });
        } else if (msg.type === 'voice_stop') {
          pushEvent({
            kind: 'voice',
            title: 'Wi-Fi Voice Call Ended',
            message: '',
          });
        }
      }
    });

    ws.on('close', () => {
      if (role === 'android' && connectedDevices.has(ws.deviceId)) {
        const device = connectedDevices.get(ws.deviceId);
        connectedDevices.delete(ws.deviceId);
        broadcastToRole('dashboard', {
          type: 'devices',
          devices: Array.from(connectedDevices.values()),
        });
        pushEvent({
          kind: 'disconnected',
          title: 'Android Disconnected',
          message: `${device.name} went offline`,
        });
      }
    });
  });

  let bonjourInstance = null;
  let clipboardTimer = null;

  async function start() {
    await new Promise((resolve) => {
      server.listen(config.port, '0.0.0.0', resolve);
    });
    const address = server.address();
    const activePort = typeof address === 'object' && address ? address.port : config.port;

    if (config.enableMdns) {
      bonjourInstance = new Bonjour();
      bonjourInstance.publish({
        name: config.deviceName,
        type: 'airbridge',
        port: activePort,
        txt: { app: 'AirBridge', version: '1.0.0' },
      });
    }

    lastClipboardText = await macos.readClipboard();
    clipboardTimer = setInterval(async () => {
      if (connectedDevices.size === 0) return;
      const current = await macos.readClipboard();
      if (current && current !== lastClipboardText) {
        lastClipboardText = current;
        if (suppressNextClipboardBroadcast) {
          suppressNextClipboardBroadcast = false;
          return;
        }
        broadcastToRole('android', { type: 'clipboard', text: current });
        pushEvent({
          kind: 'clipboard_sent',
          title: 'Mac Clipboard Synced',
          message: current.slice(0, 120),
        });
      }
    }, 1200);

    return { port: activePort, pin: config.pin, ip: getLocalIp(), uploadDir: config.uploadDir };
  }

  async function stop() {
    if (clipboardTimer) clearInterval(clipboardTimer);
    if (bonjourInstance) {
      bonjourInstance.unpublishAll(() => {
        bonjourInstance.destroy();
      });
    }
    for (const client of wss.clients) {
      client.close();
    }
    await new Promise((resolve) => server.close(resolve));
  }

  return { app, server, wss, config, start, stop };
}

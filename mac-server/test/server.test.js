import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import WebSocket from 'ws';
import { createAirBridgeServer } from '../src/server.js';

describe('AirBridge Mac Server', () => {
  let instance;
  let baseUrl;
  let wsUrl;
  let tmpDir;
  const TEST_PIN = '424242';

  before(async () => {
    tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), 'airbridge-test-'));
    instance = await createAirBridgeServer({
      port: 0,
      pin: TEST_PIN,
      uploadDir: tmpDir,
      enableMdns: false,
      enableMacOsNative: false,
    });
    const info = await instance.start();
    baseUrl = `http://127.0.0.1:${info.port}`;
    wsUrl = `ws://127.0.0.1:${info.port}/ws`;
  });

  after(async () => {
    await instance.stop();
    await fs.rm(tmpDir, { recursive: true, force: true });
  });

  it('returns public info without leaking the pairing PIN', async () => {
    const res = await fetch(`${baseUrl}/api/info`);
    assert.equal(res.status, 200);
    const body = await res.json();
    assert.equal(body.app, 'AirBridge');
    assert.equal(body.pin, undefined);
  });

  it('rejects pairing with wrong PIN and issues token for valid PIN', async () => {
    const bad = await fetch(`${baseUrl}/api/pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ pin: '000000', deviceName: 'Pixel 8' }),
    });
    assert.equal(bad.status, 401);

    const good = await fetch(`${baseUrl}/api/pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ pin: TEST_PIN, deviceName: 'Pixel 8' }),
    });
    assert.equal(good.status, 200);
    const data = await good.json();
    assert.equal(data.ok, true);
    assert.ok(data.token);
  });

  it('uploads and downloads a file over HTTP', async () => {
    const form = new FormData();
    form.append('file', new Blob(['hello airbridge'], { type: 'text/plain' }), 'hello.txt');

    const uploadRes = await fetch(`${baseUrl}/api/files/upload`, {
      method: 'POST',
      headers: { 'x-airbridge-pin': TEST_PIN },
      body: form,
    });
    assert.equal(uploadRes.status, 200);
    const uploadJson = await uploadRes.json();
    assert.equal(uploadJson.filename, 'hello.txt');

    const dlRes = await fetch(`${baseUrl}/api/files/hello.txt`, {
      headers: { 'x-airbridge-pin': TEST_PIN },
    });
    assert.equal(dlRes.status, 200);
    const text = await dlRes.text();
    assert.equal(text, 'hello airbridge');
  });

  it('syncs clipboard, notifications, calls, and handoff over WebSocket', async () => {
    const androidWs = new WebSocket(`${wsUrl}?role=android&pin=${TEST_PIN}&deviceName=OnePlus`);
    await new Promise((resolve) => androidWs.on('open', resolve));

    const receivedOnAndroid = [];
    androidWs.on('message', (raw) => receivedOnAndroid.push(JSON.parse(raw.toString())));

    androidWs.send(JSON.stringify({ type: 'clipboard', text: 'copied on phone' }));
    androidWs.send(JSON.stringify({ type: 'notification', app: 'WhatsApp', title: 'Mom', text: 'Call me' }));
    androidWs.send(JSON.stringify({ type: 'call', state: 'ringing', name: 'Mom', number: '+919999999999' }));
    androidWs.send(JSON.stringify({ type: 'battery', level: 88, charging: true }));

    await fetch(`${baseUrl}/api/dashboard/send-url`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url: 'https://github.com' }),
    });

    await fetch(`${baseUrl}/api/dashboard/ring`, { method: 'POST' });

    await fetch(`${baseUrl}/api/dashboard/send-sms`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ to: '+919876543210', body: 'Hello from Mac' }),
    });

    await fetch(`${baseUrl}/api/dashboard/call-action`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action: 'quick_reply', number: '+919999999999', replyText: 'Busy now' }),
    });

    await fetch(`${baseUrl}/api/dashboard/make-call`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ number: '+919876543210' }),
    });

    androidWs.send(JSON.stringify({ type: 'sms_received', sender: '+919876543210', body: 'OTP 1234' }));

    await new Promise((r) => setTimeout(r, 100));
    androidWs.close();

    assert.ok(receivedOnAndroid.some((m) => m.type === 'open_url' && m.url === 'https://github.com/'));
    assert.ok(receivedOnAndroid.some((m) => m.type === 'ring_phone'));
    assert.ok(receivedOnAndroid.some((m) => m.type === 'send_sms' && m.to === '+919876543210' && m.body === 'Hello from Mac'));
    assert.ok(receivedOnAndroid.some((m) => m.type === 'call_action' && m.action === 'quick_reply'));
    assert.ok(receivedOnAndroid.some((m) => m.type === 'make_call' && m.number === '+919876543210'));
  });

  it('relays Wi-Fi voice call control and audio frames between dashboard and Android', async () => {
    const dashWs = new WebSocket(`${wsUrl}?role=dashboard`);
    const androidWs = new WebSocket(`${wsUrl}?role=android&pin=${TEST_PIN}&deviceName=VoicePhone`);
    await Promise.all([
      new Promise((r) => dashWs.on('open', r)),
      new Promise((r) => androidWs.on('open', r)),
    ]);

    const androidMsgs = [];
    const dashMsgs = [];
    androidWs.on('message', (raw) => androidMsgs.push(JSON.parse(raw.toString())));
    dashWs.on('message', (raw) => dashMsgs.push(JSON.parse(raw.toString())));

    dashWs.send(JSON.stringify({ type: 'voice_start' }));
    dashWs.send(JSON.stringify({ type: 'voice_audio', data: 'AAAA' }));
    androidWs.send(JSON.stringify({ type: 'voice_audio', data: 'BBBB' }));
    dashWs.send(JSON.stringify({ type: 'voice_stop' }));

    await new Promise((r) => setTimeout(r, 100));
    dashWs.close();
    androidWs.close();

    assert.ok(androidMsgs.some((m) => m.type === 'voice_start'));
    assert.ok(androidMsgs.some((m) => m.type === 'voice_audio' && m.data === 'AAAA'));
    assert.ok(androidMsgs.some((m) => m.type === 'voice_stop'));
    assert.ok(dashMsgs.some((m) => m.type === 'voice_audio' && m.data === 'BBBB'));
  });
});

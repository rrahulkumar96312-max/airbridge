import os from 'node:os';
import { execFile, spawn } from 'node:child_process';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

/**
 * Finds the primary local IPv4 address on Wi-Fi / LAN.
 * @returns {string}
 */
export function getLocalIp() {
  const interfaces = os.networkInterfaces();
  for (const entries of Object.values(interfaces)) {
    if (!entries) continue;
    for (const info of entries) {
      if (info.family === 'IPv4' && !info.internal) {
        return info.address;
      }
    }
  }
  return '127.0.0.1';
}

/**
 * Creates macOS native integration helpers (clipboard, notifications, URL handoff).
 * Uses execFile/spawn without a shell to avoid command injection.
 * @param {{ enabled?: boolean }} options
 */
export function createMacOsBridge({ enabled = true } = {}) {
  const isMac = process.platform === 'darwin';
  let mockClipboard = '';

  async function readClipboard() {
    if (!enabled || !isMac) return mockClipboard;
    try {
      const { stdout } = await execFileAsync('pbpaste', [], {
        maxBuffer: 2 * 1024 * 1024,
      });
      return stdout;
    } catch {
      return '';
    }
  }

  async function writeClipboard(text) {
    const value = String(text ?? '');
    mockClipboard = value;
    if (!enabled || !isMac) return;

    await new Promise((resolve, reject) => {
      const proc = spawn('pbcopy', []);
      proc.on('error', reject);
      proc.on('close', (code) => {
        if (code === 0) resolve();
        else reject(new Error(`pbcopy exited with code ${code}`));
      });
      proc.stdin.end(value, 'utf8');
    });
  }

  async function showNotification(title, message, { sound = false } = {}) {
    if (!enabled || !isMac) return;
    const notifyLine = sound
      ? 'display notification (item 2 of argv) with title (item 1 of argv) sound name "Glass"'
      : 'display notification (item 2 of argv) with title (item 1 of argv)';
    const script = `on run argv\n${notifyLine}\nend run`;
    try {
      await execFileAsync('osascript', [
        '-e',
        script,
        String(title ?? 'AirBridge'),
        String(message ?? ''),
      ]);
    } catch {
      // Ignore notification errors if user disabled Script Editor notifications
    }
  }

  async function openUrl(rawUrl) {
    let parsed;
    try {
      parsed = new URL(rawUrl);
    } catch {
      throw new Error('Invalid URL');
    }
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
      throw new Error('Only http and https URLs are allowed');
    }
    if (!enabled || !isMac) return parsed.toString();
    await execFileAsync('open', [parsed.toString()]);
    return parsed.toString();
  }

  return {
    readClipboard,
    writeClipboard,
    showNotification,
    openUrl,
  };
}

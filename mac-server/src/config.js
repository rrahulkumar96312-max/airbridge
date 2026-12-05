import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';

/**
 * Generates a 6-digit pairing PIN for local Wi-Fi device authentication.
 * @returns {string}
 */
export function generatePin() {
  return String(crypto.randomInt(100000, 999999));
}

/**
 * Loads server configuration from environment variables with safe defaults.
 * @param {Partial<Record<string, unknown>>} overrides
 */
export function loadConfig(overrides = {}) {
  const port = Number(overrides.port ?? process.env.PORT ?? 3030);
  const pin = String(overrides.pin ?? process.env.AIRBRIDGE_PIN ?? generatePin());
  const uploadDir = String(
    overrides.uploadDir ??
      process.env.AIRBRIDGE_UPLOAD_DIR ??
      path.join(os.homedir(), 'Downloads', 'AirBridge')
  );
  const maxFileSizeBytes = Number(
    overrides.maxFileSizeBytes ?? 500 * 1024 * 1024
  );

  return {
    port,
    pin,
    uploadDir,
    maxFileSizeBytes,
    deviceName: os.hostname().replace(/\.local$/, ''),
    enableMdns: overrides.enableMdns ?? process.env.AIRBRIDGE_DISABLE_MDNS !== '1',
    enableMacOsNative:
      overrides.enableMacOsNative ?? process.env.AIRBRIDGE_MOCK_MACOS !== '1',
  };
}

import { createAirBridgeServer } from './server.js';

const instance = await createAirBridgeServer();
const info = await instance.start();

console.log('');
console.log('===========================================');
console.log('  AirBridge Mac Companion is Running');
console.log('===========================================');
console.log(`  Dashboard : http://localhost:${info.port}`);
console.log(`  LAN IP    : ${info.ip}:${info.port}`);
console.log(`  Pair PIN  : ${info.pin}`);
console.log(`  Files Dir : ${info.uploadDir}`);
console.log('===========================================');
console.log('');

process.on('SIGINT', async () => {
  await instance.stop();
  process.exit(0);
});

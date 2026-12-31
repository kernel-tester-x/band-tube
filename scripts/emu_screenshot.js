#!/usr/bin/env node
/**
 * Headless Xiaomi VelaOS 5.0 Emulator Screenshot Runner (212x520 Mi Band 10)
 * Uses @aiot-toolkit/emulator (bundled with aiot-toolkit 2.0) + official Xiaomi Vela CDN.
 *
 * Usage:
 *   node scripts/emu_screenshot.js --rpk band-quickapp/dist/com.marvis.bandtube.release.rpk --out emu-screenshots
 */
const fs = require('fs');
const path = require('path');
const os = require('os');
const { execSync } = require('child_process');

// Resolve @aiot-toolkit/emulator from band-quickapp/node_modules or global npm
function loadEmulatorPkg() {
  const candidates = [
    path.resolve(__dirname, '../band-quickapp/node_modules/@aiot-toolkit/emulator'),
    path.resolve(process.cwd(), 'band-quickapp/node_modules/@aiot-toolkit/emulator'),
    path.resolve(process.cwd(), 'node_modules/@aiot-toolkit/emulator'),
    '@aiot-toolkit/emulator',
  ];
  for (const c of candidates) {
    try {
      return require(c);
    } catch (_) {}
  }
  throw new Error('Could not resolve @aiot-toolkit/emulator. Run npm install in band-quickapp first.');
}

const args = process.argv.slice(2);
function getArg(flag, fallback) {
  const idx = args.indexOf(flag);
  return idx !== -1 && args[idx + 1] ? args[idx + 1] : fallback;
}

const rpkPath = path.resolve(getArg('--rpk', 'band-quickapp/dist/com.marvis.bandtube.release.rpk'));
const outDir = path.resolve(getArg('--out', 'emu-screenshots'));
const pkgName = getArg('--pkg', 'com.marvis.bandtube');
const vvdName = getArg('--name', 'MiBand10CI');
const grpcPort = parseInt(getArg('--grpc-port', '18777'), 10);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function main() {
  fs.mkdirSync(outDir, { recursive: true });
  if (!fs.existsSync(rpkPath)) {
    throw new Error(`RPK not found: ${rpkPath}`);
  }

  const { VvdManager, VelaImageType, IVvdArchType } = loadEmulatorPkg();
  const sdkHome = path.resolve(os.homedir(), '.vela/sdk');
  const vvdHome = path.resolve(os.homedir(), '.vela/vvd');
  const vvd = new VvdManager({ sdkHome, vvdHome });

  console.log('[EMU] Checking/downloading official Xiaomi Vela SDK parts...');
  const missingParts = await vvd.getNotInstalledSDKPart();
  if (missingParts.length > 0) {
    console.log('[EMU] Downloading SDK parts:', missingParts.join(', '));
    const dl = await vvd.downloadSDK({ force: false, cliProgress: false, parallelDownloads: 4 });
    await dl.downlodPromise;
  }

  if (!vvd.hasLocaleImage(VelaImageType.VELA_WATCH_5)) {
    console.log('[EMU] Downloading official vela-watch-5.0 image (220MB, supports custom 212x520)...');
    const imgDl = await vvd.downloadImage(VelaImageType.VELA_WATCH_5);
    await imgDl.downlodPromise;
  }

  // Delete stale VVD so every CI run boots clean
  try { vvd.deleteVvd(vvdName); } catch (_) {}

  console.log('[EMU] Creating Mi Band 10 VVD (212x520, density=320 enum)...');
  vvd.createVvd({
    name: vvdName,
    arch: IVvdArchType.arm,
    width: '212',
    height: '520',
    density: '320', // QEMU accepts enum 120..640; 326 exits with code 138
    shape: 'pill',
    imageType: VelaImageType.VELA_WATCH_5,
  });

  console.log('[EMU] Booting headless VelaOS 5.0 QEMU emulator...');
  const { emulatorInstance, getAgent } = await vvd.startVvd({
    vvdName,
    qtHideWindow: true, // auto-selects -no-window on headless Linux
    grpcPort,
    stdoutCallback: (line) => {
      if (/error|exception|fatal|Start main loop|onInstallResult/i.test(line)) {
        console.log('[VELA]', line.trim());
      }
    },
    stderrCallback: (line) => {
      if (/error|fatal/i.test(line)) console.error('[VELA-ERR]', line.trim());
    },
  });

  const agent = getAgent();
  try {
    await agent.waitForReady();
    console.log('[EMU] gRPC ready. Deploying RPK:', path.basename(rpkPath));

    const sn = emulatorInstance.sn || 'emulator-5554';
    const remoteRpk = `/data/app/${pkgName}.rpk`;
    execSync(`adb -s ${sn} push "${rpkPath}" "${remoteRpk}"`, { stdio: 'inherit' });
    await emulatorInstance.install(remoteRpk);
    console.log('[EMU] RPK installed! Launching app...');

    try {
      await emulatorInstance.startApp(pkgName);
    } catch (e) {
      // startApp logcat listener sometimes times out even when app renders cleanly
      console.log('[EMU] startApp wait finished with note:', String(e));
    }

    await sleep(4000);

    // 1. Capture Home screen
    const homePng = await agent.getScreenshot();
    fs.writeFileSync(path.join(outDir, '01_home.png'), homePng);
    console.log('[EMU] Saved 01_home.png (', homePng.length, 'bytes )');

    // 2. Click Shorts tab (bottom right pill: ~x=150, y=460) and capture Shorts UI
    agent.sendMouse({ x: 150, y: 460, buttons: 1 });
    await sleep(120);
    agent.sendMouse({ x: 150, y: 460, buttons: 0 });
    await sleep(2500);

    const shortsPng = await agent.getScreenshot();
    fs.writeFileSync(path.join(outDir, '02_shorts.png'), shortsPng);
    console.log('[EMU] Saved 02_shorts.png (', shortsPng.length, 'bytes )');

    console.log('[EMU] All screenshots captured successfully!');
  } finally {
    try { agent.close(); } catch (_) {}
    try { await vvd.stopVvd(vvdName, 5000); } catch (_) {}
  }
}

main().catch((err) => {
  console.error('[EMU] FAILED:', err);
  process.exit(1);
});

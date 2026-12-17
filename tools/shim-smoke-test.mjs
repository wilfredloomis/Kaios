#!/usr/bin/env node
/**
 * Syntax- and coverage-checks the KaiOS compatibility shim.
 *
 * The shim is ~2,300 lines of JavaScript held in Kotlin raw strings, so the Kotlin
 * compiler never looks at it: a stray brace or a typo only shows up as a blank app on
 * a device. This extracts every raw-string block from ShimProvider.kt, substitutes the
 * Kotlin interpolations with representative values, and parses the result, then asserts
 * that the APIs KaiOS packages depend on are actually defined.
 *
 * Usage: node tools/shim-smoke-test.mjs
 */
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import vm from 'node:vm';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const shimSource = join(root, 'app/src/main/java/com/kaios/runner/compatibility/ShimProvider.kt');

const failures = [];
function check(name, condition, detail) {
  if (condition) {
    console.log(`  ok   ${name}`);
  } else {
    failures.push(detail ? `${name}: ${detail}` : name);
    console.log(`  FAIL ${name}${detail ? ` — ${detail}` : ''}`);
  }
}

/** Pulls out each `"""..."""` raw string in the file. */
function extractRawStrings(source) {
  const blocks = [];
  let index = 0;
  while (true) {
    const start = source.indexOf('"""', index);
    if (start < 0) break;
    const end = source.indexOf('"""', start + 3);
    if (end < 0) break;
    blocks.push(source.slice(start + 3, end));
    index = end + 3;
  }
  return blocks;
}

/**
 * Replaces `${...}` Kotlin interpolations with JavaScript-valid stand-ins. Profile
 * dimensions and lists become literals of the right shape so the parse is meaningful.
 */
function substituteInterpolations(block) {
  return block.replace(/\$\{[^}]*\}/g, (match) => {
    if (/screenWidth/.test(match)) return '320';
    if (/screenHeight/.test(match)) return '240';
    if (/clockOffset/.test(match)) return '0';
    if (/joinToString|availableApis|List|listOf/.test(match)) return '"a","b"';
    if (/\.id\b|\.name\b|userAgent|description/.test(match)) return 'placeholder';
    return '0';
  });
}

const source = readFileSync(shimSource, 'utf8');
const blocks = extractRawStrings(source);

console.log(`ShimProvider.kt: ${blocks.length} embedded script blocks`);
check('shim blocks were found', blocks.length >= 8, `only ${blocks.length} found`);

// --- 1. Every block must parse as JavaScript --------------------------------------
let combined = '';
blocks.forEach((block, i) => {
  const js = substituteInterpolations(block);
  combined += js + '\n';
  let parsed = true;
  let reason = '';
  try {
    new vm.Script(js, { filename: `shim-block-${i}.js` });
  } catch (error) {
    parsed = false;
    reason = error.message;
  }
  check(`block ${i} parses`, parsed, reason);
});

// --- 2. The APIs KaiOS packages actually call must be present ----------------------
const requiredApis = [
  // Core bridge
  'KaiOSHost',
  '__kaiosBridgeMessage',
  // Legacy Firefox OS / KaiOS surface
  'mozApps',
  'mozSettings',
  'mozAlarms',
  'mozContacts',
  'mozL10n',
  'getDeviceStorage',
  'MozActivity',
  'mozMobileConnection',
  'mozMobileConnections',
  'mozBluetooth',
  'mozNfc',
  'mozWifiManager',
  'mozTelephony',
  'mozPower',
  'mozIccManager',
  'mozAudioChannelManager',
  'mozSetMessageHandler',
  'mozFMRadio',
  'mozFMManager',
  'mozDownloadManager',
  // Standard APIs legacy apps still expect to exist
  'navigator.vibrate',
  'navigator.getBattery',
  'navigator.geolocation',
  'navigator.getGamepads',
  'navigator.share',
  'navigator.mozRequestWakeLock',
  'navigator.requestWakeLock',
  'window.Notification',
  'mozLockOrientation',
  'mozUnlockOrientation',
];
for (const api of requiredApis) {
  check(`exposes ${api}`, combined.includes(api));
}

// --- 3. The fixed-viewport facade must be driven by the profile -------------------
check(
  'viewport meta uses the profile width',
  /meta\.setAttribute\('content', 'width=' \+ TARGET_WIDTH/.test(combined),
);
check(
  'window.screen reports the profile dimensions',
  /defineProperty\(window\.screen/.test(combined) && /availWidth/.test(combined),
);
check(
  'Date uses the isolated emulator clock',
  /NativeDate\.now\(\) \+ 0/.test(combined) && combined.includes("'setEmulatorTime'"),
);

// --- 4. The bridge must not be reachable from a cross-origin document -------------
check(
  'bridge posts to the loopback endpoint only',
  combined.includes("fetch('/__kaios_bridge'"),
);

// --- 5. mozFMRadio must report real tuner state, never a fabricated signal --------
// A constant signalStrength makes a band scan "find" a station at every channel step,
// which is exactly how a fake radio gives itself away.
check(
  'mozFMRadio reports no signal by default',
  /signalStrength:\s*0\b/.test(combined) && !/signalStrength:\s*1\b/.test(combined),
);
check(
  'mozFMRadio does not hard-code an available antenna',
  /antennaAvailable:\s*false/.test(combined) && !/antennaAvailable:\s*true/.test(combined),
);
check(
  'mozFMRadio is backed by the native bridge',
  combined.includes("'fmRadioEnable'") && combined.includes("'getFmRadioState'"),
);
check(
  'mozDownloadManager is backed by the native bridge',
  combined.includes("'listDownloads'") && combined.includes("'startDownload'"),
);

console.log('');
if (failures.length) {
  console.error(`${failures.length} check(s) failed:`);
  failures.forEach((failure) => console.error(`  - ${failure}`));
  process.exit(1);
}
console.log(`All ${requiredApis.length + blocks.length + 8} shim checks passed.`);

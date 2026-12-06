// Behavioral checks with simulated inputs. These do not claim physical sensor access.
const fs = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const [file, settingsFile] = process.argv.slice(2);
const settings = JSON.parse(fs.readFileSync(settingsFile, 'utf8'));
const { chromium } = require(settings.playwright);

(async () => {
  const browser = await chromium.launch({ executablePath: settings.chrome, headless: true, args: ['--no-sandbox', '--disable-dev-shm-usage'] });
  const errors = [];
  let checks = 0;
  async function open(permission = 'granted', angle = 0) {
    const page = await browser.newPage({ viewport: { width: 393, height: 840 }, isMobile: true, hasTouch: true });
    page.setDefaultTimeout(4000);
    await page.addInitScript(({ permission, angle }) => {
      window.__tiltTestAngle = angle;
      window.__tiltHidden = false;
      window.__permissionCalls = 0;
      Object.defineProperty(screen.orientation, 'angle', { get: () => window.__tiltTestAngle });
      Object.defineProperty(document, 'hidden', { get: () => window.__tiltHidden });
      Object.defineProperty(document, 'visibilityState', { get: () => window.__tiltHidden ? 'hidden' : 'visible' });
      for (const type of [window.DeviceOrientationEvent, window.DeviceMotionEvent]) {
        if (type) Object.defineProperty(type, 'requestPermission', { configurable: true, value: async () => { window.__permissionCalls++; return permission; } });
      }
    }, { permission, angle });
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(pathToFileURL(path.resolve(file)).href);
    await page.evaluate(() => { localStorage.clear(); });
    await page.reload();
    return page;
  }
  const sample = async (page, beta, gamma) => {
    await page.evaluate(({ beta, gamma }) => {
      const event = new Event('deviceorientation');
      Object.defineProperties(event, { beta: { value: beta }, gamma: { value: gamma } });
      window.dispatchEvent(event);
    }, { beta, gamma });
    await page.waitForTimeout(280);
  };
  const state = page => page.evaluate(() => ({ state: document.body.dataset.gyroStatus, angle: +document.body.dataset.gyroAngle,
    count: +document.getElementById('gyroCount').textContent, label: document.getElementById('gyroStatus').textContent,
    centerDisabled: document.getElementById('gyroRecenter').disabled, permissionCalls: window.__permissionCalls }));
  const requireTrue = (condition, message) => { if (!condition) throw Error(message); };
  async function check(name, callback) {
    try { await callback(); checks++; console.log('PASS ' + name); }
    catch (error) { errors.push(name + ': ' + error.message); console.log('FAIL ' + name + ': ' + error.message); }
  }
  try {
    await check('waits for valid data and reports a timeout', async () => {
      const page = await open();
      try {
        requireTrue((await state(page)).label === '傾き OFF', 'Initial label must be 傾き OFF');
        await page.click('#gyroBtn');
        requireTrue((await state(page)).state !== 'receiving', 'ON before a sensor sample');
        requireTrue(!/ON/.test(await page.locator('#domToast').textContent()), 'Toast claims ON before data arrives');
        await sample(page, null, null);
        await sample(page, NaN, NaN);
        await sample(page, Infinity, Infinity);
        requireTrue((await state(page)).count === 0, 'Invalid samples counted as received');
        await page.waitForTimeout(3800);
        const result = await state(page);
        requireTrue(result.label.includes('データ未受信'), 'Waiting forever without reporting データ未受信');
        requireTrue(result.centerDisabled, 'Center adjustment must be disabled without fresh data');
      } finally { await page.close(); }
    });
    for (const [rotation, expected] of [[0, 10], [90, 10], [180, -10], [270, -10]]) {
      await check('screen orientation ' + rotation, async () => {
        const page = await open('granted', rotation);
        try {
          await page.click('#gyroBtn');
          await sample(page, 0, 0);
          await sample(page, 10, 10);
          const result = await state(page);
          requireTrue(result.state === 'receiving', 'A finite sample was not accepted');
          requireTrue(Math.abs(result.angle - expected) < .2, `Expected ${expected}°, got ${result.angle}°`);
        } finally { await page.close(); }
      });
    }
    await check('calibration inversion stale data and hidden pages', async () => {
      const page = await open();
      try {
        await page.click('#gyroBtn'); await sample(page, 0, 12);
        await page.click('#gearBtn'); await page.click('#gyroRecenter'); await sample(page, 0, 22);
        requireTrue(Math.abs((await state(page)).angle - 10) < .2, 'Calibration does not subtract the current holding angle');
        await page.click('#setGyroInv'); await sample(page, 0, 27);
        requireTrue(Math.abs((await state(page)).angle + 15) < .2, 'Left/right inversion failed');
        await page.waitForTimeout(3200);
        requireTrue((await state(page)).state !== 'receiving', 'Stale data still reports ON');
        requireTrue((await state(page)).centerDisabled, 'Stale data can still be used as the center');
        const count = (await state(page)).count;
        await page.evaluate(() => { window.__tiltHidden = true; document.dispatchEvent(new Event('visibilitychange')); });
        await sample(page, 0, 35);
        requireTrue((await state(page)).count === count, 'Hidden page accepts new readings');
      } finally { await page.close(); }
    });
    await check('permission denial is visible', async () => {
      const page = await open('denied');
      try { await page.click('#gyroBtn'); requireTrue((await state(page)).state === 'denied', 'Permission denial is hidden as OFF'); }
      finally { await page.close(); }
    });
    await check('gravity fallback rejects invalid data and agrees with orientation', async () => {
      const page = await open();
      const motion = async gravity => {
        await page.evaluate(gravity => { const event = new Event('devicemotion'); Object.defineProperty(event, 'accelerationIncludingGravity', { value: gravity }); window.dispatchEvent(event); }, gravity);
        await page.waitForTimeout(280);
      };
      try {
        await page.click('#gyroBtn');
        await motion({ x: 0, y: 0, z: NaN }); await motion({ x: 0, y: 0, z: 0 });
        requireTrue((await state(page)).count === 0, 'Invalid gravity accepted');
        await motion({ x: 0, y: 0, z: 9.80665 });
        await motion({ x: -9.80665 * Math.sin(Math.PI / 18), y: 0, z: 9.80665 * Math.cos(Math.PI / 18) });
        const result = await state(page);
        requireTrue(result.state === 'receiving' && Math.abs(result.angle - 10) < .3, `Gravity direction mismatch: ${result.angle}°`);
      } finally { await page.close(); }
    });
  } finally { await browser.close(); }
  console.log(JSON.stringify({ ok: !errors.length, passed: checks, errors }, null, 2));
  process.exitCode = errors.length ? 1 : 0;
})().catch(error => { console.error(error); process.exit(1); });

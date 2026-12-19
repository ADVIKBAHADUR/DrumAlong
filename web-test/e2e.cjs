// End-to-end: serve docs/, open in headless Chromium with a fake mic playing a guitar WAV,
// press Play along, and watch the app listen, lock and join in.
// usage: node web-test/e2e.cjs <guitar.wav> <port or full URL>
const { chromium } = require('playwright');
(async () => {
  const [wavPath, port] = process.argv.slice(2);
  const proxy = process.env.HTTPS_PROXY || process.env.https_proxy;
  const browser = await chromium.launch({
    args: ['--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream',
      `--use-file-for-fake-audio-capture=${wavPath}`, '--autoplay-policy=no-user-gesture-required'],
    proxy: proxy ? { server: proxy, bypass: 'localhost,127.0.0.1' } : undefined,
  });
  const page = await browser.newPage({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1 });
  const errors = [];
  page.on('pageerror', e => errors.push('pageerror: ' + e.message));
  page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text()); });
  await page.goto(/^https?:/.test(port) ? port : `http://localhost:${port}/`);
  await page.waitForFunction(() => !document.getElementById('play').disabled, null, { timeout: 120000 });
  console.log('log:', (await page.textContent('#log')).trim().split('\n')[0]);
  await page.screenshot({ path: process.env.SHOT_DIR + '/ready.png' });
  await page.click('#play');
  for (let i = 0; i < 10; i++) {
    await page.waitForTimeout(3000);
    console.log(((i + 1) * 3 + 's').padStart(4), '|', await page.textContent('#status'), '|', await page.textContent('#info'));
  }
  await page.screenshot({ path: process.env.SHOT_DIR + '/playing.png' });
  await page.click('#play'); // stop -> recording kept
  await page.waitForTimeout(1500);
  console.log('recordings:', (await page.$$eval('#recs a', as => as.map(a => a.textContent))).join(', '));
  console.log('errors:', errors.length ? errors.join('\n') : 'none');
  await browser.close();
})();

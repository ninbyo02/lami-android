const fs = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const [file, chrome, library, screenshots] = process.argv.slice(2);

(async () => {
  const { chromium } = require(library);
  const browser = await chromium.launch({ executablePath: chrome, headless: true,
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--disable-background-networking'] });
  process.once('SIGTERM', () => browser.close().finally(() => process.exit(143)));
  const errors = [];
  try {
    for (const [width, height] of [[393, 840], [360, 640], [320, 568]]) {
      const page = await browser.newPage({ viewport: { width, height }, isMobile: true, hasTouch: true });
      page.setDefaultTimeout(5000);
      page.on('pageerror', error => errors.push(`${width}x${height}: ${error.message}`));
      await page.goto(pathToFileURL(file).href, { waitUntil: 'load', timeout: 8000 });
      await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
      const layout = await page.evaluate(() => {
        const problems = [];
        if (document.documentElement.scrollWidth > innerWidth + 2) problems.push('ページ全体が画面の横幅を超えています');
        for (const element of document.querySelectorAll('body *')) {
          const style = getComputedStyle(element);
          if (!['auto', 'scroll'].includes(style.overflowY) || element.scrollHeight <= element.clientHeight + 2 || element.scrollTop > 0) continue;
          const first = [...element.children].find(child => child.getBoundingClientRect().height > 0);
          if (first && first.getBoundingClientRect().top < element.getBoundingClientRect().top - 2) {
            problems.push(`${element.id || element.tagName}: メニュー上端が切れていてスクロールで戻れません`);
          }
        }
        return problems;
      });
      errors.push(...layout.map(error => `${width}x${height}: ${error}`));
      if (screenshots) {
        fs.mkdirSync(screenshots, { recursive: true });
        await page.screenshot({ path: path.join(screenshots, `${path.basename(file)}-${width}x${height}.png`) });
      }
      await page.close();
    }
  } finally {
    await browser.close();
  }
  console.log(JSON.stringify({ ok: !errors.length, errors }));
  process.exitCode = errors.length ? 1 : 0;
})().catch(error => {
  console.log(JSON.stringify({ ok: false, errors: [error.message] }));
  process.exitCode = 1;
});

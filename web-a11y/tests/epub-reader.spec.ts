import { expect, test } from '@playwright/test';
import {
  assertAccessible,
  assertNoHorizontalOverflow,
  gotoAndAssertOk,
  withDarkTheme,
} from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';
import { PNG_1X1 } from './fixtures/seed';

function crc32Ieee(bytes: Uint8Array): number {
  let crc = 0xffff_ffff;
  for (let i = 0; i < bytes.length; i += 1) {
    crc ^= bytes[i]!;
    for (let bit = 0; bit < 8; bit += 1) {
      crc = (crc >>> 1) ^ (0xedb8_8320 & -(crc & 1));
    }
  }
  return ~crc >>> 0;
}

function buildStoredZip(entries: Array<[string, Uint8Array]>): Buffer {
  const localParts: Buffer[] = [];
  const centralParts: Buffer[] = [];
  let offset = 0;

  for (const [name, data] of entries) {
    const nameBuf = Buffer.from(name, 'utf8');
    const dataBuf = Buffer.from(data);
    const crc = crc32Ieee(dataBuf);

    const localHeader = Buffer.alloc(30);
    localHeader.writeUInt32LE(0x0403_4b50, 0);
    localHeader.writeUInt16LE(20, 4);
    localHeader.writeUInt16LE(0x0800, 6);
    localHeader.writeUInt16LE(0, 8);
    localHeader.writeUInt32LE(0, 10);
    localHeader.writeUInt32LE(crc, 14);
    localHeader.writeUInt32LE(dataBuf.length, 18);
    localHeader.writeUInt32LE(dataBuf.length, 22);
    localHeader.writeUInt16LE(nameBuf.length, 26);
    localHeader.writeUInt16LE(0, 28);
    localParts.push(localHeader, nameBuf, dataBuf);

    const cdHeader = Buffer.alloc(46);
    cdHeader.writeUInt32LE(0x0201_4b50, 0);
    cdHeader.writeUInt16LE(20, 4);
    cdHeader.writeUInt16LE(20, 6);
    cdHeader.writeUInt16LE(0x0800, 8);
    cdHeader.writeUInt16LE(0, 10);
    cdHeader.writeUInt32LE(0, 12);
    cdHeader.writeUInt32LE(crc, 16);
    cdHeader.writeUInt32LE(dataBuf.length, 20);
    cdHeader.writeUInt32LE(dataBuf.length, 24);
    cdHeader.writeUInt16LE(nameBuf.length, 28);
    cdHeader.writeUInt16LE(0, 30);
    cdHeader.writeUInt16LE(0, 32);
    cdHeader.writeUInt16LE(0, 34);
    cdHeader.writeUInt16LE(0, 36);
    cdHeader.writeUInt32LE(0, 38);
    cdHeader.writeUInt32LE(offset, 42);
    centralParts.push(cdHeader, nameBuf);

    offset += localHeader.length + nameBuf.length + dataBuf.length;
  }

  const centralDir = Buffer.concat(centralParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x0605_4b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(centralDir.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);

  return Buffer.concat([...localParts, centralDir, eocd]);
}

function utf8(s: string): Buffer {
  return Buffer.from(s, 'utf8');
}

function buildSampleA11yEpub(): Buffer {
  const containerXml = `<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>`;

  const packageOpf = `<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>Letters from the North</dc:title>
    <dc:creator>Ada Lovelace</dc:creator>
    <dc:publisher>Northern Press</dc:publisher>
    <dc:date>1843</dc:date>
    <dc:language>en</dc:language>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="cov" href="Images/cover.png" media-type="image/png" properties="cover-image"/>
    <item id="fig1" href="Images/chart.png" media-type="image/png"/>
    <item id="ch1" href="Text/ch01.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch2" href="Text/ch02.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="ch1"/>
    <itemref idref="ch2"/>
  </spine>
</package>`;

  const navXhtml = `<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body>
  <nav epub:type="toc">
    <ol>
      <li>
        <a href="Text/ch01.xhtml">Chapter I: Departure</a>
        <ol>
          <li><a href="Text/ch01.xhtml#notes">Author Notes</a></li>
        </ol>
      </li>
      <li><a href="Text/ch02.xhtml">Chapter II: Observations</a></li>
    </ol>
  </nav>
</body>
</html>`;

  const ch1Xhtml = `<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>Chapter I: Departure</title></head>
<body>
  <h1 id="top">Chapter I: Departure</h1>
  <p>We departed harbor at dawn under a clear northern sky. See <a epub:type="noteref" href="ch02.xhtml#appendix">the appendix in Chapter II</a> for instrument calibrations.</p>
  <figure>
    <img src="../Images/chart.png" alt="Navigation chart"/>
    <figcaption>Figure 1. Coastal soundings.</figcaption>
  </figure>
  <h2 id="notes">Author Notes</h2>
  <p>Compass bearings were recorded hourly throughout the voyage.</p>
</body>
</html>`;

  // Long scrollable chapter with two occurrences of "emerald shimmer" (one spanning <em> near the bottom)
  // so search-jump scroll-into-view and char_offset targeting are genuinely verified.
  const fillerParagraphs = Array.from(
    { length: 24 },
    (_, i) =>
      `<p>Log entry ${i + 1}: Wind held steady from the north-northeast while soundings confirmed deep water along the shelf.</p>`,
  ).join('\n  ');

  const ch2Xhtml = `<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Chapter II: Observations</title></head>
<body>
  <h1>Chapter II: Observations</h1>
  <p>At midnight we noted an initial emerald shimmer across the ice pack.</p>
  ${fillerParagraphs}
  <p>Hours later the aurora returned with a second <em>emerald</em> shimmer directly overhead.</p>
  <h2 id="appendix">Instrument Appendix</h2>
  <p>All chronometers kept exact sidereal time across both watches.</p>
</body>
</html>`;

  return buildStoredZip([
    ['mimetype', utf8('application/epub+zip')],
    ['META-INF/container.xml', utf8(containerXml)],
    ['OEBPS/package.opf', utf8(packageOpf)],
    ['OEBPS/nav.xhtml', utf8(navXhtml)],
    ['OEBPS/Images/cover.png', PNG_1X1],
    ['OEBPS/Images/chart.png', PNG_1X1],
    ['OEBPS/Text/ch01.xhtml', utf8(ch1Xhtml)],
    ['OEBPS/Text/ch02.xhtml', utf8(ch2Xhtml)],
  ]);
}

const MINIMAL_PDF = Buffer.from('%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n', 'utf8');

describeRocheA11y('Roche Web Accessibility — Unified Document Upload & EPUB Reader', (ctx) => {
  test('uploads EPUB & PDF via Quick Capture modal, preserves sibling drafts, navigates chapters/TOC/links/search/shortcuts, and passes axe in light & dark modes', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    await gotoAndAssertOk(page, ctx.server.baseUrl, '/queue', '/queue');

    // 1. Open Upload tab from Queue right rail
    const railUploadBtn = page.locator('aside.queue-rail button', {
      hasText: 'Upload EPUB / PDF…',
    });
    await expect(railUploadBtn).toBeVisible();
    await railUploadBtn.click();

    const dialog = page.locator('#roche-quick-log-dialog');
    await expect(dialog).toBeVisible();
    const uploadTab = dialog.locator('#roche-ql-tab-upload');
    await expect(uploadTab).toHaveAttribute('aria-selected', 'true');

    // Verify modal internal overflow (including 320px reflow) + roving tab keyboard navigation
    const modalOverflows = await dialog.evaluate((el) => el.scrollWidth > el.clientWidth + 1);
    expect(modalOverflows).toBe(false);

    await uploadTab.focus();
    await page.keyboard.press('Home');
    await expect(dialog.locator('#roche-ql-tab-media')).toHaveAttribute('aria-selected', 'true');
    await page.keyboard.press('ArrowRight');
    await expect(dialog.locator('#roche-ql-tab-url')).toHaveAttribute('aria-selected', 'true');
    await page.keyboard.press('ArrowRight');
    await expect(uploadTab).toHaveAttribute('aria-selected', 'true');

    // Verify modal accessibility in light theme, then dark theme
    await assertNoHorizontalOverflow(page, 'Upload EPUB/PDF modal (light)');
    await assertAccessible(page, 'Upload EPUB/PDF modal (light)');
    await dialog.locator('.js-modal-close').first().click();
    await expect(dialog).not.toBeVisible();

    await withDarkTheme(page, async () => {
      await railUploadBtn.click();
      await expect(dialog).toBeVisible();
      await assertNoHorizontalOverflow(page, 'Upload EPUB/PDF modal (dark)');
      await assertAccessible(page, 'Upload EPUB/PDF modal (dark)');
      await dialog.locator('.js-modal-close').first().click();
      await expect(dialog).not.toBeVisible();
    });

    await railUploadBtn.click();
    await expect(dialog).toBeVisible();

    // 2. Unsupported file type shows clear client-side validation error
    const fileInput = dialog.locator('#qlm-upload-file');
    await fileInput.setInputFiles({
      name: 'notes.txt',
      mimeType: 'text/plain',
      buffer: Buffer.from('plain text', 'utf8'),
    });
    await expect(dialog.locator('.notice-error')).toContainText('Unsupported file type');

    // 3. Selecting a file then clicking Remove restores focus cleanly to the file chooser button
    const epubBuffer = buildSampleA11yEpub();
    await fileInput.setInputFiles({
      name: 'letters_from_the_north.epub',
      mimeType: 'application/epub+zip',
      buffer: epubBuffer,
    });
    await expect(dialog.locator('.upload-format-badge')).toHaveText('EPUB');
    await expect(dialog.locator('#qlm-upload-kind option[value=""]')).toHaveText('Auto (Book)');

    await dialog.locator('button', { hasText: 'Remove' }).click();
    await expect(dialog.locator('.upload-dropzone-trigger')).toBeFocused();

    // 4. Dirty sibling-tab protection: type draft in Save URL tab, upload a PDF with Open in Reader,
    //    choose Keep Editing -> stays in modal on Save URL tab without losing draft!
    await dialog.locator('#roche-ql-tab-url').click();
    await dialog.locator('#qlm-url').fill('https://example.org/unsaved-draft');
    await uploadTab.click();

    await fileInput.setInputFiles({
      name: 'attention_notes.pdf',
      mimeType: 'application/pdf',
      buffer: MINIMAL_PDF,
    });
    await expect(dialog.locator('.upload-format-badge')).toHaveText('PDF');
    await expect(dialog.locator('#qlm-upload-kind option[value=""]')).toHaveText('Auto (Paper)');
    await dialog.locator('label', { hasText: 'Open in Reader after upload' }).click();

    const [pdfUploadResp] = await Promise.all([
      page.waitForResponse(
        (r) =>
          new URL(r.url()).pathname === '/api/v1/documents/upload' &&
          r.request().method() === 'POST',
      ),
      dialog.locator('button[type="submit"]', { hasText: 'Upload Document' }).click(),
    ]);
    expect(pdfUploadResp.status()).toBe(201);

    const confirmModal = page.locator('#roche-confirm-dialog');
    await expect(confirmModal).toBeVisible();
    await confirmModal.locator('button', { hasText: 'Keep Editing' }).click();
    await expect(dialog).toBeVisible();
    await expect(dialog.locator('#qlm-url')).toHaveValue('https://example.org/unsaved-draft');

    // Clear the URL draft and upload our EPUB with Open in Reader checked
    await dialog.locator('#qlm-url').fill('');
    await uploadTab.click();
    await fileInput.setInputFiles({
      name: 'letters_from_the_north.epub',
      mimeType: 'application/epub+zip',
      buffer: epubBuffer,
    });
    await dialog.locator('label', { hasText: 'Open in Reader after upload' }).click();

    const [uploadResp] = await Promise.all([
      page.waitForResponse(
        (r) =>
          new URL(r.url()).pathname === '/api/v1/documents/upload' &&
          r.request().method() === 'POST',
      ),
      dialog.locator('button[type="submit"]', { hasText: 'Upload Document' }).click(),
    ]);
    expect(uploadResp.status()).toBe(201);

    // 5. Navigates directly into EPUB Reader and renders Chapter 1 with inline image + cover on desktop
    await page.waitForURL(/\/reader\/[^/]+/);
    await expect(page.locator('.reader-header h2')).toContainText('Letters from the North');
    await expect(page.locator('.reader-epub-toolbar')).toBeVisible();
    await expect(page.locator('.epub-pos-count')).toHaveText('1 / 2');
    await expect(page.locator('.reader-epub-prose')).toContainText(
      'We departed harbor at dawn under a clear northern sky.',
    );

    const inlineImg = page.locator('.reader-epub-prose img[alt="Navigation chart"]');
    await expect(inlineImg).toBeVisible();
    await expect
      .poll(async () => inlineImg.evaluate((el: HTMLImageElement) => el.naturalWidth))
      .toBeGreaterThan(0);

    await assertNoHorizontalOverflow(page, 'EPUB Reader Chapter 1 (light)');
    await assertAccessible(page, 'EPUB Reader Chapter 1 (light)');
    await withDarkTheme(page, async () => {
      await assertNoHorizontalOverflow(page, 'EPUB Reader Chapter 1 (dark)');
      await assertAccessible(page, 'EPUB Reader Chapter 1 (dark)');
    });

    // 6. Cross-chapter internal link jumps to Chapter 2; floating Back return pill is reachable & restores Chapter 1
    await page.locator('.reader-epub-prose a', { hasText: 'the appendix in Chapter II' }).click();
    await expect(page.locator('.epub-pos-count')).toHaveText('2 / 2');
    await expect(page.locator('.reader-epub-prose')).toContainText(
      'All chronometers kept exact sidereal time across both watches.',
    );

    const floatingBackBtn = page.locator('.epub-floating-return-btn');
    await expect(floatingBackBtn).toBeVisible();
    await floatingBackBtn.click();
    await expect(page.locator('.epub-pos-count')).toHaveText('1 / 2');
    await expect(page.locator('.epub-chapter-region')).toBeFocused();

    // 7. In-book search: open via 'f' shortcut, search multi-occurrence phrase spanning <em>,
    //    click 2nd occurrence -> verifies viewport actually scrolls down to the highlighted mark!
    await page.keyboard.press('f');
    const searchPanel = page.locator('#reader-epub-search');
    await expect(searchPanel).toBeVisible();
    const searchInput = searchPanel.locator('#epub-search-input');
    await expect(searchInput).toBeFocused();

    await searchInput.fill('emerald shimmer');
    await searchPanel.locator('button[type="submit"]', { hasText: 'Find' }).click();
    await expect(searchPanel.locator('.epub-search-status')).toContainText('2 matches');
    await expect(searchPanel.locator('.epub-search-hit')).toHaveCount(2);

    await assertNoHorizontalOverflow(page, 'EPUB Reader Search Panel (light)');
    await assertAccessible(page, 'EPUB Reader Search Panel (light)');
    await withDarkTheme(page, async () => {
      await assertAccessible(page, 'EPUB Reader Search Panel (dark)');
    });

    // Click the 2nd match (near the bottom of the long scrollable Chapter 2, spanning <em>emerald</em> shimmer)
    await searchPanel.locator('.epub-search-hit').nth(1).click();
    await expect(page.locator('.epub-pos-count')).toHaveText('2 / 2');
    const marks = page.locator('.reader-epub-prose mark.epub-search-mark');
    await expect(marks.first()).toBeVisible();
    const highlightedText = await marks.evaluateAll((els) =>
      els.map((el) => el.textContent ?? '').join(''),
    );
    expect(highlightedText.toLowerCase()).toBe('emerald shimmer');

    // Viewport must actually have scrolled down (not yanked back to y=0!)
    const scrollYAfterJump = await page.evaluate(() => window.scrollY);
    expect(scrollYAfterJump).toBeGreaterThan(100);

    // Clear search retains focus on input; Escape closes search & returns focus to Search toolbar button
    await searchPanel.locator('button', { hasText: 'Clear' }).click();
    await expect(searchInput).toBeFocused();
    await page.keyboard.press('Escape');
    await expect(searchPanel).toHaveCount(0);
    await expect(
      page.locator('.reader-epub-toolbar button[aria-controls="reader-epub-search"]'),
    ).toBeFocused();

    // 8. Keyboard 'p' / 'n' chapter navigation + TOC jump + font size adjustment
    await page.keyboard.press('p');
    await expect(page.locator('.epub-pos-count')).toHaveText('1 / 2');

    const vpWidth = page.viewportSize()?.width ?? 1280;
    if (vpWidth > 1020) {
      await page
        .locator('aside.reader-rail .reader-epub-toc button', {
          hasText: 'Chapter II: Observations',
        })
        .click();
    } else {
      const compactToc = page.locator('details.reader-compact-toc');
      await compactToc.locator('summary').click();
      await compactToc
        .locator('.reader-epub-toc button', { hasText: 'Chapter II: Observations' })
        .click();
      await expect(compactToc).not.toHaveAttribute('open', '');
    }
    await expect(page.locator('.epub-pos-count')).toHaveText('2 / 2');

    // 9. Reading position persists and resumes on full page reload
    const patchPromise = page.waitForResponse(
      (r) =>
        new URL(r.url()).pathname.startsWith('/api/v1/items/') && r.request().method() === 'PATCH',
    );
    await page.evaluate(() => {
      window.scrollTo(0, Math.round(document.documentElement.scrollHeight * 0.35));
    });
    const patchResp = await patchPromise;
    expect(patchResp.status()).toBe(200);

    await page.reload({ waitUntil: 'load' });
    await expect(page.locator('.epub-pos-count')).toHaveText('2 / 2');

    const articleEl = page.locator('article.reader-article');
    const initialSize = await articleEl.getAttribute('data-reader-size');
    const fontIncSelector =
      vpWidth > 1020
        ? 'aside.reader-rail button.js-font-inc'
        : '.reader-compact-tools button.js-font-inc';
    await page.locator(fontIncSelector).click();
    await expect(articleEl).not.toHaveAttribute('data-reader-size', initialSize ?? '');
  });
});

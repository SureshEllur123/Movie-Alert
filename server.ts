import express from 'express';
import { createServer as createViteServer } from 'vite';
import path from 'path';
import { fileURLToPath } from 'url';

/**
 * Optional companion server for the WEB build only.
 *
 * BookMyShow and District offer no official public API and browsers cannot
 * fetch their pages cross-origin, so this server fetches public
 * bookmyshow.com / district.in pages server-side and returns the HTML for
 * the client-side parser. It never fabricates shows or seats: upstream
 * errors (including bot-check 403/429 responses, which we do not bypass)
 * are surfaced as errors.
 *
 * The Android app does not use this server; its native engine fetches
 * pages directly on-device.
 */

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.env.PORT) || 3000;
const MAX_PAGE_BYTES = 3_000_000;

function isAllowedUrl(raw: string): URL | null {
  try {
    const url = new URL(raw);
    if (url.protocol !== 'https:') return null;
    const host = url.hostname.toLowerCase();
    const allowed =
      host === 'bookmyshow.com' ||
      host.endsWith('.bookmyshow.com') ||
      host === 'district.in' ||
      host.endsWith('.district.in');
    return allowed ? url : null;
  } catch {
    return null;
  }
}

async function startServer() {
  const app = express();
  app.use(express.json());

  app.get('/api/health', (_req, res) => {
    res.json({ ok: true, service: 'cinema-alert-companion' });
  });

  app.get('/api/page', async (req, res) => {
    const target = isAllowedUrl(String(req.query.url ?? ''));
    if (!target) {
      return res.status(400).json({
        error: 'Only https://bookmyshow.com and https://district.in URLs can be fetched.',
      });
    }
    try {
      const upstream = await fetch(target, {
        headers: {
          Accept: 'text/html,application/xhtml+xml',
          'Accept-Language': 'en-IN,en;q=0.9',
          'User-Agent':
            'Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36 CinemaAlert/1.0',
        },
        redirect: 'follow',
        signal: AbortSignal.timeout(20_000),
      });
      if (!upstream.ok) {
        return res.status(502).json({
          error: `Provider returned HTTP ${upstream.status} for ${target.hostname}. ` +
            'The platform may be blocking automated access; try a direct booking URL.',
        });
      }
      const finalUrl = isAllowedUrl(upstream.url);
      if (!finalUrl) {
        return res.status(502).json({ error: 'Provider redirected off-platform.' });
      }
      const html = (await upstream.text()).slice(0, MAX_PAGE_BYTES);
      if (/captcha|are you a robot|verify you are human/i.test(html)) {
        return res.status(502).json({
          error: 'Provider presented a bot check, which this app does not bypass.',
        });
      }
      return res.json({ url: finalUrl.toString(), html });
    } catch (err) {
      return res.status(502).json({
        error: `Could not fetch provider page: ${err instanceof Error ? err.message : String(err)}`,
      });
    }
  });

  if (process.env.NODE_ENV !== 'production') {
    const vite = await createViteServer({ server: { middlewareMode: true }, appType: 'spa' });
    app.use(vite.middlewares);
  } else {
    app.use(express.static(path.resolve(__dirname, 'dist')));
    app.get('*', (_req, res) => {
      res.sendFile(path.resolve(__dirname, 'dist', 'index.html'));
    });
  }

  app.listen(PORT, '0.0.0.0', () => {
    console.log(`[Cinema Alert] Server running on http://0.0.0.0:${PORT}`);
  });
}

void startServer();

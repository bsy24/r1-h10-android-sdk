import http from 'node:http';
import https from 'node:https';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const root = path.dirname(fileURLToPath(import.meta.url));
const files = new Set([
  'index.html', 'mobile.html', 'style.css', 'app.js', 'protocol.js',
  'transport.js', 'manifest.webmanifest', 'sw.js', 'icon.svg',
]);
const types = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.svg': 'image/svg+xml',
};
const port = Number(process.env.PORT || 8765);
const host = process.env.HOST || '127.0.0.1';
const certPath = process.env.HTTPS_CERT || '';
const keyPath = process.env.HTTPS_KEY || '';

async function handler(request, response) {
  try {
    const url = new URL(request.url, 'http://localhost');
    let file = url.pathname === '/' ? 'index.html'
      : url.pathname === '/mobile' || url.pathname === '/mobile/' ? 'mobile.html'
      : url.pathname.slice(1);
    if (request.method !== 'GET' || !files.has(file)) {
      response.writeHead(404);
      response.end('Not found');
      return;
    }
    const content = await readFile(path.join(root, file));
    response.writeHead(200, {
      'Content-Type': types[path.extname(file)] || 'application/octet-stream',
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
      'Content-Security-Policy': "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; manifest-src 'self'; worker-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'",
      'Permissions-Policy': 'bluetooth=(self), serial=(self)',
    });
    response.end(content);
  } catch {
    response.writeHead(500);
    response.end('Server error');
  }
}

const useHttps = Boolean(certPath && keyPath);
const server = useHttps
  ? https.createServer({ cert: await readFile(certPath), key: await readFile(keyPath) }, handler)
  : http.createServer(handler);
const scheme = useHttps ? 'https' : 'http';
server.listen(port, host, () => {
  console.log(`Capsule 电脑版管理台: ${scheme}://${host === '0.0.0.0' ? 'localhost' : host}:${port}/`);
  console.log(`Capsule 手机版管理台: ${scheme}://${host === '0.0.0.0' ? 'localhost' : host}:${port}/mobile.html`);
});

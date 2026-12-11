import http from 'node:http';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
const root = path.dirname(fileURLToPath(import.meta.url));
const files = new Set(['index.html', 'style.css', 'app.js', 'protocol.js', 'transport.js']);
const types = { '.html': 'text/html; charset=utf-8', '.css': 'text/css; charset=utf-8', '.js': 'text/javascript; charset=utf-8' };
const port = Number(process.env.PORT || 8765);
const server = http.createServer(async (request, response) => {
  try {
    const url = new URL(request.url, 'http://localhost');
    const file = url.pathname === '/' ? 'index.html' : url.pathname.slice(1);
    if (request.method !== 'GET' || !files.has(file)) { response.writeHead(404); response.end('Not found'); return; }
    const content = await readFile(path.join(root, file));
    response.writeHead(200, {
      'Content-Type': types[path.extname(file)], 'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
      'Content-Security-Policy': "default-src 'self'; script-src 'self'; style-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'",
      'Permissions-Policy': 'bluetooth=(self), serial=(self)',
    });
    response.end(content);
  } catch { response.writeHead(500); response.end('Server error'); }
});
server.listen(port, '127.0.0.1', () => console.log(`Capsule manager: http://localhost:${port}`));

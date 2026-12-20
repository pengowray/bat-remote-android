/* Serves the phone page as the app bundles it, with tools/fake_host.js in place of the app,
   for trying x8_bt_native.js in a desktop browser:
     node tools/preview.mjs [port]      then open http://localhost:8745/?fake-x8=locked#x8bt
   The page's files come from ../batchi-remote, or from the folder in CHIME_DIR. */
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import path from 'node:path';

const here = import.meta.dirname;
const chime = process.env.CHIME_DIR || path.join(here, '..', '..', 'batchi-remote');
const port = Number(process.argv[2]) || 8745;
const types = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.txt': 'text/plain; charset=utf-8' };
const own = {
    '/x8_bt_native.js': path.join(here, '..', 'app', 'src', 'main', 'assets', 'page', 'x8_bt_native.js'),
    '/fake_host.js': path.join(here, 'fake_host.js')
};

createServer(async (request, response) => {
    const name = new URL(request.url, 'http://localhost').pathname;
    const file = name === '/' ? '/index.html' : name;
    try {
        if (!/^\/[\w.-]+$/.test(file)) throw new Error('not a page file');
        let body = await readFile(own[file] || path.join(chime, file));
        if (file === '/index.html') {
            /* The same place the build puts x8_bt_native.js, with the fake host before it. */
            const html = body.toString().replace(/<script src="setup\.js[^"]*"><\/script>/,
                (tag) => `<script src="fake_host.js"></script>\n<script src="x8_bt_native.js"></script>\n${tag}`);
            if (!html.includes('x8_bt_native.js')) throw new Error('index.html has no script tag for setup.js');
            body = Buffer.from(html);
        }
        response.writeHead(200, { 'Content-Type': types[path.extname(file)] || 'application/octet-stream', 'Cache-Control': 'no-store' });
        response.end(body);
    } catch (error) {
        response.writeHead(404, { 'Content-Type': 'text/plain' });
        response.end('Not found');
    }
}).listen(port, '127.0.0.1', () => console.log(`http://localhost:${port}/?fake-x8=locked#x8bt`));

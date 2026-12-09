import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createServer, request } from 'node:http';
import { connect } from 'node:net';
import { after, before, test } from 'node:test';
import { createProxyServer } from './proxy-frontend.mjs';

const host = '127.0.0.1';
const maxBodyBytes = 64;
const backend = createServer();
const frontend = createServer();
const hits = [];
const sse = deferred();
const uploadStarted = deferred();
const uploadAborted = deferred();
let proxy;
let base;

function deferred() {
  let resolve;
  const promise = new Promise(complete => { resolve = complete; });
  return { promise, resolve };
}

backend.on('request', (req, res) => {
  hits.push(req.url);
  if (req.url === '/api/chat') {
    res.writeHead(200, { 'content-type': 'text/event-stream' });
    res.write('data: first\n\n');
    sse.promise.then(() => res.end('data: second\n\n'));
  } else if (req.url === '/api/file') {
    assert.equal(req.headers.range, 'bytes=1-3');
    res.writeHead(206, { 'content-range': 'bytes 1-3/5' }).end('bcd');
  } else if (req.url === '/api/chunked') {
    req.once('data', uploadStarted.resolve);
    req.once('aborted', uploadAborted.resolve);
  } else if (req.url === '/api/upload') {
    const parts = [];
    req.on('data', chunk => parts.push(chunk));
    req.on('end', () => res.end(Buffer.concat(parts)));
  } else {
    res.end(req.url === '/mcp' ? req.headers.host : 'healthy');
  }
});
frontend.on('upgrade', (req, socket) => {
  assert.equal(req.url, '/hmr');
  socket.end('HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n');
});

async function listen(server) {
  server.listen(0, host);
  await once(server, 'listening');
  return 'http://' + host + ':' + server.address().port;
}

before(async () => {
  const [backendUrl, frontendUrl] = await Promise.all([listen(backend), listen(frontend)]);
  proxy = createProxyServer({ backendUrl, frontendUrl, maxBodyBytes });
  base = await listen(proxy);
});

after(async () => {
  sse.resolve();
  await Promise.all([proxy, backend, frontend].map(server => {
    server.close();
    server.closeAllConnections();
    return once(server, 'close');
  }));
});

test('routes health and MCP to Java, preserving the MCP Host', { timeout: 3000 }, async () => {
  assert.equal(await (await fetch(base + '/api/health')).text(), 'healthy');
  assert.equal(await (await fetch(base + '/mcp')).text(), new URL(base).host);
});

test('forwards SSE before the upstream finishes', { timeout: 3000 }, async () => {
  const response = await fetch(base + '/api/chat');
  assert.equal(response.headers.get('content-type'), 'text/event-stream');
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  try {
    assert.equal((await reader.read()).value, 'data: first\n\n');
    sse.resolve();
    assert.equal((await reader.read()).value, 'data: second\n\n');
    assert.equal((await reader.read()).done, true);
  } finally {
    sse.resolve();
    await reader.cancel();
  }
});

test('forwards byte ranges', { timeout: 3000 }, async () => {
  const response = await fetch(base + '/api/file', { headers: { Range: 'bytes=1-3' } });
  assert.equal(response.status, 206);
  assert.equal(response.headers.get('content-range'), 'bytes 1-3/5');
  assert.equal(await response.text(), 'bcd');
});

test('rejects oversized Content-Length without opening a request upstream', { timeout: 3000 }, async () => {
  const response = await fetch(base + '/api/too-large', { method: 'POST', body: 'a'.repeat(maxBodyBytes + 1) });
  assert.equal(response.status, 413);
  assert.equal(response.headers.get('connection'), 'close');
  await response.text();
  assert.ok(!hits.includes('/api/too-large'));
});

test('rejects an oversized upload before sending 100 Continue', { timeout: 3000 }, async () => {
  const req = request(base + '/api/expect', {
    method: 'POST',
    headers: { 'Content-Length': maxBodyBytes + 1, Expect: '100-continue' },
  });
  const pending = once(req, 'response');
  let continued = false;
  req.on('continue', () => { continued = true; });
  req.flushHeaders();
  try {
    const [response] = await pending;
    response.resume();
    assert.equal(response.statusCode, 413);
    assert.equal(continued, false);
    assert.ok(!hits.includes('/api/expect'));
  } finally {
    req.destroy();
  }
});

test('rejects a malformed Content-Length', { timeout: 3000 }, async () => {
  const req = request(base + '/api/bad-length', { method: 'POST', headers: { 'Content-Length': '-1' } });
  const pending = once(req, 'response');
  req.end();
  const [response] = await pending;
  response.resume();
  assert.equal(response.statusCode, 400);
  assert.ok(!hits.includes('/api/bad-length'));
});

test('aborts an upstream request when a streamed upload crosses the limit', { timeout: 3000 }, async () => {
  const req = request(base + '/api/chunked', { method: 'POST' });
  const response = once(req, 'response');
  try {
    req.write(Buffer.alloc(maxBodyBytes));
    await uploadStarted.promise;
    req.end('a');
    const [res] = await response;
    assert.equal(res.statusCode, 413);
    assert.equal(res.headers.connection, 'close');
    res.resume();
    await uploadAborted.promise;
  } finally {
    req.destroy();
  }
});

test('forwards valid fixed-length and chunked bodies at the limit', { timeout: 3000 }, async () => {
  const body = 'a'.repeat(maxBodyBytes);
  const response = await fetch(base + '/api/upload', { method: 'POST', body });
  assert.equal(response.status, 200);
  assert.equal(await response.text(), body);
  const req = request(base + '/api/upload', { method: 'POST' });
  const pending = once(req, 'response');
  req.write(body.slice(0, 10));
  req.end(body.slice(10));
  const [res] = await pending;
  assert.equal(res.statusCode, 200);
  const parts = [];
  for await (const chunk of res) parts.push(chunk);
  assert.equal(Buffer.concat(parts).toString(), body);
});

test('forwards WebSocket upgrades to the frontend', { timeout: 3000 }, async () => {
  const socket = connect(proxy.address().port, host);
  try {
    await once(socket, 'connect');
    socket.write('GET /hmr HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n');
    const [chunk] = await once(socket, 'data');
    assert.match(chunk.toString(), /^HTTP\/1\.1 101 Switching Protocols/);
  } finally {
    socket.destroy();
  }
});

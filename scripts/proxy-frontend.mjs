import { createServer, request } from 'node:http';
import { connect } from 'node:net';
import { Transform } from 'node:stream';
import { pathToFileURL } from 'node:url';

const BACKEND_PATH = /^(?:\/(?:api|actuator)(?:\/|$)|\/mcp$)/;
const HOP_BY_HOP = [
  'connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization',
  'proxy-connection', 'te', 'trailer', 'transfer-encoding', 'upgrade',
];

function upstreamUrl(value) {
  const url = new URL(value);
  if (url.protocol !== 'http:' || url.username || url.password || url.search || url.hash) {
    throw new Error('Proxy upstream URLs must be HTTP endpoints without credentials, query, or fragment.');
  }
  return url;
}

function endToEndHeaders(headers) {
  const result = { ...headers };
  const nominated = String(headers.connection ?? '').toLowerCase().split(',').map(part => part.trim());
  for (const header of [...HOP_BY_HOP, ...nominated]) delete result[header];
  return result;
}

function upstreamPath(target, requestPath) {
  return target.pathname.replace(/\/$/, '') + requestPath;
}

export function createProxyServer({
  backendUrl = process.env.BACKEND_URL ?? 'http://127.0.0.1:8080',
  frontendUrl = process.env.FRONTEND_URL ?? 'http://127.0.0.1:3000',
  maxBodyBytes = Number(process.env.PROXY_MAX_BODY_BYTES ?? 65 * 1024 * 1024),
} = {}) {
  if (!Number.isSafeInteger(maxBodyBytes) || maxBodyBytes < 0) {
    throw new RangeError('maxBodyBytes must be a non-negative safe integer.');
  }
  const backend = upstreamUrl(backendUrl);
  const frontend = upstreamUrl(frontendUrl);
  const server = createServer(handleRequest);
  server.on('checkContinue', (incoming, outgoing) => handleRequest(incoming, outgoing, true));

  function handleRequest(incoming, outgoing, expectContinue = false) {
    if (!incoming.url?.startsWith('/')) {
      outgoing.writeHead(400).end();
      return;
    }
    const length = incoming.headers['content-length'];
    if (length !== undefined) {
      if (!/^\d+$/.test(length)) {
        outgoing.writeHead(400, { connection: 'close' }).end();
        return;
      }
      if (Number(length) > maxBodyBytes) {
        outgoing.writeHead(413, { connection: 'close' }).end();
        return;
      }
    }

    const pathname = incoming.url.split('?', 1)[0];
    const mcp = pathname === '/mcp';
    const target = BACKEND_PATH.test(pathname) ? backend : frontend;
    const headers = endToEndHeaders(incoming.headers);
    if (mcp) {
      // Preserve the public authority so the MCP loopback check sees the client's Host.
      headers.host = incoming.headers.host;
      if (headers.host === undefined) delete headers.host;
    } else {
      headers.host = target.host;
    }
    headers['x-forwarded-host'] = incoming.headers.host ?? '';
    headers['x-forwarded-proto'] = 'http';
    if (expectContinue) {
      outgoing.writeContinue();
      delete headers.expect;
    }

    let oversized = false;
    let upstreamResponse;
    const upstream = request(target, {
      method: incoming.method,
      path: upstreamPath(target, incoming.url),
      setHost: !mcp,
      headers,
    }, response => {
      if (oversized) {
        response.destroy();
        return;
      }
      upstreamResponse = response;
      outgoing.writeHead(response.statusCode, endToEndHeaders(response.headers));
      outgoing.flushHeaders();
      response.on('error', () => outgoing.destroy());
      response.pipe(outgoing);
    });

    upstream.on('error', () => {
      if (oversized || outgoing.destroyed) return;
      if (outgoing.headersSent) outgoing.destroy();
      else outgoing.writeHead(502, { 'content-type': 'text/plain; charset=utf-8' }).end('Bad Gateway\n');
    });
    incoming.on('aborted', () => upstream.destroy());
    incoming.on('error', () => upstream.destroy());
    outgoing.on('close', () => {
      if (!outgoing.writableFinished) {
        upstream.destroy();
        upstreamResponse?.destroy();
      }
    });
    let bodyBytes = 0;
    const bounded = new Transform({
      transform(chunk, encoding, callback) {
        bodyBytes += chunk.length;
        if (bodyBytes > maxBodyBytes) {
          oversized = true;
          incoming.unpipe(bounded);
          incoming.pause();
          bounded.unpipe(upstream);
          upstream.destroy();
          if (outgoing.headersSent) {
            outgoing.destroy();
          } else {
            outgoing.once('finish', () => incoming.destroy());
            outgoing.writeHead(413, { connection: 'close' }).end();
          }
          callback();
          bounded.destroy();
          return;
        }
        callback(null, chunk);
      },
    });
    incoming.pipe(bounded).pipe(upstream);
  }

  server.on('upgrade', (incoming, client, head) => {
    if (!incoming.url?.startsWith('/')) {
      client.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
      return;
    }
    client.pause();
    const socket = connect({
      host: frontend.hostname.replace(/^\[|\]$/g, ''),
      port: Number(frontend.port || 80),
    });
    let connected = false;
    client.on('error', () => socket.destroy());
    client.on('close', () => socket.destroy());
    socket.on('error', () => {
      if (!client.destroyed && !connected) {
        client.end('HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n');
      } else {
        client.destroy();
      }
    });
    socket.on('close', () => client.end());
    socket.once('connect', () => {
      connected = true;
      const path = upstreamPath(frontend, incoming.url);
      const lines = [incoming.method + ' ' + path + ' HTTP/' + incoming.httpVersion, 'Host: ' + frontend.host];
      for (let index = 0; index < incoming.rawHeaders.length; index += 2) {
        const name = incoming.rawHeaders[index];
        if (name.toLowerCase() !== 'host') lines.push(name + ': ' + incoming.rawHeaders[index + 1]);
      }
      socket.write(lines.join('\r\n') + '\r\n\r\n', 'latin1');
      if (head.length) socket.write(head);
      client.pipe(socket).pipe(client);
    });
  });

  return server;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const host = process.env.PROXY_HOST ?? '127.0.0.1';
  const port = Number(process.env.PROXY_PORT ?? 3001);
  const server = createProxyServer();
  server.listen(port, host, () => {
    console.log('RAG Workbench frontend proxy listening on ' + host + ':' + server.address().port);
  });
}

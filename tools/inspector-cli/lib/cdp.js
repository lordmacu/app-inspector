import net from 'node:net';
import { forwardTo, runAdb, InspectorError } from './transport.js';

/** Candidatos de socket abstracto DevTools, por orden: el de Android por defecto y el fallback por nombre de proceso. */
export function devtoolsSockName(pid, procName) {
  const c = [`webview_devtools_remote_${pid}`];
  if (procName) c.push(`${procName}_devtools_remote`);
  return c;
}

function httpGet(port, path, timeoutMs) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    const sock = net.connect({ host: '127.0.0.1', port });
    const timer = setTimeout(() => sock.destroy(new Error('tiempo de espera agotado')), timeoutMs);
    sock.on('connect', () => sock.write(`GET ${path} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n`));
    sock.on('data', (d) => chunks.push(d));
    sock.on('error', (e) => { clearTimeout(timer); reject(e); });
    sock.on('close', () => { clearTimeout(timer); resolve(Buffer.concat(chunks)); });
  });
}

/** Targets DevTools del WebView. pidOrSock: pid numérico (prueba devtoolsSockName) o nombre de socket tal cual. */
export async function listTargets(serial, pidOrSock, { procName, timeoutMs = 5000 } = {}) {
  const socks = /^\d+$/.test(String(pidOrSock)) ? devtoolsSockName(pidOrSock, procName) : [String(pidOrSock).replace(/^@/, '')];
  let lastErr;
  for (const sock of socks) {
    let port;
    try {
      port = await forwardTo(serial, sock);
      const buf = await httpGet(port, '/json/list', timeoutMs);
      const i = buf.indexOf('\r\n\r\n');
      if (i < 0) throw new Error('respuesta HTTP incompleta');
      const status = /^HTTP\/1\.\d (\d{3})/.exec(buf.toString('latin1', 0, i))?.[1];
      if (status !== '200') throw new Error(`HTTP ${status}`);
      // shortcut: sin soporte de Transfer-Encoding: chunked (DevTools de Chromium responde con Content-Length)
      const list = JSON.parse(buf.subarray(i + 4).toString('utf8'));
      return list.map(({ id, type, url, title, webSocketDebuggerUrl }) => ({ id, type, url, title, webSocketDebuggerUrl }));
    } catch (e) { lastErr = e; }
    finally { if (port) await runAdb(['-s', serial, 'forward', '--remove', `tcp:${port}`]).catch(() => {}); }
  }
  throw new InspectorError(`no se pudo leer /json/list del WebView (${lastErr?.message}): ¿está activo el depurado del WebView?`, 3);
}

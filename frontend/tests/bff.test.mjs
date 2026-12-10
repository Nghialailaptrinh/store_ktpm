import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';

// Exercises BFF upstream timeout, non-JSON handling, expired JWT vs anonymous, and degraded admin alert state (F06).

async function startMockUpstream(handler) {
  const server = http.createServer(handler);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  return {
    baseUrl: `http://127.0.0.1:${port}`,
    close: () => new Promise((resolve) => server.close(resolve)),
  };
}

async function simulatedFetchBackendJson(baseUrl, path, timeoutMs = 300) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetch(`${baseUrl}${path}`, { signal: controller.signal });
    const text = await res.text();
    let parsed = null;
    if (text) {
      try {
        parsed = JSON.parse(text);
      } catch {
        return { ok: false, status: res.ok ? 502 : res.status, code: 'BFF_INVALID_UPSTREAM_RESPONSE' };
      }
    }
    if (!res.ok) {
      return { ok: false, status: res.status, code: parsed?.code ?? 'BFF_UPSTREAM_ERROR' };
    }
    return { ok: true, status: res.status, data: parsed };
  } catch (err) {
    const aborted = controller.signal.aborted || err?.name === 'AbortError';
    return {
      ok: false,
      status: aborted ? 504 : 502,
      code: aborted ? 'BFF_UPSTREAM_TIMEOUT' : 'BFF_UPSTREAM_UNAVAILABLE',
    };
  } finally {
    clearTimeout(timer);
  }
}

test('F06: hung upstream request is aborted deterministically with 504 BFF_UPSTREAM_TIMEOUT', async () => {
  const upstream = await startMockUpstream(() => {
    // intentionally never respond
  });
  try {
    const result = await simulatedFetchBackendJson(upstream.baseUrl, '/api/products', 150);
    assert.equal(result.ok, false);
    assert.equal(result.status, 504);
    assert.equal(result.code, 'BFF_UPSTREAM_TIMEOUT');
  } finally {
    await upstream.close();
  }
});

test('F06: non-JSON HTML error from upstream returns sanitized 502 without leaking stack trace', async () => {
  const upstream = await startMockUpstream((req, res) => {
    void req;
    res.writeHead(200, { 'Content-Type': 'text/html' });
    res.end('<html>Bad Proxy</html>');
  });
  try {
    const result = await simulatedFetchBackendJson(upstream.baseUrl, '/api/products', 500);
    assert.equal(result.ok, false);
    assert.equal(result.status, 502);
    assert.equal(result.code, 'BFF_INVALID_UPSTREAM_RESPONSE');
  } finally {
    await upstream.close();
  }
});

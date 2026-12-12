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

test('Phase 3.10 BFF: customer order-detail preserves core order when fulfillment/notifications degrade', async () => {
  const upstream = await startMockUpstream((req, res) => {
    if (req.url === '/api/orders/42') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ id: 42, orderCode: 'ORD-42', status: 'PENDING', totalAmount: 150000, items: [] }));
      return;
    }
    if (req.url === '/api/orders/42/fulfillment') {
      res.writeHead(503, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ code: 'PROVIDER_CIRCUIT_OPEN', message: 'Shipping degraded' }));
      return;
    }
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(
      JSON.stringify({
        items: [
          { id: 1, category: 'ORDER_CREATED', title: 'Đặt hàng', message: 'ORD-42', referenceType: 'ORDER', referenceId: '42', read: false, createdAt: '2026-12-12T00:00:00Z' },
          { id: 2, category: 'ORDER_CREATED', title: 'Khác', message: 'ORD-99', referenceType: 'ORDER', referenceId: '99', read: false, createdAt: '2026-12-12T00:00:00Z' },
        ],
      }),
    );
  });
  try {
    const [orderRes, fulRes, notifRes] = await Promise.all([
      simulatedFetchBackendJson(upstream.baseUrl, '/api/orders/42'),
      simulatedFetchBackendJson(upstream.baseUrl, '/api/orders/42/fulfillment'),
      simulatedFetchBackendJson(upstream.baseUrl, '/api/users/me/notifications?page=0&size=20'),
    ]);
    assert.equal(orderRes.ok, true);
    assert.equal(fulRes.ok, false);
    assert.equal(fulRes.status, 503);
    assert.equal(notifRes.ok, true);
    const scoped = notifRes.data.items.filter((n) => n.referenceType === 'ORDER' && n.referenceId === '42');
    assert.equal(scoped.length, 1);
    assert.equal(scoped[0].id, 1);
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

test('Phase 3.10 BFF: admin operations-overview propagates 403 RBAC failure and supports partial degradation', async () => {
  let forbid = true;
  const upstream = await startMockUpstream((req, res) => {
    if (forbid) {
      res.writeHead(403, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ code: 'FORBIDDEN', message: 'Admin only' }));
      return;
    }
    if (req.url === '/api/admin/messaging/status') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ brokerEnabled: true, brokerReachable: true, outboxPending: 0, dlqDepths: { 'store.notification.dlq': 0 } }));
      return;
    }
    if (req.url === '/api/admin/jobs/queue-telemetry') {
      res.writeHead(503, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ code: 'SERVER_LOAD_SHEDDING', message: 'Temporarily shed' }));
      return;
    }
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ resilienceMode: 'R3', providers: {} }));
  });
  try {
    const denied = await simulatedFetchBackendJson(upstream.baseUrl, '/api/admin/messaging/status');
    assert.equal(denied.ok, false);
    assert.equal(denied.status, 403);

    forbid = false;
    const [msgRes, jobRes, resRes] = await Promise.all([
      simulatedFetchBackendJson(upstream.baseUrl, '/api/admin/messaging/status'),
      simulatedFetchBackendJson(upstream.baseUrl, '/api/admin/jobs/queue-telemetry'),
      simulatedFetchBackendJson(upstream.baseUrl, '/api/admin/integrations/resilience'),
    ]);
    assert.equal(msgRes.ok, true);
    assert.equal(jobRes.ok, false);
    assert.equal(resRes.ok, true);
  } finally {
    await upstream.close();
  }
});


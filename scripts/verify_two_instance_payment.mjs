import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {randomUUID} from 'node:crypto';

const env = process.env;
const primary = env.E2E_BASE_URL;
const secondary = env.E2E_SECOND_API;
const suffix = randomUUID();
async function post(url, body, token, status = 200) {
  const response = await fetch(url, {
    method: 'POST', signal: AbortSignal.timeout(20000),
    headers: {'Content-Type': 'application/json', ...(token && {Authorization: 'Bearer ' + token})},
    body: JSON.stringify(body)
  });
  assert.equal(response.status, status, new URL(url).pathname);
  return response.json();
}

const admin = await post(primary + '/api/auth/login', {email: env.E2E_ADMIN_EMAIL, password: env.E2E_ADMIN_PASSWORD});
const customer = await post(primary + '/api/auth/register', {
  fullName: 'Acceptance user', email: suffix + '@example.test', password: randomUUID()
}, undefined, 201);
const item = await post(primary + '/api/products', {
  sku: 'IT-' + suffix.slice(0, 10), name: 'Acceptance payment item', price: 95000, stockQuantity: 20
}, admin.accessToken, 201);
const order = await post(primary + '/api/orders', {
  recipientName: 'Acceptance user', recipientPhone: '0901234567', shippingAddress: 'Test address',
  items: [{productId: item.id, quantity: 2}]
}, customer.accessToken, 201);
assert.ok(Number.isSafeInteger(order.id));
assert.ok(Number.isSafeInteger(item.id));
const plan = 'EXPLAIN ANALYZE SELECT * FROM inventory_movements WHERE product_id=' + item.id
  + ' ORDER BY created_at DESC,id DESC LIMIT 20 OFFSET 0';
console.log(execFileSync('docker', ['exec', '-e', 'MYSQL_PWD', env.E2E_MYSQL_CONTAINER, 'mysql',
  '-u' + env.MYSQL_USER, '-BNr', 'single_store_team', '-e', plan], {encoding:'utf8'}));
const path = '/api/orders/' + order.id + '/payments';
function settledCharges() {
  const script = [
    'import json, os, urllib.request as http',
    'req = http.Request("http://127.0.0.1:8090/internal/stats",headers={"X-Sim-Control-Token":os.environ["SIMULATOR_CONTROL_TOKEN"]})',
    'print(json.load(http.urlopen(req, timeout=5))["stats"]["settled_charges"])'
  ].join('\n');
  return Number(execFileSync('docker', ['exec', env.E2E_PROVIDER_CONTAINER, 'python', '-c', script]));
}
const before = settledCharges();
const attempts = await Promise.all(Array.from({length: 20}, (_, i) =>
  post((i % 2 ? primary : secondary) + path, {paymentToken: 'tok_ok'}, customer.accessToken)));
assert.equal(new Set(attempts.map(p => p.paymentId)).size, 1);
const settled = attempts.find(p => p.status === 'CONFIRMED');
assert.ok(settled);
assert.equal(Number(settled.amount), 190000);
const readback = await post(secondary + path + '/reconcile', {}, customer.accessToken);
assert.equal(readback.providerTransactionId, settled.providerTransactionId);
const sql = 'SELECT COUNT(*),SUM(status=\'CONFIRMED\'),SUM(amount) FROM payments WHERE order_id=' + order.id;
const result = execFileSync('docker', ['exec', '-e', 'MYSQL_PWD', env.E2E_MYSQL_CONTAINER, 'mysql',
  '-u' + env.MYSQL_USER, '-BN', 'single_store_team', '-e', sql], {encoding:'utf8'}).trim().split(/\s+/).map(Number);
assert.deepEqual(result, [1,1,190000]);
assert.equal(settledCharges(), before + 1);
console.log('One additional SETTLED provider receipt verified.');
console.log('20 requests, 2 API processes, 1 database attempt and confirmed payment of 190000 VND.');

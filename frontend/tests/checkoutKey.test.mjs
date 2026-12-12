import test from 'node:test';
import assert from 'node:assert/strict';

// Pure JS mirror verification of checkoutKey lifecycle semantics
function serializeCheckoutPayload(payload) {
  return JSON.stringify([
    payload.recipientName.trim(),
    payload.recipientPhone.trim(),
    payload.shippingAddress.trim(),
  ]);
}

function resolveAttemptKey(state, payloadSignature, keyFactory) {
  if (state.payloadSignature === null) {
    return { key: state.key, payloadSignature };
  }
  if (state.payloadSignature === payloadSignature) {
    return state;
  }
  return { key: keyFactory(), payloadSignature };
}

test('reuses exact same Idempotency-Key on retry with identical payload', () => {
  let seq = 0;
  const nextKey = () => `key-${++seq}`;
  const sig = serializeCheckoutPayload({
    recipientName: 'Nguyen Van A ',
    recipientPhone: ' 0901234567',
    shippingAddress: '144 Xuan Thuy',
  });

  const first = resolveAttemptKey({ key: 'initial-key', payloadSignature: null }, sig, nextKey);
  assert.equal(first.key, 'initial-key');

  // Network timeout retry with same payload must reuse initial-key
  const retry = resolveAttemptKey(first, sig, nextKey);
  assert.equal(retry.key, 'initial-key');
  assert.equal(seq, 0);
});

test('rotates Idempotency-Key when user edits payload for a distinct purchase attempt', () => {
  let seq = 0;
  const nextKey = () => `key-${++seq}`;
  const sig1 = serializeCheckoutPayload({
    recipientName: 'Nguyen Van A',
    recipientPhone: '0901234567',
    shippingAddress: 'Hanoi',
  });
  const sig2 = serializeCheckoutPayload({
    recipientName: 'Nguyen Van A',
    recipientPhone: '0901234567',
    shippingAddress: 'Ho Chi Minh City',
  });

  const first = resolveAttemptKey({ key: 'initial-key', payloadSignature: null }, sig1, nextKey);
  const second = resolveAttemptKey(first, sig2, nextKey);
  assert.equal(second.key, 'key-1');
  assert.notEqual(second.key, first.key);
});

function resolveClientApiBaseUrl(rawBaseUrl) {
  return (rawBaseUrl ?? '').trim().replace(/\/+$/, '');
}

test('F02: deployment empty or unset NEXT_PUBLIC_API_BASE_URL uses same-origin relative URL via Gateway', () => {
  assert.equal(resolveClientApiBaseUrl(undefined), '');
  assert.equal(resolveClientApiBaseUrl(''), '');
  assert.equal(resolveClientApiBaseUrl('   '), '');
  assert.equal(resolveClientApiBaseUrl('http://localhost:18080/'), 'http://localhost:18080');
});

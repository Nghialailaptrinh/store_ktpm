/**
 * Manages Idempotency-Key lifecycle for a checkout attempt:
 * - Same payload + network/timeout retry reuses the exact same key.
 * - Changing payload after an explicit IDEMPOTENCY_CONFLICT or starting a new purchase rotates the key.
 */
export interface CheckoutAttemptState {
  key: string;
  payloadSignature: string | null;
}

export function createCheckoutKey(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return `checkout-${Date.now()}-${Math.random().toString(36).slice(2, 11)}`;
}

export function serializeCheckoutPayload(payload: {
  recipientName: string;
  recipientPhone: string;
  shippingAddress: string;
}): string {
  return JSON.stringify([
    payload.recipientName.trim(),
    payload.recipientPhone.trim(),
    payload.shippingAddress.trim(),
  ]);
}

export function resolveAttemptKey(
  state: CheckoutAttemptState,
  payloadSignature: string,
  keyFactory: () => string = createCheckoutKey,
): CheckoutAttemptState {
  if (state.payloadSignature === null) {
    return { key: state.key, payloadSignature };
  }
  if (state.payloadSignature === payloadSignature) {
    return state;
  }
  return { key: keyFactory(), payloadSignature };
}

export function isAmbiguousNetworkError(error: unknown, apiErrorStatus?: number): boolean {
  if (apiErrorStatus !== undefined) {
    return apiErrorStatus === 0 || apiErrorStatus === 502 || apiErrorStatus === 503 || apiErrorStatus === 504;
  }
  return error instanceof Error;
}

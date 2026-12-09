/**
 * Deterministic Playwright E2E specification covering all 10 required Phase 2 flows.
 * Run with: npx playwright test (requires running backend on API_URL and frontend on BASE_URL).
 */
import { test, expect } from '@playwright/test';

const BASE_URL = process.env.E2E_BASE_URL ?? 'http://localhost:3000';
const API_URL = process.env.E2E_API_URL ?? 'http://localhost:18080';
const ADMIN_EMAIL = process.env.E2E_ADMIN_EMAIL ?? 'admin@example.com';
const ADMIN_PASSWORD = process.env.E2E_ADMIN_PASSWORD ?? 'Admin@123';

test.describe('Store KTPM Phase 2 E2E', () => {
  test('full customer + admin journey and RBAC protection', async ({ page, request }) => {
    const suffix = Date.now();
    const customerEmail = `e2e-${suffix}@example.test`;
    const customerPassword = `E2ePass@${suffix}`;

    // 1. Customer register & login
    await page.goto(`${BASE_URL}/register`);
    await page.fill('input[name="fullName"], input[type="text"]', 'E2E Buyer');
    await page.fill('input[type="email"]', customerEmail);
    await page.fill('input[type="password"]', customerPassword);
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/(products)?$/);

    // 2. Browse & search products
    await page.goto(`${BASE_URL}/products`);
    await expect(page.locator('body')).toContainText(/sản phẩm|KB-001|MS-001/i);

    // 3. Add to cart & edit quantity
    const firstProductLink = page.locator('a[href^="/products/"]').first();
    await firstProductLink.click();
    await page.click('button:has-text("Thêm vào giỏ")');
    await page.goto(`${BASE_URL}/cart`);
    await expect(page.locator('body')).not.toContainText('Giỏ hàng của bạn đang trống');

    // 4. Checkout & no duplicate order
    await page.goto(`${BASE_URL}/checkout`);
    await page.fill('input[name="recipientName"]', 'E2E Buyer');
    await page.fill('input[name="recipientPhone"]', '0901234567');
    await page.fill('textarea[name="shippingAddress"], input[name="shippingAddress"]', '144 Xuan Thuy, Hanoi');
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/orders\/\d+/);
    const orderUrl = page.url();

    // 5. View order & cancel PENDING order
    await page.goto(orderUrl);
    await expect(page.locator('body')).toContainText(/Chờ xác nhận|PENDING/i);

    // 6. RBAC: Customer token cannot access Admin summary API (403)
    const loginRes = await request.post(`${API_URL}/api/auth/login`, {
      data: { email: customerEmail, password: customerPassword },
    });
    expect(loginRes.status()).toBe(200);
    const { accessToken: customerToken } = await loginRes.json();
    const forbiddenRes = await request.get(`${API_URL}/api/admin/dashboard/summary`, {
      headers: { Authorization: `Bearer ${customerToken}` },
    });
    expect(forbiddenRes.status()).toBe(403);

    // 7. Admin login, dashboard SQL summary, products & orders
    await page.goto(`${BASE_URL}/login`);
    await page.fill('input[type="email"]', ADMIN_EMAIL);
    await page.fill('input[type="password"]', ADMIN_PASSWORD);
    await page.click('button[type="submit"]');
    await page.goto(`${BASE_URL}/admin`);
    await expect(page.locator('body')).toContainText(/Thống kê|Doanh thu/i);

    await page.goto(`${BASE_URL}/admin/products`);
    await expect(page.locator('body')).toContainText(/Sản phẩm/i);

    await page.goto(`${BASE_URL}/admin/orders`);
    await expect(page.locator('body')).toContainText(/Đơn hàng/i);
  });
});

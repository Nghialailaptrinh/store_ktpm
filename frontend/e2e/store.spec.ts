/**
 * Deterministic Playwright E2E specification routed through Nginx Gatekeeper/Gateway (H08.10.4).
 * Covers: Registration/Login, Catalog, Search, Cart, Checkout, Retry Checkout (Idempotency),
 * Order History, Cancellation, Admin Dashboard + Low-Stock BFF, Product Management,
 * Order Status Management, and Customer/Admin RBAC enforcement.
 */
import { test, expect } from '@playwright/test';

const BASE_URL = process.env.E2E_BASE_URL ?? 'http://127.0.0.1:18080';
const API_URL = process.env.E2E_API_URL ?? BASE_URL;
const ADMIN_EMAIL = process.env.E2E_ADMIN_EMAIL ?? 'admin@example.com';
const ADMIN_PASSWORD = process.env.E2E_ADMIN_PASSWORD ?? 'Admin@123';

test.describe('Store KTPM Gateway + BFF + End-to-End Flows', () => {
  test('full customer + admin journey, idempotent retry, cancellation, low-stock BFF, and RBAC', async ({
    page,
    request,
  }) => {
    const suffix = Date.now();
    const customerEmail = `e2e-${suffix}@example.test`;
    const customerPassword = `E2ePass@${suffix}`;

    // Pre-seed a dedicated E2E low-stock product via Admin API through Gateway so search & low-stock BFF are deterministic
    const adminLoginApi = await request.post(`${API_URL}/api/auth/login`, {
      data: { email: ADMIN_EMAIL, password: ADMIN_PASSWORD },
    });
    expect(adminLoginApi.status()).toBe(200);
    const { accessToken: adminToken } = await adminLoginApi.json();

    const e2eSku = `E2E-LOW-${suffix}`;
    const createProdRes = await request.post(`${API_URL}/api/products`, {
      headers: { Authorization: `Bearer ${adminToken}` },
      data: {
        sku: e2eSku,
        name: `Bàn phím cơ E2E ${suffix}`,
        description: 'Sản phẩm kiểm thử E2E qua Gateway',
        price: 450000,
        stockQuantity: 4,
      },
    });
    expect(createProdRes.status()).toBe(201);
    const seededProduct = await createProdRes.json();

    // 1. Customer Registration & Session
    await page.goto(`${BASE_URL}/register`);
    await page.getByLabel('Họ và tên').fill('E2E Buyer');
    await page.getByLabel('Email').fill(customerEmail);
    await page.getByLabel(/Mật khẩu/i).fill(customerPassword);
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/(products)?$/);

    // 2. Catalog & Search through Gateway
    await page.goto(`${BASE_URL}/products?q=${encodeURIComponent(e2eSku)}`);
    await expect(page.locator('body')).toContainText(seededProduct.name);

    // 3. Product detail -> Add to Cart -> Verify Cart
    await page.goto(`${BASE_URL}/products/${seededProduct.id}`);
    await page.click('button:has-text("Thêm vào giỏ")');
    await expect(page.locator('body')).toContainText(/Đã thêm/i);
    await page.goto(`${BASE_URL}/cart`);
    await expect(page.locator('body')).toContainText(seededProduct.name);

    // 4. UI Checkout -> Order Detail + Order History
    await page.goto(`${BASE_URL}/checkout`);
    await page.getByLabel('Họ tên người nhận').fill('E2E Buyer');
    await page.getByLabel('Số điện thoại').fill('0901234567');
    await page.getByLabel('Địa chỉ giao hàng').fill('144 Xuan Thuy, Hanoi');
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/orders\/\d+/);
    const uiOrderUrl = page.url();

    await page.goto(`${BASE_URL}/orders`);
    await expect(page.locator('body')).toContainText(/ORD-/);

    // 5. Customer Cancellation via UI (PENDING -> CANCELLED)
    await page.goto(uiOrderUrl);
    await expect(page.locator('body')).toContainText(/Chờ xác nhận|PENDING/i);
    page.once('dialog', (dialog) => dialog.accept());
    await page.click('button:has-text("Hủy đơn")');
    await expect(page.locator('body')).toContainText(/Đã hủy|CANCELLED/i);

    // 6. Retry Checkout with identical Idempotency-Key + RBAC enforcement through Gateway
    const custLoginRes = await request.post(`${API_URL}/api/auth/login`, {
      data: { email: customerEmail, password: customerPassword },
    });
    expect(custLoginRes.status()).toBe(200);
    const { accessToken: customerToken } = await custLoginRes.json();

    await request.post(`${API_URL}/api/cart/items/${seededProduct.id}/increment`, {
      headers: { Authorization: `Bearer ${customerToken}` },
      data: { quantity: 1 },
    });

    const retryKey = `e2e-retry-${suffix}`;
    const checkoutPayload = {
      recipientName: 'E2E Retry Buyer',
      recipientPhone: '0909888777',
      shippingAddress: '144 Xuan Thuy, Hanoi',
    };
    const attempt1 = await request.post(`${API_URL}/api/cart/checkout`, {
      headers: { Authorization: `Bearer ${customerToken}`, 'Idempotency-Key': retryKey },
      data: checkoutPayload,
    });
    const attempt2 = await request.post(`${API_URL}/api/cart/checkout`, {
      headers: { Authorization: `Bearer ${customerToken}`, 'Idempotency-Key': retryKey },
      data: checkoutPayload,
    });
    expect(attempt1.status()).toBe(201);
    expect(attempt2.status()).toBe(201);
    const orderAttempt1 = await attempt1.json();
    const orderAttempt2 = await attempt2.json();
    expect(orderAttempt1.id).toBe(orderAttempt2.id);

    // RBAC: Customer token denied on Admin API and Admin BFF (403)
    const forbiddenApi = await request.get(`${API_URL}/api/admin/dashboard/summary`, {
      headers: { Authorization: `Bearer ${customerToken}` },
    });
    expect(forbiddenApi.status()).toBe(403);
    const forbiddenBff = await request.get(`${API_URL}/bff/admin/overview`, {
      headers: { Authorization: `Bearer ${customerToken}` },
    });
    expect(forbiddenBff.status()).toBe(403);

    // 7. Admin Login, Admin Dashboard + Low-Stock warning, Product Management, and Order Status Update
    await page.goto(`${BASE_URL}/login`);
    await page.getByLabel('Email').fill(ADMIN_EMAIL);
    await page.getByLabel('Mật khẩu').fill(ADMIN_PASSWORD);
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/admin$/);

    await expect(page.locator('body')).toContainText(/Thống kê|Doanh thu/i);
    await expect(page.locator('body')).toContainText(new RegExp(e2eSku));

    await page.goto(`${BASE_URL}/admin/products`);
    await expect(page.locator('body')).toContainText(/Sản phẩm/i);

    // Admin advances orderAttempt1 status (PENDING -> CONFIRMED) via Gateway and verifies Admin Orders UI
    const statusUpdateRes = await request.patch(`${API_URL}/api/admin/orders/${orderAttempt1.id}/status`, {
      headers: { Authorization: `Bearer ${adminToken}` },
      data: { status: 'CONFIRMED' },
    });
    expect(statusUpdateRes.status()).toBe(200);

    await page.goto(`${BASE_URL}/admin/orders`);
    await expect(page.locator('body')).toContainText(orderAttempt1.orderCode);
  });

  test('admin inventory history pagination, movement type filtering, and responsive viewports (mobile/tablet/desktop)', async ({
    page,
    request,
  }) => {
    const suffix = Date.now();
    const adminLoginApi = await request.post(`${API_URL}/api/auth/login`, {
      data: { email: ADMIN_EMAIL, password: ADMIN_PASSWORD },
    });
    expect(adminLoginApi.status()).toBe(200);
    const { accessToken: adminToken } = await adminLoginApi.json();

    const invSku = `E2E-INV-${suffix}`;
    const createRes = await request.post(`${API_URL}/api/products`, {
      headers: { Authorization: `Bearer ${adminToken}` },
      data: {
        sku: invSku,
        name: `Chuột không dây E2E ${suffix}`,
        description: 'Kiểm thử phân trang lịch sử kho và responsive',
        price: 320000,
        stockQuantity: 10,
      },
    });
    expect(createRes.status()).toBe(201);
    const product = await createRes.json();

    // Seed 21 inventory adjustments (20 ADJUSTMENT_IN + 1 ADJUSTMENT_OUT + 1 OPENING_BALANCE = 22 movements -> 2 pages of 20)
    for (let i = 1; i <= 20; i++) {
      const adj = await request.post(`${API_URL}/api/admin/products/${product.id}/inventory/adjustments`, {
        headers: { Authorization: `Bearer ${adminToken}` },
        data: { quantityChange: 1, note: `Nhập lô E2E #${i}` },
      });
      expect(adj.status()).toBe(201);
    }
    const outAdj = await request.post(`${API_URL}/api/admin/products/${product.id}/inventory/adjustments`, {
      headers: { Authorization: `Bearer ${adminToken}` },
      data: { quantityChange: -2, note: 'Xuất kiểm kê E2E' },
    });
    expect(outAdj.status()).toBe(201);

    // Responsive check 1: Mobile viewport (375x812) on Storefront Catalog
    await page.setViewportSize({ width: 375, height: 812 });
    await page.goto(`${BASE_URL}/products?q=${encodeURIComponent(invSku)}`);
    await expect(page.locator('body')).toContainText(product.name);

    // Responsive check 2: Tablet viewport (768x1024) on Admin Login
    await page.setViewportSize({ width: 768, height: 1024 });
    await page.goto(`${BASE_URL}/login`);
    await page.getByLabel('Email').fill(ADMIN_EMAIL);
    await page.getByLabel('Mật khẩu').fill(ADMIN_PASSWORD);
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/admin$/);

    // Responsive check 3: Desktop viewport (1280x800) on Admin Inventory pagination & movement filter
    await page.setViewportSize({ width: 1280, height: 800 });
    await page.goto(`${BASE_URL}/admin/inventory`);
    await page.getByPlaceholder(/Tìm theo tên hoặc SKU/i).fill(invSku);
    await page.click('button:has-text("Tìm kiếm")');
    await expect(page.locator('body')).toContainText(product.name);

    await page.click('button:has-text("Xem lịch sử")');
    const historySection = page.locator('.inventory-movement-history');
    await expect(historySection).toContainText(/Trang 1 \/ 2/);
    await expect(historySection).toContainText('ADJUSTMENT_OUT');

    // Navigate to Page 2 of inventory movements
    await historySection.getByRole('button', { name: 'Sau' }).click();
    await expect(historySection).toContainText(/Trang 2 \/ 2/);

    // Filter by ADJUSTMENT_OUT -> resets to Page 1 / 1 and shows only the outbound adjustment
    await page.getByTestId('inventory-movement-type-filter').selectOption('ADJUSTMENT_OUT');
    await expect(historySection).toContainText(/Trang 1 \/ 1/);
    await expect(historySection).toContainText('Xuất kiểm kê E2E');

    // Switch back to All movement types -> restores 2 pages
    await page.getByTestId('inventory-movement-type-filter').selectOption('');
    await expect(historySection).toContainText(/Trang 1 \/ 2/);
  });
});

/**
 * Phase 3 Advanced Architecture End-to-End Playwright Suite routed strictly through Nginx Gatekeeper/Gateway.
 *
 * Covers Section XXI.6 requirements without modifying or weakening Phase 2 E2E coverage (`store.spec.ts`):
 *  - Admin CQRS Read Model Projection panel, freshness notice, atomic Rebuild button, & Operations Overview BFF.
 *  - Cross-customer IDOR / ownership isolation & Admin RBAC protection.
 *  - Full Phase 3 stack (`E2E_PHASE3_FULL=true`):
 *      1. Admin direct Valet Key PNG image upload -> binary signature verification -> Customer product gallery view.
 *      2. Customer checkout -> Transactional Outbox -> RabbitMQ -> Notification Bell badge & dropdown item.
 *      3. Admin asynchronous CSV product import (Pipes & Filters + Claim Check) & Sales Report export + CSV download.
 *      4. Trial Payment Simulator (`CONFIRMED`) & Shipping Carrier Simulator (waybill creation) via Outbound Ambassador + ACL.
 *      5. External Provider outage injection -> Circuit Breaker OPEN -> degraded provider warning banner on Customer Order UI.
 */
import { execFileSync } from 'node:child_process';
import { test, expect } from '@playwright/test';

const BASE_URL = process.env.E2E_BASE_URL ?? 'http://127.0.0.1:18080';
const API_URL = process.env.E2E_API_URL ?? BASE_URL;
const ADMIN_EMAIL = process.env.E2E_ADMIN_EMAIL ?? 'admin@example.com';
const ADMIN_PASSWORD = process.env.E2E_ADMIN_PASSWORD ?? 'Admin@123';
const PHASE3_FULL = process.env.E2E_PHASE3_FULL === 'true';
const SIMULATOR_PROJECT = process.env.E2E_DOCKER_PROJECT ?? '';
const SIMULATOR_TOKEN = process.env.E2E_SIMULATOR_TOKEN ?? 'sim-test-control-token';

// Minimal valid 1x1 transparent PNG (67 bytes) with authentic PNG magic signature & IHDR/IDAT/IEND chunks
const VALID_1X1_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64'
);

function configureSimulatorFaultInsideDocker(
  provider: 'shipping' | 'payment',
  mode: 'PERSISTENT_FAILURE' | 'NORMAL'
): void {
  if (!SIMULATOR_PROJECT) {
    throw new Error('E2E_DOCKER_PROJECT is required to control internal provider-simulator fault mode');
  }
  const cid = execFileSync(
    'docker',
    [
      'ps',
      '--filter',
      `label=com.docker.compose.project=${SIMULATOR_PROJECT}`,
      '--filter',
      'label=com.docker.compose.service=provider-simulator',
      '-q',
    ],
    { encoding: 'utf-8' }
  )
    .trim()
    .split(/\r?\n/)[0];
  if (!cid) {
    throw new Error(`No running provider-simulator container found for project ${SIMULATOR_PROJECT}`);
  }
  const pyScript = [
    'import json, urllib.request',
    `payload = json.dumps({"service": "${provider}", "mode": "${mode}"}).encode("utf-8")`,
    'req = urllib.request.Request("http://127.0.0.1:8090/internal/fault-control", data=payload, method="POST", headers={"Content-Type": "application/json", "X-Sim-Control-Token": "' +
      SIMULATOR_TOKEN +
      '"})',
    'urllib.request.urlopen(req, timeout=5).read()',
  ].join('; ');
  execFileSync('docker', ['exec', cid, 'python', '-c', pyScript], { stdio: 'pipe' });
}

test.describe('Store KTPM Phase 3 Architecture End-to-End Flows', () => {
  test('Admin CQRS Read Model projection panel, atomic rebuild, Operations Overview BFF, and IDOR ownership', async ({
    page,
    request,
  }) => {
    const suffix = Date.now();
    const aliceEmail = `p3-alice-${suffix}@example.test`;
    const bobEmail = `p3-bob-${suffix}@example.test`;
    const pass = `P3Pass@${suffix}!`;

    const adminLogin = await request.post(`${API_URL}/api/auth/login`, {
      data: { email: ADMIN_EMAIL, password: ADMIN_PASSWORD },
    });
    expect(adminLogin.status()).toBe(200);
    const { accessToken: adminToken } = await adminLogin.json();

    const prodRes = await request.post(`${API_URL}/api/products`, {
      headers: { Authorization: `Bearer ${adminToken}` },
      data: {
        sku: `P3-CQRS-${suffix}`,
        name: `Tai nghe KTPM Studio ${suffix}`,
        description: 'Kiểm thử CQRS và phân quyền sở hữu đơn hàng',
        price: 680000,
        stockQuantity: 15,
      },
    });
    expect(prodRes.status()).toBe(201);
    const seeded = await prodRes.json();

    const aliceReg = await request.post(`${API_URL}/api/auth/register`, {
      data: { fullName: 'Alice Owner', email: aliceEmail, password: pass },
    });
    const bobReg = await request.post(`${API_URL}/api/auth/register`, {
      data: { fullName: 'Bob Intruder', email: bobEmail, password: pass },
    });
    expect(aliceReg.status()).toBe(201);
    expect(bobReg.status()).toBe(201);
    const aliceToken = (await aliceReg.json()).accessToken as string;
    const bobToken = (await bobReg.json()).accessToken as string;

    const aliceOrderRes = await request.post(`${API_URL}/api/orders`, {
      headers: {
        Authorization: `Bearer ${aliceToken}`,
        'Idempotency-Key': `p3-alice-ord-${suffix}`,
      },
      data: {
        recipientName: 'Alice Owner',
        recipientPhone: '0901112233',
        shippingAddress: '268 Lý Thường Kiệt, TP.HCM',
        items: [{ productId: seeded.id, quantity: 1 }],
      },
    });
    expect(aliceOrderRes.status()).toBe(201);
    const aliceOrder = await aliceOrderRes.json();

    // Ownership / IDOR check: Bob CANNOT access Alice's order via API or Customer Order-Detail BFF, and CANNOT access Admin CQRS API
    const bobReadAliceOrder = await request.get(`${API_URL}/api/orders/${aliceOrder.id}`, {
      headers: { Authorization: `Bearer ${bobToken}` },
    });
    expect(bobReadAliceOrder.status()).toBe(404);

    const bobReadAliceBff = await request.get(`${API_URL}/bff/customer/order-detail?id=${aliceOrder.id}`, {
      headers: { Authorization: `Bearer ${bobToken}` },
    });
    expect(bobReadAliceBff.status()).toBe(404);

    const bobCqrsForbidden = await request.post(`${API_URL}/api/admin/dashboard/projections/rebuild`, {
      headers: { Authorization: `Bearer ${bobToken}` },
    });
    expect(bobCqrsForbidden.status()).toBe(403);

    // Admin logs in via UI and verifies CQRS Read Model panel + atomic Rebuild + Operations Overview BFF
    await page.goto(`${BASE_URL}/login`);
    await page.getByLabel('Email').fill(ADMIN_EMAIL);
    await page.getByLabel('Mật khẩu').fill(ADMIN_PASSWORD);
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/admin$/);

    const cqrsPanel = page.getByTestId('cqrs-projection-panel');
    await expect(cqrsPanel).toBeVisible();
    await expect(page.getByTestId('cqrs-freshness-notice')).toContainText(/Eventual Consistency/i);

    await page.getByTestId('rebuild-projection-btn').click();
    await expect(page.getByTestId('cqrs-rebuild-status')).toContainText(/Đã đối soát/i);
    await expect(page.getByTestId('admin-operations-overview')).toBeVisible();
  });

  test('Valet Key upload & gallery, RabbitMQ Notification Bell, CSV Import & Report Export, and Payment/Shipping resilience UI', async ({
    page,
    request,
  }) => {
    test.skip(!PHASE3_FULL, 'Requires E2E_PHASE3_FULL=true with Storage, RabbitMQ, Workers, and Provider Simulator');

    const suffix = Date.now();
    const customerEmail = `p3-full-${suffix}@example.test`;
    const customerPassword = `P3Full@${suffix}!`;

    const adminLoginApi = await request.post(`${API_URL}/api/auth/login`, {
      data: { email: ADMIN_EMAIL, password: ADMIN_PASSWORD },
    });
    expect(adminLoginApi.status()).toBe(200);
    const { accessToken: adminToken } = await adminLoginApi.json();

    const gallerySku = `P3-VALET-${suffix}`;
    const createProdRes = await request.post(`${API_URL}/api/products`, {
      headers: { Authorization: `Bearer ${adminToken}` },
      data: {
        sku: gallerySku,
        name: `Màn hình KTPM 4K ${suffix}`,
        description: 'Sản phẩm kiểm thử Valet Key, Pub/Sub và Resilience',
        price: 8900000,
        stockQuantity: 20,
      },
    });
    expect(createProdRes.status()).toBe(201);
    const galleryProduct = await createProdRes.json();

    // 1. Admin logs in, uploads a valid PNG via Valet Key on /admin/products, and submits CSV Import + Report Export on /admin/jobs
    await page.goto(`${BASE_URL}/login`);
    await page.getByLabel('Email').fill(ADMIN_EMAIL);
    await page.getByLabel('Mật khẩu').fill(ADMIN_PASSWORD);
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/admin$/);

    await page.goto(`${BASE_URL}/admin/products`);
    await page.getByPlaceholder(/Tìm kiếm theo tên hoặc SKU/i).fill(gallerySku);
    await page.click('button:has-text("Tìm kiếm")');
    await page.getByTestId(`manage-images-${gallerySku}`).click();
    await expect(page.getByTestId('product-image-manager-modal')).toBeVisible();

    await page.getByTestId('product-image-file-input').setInputFiles({
      name: 'monitor-4k.png',
      mimeType: 'image/png',
      buffer: VALID_1X1_PNG,
    });
    await expect(page.getByTestId('valet-transfer-status').first()).toContainText(/VERIFIED/);
    await page.getByRole('button', { name: 'Đóng' }).click();

    // 2. Admin CSV Import (Pipes & Filters + Claim Check) and Sales Report Export on /admin/jobs
    const importedSku = `P3-CSV-${suffix}`;
    const csvContent = [
      'sku,name,description,price,stockQuantity,status',
      `${importedSku},Ổ cứng NVMe KTPM ${suffix},Import từ Playwright E2E,1950000,35,ACTIVE`,
    ].join('\n');

    await page.goto(`${BASE_URL}/admin/jobs`);
    await page.getByTestId('csv-inline-textarea').fill(csvContent);
    await page.getByTestId('submit-import-btn').click();
    await expect(page.getByTestId('jobs-success-banner')).toContainText(/Import/i);

    await page.getByTestId('submit-report-btn').click();
    await expect(page.getByTestId('jobs-success-banner')).toContainText(/xuất báo cáo/i);

    // Wait for worker to finish both jobs (`SUCCEEDED`) and expose presigned download link for report export
    const downloadLink = page.locator('[data-testid^="job-download-"]').first();
    await expect(downloadLink).toBeVisible({ timeout: 25_000 });
    const presignedReportHref = await downloadLink.getAttribute('href');
    expect(presignedReportHref).toBeTruthy();

    const csvDownloadRes = await request.get(presignedReportHref!);
    expect(csvDownloadRes.status()).toBe(200);
    const downloadedCsvText = await csvDownloadRes.text();
    expect(downloadedCsvText.length).toBeGreaterThan(10);

    // Verify imported CSV SKU is live in public catalog via /api/products/search!
    await expect
      .poll(
        async () => {
          const verifyImportedRes = await request.get(
            `${API_URL}/api/products/search?q=${encodeURIComponent(importedSku)}`
          );
          if (verifyImportedRes.status() !== 200) return 0;
          const importedPage = await verifyImportedRes.json();
          return Array.isArray(importedPage.items)
            ? importedPage.items.filter((it: { sku: string }) => it.sku === importedSku).length
            : 0;
        },
        { timeout: 20_000, intervals: [500, 1000] }
      )
      .toBe(1);

    // 3. Clear session, register Customer, verify Valet Key product image renders in Customer Gallery, and place Order
    await page.evaluate(() => localStorage.clear());
    await page.goto(`${BASE_URL}/register`);
    await page.getByLabel('Họ và tên').fill('Phase 3 E2E Customer');
    await page.getByLabel('Email').fill(customerEmail);
    await page.getByLabel(/Mật khẩu/i).fill(customerPassword);
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/(products)?$/);

    await page.goto(`${BASE_URL}/products/${galleryProduct.id}`);
    const mainImage = page.getByTestId('product-detail-main-image');
    await expect(mainImage).toBeVisible();
    await expect
      .poll(async () => mainImage.evaluate((img: HTMLImageElement) => img.complete && img.naturalWidth > 0))
      .toBe(true);

    await page.click('button:has-text("Thêm vào giỏ")');
    await expect(page.locator('body')).toContainText(/Đã thêm/i);

    await page.goto(`${BASE_URL}/checkout`);
    await page.getByLabel('Họ tên người nhận').fill('Phase 3 E2E Customer');
    await page.getByLabel('Số điện thoại').fill('0912345678');
    await page.getByLabel('Địa chỉ giao hàng').fill('1 Đại Cồ Việt, Hai Bà Trưng, Hà Nội');
    await page.click('button[type="submit"]');
    await expect(page).toHaveURL(/\/orders\/\d+/);
    const orderDetailUrl = page.url();

    // 4. Verify RabbitMQ Pub/Sub Notification Bell receives order notification
    await expect
      .poll(
        async () => {
          const bellBtn = page.getByTestId('notification-bell-button');
          await bellBtn.click();
          const count = await page.getByTestId('notification-item').count();
          if (count === 0) {
            await bellBtn.click();
          }
          return count;
        },
        { timeout: 20_000, intervals: [500, 1000, 1500] }
      )
      .toBeGreaterThan(0);
    await expect(page.getByTestId('notification-dropdown')).toContainText(/ORD-/);
    // Close dropdown
    await page.getByTestId('notification-bell-button').click();

    // 5. Trial Payment Simulator & Shipping Carrier Simulator (via Outbound Ambassador + ACL)
    await page.getByTestId('pay-online-btn').click();
    await expect(page.getByTestId('order-payment-status')).toContainText(/CONFIRMED/);

    await page.getByTestId('sync-shipment-btn').click();
    await expect(page.getByTestId('order-shipment-status')).toContainText(/Mã vận đơn:/);

    // 6. Provider Failure UI: inject PERSISTENT_FAILURE on external shipping carrier -> trip Circuit Breaker -> verify degraded UI banner
    if (SIMULATOR_PROJECT) {
      try {
        configureSimulatorFaultInsideDocker('shipping', 'PERSISTENT_FAILURE');
        const custAuth = await request.post(`${API_URL}/api/auth/login`, {
          data: { email: customerEmail, password: customerPassword },
        });
        const custToken = (await custAuth.json()).accessToken as string;

        // Send enough shipping quote probes to trip Shipping Circuit Breaker into OPEN
        for (let i = 0; i < 7; i++) {
          await request.post(`${API_URL}/api/orders/shipping-quotes`, {
            headers: { Authorization: `Bearer ${custToken}` },
            data: { destinationAddress: 'Hà Nội', itemCount: 1 },
          });
        }

        await page.goto(orderDetailUrl);
        await expect(page.getByTestId('provider-degraded-banner')).toBeVisible();
        await expect(page.getByTestId('provider-degraded-banner')).toContainText(/Circuit Breaker/i);
      } finally {
        configureSimulatorFaultInsideDocker('shipping', 'NORMAL');
      }
    }
  });
});

/* eslint-disable @next/next/no-img-element */
"use client";

import { useCallback, useEffect, useState } from "react";
import adminApi from "@/features/admin/api/adminApi";
import { ApiRequestError } from "@/lib/http/client";
import type { Product, ProductImageItem, UploadSessionItem } from "@/lib/types/models";
import { uploadDirectWithValetKey } from "@/lib/valetUpload";

interface ProductImageManagerModalProps {
  product: Product;
  onClose: () => void;
  onChanged: () => void;
}

interface ActiveTransfer {
  localId: string;
  fileName: string;
  stage: "REQUESTING_KEY" | "UPLOADING_STORAGE" | "VERIFYING" | "VERIFIED" | "FAILED";
  detail?: string;
}

export default function ProductImageManagerModal({
  product,
  onClose,
  onChanged,
}: ProductImageManagerModalProps) {
  const [images, setImages] = useState<ProductImageItem[]>([]);
  const [sessions, setSessions] = useState<UploadSessionItem[]>([]);
  const [transfers, setTransfers] = useState<ActiveTransfer[]>([]);
  const [loading, setLoading] = useState<boolean>(true);
  const [busy, setBusy] = useState<boolean>(false);
  const [error, setError] = useState<string | null>(null);

  const reload = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const overview = await adminApi.getProductImagesOverview(product.id);
      setImages(overview.images);
      setSessions(overview.uploadSessions);
    } catch (err) {
      setError(err instanceof ApiRequestError ? err.message : "Không tải được danh sách ảnh sản phẩm.");
    } finally {
      setLoading(false);
    }
  }, [product.id]);

  useEffect(() => {
    void reload();
  }, [reload]);

  const updateTransfer = (localId: string, patch: Partial<ActiveTransfer>) => {
    setTransfers((prev) =>
      prev.map((item) => (item.localId === localId ? { ...item, ...patch } : item))
    );
  };

  const handleFilesSelected = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const fileList = event.target.files;
    if (!fileList || fileList.length === 0) return;
    const files = Array.from(fileList);
    event.target.value = "";

    setBusy(true);
    setError(null);
    const initial: ActiveTransfer[] = files.map((file, idx) => ({
      localId: `${Date.now()}-${idx}-${file.name}`,
      fileName: file.name,
      stage: "REQUESTING_KEY",
    }));
    setTransfers((prev) => [...initial, ...prev]);

    for (let i = 0; i < files.length; i++) {
      const file = files[i];
      const localId = initial[i].localId;
      try {
        const intent = await adminApi.createProductImageUploadIntent(product.id, {
          fileName: file.name,
          contentType: file.type || "image/png",
          sizeBytes: file.size,
        });
        updateTransfer(localId, { stage: "UPLOADING_STORAGE", detail: intent.objectKey });

        await uploadDirectWithValetKey(intent.uploadUrl, intent.requiredHeaders, file);
        updateTransfer(localId, { stage: "VERIFYING" });

        await adminApi.completeProductImageUpload(product.id, intent.imageId, {});
        updateTransfer(localId, { stage: "VERIFIED", detail: "Đã xác minh chữ ký nhị phân" });
      } catch (err) {
        const msg =
          err instanceof ApiRequestError
            ? err.message
            : err instanceof Error
              ? err.message
              : "Tải ảnh thất bại";
        updateTransfer(localId, { stage: "FAILED", detail: msg });
        setError(msg);
      }
    }

    await reload();
    onChanged();
    setBusy(false);
  };

  const handleMakePrimary = async (image: ProductImageItem) => {
    setBusy(true);
    setError(null);
    try {
      await adminApi.updateProductImage(product.id, image.imageId, { primary: true });
      await reload();
      onChanged();
    } catch (err) {
      setError(err instanceof ApiRequestError ? err.message : "Không thể đặt ảnh đại diện.");
    } finally {
      setBusy(false);
    }
  };

  const handleMoveOrder = async (index: number, direction: -1 | 1) => {
    const targetIdx = index + direction;
    if (targetIdx < 0 || targetIdx >= images.length) return;
    const current = images[index];
    const neighbor = images[targetIdx];
    setBusy(true);
    setError(null);
    try {
      await adminApi.updateProductImage(product.id, current.imageId, {
        displayOrder: neighbor.displayOrder,
      });
      await adminApi.updateProductImage(product.id, neighbor.imageId, {
        displayOrder: current.displayOrder === neighbor.displayOrder ? index : current.displayOrder,
      });
      await reload();
      onChanged();
    } catch (err) {
      setError(err instanceof ApiRequestError ? err.message : "Không thể cập nhật thứ tự ảnh.");
    } finally {
      setBusy(false);
    }
  };

  const handleDelete = async (image: ProductImageItem) => {
    setBusy(true);
    setError(null);
    try {
      await adminApi.deleteProductImage(product.id, image.imageId);
      await reload();
      onChanged();
    } catch (err) {
      setError(err instanceof ApiRequestError ? err.message : "Không thể xóa ảnh.");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div
      className="modal-backdrop"
      style={{
        position: "fixed",
        inset: 0,
        background: "rgba(15, 23, 42, 0.55)",
        display: "flex",
        alignItems: "center",
        justifyContent: "center",
        zIndex: 1000,
        padding: "16px",
      }}
    >
      <div
        className="card"
        data-testid="product-image-manager-modal"
        style={{
          background: "#fff",
          width: "min(760px, 100%)",
          maxHeight: "90vh",
          overflowY: "auto",
          padding: "20px",
          borderRadius: "10px",
        }}
      >
        <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", gap: "12px" }}>
          <h2 style={{ margin: 0 }}>Ảnh sản phẩm: {product.name} ({product.sku})</h2>
          <button type="button" onClick={onClose} disabled={busy}>
            Đóng
          </button>
        </div>

        <p className="muted" style={{ marginTop: "8px" }}>
          Tải trực tiếp lên Object Storage qua Valet Key (PNG, JPEG, WEBP, tối đa 5 MB).
        </p>

        <div style={{ margin: "12px 0" }}>
          <label
            style={{
              display: "inline-block",
              padding: "8px 14px",
              background: "#2563eb",
              color: "#fff",
              borderRadius: "6px",
              cursor: busy ? "not-allowed" : "pointer",
            }}
          >
            {busy ? "Đang xử lý..." : "Chọn một hoặc nhiều ảnh"}
            <input
              data-testid="product-image-file-input"
              type="file"
              accept="image/png,image/jpeg,image/webp"
              multiple
              disabled={busy}
              onChange={handleFilesSelected}
              style={{ display: "none" }}
            />
          </label>
        </div>

        {error && (
          <p className="error" role="alert">
            {error}
          </p>
        )}

        {transfers.length > 0 && (
          <div style={{ marginBottom: "16px" }}>
            <h4 style={{ margin: "8px 0" }}>Tiến độ Valet Key hiện tại</h4>
            <ul style={{ margin: 0, paddingLeft: "18px", fontSize: "14px" }}>
              {transfers.slice(0, 6).map((tr) => (
                <li key={tr.localId} data-testid="valet-transfer-status">
                  <strong>{tr.fileName}</strong>: {tr.stage}
                  {tr.detail ? ` — ${tr.detail}` : ""}
                </li>
              ))}
            </ul>
          </div>
        )}

        {loading ? (
          <p>Đang tải danh sách ảnh...</p>
        ) : images.length === 0 ? (
          <p className="muted">Sản phẩm chưa có ảnh đã xác minh.</p>
        ) : (
          <div
            style={{
              display: "grid",
              gridTemplateColumns: "repeat(auto-fill, minmax(200px, 1fr))",
              gap: "12px",
              marginTop: "12px",
            }}
          >
            {images.map((img, idx) => (
              <div
                key={img.imageId}
                data-testid="admin-product-image-item"
                style={{
                  border: img.primary ? "2px solid #2563eb" : "1px solid #cbd5e1",
                  borderRadius: "8px",
                  padding: "10px",
                }}
              >
                <img
                  src={img.url}
                  alt={product.name}
                  style={{
                    width: "100%",
                    height: "130px",
                    objectFit: "cover",
                    borderRadius: "6px",
                    background: "#f8fafc",
                  }}
                />
                <div style={{ fontSize: "12px", marginTop: "6px" }}>
                  <div>
                    Thứ tự: <strong>{img.displayOrder}</strong>{" "}
                    {img.primary && (
                      <span
                        data-testid="primary-image-badge"
                        style={{ color: "#1d4ed8", fontWeight: 700 }}
                      >
                        [Ảnh đại diện]
                      </span>
                    )}
                  </div>
                  <div className="muted">{Math.max(1, Math.round(img.sizeBytes / 1024))} KB</div>
                </div>
                <div style={{ display: "flex", flexWrap: "wrap", gap: "6px", marginTop: "8px" }}>
                  {!img.primary && (
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() => handleMakePrimary(img)}
                    >
                      Đặt đại diện
                    </button>
                  )}
                  <button
                    type="button"
                    disabled={busy || idx === 0}
                    onClick={() => handleMoveOrder(idx, -1)}
                  >
                    Lên
                  </button>
                  <button
                    type="button"
                    disabled={busy || idx === images.length - 1}
                    onClick={() => handleMoveOrder(idx, 1)}
                  >
                    Xuống
                  </button>
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => handleDelete(img)}
                  >
                    Xóa ảnh
                  </button>
                </div>
              </div>
            ))}
          </div>
        )}

        {sessions.length > 0 && (
          <details style={{ marginTop: "16px", fontSize: "13px" }}>
            <summary>Lịch sử phiên upload gần đây ({sessions.length})</summary>
            <ul style={{ paddingLeft: "18px", marginTop: "8px" }}>
              {sessions.slice(0, 8).map((s) => (
                <li key={s.imageId}>
                  {s.originalFilename} — <strong>{s.status}</strong>
                  {s.failureReason ? ` (${s.failureReason})` : ""}
                </li>
              ))}
            </ul>
          </details>
        )}
      </div>
    </div>
  );
}

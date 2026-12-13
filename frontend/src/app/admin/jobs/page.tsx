"use client";

import React, { useCallback, useEffect, useRef, useState } from "react";
import adminApi from "@/features/admin/api/adminApi";
import { uploadDirectWithValetKey } from "@/lib/valetUpload";
import {
    BackgroundJobItem,
    ImportRowErrorItem,
    JobPriority,
    JobQueueTelemetry,
    ReportExportType,
} from "@/lib/types/models";
import { ApiRequestError } from "@/lib/http/client";

const SAMPLE_CSV = `sku,name,description,price,stockQuantity,status
CSV-DEMO-001,Bàn phím cơ KTPM Pro,Switch tuyến tính giảm ồn,1250000,25,ACTIVE
CSV-DEMO-002,Chuột không dây KTPM Air,Cảm biến quang 26000 DPI,790000,40,ACTIVE
`;

const REPORT_LABELS: Record<ReportExportType, string> = {
    REVENUE: "Doanh thu theo ngày",
    ORDERS: "Danh sách đơn hàng",
    INVENTORY: "Tồn kho & giá trị kho",
    TOP_PRODUCTS: "Sản phẩm bán chạy",
};

export default function AdminJobsPage() {
    const refreshSeqRef = useRef(0);
    const [jobs, setJobs] = useState<BackgroundJobItem[]>([]);
    const [jobPage, setJobPage] = useState<number>(0);
    const [jobTotalPages, setJobTotalPages] = useState<number>(0);
    const [telemetry, setTelemetry] = useState<JobQueueTelemetry | null>(null);
    const [loading, setLoading] = useState(true);
    const [bannerError, setBannerError] = useState<string | null>(null);
    const [bannerSuccess, setBannerSuccess] = useState<string | null>(null);

    const [selectedFile, setSelectedFile] = useState<File | null>(null);
    const [inlineCsv, setInlineCsv] = useState<string>("");
    const [importPriority, setImportPriority] = useState<JobPriority>("NORMAL");
    const [submittingImport, setSubmittingImport] = useState(false);

    const [reportType, setReportType] = useState<ReportExportType>("REVENUE");
    const [reportPriority, setReportPriority] = useState<JobPriority>("LOW");
    const [submittingReport, setSubmittingReport] = useState(false);

    const [selectedErrorJobId, setSelectedErrorJobId] = useState<string | null>(null);
    const [rowErrors, setRowErrors] = useState<ImportRowErrorItem[]>([]);
    const [rowErrorsTotal, setRowErrorsTotal] = useState<number>(0);

    const refreshData = useCallback(async (targetPage: number = jobPage) => {
        const seq = ++refreshSeqRef.current;
        try {
            const [pageRes, queueSnap] = await Promise.all([
                adminApi.listJobs(targetPage, 20),
                adminApi.getJobQueueTelemetry().catch(() => null),
            ]);
            if (seq !== refreshSeqRef.current) return;
            setJobs(pageRes.items);
            setJobPage(pageRes.page);
            setJobTotalPages(pageRes.totalPages);
            if (queueSnap) {
                setTelemetry(queueSnap);
            }
        } catch (err) {
            if (seq !== refreshSeqRef.current) return;
            setBannerError(err instanceof ApiRequestError ? err.message : "Không thể tải danh sách tác vụ nền.");
        } finally {
            if (seq === refreshSeqRef.current) {
                setLoading(false);
            }
        }
    }, [jobPage]);

    useEffect(() => {
        void refreshData(jobPage);
        const timer = setInterval(() => {
            void refreshData(jobPage);
        }, 3000);
        return () => clearInterval(timer);
    }, [jobPage, refreshData]);

    async function handleImportSubmit(e: React.FormEvent) {
        e.preventDefault();
        setBannerError(null);
        setBannerSuccess(null);

        if (!selectedFile && !inlineCsv.trim()) {
            setBannerError("Vui lòng chọn tệp CSV hoặc nhập nội dung CSV cần import.");
            return;
        }

        setSubmittingImport(true);
        try {
            if (selectedFile) {
                // Claim Check + Valet Key direct S3 upload -> RabbitMQ message only carries objectKey
                const intent = await adminApi.createCsvImportUploadIntent({
                    fileName: selectedFile.name,
                    sizeBytes: selectedFile.size,
                });
                if (intent.uploadUrl.includes("/in-memory-object-storage/")) {
                    // Explicit local H2/in-memory storage dev profile only (never masks real S3 errors)
                    const text = await selectedFile.text();
                    const accepted = await adminApi.submitImportJob({
                        csvContent: text,
                        priority: importPriority,
                    });
                    setBannerSuccess(
                        `Đã lưu Object Storage & xếp hàng tác vụ Import #${accepted.jobId.slice(0, 8)} (${accepted.status}).`
                    );
                } else {
                    await uploadDirectWithValetKey(intent.uploadUrl, intent.requiredHeaders, selectedFile);
                    const accepted = await adminApi.submitImportJob({
                        objectKey: intent.objectKey,
                        priority: importPriority,
                    });
                    setBannerSuccess(`Đã xếp hàng tác vụ Import CSV (Claim Check) #${accepted.jobId.slice(0, 8)} (${accepted.status}).`);
                }
                setSelectedFile(null);
            } else {
                const accepted = await adminApi.submitImportJob({
                    csvContent: inlineCsv,
                    priority: importPriority,
                });
                setBannerSuccess(`Đã xếp hàng tác vụ Import CSV #${accepted.jobId.slice(0, 8)} (${accepted.status}).`);
                setInlineCsv("");
            }
            await refreshData();
        } catch (err) {
            setBannerError(err instanceof ApiRequestError ? err.message : "Gửi tác vụ import thất bại.");
        } finally {
            setSubmittingImport(false);
        }
    }

    async function handleExportReport(e: React.FormEvent) {
        e.preventDefault();
        setBannerError(null);
        setBannerSuccess(null);
        setSubmittingReport(true);
        try {
            const accepted = await adminApi.submitReportJob({
                reportType,
                priority: reportPriority,
            });
            setBannerSuccess(
                `Đã đưa yêu cầu xuất báo cáo ${REPORT_LABELS[reportType]} vào hàng đợi (#${accepted.jobId.slice(0, 8)}).`
            );
            await refreshData();
        } catch (err) {
            setBannerError(err instanceof ApiRequestError ? err.message : "Yêu cầu xuất báo cáo thất bại.");
        } finally {
            setSubmittingReport(false);
        }
    }

    async function handleInspectRowErrors(jobId: string) {
        setSelectedErrorJobId(jobId);
        try {
            const page = await adminApi.getImportRowErrors(jobId, 0, 50);
            setRowErrors(page.items);
            setRowErrorsTotal(page.totalElements);
        } catch (err) {
            setBannerError(err instanceof ApiRequestError ? err.message : "Không thể tải danh sách dòng lỗi.");
        }
    }

    async function handleCancelJob(jobId: string) {
        setBannerError(null);
        try {
            await adminApi.cancelJob(jobId);
            setBannerSuccess(`Đã hủy tác vụ đang chờ #${jobId.slice(0, 8)}.`);
            await refreshData();
        } catch (err) {
            setBannerError(err instanceof ApiRequestError ? err.message : "Không thể hủy tác vụ.");
        }
    }

    return (
        <div className="stack" style={{ gap: "1.25rem" }}>
            <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", flexWrap: "wrap", gap: "0.75rem" }}>
                <div>
                    <h1 style={{ margin: 0, fontSize: "1.45rem" }}>Tác vụ nền, Import CSV & Xuất báo cáo</h1>
                    <p className="muted" style={{ margin: "0.25rem 0 0" }}>
                        Queue-Based Load Leveling · Priority Queue · Competing Consumers · Pipes &amp; Filters · Claim Check
                    </p>
                </div>
                {telemetry && (
                    <div className="card" style={{ padding: "0.6rem 0.9rem", fontSize: "0.85rem" }}>
                        <strong>Workers:</strong> {telemetry.activeWorkers} ·{" "}
                        <strong>Đang xếp hàng/chạy:</strong> {telemetry.activeJobsInDb} ·{" "}
                        <strong>Hoàn tất:</strong> {telemetry.jobsCompletedCount} ·{" "}
                        <strong>Tuổi chờ lâu nhất:</strong> {telemetry.oldestQueuedJobAgeMs ?? 0} ms
                    </div>
                )}
            </div>

            {bannerError && (
                <div role="alert" className="alert error" data-testid="jobs-error-banner">
                    {bannerError}
                </div>
            )}
            {bannerSuccess && (
                <div role="status" className="alert success" data-testid="jobs-success-banner">
                    {bannerSuccess}
                </div>
            )}

            <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(320px, 1fr))", gap: "1rem" }}>
                <form className="card stack" onSubmit={handleImportSubmit} data-testid="csv-import-form">
                    <h2 style={{ margin: 0, fontSize: "1.1rem" }}>1. Import danh mục sản phẩm (CSV Pipeline)</h2>
                    <p className="muted" style={{ margin: 0, fontSize: "0.85rem" }}>
                        Chính sách: <code>BATCH_PARTIAL_SUCCESS</code> (Parse → Validate → Normalize → Batch Duplicate Check → Opening Balance Movement).
                    </p>
                    <label className="stack" style={{ gap: "0.3rem" }}>
                        <span>Tệp CSV (Valet Key + Claim Check)</span>
                        <input
                            type="file"
                            accept=".csv,text/csv"
                            data-testid="csv-file-input"
                            onChange={(ev) => setSelectedFile(ev.target.files?.[0] ?? null)}
                        />
                    </label>
                    <label className="stack" style={{ gap: "0.3rem" }}>
                        <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center" }}>
                            <span>Hoặc dán nhanh nội dung CSV</span>
                            <button
                                type="button"
                                className="btn secondary"
                                style={{ padding: "0.2rem 0.5rem", fontSize: "0.78rem" }}
                                onClick={() => setInlineCsv(SAMPLE_CSV)}
                            >
                                Chèn mẫu CSV
                            </button>
                        </div>
                        <textarea
                            rows={4}
                            value={inlineCsv}
                            data-testid="csv-inline-textarea"
                            onChange={(ev) => setInlineCsv(ev.target.value)}
                            placeholder="sku,name,description,price,stockQuantity,status"
                            style={{ fontFamily: "monospace", fontSize: "0.82rem", padding: "0.5rem" }}
                        />
                    </label>
                    <label className="stack" style={{ gap: "0.3rem" }}>
                        <span>Mức ưu tiên hàng đợi</span>
                        <select
                            value={importPriority}
                            onChange={(ev) => setImportPriority(ev.target.value as JobPriority)}
                        >
                            <option value="NORMAL">NORMAL (Mặc định cho Import danh mục)</option>
                            <option value="HIGH">HIGH (Khẩn cấp)</option>
                            <option value="LOW">LOW (Nền)</option>
                        </select>
                    </label>
                    <button
                        type="submit"
                        className="btn primary"
                        disabled={submittingImport}
                        data-testid="submit-import-btn"
                    >
                        {submittingImport ? "Đang xếp hàng..." : "Bắt đầu Import bất đồng bộ (202 Accepted)"}
                    </button>
                </form>

                <form className="card stack" onSubmit={handleExportReport} data-testid="report-export-form">
                    <h2 style={{ margin: 0, fontSize: "1.1rem" }}>2. Xuất báo cáo quản trị (Object Storage)</h2>
                    <p className="muted" style={{ margin: 0, fontSize: "0.85rem" }}>
                        Worker tổng hợp dữ liệu bất đồng bộ, lưu CSV vào Object Storage và cấp Presigned Download URL có thời hạn.
                    </p>
                    <label className="stack" style={{ gap: "0.3rem" }}>
                        <span>Loại báo cáo</span>
                        <select
                            value={reportType}
                            data-testid="report-type-select"
                            onChange={(ev) => setReportType(ev.target.value as ReportExportType)}
                        >
                            {(Object.keys(REPORT_LABELS) as ReportExportType[]).map((key) => (
                                <option key={key} value={key}>
                                    {REPORT_LABELS[key]} ({key})
                                </option>
                            ))}
                        </select>
                    </label>
                    <label className="stack" style={{ gap: "0.3rem" }}>
                        <span>Mức ưu tiên hàng đợi</span>
                        <select
                            value={reportPriority}
                            onChange={(ev) => setReportPriority(ev.target.value as JobPriority)}
                        >
                            <option value="LOW">LOW (Mặc định để không nghẽn giao dịch)</option>
                            <option value="NORMAL">NORMAL</option>
                            <option value="HIGH">HIGH</option>
                        </select>
                    </label>
                    <button
                        type="submit"
                        className="btn primary"
                        disabled={submittingReport}
                        data-testid="submit-report-btn"
                    >
                        {submittingReport ? "Đang gửi yêu cầu..." : "Yêu cầu xuất báo cáo (202 Accepted)"}
                    </button>
                </form>
            </div>

            <div className="card stack">
                <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center" }}>
                    <h2 style={{ margin: 0, fontSize: "1.1rem" }}>Danh sách tác vụ nền gần đây</h2>
                    <button type="button" className="btn secondary" onClick={() => void refreshData()}>
                        Làm mới
                    </button>
                </div>

                {loading ? (
                    <p className="muted">Đang tải danh sách tác vụ...</p>
                ) : jobs.length === 0 ? (
                    <p className="muted">Chưa có tác vụ nền nào.</p>
                ) : (
                    <div style={{ overflowX: "auto" }}>
                        <table className="table" data-testid="background-jobs-table" style={{ width: "100%", borderCollapse: "collapse" }}>
                            <thead>
                                <tr>
                                    <th style={{ textAlign: "left", padding: "0.5rem" }}>Job ID</th>
                                    <th style={{ textAlign: "left", padding: "0.5rem" }}>Loại</th>
                                    <th style={{ textAlign: "left", padding: "0.5rem" }}>Ưu tiên</th>
                                    <th style={{ textAlign: "left", padding: "0.5rem" }}>Trạng thái</th>
                                    <th style={{ textAlign: "left", padding: "0.5rem" }}>Tiến độ (OK / Lỗi / Tổng)</th>
                                    <th style={{ textAlign: "left", padding: "0.5rem" }}>Worker</th>
                                    <th style={{ textAlign: "left", padding: "0.5rem" }}>Thao tác / Kết quả</th>
                                </tr>
                            </thead>
                            <tbody>
                                {jobs.map((job) => {
                                    const pct = job.totalItems > 0
                                        ? Math.min(100, Math.round((job.processedItems / job.totalItems) * 100))
                                        : job.status === "SUCCEEDED" ? 100 : 0;
                                    return (
                                        <tr key={job.jobId} data-testid={`job-row-${job.jobId}`}>
                                            <td style={{ padding: "0.5rem", fontFamily: "monospace", fontSize: "0.82rem" }}>
                                                {job.jobId.slice(0, 8)}
                                            </td>
                                            <td style={{ padding: "0.5rem", fontSize: "0.85rem" }}>
                                                {job.jobType}
                                                {job.parameters ? ` (${job.parameters})` : ""}
                                            </td>
                                            <td style={{ padding: "0.5rem", fontSize: "0.82rem" }}>{job.priority}</td>
                                            <td style={{ padding: "0.5rem", fontWeight: 600 }} data-testid={`job-status-${job.jobId}`}>
                                                {job.status}
                                                {job.errorSummary && (
                                                    <div style={{ color: "#b91c1c", fontSize: "0.78rem", fontWeight: 400 }}>
                                                        {job.errorSummary}
                                                    </div>
                                                )}
                                            </td>
                                            <td style={{ padding: "0.5rem", fontSize: "0.84rem" }}>
                                                <div>
                                                    {job.succeededItems} OK / {job.failedItems} lỗi / {job.totalItems} dòng ({pct}%)
                                                </div>
                                                <div style={{ background: "#e5e7eb", height: "6px", borderRadius: "4px", marginTop: "4px" }}>
                                                    <div
                                                        style={{
                                                            width: `${pct}%`,
                                                            background: job.status === "FAILED" ? "#dc2626" : "#2563eb",
                                                            height: "100%",
                                                            borderRadius: "4px",
                                                        }}
                                                    />
                                                </div>
                                            </td>
                                            <td style={{ padding: "0.5rem", fontSize: "0.78rem", color: "#4b5563" }}>
                                                {job.workerId ?? "—"}
                                            </td>
                                            <td style={{ padding: "0.5rem" }}>
                                                <div style={{ display: "flex", gap: "0.4rem", flexWrap: "wrap" }}>
                                                    {job.downloadUrl && (
                                                        <a
                                                            href={job.downloadUrl}
                                                            target="_blank"
                                                            rel="noreferrer"
                                                            className="btn secondary"
                                                            data-testid={`job-download-${job.jobId}`}
                                                            style={{ fontSize: "0.78rem", padding: "0.25rem 0.55rem" }}
                                                        >
                                                            Tải kết quả CSV
                                                        </a>
                                                    )}
                                                    {job.jobType === "IMPORT_PRODUCTS" && job.failedItems > 0 && (
                                                        <button
                                                            type="button"
                                                            className="btn secondary"
                                                            data-testid={`job-errors-btn-${job.jobId}`}
                                                            style={{ fontSize: "0.78rem", padding: "0.25rem 0.55rem" }}
                                                            onClick={() => void handleInspectRowErrors(job.jobId)}
                                                        >
                                                            Xem {job.failedItems} dòng lỗi
                                                        </button>
                                                    )}
                                                    {job.status === "QUEUED" && (
                                                        <button
                                                            type="button"
                                                            className="btn secondary"
                                                            style={{ fontSize: "0.78rem", padding: "0.25rem 0.55rem" }}
                                                            onClick={() => void handleCancelJob(job.jobId)}
                                                        >
                                                            Hủy chờ
                                                        </button>
                                                    )}
                                                </div>
                                            </td>
                                        </tr>
                                    );
                                })}
                            </tbody>
                        </table>
                        {jobTotalPages > 1 && (
                            <div style={{ display: "flex", justifyContent: "flex-end", alignItems: "center", gap: "0.6rem", marginTop: "0.75rem", fontSize: "0.85rem" }}>
                                <button
                                    type="button"
                                    className="btn secondary"
                                    disabled={jobPage === 0}
                                    onClick={() => setJobPage((p) => Math.max(0, p - 1))}
                                >
                                    Trước
                                </button>
                                <span>Trang {jobPage + 1} / {jobTotalPages}</span>
                                <button
                                    type="button"
                                    className="btn secondary"
                                    disabled={jobPage + 1 >= jobTotalPages}
                                    onClick={() => setJobPage((p) => p + 1)}
                                >
                                    Sau
                                </button>
                            </div>
                        )}
                    </div>
                )}
            </div>

            {selectedErrorJobId && (
                <div className="card stack" data-testid="import-row-errors-panel">
                    <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center" }}>
                        <h3 style={{ margin: 0, fontSize: "1rem" }}>
                            Chi tiết lỗi theo dòng — Job #{selectedErrorJobId.slice(0, 8)} ({rowErrorsTotal} lỗi)
                        </h3>
                        <button
                            type="button"
                            className="btn secondary"
                            onClick={() => {
                                setSelectedErrorJobId(null);
                                setRowErrors([]);
                            }}
                        >
                            Đóng
                        </button>
                    </div>
                    {rowErrors.length === 0 ? (
                        <p className="muted">Không có lỗi dòng nào.</p>
                    ) : (
                        <table className="table" style={{ width: "100%", borderCollapse: "collapse", fontSize: "0.84rem" }}>
                            <thead>
                                <tr>
                                    <th style={{ textAlign: "left", padding: "0.4rem" }}>Dòng CSV</th>
                                    <th style={{ textAlign: "left", padding: "0.4rem" }}>SKU gốc</th>
                                    <th style={{ textAlign: "left", padding: "0.4rem" }}>Mã lỗi</th>
                                    <th style={{ textAlign: "left", padding: "0.4rem" }}>Chi tiết</th>
                                </tr>
                            </thead>
                            <tbody>
                                {rowErrors.map((err) => (
                                    <tr key={err.id}>
                                        <td style={{ padding: "0.4rem" }}>#{err.lineNumber}</td>
                                        <td style={{ padding: "0.4rem", fontFamily: "monospace" }}>{err.rawSku ?? "—"}</td>
                                        <td style={{ padding: "0.4rem", fontWeight: 600, color: "#b91c1c" }}>{err.errorCode}</td>
                                        <td style={{ padding: "0.4rem" }}>{err.errorMessage}</td>
                                    </tr>
                                ))}
                            </tbody>
                        </table>
                    )}
                </div>
            )}
        </div>
    );
}

"use client";

interface AdminPaginationProps {
  page: number;
  totalPages: number;
  totalElements: number;
  isLoading?: boolean;
  onPageChange: (nextPage: number) => void;
}

export default function AdminPagination({
  page,
  totalPages,
  totalElements,
  isLoading = false,
  onPageChange,
}: AdminPaginationProps) {
  const safeTotalPages = Math.max(1, totalPages);
  const canGoPrev = page > 0 && !isLoading;
  const canGoNext = page + 1 < safeTotalPages && !isLoading;

  return (
    <div className="paginationBar">
      <span>
        Trang {page + 1} / {safeTotalPages} (Tổng: {totalElements})
      </span>
      <div className="paginationActions">
        <button
          type="button"
          className="secondaryButton"
          disabled={!canGoPrev}
          onClick={() => onPageChange(page - 1)}
        >
          Trang trước
        </button>
        <button
          type="button"
          className="secondaryButton"
          disabled={!canGoNext}
          onClick={() => onPageChange(page + 1)}
        >
          Trang sau
        </button>
      </div>
    </div>
  );
}

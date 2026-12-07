"use client";

import { useState } from "react";
import { AdjustmentRequest } from "@/lib/types/api";
import {Product} from "@/lib/types/models";

interface StockAdjustmentFormProps {
    product: Product;
    onSubmit: (data: AdjustmentRequest) => void;
    onClose: () => void;
}

export default function StockAdjustmentForm({
                                                product,
                                                onSubmit,
                                                onClose,
                                            }: StockAdjustmentFormProps) {
    const [quantityChange, setQuantityChange] = useState<string>("");
    const [note, setNote] = useState<string>("");

    const handleSubmit = (e: React.FormEvent<HTMLFormElement>) => {
        e.preventDefault();

        if (quantityChange.trim() === "") {
            alert("Vui lòng nhập số lượng thay đổi!");
            return;
        }

        const parsedQuantityChange = Number(quantityChange);

        if (!Number.isInteger(parsedQuantityChange)) {
            alert("Số lượng thay đổi phải là số nguyên!");
            return;
        }

        if (parsedQuantityChange === 0) {
            alert("Số lượng thay đổi phải khác 0!");
            return;
        }

        const data: AdjustmentRequest = {
            quantityChange: parsedQuantityChange,
            note: note.trim()
        };

        onSubmit(data);
    };

    return (
        <div className="inventory-modal-overlay">
            <div className="inventory-modal">
                <h2>Điều chỉnh tồn kho</h2>
                <div className="product-info">
                    <p>Tên sản phẩm: {product.name}</p>
                    <p>Mã sản phẩm: {product.sku}</p>
                    <p>Tồn kho: {product.stockQuantity}</p>
                </div>

                <form
                    className="stock-adjustment-form"
                    onSubmit={handleSubmit}
                >
                    <div className="stock-adjustment-field">
                        <label htmlFor="quantityChange">
                            Số lượng thay đổi
                        </label>

                        <input
                            id="quantityChange"
                            type="number"
                            step="1"
                            value={quantityChange}
                            onChange={(e) =>
                                setQuantityChange(e.target.value)
                            }
                            required
                        />
                    </div>

                    <div className="stock-adjustment-field">
                        <label htmlFor="note">Ghi chú</label>

                        <textarea
                            id="note"
                            value={note}
                            onChange={(e) => setNote(e.target.value)}
                        />
                    </div>

                    <div className="stock-adjustment-actions">
                        <button
                            className="stock-adjustment-button"
                            type="submit"
                        >
                            Điều chỉnh tồn kho
                        </button>

                        <button
                            type="button"
                            className="stock-adjustment-close-button"
                            onClick={onClose}
                        >
                            Đóng
                        </button>
                    </div>

                </form>
            </div>
        </div>
    );
}

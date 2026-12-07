
"use client";

import { useState } from "react";
import type { OrderStatus } from "@/lib/types/models";
import {
    ORDER_STATUS_LABEL,
    ORDER_STATUS_TRANSITIONS
} from "@/lib/order";

interface OrderStatusSelectProps {
    currentStatus: OrderStatus;
    onChange: (status: OrderStatus) => void;
}

export default function OrderStatusSelect({
                                              currentStatus,
                                              onChange,
                                          }: OrderStatusSelectProps) {
    const [isOpen, setIsOpen] = useState(false);

    const allowedStatuses = ORDER_STATUS_TRANSITIONS[currentStatus];

    const handleSelect = (status: OrderStatus) => {
        onChange(status);
        setIsOpen(false);
    };

    return (
        <div className="order-update-dropdown">
            <button
                type="button"
                className={`order-status-react-button status-${currentStatus.toLowerCase()}`}
                onClick={() => setIsOpen(!isOpen)}
                aria-expanded={isOpen}
            >
                {ORDER_STATUS_LABEL[currentStatus]}
                <span className="order-status-react-arrow">
                    {isOpen ? "▲" : "▼"}
                </span>
            </button>

            {isOpen && allowedStatuses.length > 0 && (
                <div className="order-status-react-menu">
                    {allowedStatuses.map((status) => (
                        <button
                            key={status}
                            type="button"
                            className={`order-status-react-option status-${status.toLowerCase()}`}
                            onClick={() => handleSelect(status)}
                        >
                            {ORDER_STATUS_LABEL[status]}
                        </button>
                    ))}
                </div>
            )}
        </div>
    );
}

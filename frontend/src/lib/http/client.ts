
import type { ApiError } from "@/lib/types/api";

const DEFAULT_ERROR_CODE = "API_REQUEST_FAILED";

export interface ApiRequestOptions {
    headers?: HeadersInit;
    token?: boolean;
}

export class ApiRequestError extends Error {
    readonly status: number;
    readonly code: string;
    readonly fields?: Record<string, string> | null;

    constructor(status: number, code: string, message: string, fields?: Record<string, string> | null) {
        super(message);
        this.name = "ApiRequestError";
        this.status = status;
        this.code = code;
        this.fields = fields;
    }
}

function isApiError(data: unknown): data is ApiError {
    if (typeof data !== "object" || data === null) {
        return false;
    }

    if (
        !("timestamp" in data) ||
        typeof data.timestamp !== "string"
    ) {
        return false;
    }

    if (
        !("status" in data) ||
        typeof data.status !== "number"
    ) {
        return false;
    }

    if (
        !("code" in data) ||
        typeof data.code !== "string"
    ) {
        return false;
    }

    if (
        !("message" in data) ||
        typeof data.message !== "string"
    ) {
        return false;
    }

    if (
        !("path" in data) ||
        typeof data.path !== "string"
    ) {
        return false;
    }

    if ("fields" in data && data.fields != null) {
        if (
            typeof data.fields !== "object" ||
            Array.isArray(data.fields)
        ) {
            return false;
        }

        if (
            !Object.values(data.fields).every(
                value => typeof value === "string"
            )
        ) {
            return false;
        }
    }

    return true;
}

export function resolveClientApiBaseUrl(rawBaseUrl: string | undefined): string {
    return (rawBaseUrl ?? "").trim().replace(/\/+$/, "");
}

export class ApiClient {
    private readonly baseUrl = resolveClientApiBaseUrl(
        process.env.NEXT_PUBLIC_API_BASE_URL
    );

    getStoredToken(): string | null {
        if (typeof window === "undefined") {
            return null;
        }

        return localStorage.getItem("accessToken");
    }

    setStoredToken(token: string | null): void {
        if (typeof window === "undefined") {
            return;
        }

        if (token === null) {
            localStorage.removeItem("accessToken");
        } else {
            localStorage.setItem("accessToken", token);
        }
    }

    generateIdempotencyKey(): string {
        return crypto.randomUUID();
    }

    private createHeaders(options?: ApiRequestOptions): Headers {
        const headers = new Headers(options?.headers);
        const token = this.getStoredToken();

        if (
            options?.token !== false &&
            token !== null
        ) {
            const authorization = "Bearer " + token;
            headers.set(
                "Authorization",
                authorization,
            );
        }
        return headers;
    }

    private async handleError(response: Response): Promise<never> {
        const responseText = await response.text();

        let errorData: unknown = null;

        if (responseText) {
            try {
                errorData = JSON.parse(responseText);
            } catch {
                errorData = null;
            }
        }

        if (isApiError(errorData)) {
            throw new ApiRequestError(
                response.status,
                errorData.code,
                errorData.message,
                errorData.fields,
            );
        }

        if (
            typeof errorData === "object" &&
            errorData !== null &&
            "code" in errorData &&
            typeof (errorData as { code: unknown }).code === "string" &&
            "message" in errorData &&
            typeof (errorData as { message: unknown }).message === "string"
        ) {
            const partial = errorData as { code: string; message: string };
            throw new ApiRequestError(response.status, partial.code, partial.message);
        }

        throw new ApiRequestError(
            response.status,
            DEFAULT_ERROR_CODE,
            "Api request failed: " + response.status + " " + response.statusText,
        );
    }

    private async request<T>(
        method: string,
        url: string,
        data?: unknown,
        options?: ApiRequestOptions
    ): Promise<T> {
        const headers = this.createHeaders(options);

        const hasBody = data !== undefined && data !== null;

        if (hasBody) {
            headers.set("Content-Type", "application/json");
        }

        const response = await fetch(
            this.baseUrl+url,
            {
                method,
                headers,
                ...(hasBody && {
                    body: JSON.stringify(data)
                })
            }
        );

        if (!response.ok) {
            return this.handleError(response);
        }

        if (
            response.status === 204 ||
            response.status === 205
        ) {
            return undefined as T;
        }

        const responseText = await response.text();

        if (!responseText) {
            return undefined as T;
        }

        try {
            return JSON.parse(responseText) as T;
        } catch {
            throw new Error("Invalid JSON response from API");
        }
    }

    get<T>(url: string): Promise<T> {
        return this.request<T>("GET", url);
    }

    post<T>(
        url: string,
        data: unknown,
        options?: ApiRequestOptions
    ): Promise<T> {
        return this.request<T>("POST", url, data, options);
    }

    put<T>(url: string, data: unknown): Promise<T> {
        return this.request<T>("PUT", url, data);
    }

    patch<T>(url: string, data?: unknown): Promise<T> {
        return this.request<T>("PATCH", url, data);
    }

    delete(url: string): Promise<void> {
        return this.request<void>("DELETE", url);
    }
}

const http = new ApiClient();

export function setStoredToken(token: string | null): void {
    http.setStoredToken(token);
}

export function getStoredToken(): string | null {
    return http.getStoredToken();
}

export function generateIdempotencyKey(): string {
    return http.generateIdempotencyKey();
}

export default http;


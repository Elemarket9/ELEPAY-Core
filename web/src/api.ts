import { getToken } from "./auth";
import { config, resolveApiUrl } from "./config";

export class ApiError extends Error {
  /** Set when the payer must enter a code to finish a payment. */
  check?: { token: string; phone: string };

  constructor(public status: number, public code: string, message: string) {
    super(message);
  }
}

/** Shows the code prompt. Resolves to null when the payer cancels. */
export type CodePrompt = (request: { phone: string; error: string | null }) => Promise<string | null>;
let codePrompt: CodePrompt | null = null;
export function setCodePrompt(prompt: CodePrompt | null): void {
  codePrompt = prompt;
}

/**
 * Runs a payment. When the server wants the payer to confirm it, asks for the code and then repeats the same payment
 * with the same idempotency key, so it can only happen once.
 */
export async function withPaymentCheck<T>(
  pay: (check?: string) => Promise<T>,
  confirm: (check: string, code: string) => Promise<unknown>,
): Promise<T> {
  try {
    return await pay();
  } catch (e) {
    if (!(e instanceof ApiError) || e.code !== "verification_required" || !e.check || !codePrompt) throw e;
    let error: string | null = null;
    for (;;) {
      const code = await codePrompt({ phone: e.check.phone, error });
      if (!code) throw new ApiError(403, "verification_cancelled", "Payment not made: the code was not entered.");
      try {
        await confirm(e.check.token, code);
        break;
      } catch (wrong) {
        if (!(wrong instanceof ApiError) || wrong.code !== "wrong_code" || !wrong.message.includes("Tries left")) throw wrong;
        error = wrong.message;
      }
    }
    return pay(e.check.token);
  }
}

export function newKey(): string {
  return crypto.randomUUID();
}

export const DEFAULT_TIMEOUT_MS = config.apiTimeoutMs;

export interface CallOptions {
  method?: string;
  body?: unknown;
  idempotencyKey?: string;
  anonymous?: boolean;
  /** Keep the current user's session tokens on HTTP 401 (e.g. secondary PIN checks like cashier auth). */
  preserveAuthOn401?: boolean;
  timeoutMs?: number;
}

export function api<T>(path: string, options: CallOptions = {}): Promise<T> {
  return withPaymentCheck(
    (check) => request<T>(path, options, check),
    (check, code) => request(`/v1/payment-checks/${encodeURIComponent(check)}/confirm`, { body: { code } }),
  );
}

async function request<T>(path: string, options: CallOptions, check?: string): Promise<T> {
  const headers: Record<string, string> = { Accept: "application/json" };
  if (options.body !== undefined) headers["Content-Type"] = "application/json";
  if (options.idempotencyKey) headers["Idempotency-Key"] = options.idempotencyKey;
  if (check) headers["X-Elepay-Check"] = check;
  if (!options.anonymous) {
    const token = await getToken();
    if (token) headers.Authorization = `Bearer ${token}`;
  }
  const timeoutMs = options.timeoutMs ?? DEFAULT_TIMEOUT_MS;
  const controller = typeof AbortController !== "undefined" && timeoutMs > 0 ? new AbortController() : null;
  const timer = controller ? setTimeout(() => controller.abort(), timeoutMs) : null;
  let response: Response;
  try {
    response = await fetch(resolveApiUrl(path), {
      method: options.method ?? (options.body === undefined ? "GET" : "POST"),
      headers,
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
      ...(controller ? { signal: controller.signal } : {}),
    });
  } catch (e) {
    if (controller?.signal.aborted) {
      throw new ApiError(408, "request_timeout", "Request timed out. Please check status before retrying.");
    }
    throw e;
  } finally {
    if (timer) clearTimeout(timer);
  }
  const text = await response.text();
  let data: { code?: string; detail?: string; message?: string; check?: string; phone?: string } | null = null;
  if (text) {
    try {
      data = JSON.parse(text) as { code?: string; detail?: string; message?: string; check?: string; phone?: string };
    } catch {
      throw new ApiError(response.status, "invalid_response", response.statusText || `HTTP ${response.status}`);
    }
  }
  if (!response.ok) {
    if (response.status === 401 && !options.anonymous && !options.preserveAuthOn401) {
      try {
        sessionStorage.removeItem("elepay.nativeToken");
        sessionStorage.removeItem("elepay.authUser");
        sessionStorage.removeItem("elepay.devToken");
      } catch {
        // ignore storage errors
      }
    }
    const error = new ApiError(
      response.status,
      data?.code ?? "error",
      data?.detail ?? data?.message ?? (response.statusText || `HTTP ${response.status}`),
    );
    if (data?.check) error.check = { token: data.check, phone: data.phone ?? "your phone" };
    throw error;
  }
  return data as T;
}

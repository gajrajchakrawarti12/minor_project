import axios, { AxiosError } from "axios";
import client from "@/shared/api/client";

export type ApiError = {
  message: string;
  status?: number;
  data?: unknown;
  code?: string;
};

type ApiErrorPayload = {
  message?: string;
  error?: string;
  status?: number;
  code?: string;
  errors?: Array<{ field?: string; defaultMessage?: string; message?: string }>;
};

const statusMessages: Record<number, string> = {
  400: "The request contains invalid information. Check the fields and try again.",
  401: "Your session is not valid. Please sign in again.",
  403: "You do not have permission to perform this action. If this happened during signup or login, refresh the page and try again.",
  404: "The requested resource was not found.",
  409: "This request conflicts with existing data. Check for duplicates and try again.",
  422: "The submitted information could not be processed.",
  429: "Too many requests. Please wait a moment and try again.",
  500: "A server error occurred. Please try again later.",
  502: "The server is temporarily unavailable. Please try again later.",
  503: "The service is temporarily unavailable. Please try again later.",
  504: "The server took too long to respond. Please try again.",
};

function getPayloadMessage(payload: unknown): string | undefined {
  if (!payload || typeof payload !== "object") return undefined;
  const body = payload as ApiErrorPayload;

  if (Array.isArray(body.errors) && body.errors.length > 0) {
    const validationMessages = body.errors
      .map((item) => item.defaultMessage ?? item.message)
      .filter((item): item is string => Boolean(item));
    if (validationMessages.length > 0) return validationMessages.join("; ");
  }

  return typeof body.message === "string" && body.message.trim()
    ? body.message
    : undefined;
}

export function getApiErrorMessage(error: unknown, fallback = "Something went wrong. Please try again."): string {
  if (error && typeof error === "object" && "message" in error) {
    const candidate = error as Partial<ApiError>;
    if (typeof candidate.message === "string" && candidate.message.trim()) {
      return candidate.message;
    }
  }
  return fallback;
}

const handleError = (error: unknown): never => {
  if (axios.isAxiosError(error)) {
    const axiosError = error as AxiosError<ApiErrorPayload>;
    const status = axiosError.response?.status;
    const serverMessage = getPayloadMessage(axiosError.response?.data);
    const message = serverMessage ?? (status ? statusMessages[status] : undefined) ??
      (axiosError.code === "ECONNABORTED"
        ? "The request timed out. Please try again."
        : axiosError.code === "ERR_NETWORK"
          ? "Cannot connect to the server. Check that the backend is running and try again."
          : axiosError.message || fallbackMessage());

    const apiError: ApiError = {
      message,
      status,
      data: axiosError.response?.data,
      code: axiosError.code,
    };
    throw apiError;
  }

  if (error && typeof error === "object" && "message" in error) {
    throw { message: String((error as { message: unknown }).message) } satisfies ApiError;
  }

  throw { message: fallbackMessage() } satisfies ApiError;
};

function fallbackMessage(): string {
  return "An unexpected error occurred. Please try again.";
}

export const get = async <T>(url: string): Promise<T> => {
  try {
    const res = await client.get<T>(url);
    return res.data;
  } catch (error) {
    return handleError(error);
  }
};

export const post = async <T, D>(url: string, data: D): Promise<T> => {
  try {
    const res = await client.post<T>(url, data);
    return res.data;
  } catch (error) {
    return handleError(error);
  }
};

export const put = async <T, D>(url: string, data: D): Promise<T> => {
  try {
    const res = await client.put<T>(url, data);
    return res.data;
  } catch (error) {
    return handleError(error);
  }
};

export const del = async <T>(url: string): Promise<T> => {
  try {
    const res = await client.delete<T>(url);
    return res.data;
  } catch (error) {
    return handleError(error);
  }
};

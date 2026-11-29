import axios from "axios";

const apiClient = axios.create({
  baseURL: import.meta.env.VITE_API_URL ?? "http://localhost:8081/api",
  withCredentials: true,
  headers: {
    "Content-Type": "application/json",
  },
});

let csrfToken: string | null = null;
let csrfTokenRequest: Promise<string> | null = null;

function getCsrfToken(): Promise<string> {
  if (csrfToken) {
    return Promise.resolve(csrfToken);
  }

  if (!csrfTokenRequest) {
    csrfTokenRequest = apiClient
      .get<{ token: string }>("/auth/csrf")
      .then(({ data }) => {
        csrfToken = data.token;
        return data.token;
      })
      .finally(() => {
        csrfTokenRequest = null;
      });
  }

  return csrfTokenRequest;
}

apiClient.interceptors.request.use(async (config) => {
  const method = (config.method ?? "get").toUpperCase();
  const safeMethods = ["GET", "HEAD", "OPTIONS", "TRACE"];

  if (!safeMethods.includes(method)) {
    const token = await getCsrfToken();
    config.headers["X-XSRF-TOKEN"] = token;
  }

  // Authentication is carried only by the HttpOnly cookie. Do not copy
  // bearer tokens from localStorage into JavaScript-readable request headers.
  return config;
});

apiClient.interceptors.response.use(
  (response) => response,
  (error) => {
    if (error.response?.status === 403) {
      csrfToken = null;
    }
    return Promise.reject(error);
  },
);

export default apiClient;

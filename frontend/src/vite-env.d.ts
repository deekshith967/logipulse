/// <reference types="vite/client" />

/**
 * Build-time configuration. These values are public (they end up in the JavaScript bundle): never put an API
 * key or any other secret in a VITE_ variable. The API key is entered at runtime in the dashboard.
 */
interface ImportMetaEnv {
  /** Base URL of the LogiPulse API. Empty (the default) means the same origin as the page, through a proxy. */
  readonly VITE_API_BASE_URL?: string;
  /** Development/preview proxy target for the Spring Boot backend. Defaults to http://localhost:8080. */
  readonly VITE_DEV_PROXY_TARGET?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}

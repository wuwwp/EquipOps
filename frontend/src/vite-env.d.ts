/// <reference types="vite/client" />

declare module '*.vue' {
  import type { DefineComponent } from 'vue'
  const component: DefineComponent<Record<string, unknown>, Record<string, unknown>, unknown>
  export default component
}

interface ImportMetaEnv {
  readonly VITE_API_BASE_URL?: string
  readonly VITE_DEV_PROXY_TARGET?: string
  readonly VITE_XSRF_COOKIE_NAME?: string
  readonly VITE_XSRF_HEADER_NAME?: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
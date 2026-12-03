/// <reference types="vite/client" />

interface ImportMetaEnv {
  /** Build-time flag: 'true' shows the one-click demo logins on the login page. */
  readonly VITE_DEMO_MODE?: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}

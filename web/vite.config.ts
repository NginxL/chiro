import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// The Ktor server runs on :8080 during development (`./gradlew :server:run`); CHIRO_SERVER points elsewhere.
const server = process.env.CHIRO_SERVER ?? 'http://localhost:8080'
// The Host header stays the dev server's: chiro refuses a change whose Origin is not the host it reached.
const proxy = { target: server, changeOrigin: false }

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/health': proxy,
      '/version': proxy,
      '/api': proxy,
      '/approvals': proxy,
    },
  },
})

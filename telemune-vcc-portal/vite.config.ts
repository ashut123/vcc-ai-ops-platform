// @lovable.dev/vite-tanstack-config already includes the following — do NOT add them manually
// or the app will break with duplicate plugins:
//   - TanStack devtools (dev-only, first), tanstackStart, viteReact, tailwindcss, tsConfigPaths,
//     nitro (build-only using cloudflare as a default target), VITE_* env injection, @ path alias,
//     React/TanStack dedupe, error logger plugins, and sandbox detection (port/host/strictPort).
// You can pass additional config via defineConfig({ vite: { ... }, etc... }) if needed.
import { defineConfig } from "@lovable.dev/vite-tanstack-config";

// VCC backend (vcc-mcp-client) runs on port 8083. We proxy /api and /agent to it
// during dev so the browser makes same-origin requests (no CORS needed). When you
// deploy to the live Expresso server, set VCC_BACKEND to that server's address.
const VCC_BACKEND = process.env.VCC_BACKEND || "http://localhost:8083";
// AI-DBA read-only state is relayed by vcc-database-tool (port 8091), not by vcc-mcp-client.
const VCC_DBA_TOOL = process.env.VCC_DBA_TOOL || "http://localhost:8091";

export default defineConfig({
  tanstackStart: {
    // Redirect TanStack Start's bundled server entry to src/server.ts (our SSR error wrapper).
    // nitro/vite builds from this
    server: { entry: "server" },
  },
  vite: {
    server: {
      proxy: {
        // Must stay ABOVE "/api": the first matching prefix wins.
        "/api/dba": { target: VCC_DBA_TOOL, changeOrigin: true },
        "/api": { target: VCC_BACKEND, changeOrigin: true },
        "/agent": { target: VCC_BACKEND, changeOrigin: true },
      },
    },
  },
});

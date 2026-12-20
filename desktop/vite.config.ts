// SPDX-License-Identifier: AGPL-3.0-or-later
import { defineConfig } from "vitest/config";

// In the app, Tauri serves the built pages. For working on the screens in an
// ordinary browser, `SIMPLEAPB_DEV_SERVER=http://localhost:8080 npm run dev`
// passes /api through to a server, adding the token the page keeps in a
// cookie (a browser can't add a header to an <audio> request itself).
const devServer = process.env.SIMPLEAPB_DEV_SERVER;

export default defineConfig({
  clearScreen: false,
  build: { target: "es2022", outDir: "dist", emptyOutDir: true },
  server: {
    port: 5173,
    strictPort: true,
    proxy: devServer
      ? {
          "/api": {
            target: devServer,
            changeOrigin: true,
            configure: (proxy) => {
              proxy.on("proxyReq", (req, incoming) => {
                const m = /(?:^|;\s*)apb_token=([^;]+)/.exec(incoming.headers.cookie ?? "");
                if (m && !req.getHeader("authorization")) req.setHeader("authorization", `Bearer ${decodeURIComponent(m[1])}`);
              });
            },
          },
        }
      : undefined,
  },
  test: { include: ["src/**/*.test.ts"] },
});

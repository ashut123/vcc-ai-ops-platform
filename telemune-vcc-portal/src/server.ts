import "./lib/error-capture";

import { consumeLastCapturedError } from "./lib/error-capture";
import { renderErrorPage } from "./lib/error-page";

type ServerEntry = {
  fetch: (request: Request, env: unknown, ctx: unknown) => Promise<Response> | Response;
};

// 2026-09-17: vite.config.ts's server.proxy for /api and /agent is a Vite DEV-SERVER-ONLY
// feature — confirmed live that a production build (NITRO_PRESET=node-server) drops it
// entirely, so every dashboard tile and chatbot call 404s once deployed, unless something
// else routes those two paths to vcc-mcp-client. Rather than requiring a separate reverse
// proxy (nginx, which typically needs root to install/configure), the built Node server
// proxies them itself, right here, before falling through to the SSR/static handler.
// VCC_BACKEND mirrors the dev-time env var name from vite.config.ts for consistency, even
// though this is a completely separate code path (dev proxy vs. this runtime one).
const BACKEND_URL = process.env.VCC_BACKEND || "http://localhost:8083";

async function proxyToBackend(request: Request): Promise<Response> {
  const url = new URL(request.url);
  const target = new URL(url.pathname + url.search, BACKEND_URL);
  const hasBody = request.method !== "GET" && request.method !== "HEAD";
  const init: RequestInit & { duplex?: "half" } = {
    method: request.method,
    headers: request.headers,
    body: hasBody ? request.body : undefined,
  };
  if (hasBody) init.duplex = "half"; // required by undici when streaming a request body
  try {
    return await fetch(target, init);
  } catch (error) {
    console.error(`[proxy] ${request.method} ${url.pathname} -> ${target} failed:`, error);
    return new Response(JSON.stringify({ error: "backend unreachable" }), {
      status: 502,
      headers: { "content-type": "application/json" },
    });
  }
}

let serverEntryPromise: Promise<ServerEntry> | undefined;

async function getServerEntry(): Promise<ServerEntry> {
  if (!serverEntryPromise) {
    serverEntryPromise = import("@tanstack/react-start/server-entry").then(
      (m) => (m.default ?? m) as ServerEntry,
    );
  }
  return serverEntryPromise;
}

// h3 swallows in-handler throws into a normal 500 Response with body
// {"unhandled":true,"message":"HTTPError"} — try/catch alone never fires for those.
async function normalizeCatastrophicSsrResponse(response: Response): Promise<Response> {
  if (response.status < 500) return response;
  const contentType = response.headers.get("content-type") ?? "";
  if (!contentType.includes("application/json")) return response;

  const body = await response.clone().text();
  if (!isH3SwallowedErrorBody(body)) return response;

  console.error(consumeLastCapturedError() ?? new Error(`h3 swallowed SSR error: ${body}`));
  return new Response(renderErrorPage(), {
    status: 500,
    headers: { "content-type": "text/html; charset=utf-8" },
  });
}

function isH3SwallowedErrorBody(body: string): boolean {
  try {
    const payload = JSON.parse(body) as { unhandled?: unknown; message?: unknown };
    return payload.unhandled === true && payload.message === "HTTPError";
  } catch {
    return false;
  }
}

export default {
  async fetch(request: Request, env: unknown, ctx: unknown) {
    const pathname = new URL(request.url).pathname;
    if (pathname.startsWith("/api/") || pathname.startsWith("/agent/")) {
      return proxyToBackend(request);
    }
    try {
      const handler = await getServerEntry();
      const response = await handler.fetch(request, env, ctx);
      return await normalizeCatastrophicSsrResponse(response);
    } catch (error) {
      console.error(error);
      return new Response(renderErrorPage(), {
        status: 500,
        headers: { "content-type": "text/html; charset=utf-8" },
      });
    }
  },
};

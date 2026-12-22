import assert from "node:assert/strict";
import test from "node:test";
import React, { act } from "react";
import { JSDOM } from "jsdom";
import { createServer } from "vite";

test("Foreman shows saved memory and requires approval for an update", { timeout: 30000 }, async context => {
  const dom = new JSDOM('<div id="root"></div>', { url: "http://localhost/#/" });
  const previous = new Map();
  for (const name of ["window", "document", "navigator", "localStorage", "Event", "MouseEvent", "HTMLElement", "fetch", "IS_REACT_ACT_ENVIRONMENT"]) {
    previous.set(name, Object.getOwnPropertyDescriptor(globalThis, name));
    if (name in dom.window) Object.defineProperty(globalThis, name, { configurable: true, writable: true, value: dom.window[name] });
  }
  dom.window.HTMLElement.prototype.scrollIntoView = () => {};
  let chat = {
    messages: [],
    proposals: { memory1: { type: "memory", text: "Use short plans." } },
    memory: "Keep plans concise.",
  };
  let decision;
  globalThis.fetch = async (url, options = {}) => {
    if (url === "/api/foreman") return { ok: true, status: 200, json: async () => chat };
    if (url === "/api/v1/tickets?limit=50") return { ok: true, status: 200, json: async () => ({ tickets: [] }) };
    if (url === "/api/foreman/decision" && options.method === "POST") {
      decision = JSON.parse(options.body);
      chat = { messages: [{ role: "assistant", text: "Foreman memory updated." }], proposals: {}, memory: "Use short plans." };
      return { ok: true, status: 200, json: async () => chat };
    }
    throw new Error(`unexpected ${url}`);
  };

  const server = await createServer({ server: { middlewareMode: true, hmr: false }, appType: "custom", logLevel: "silent" });
  const { createRoot } = await import("react-dom/client");
  const root = createRoot(document.getElementById("root"));
  context.after(async () => {
    await act(async () => root.unmount());
    await server.close();
    dom.window.close();
    for (const [name, descriptor] of previous) {
      if (descriptor) Object.defineProperty(globalThis, name, descriptor);
      else delete globalThis[name];
    }
  });

  const { ForemanPage } = await server.ssrLoadModule("/src/foreman-page.jsx");
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;
  await act(async () => root.render(React.createElement(ForemanPage)));
  for (let i = 0; i < 60 && !document.querySelector(".foreman-memory"); i++) await act(() => new Promise(resolve => setTimeout(resolve, 20)));

  assert.match(document.querySelector(".foreman-memory").textContent, /Keep plans concise/);
  assert.match(document.body.textContent, /Proposed memory update/);
  await act(async () => document.querySelector('button').click());
  assert.deepEqual(decision, { id: "memory1", approve: true });
  assert.match(document.querySelector(".foreman-memory").textContent, /Use short plans/);
});

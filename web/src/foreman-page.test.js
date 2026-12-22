import assert from "node:assert/strict";
import test from "node:test";
import React, { act } from "react";
import { JSDOM } from "jsdom";
import { createServer } from "vite";

test("Foreman uses Codex memory and keeps job approval", { timeout: 30000 }, async context => {
  const dom = new JSDOM('<div id="root"></div>', { url: "http://localhost/#/" });
  const previous = new Map();
  for (const name of ["window", "document", "navigator", "localStorage", "Event", "MouseEvent", "HTMLElement", "fetch", "IS_REACT_ACT_ENVIRONMENT"]) {
    previous.set(name, Object.getOwnPropertyDescriptor(globalThis, name));
    if (name in dom.window) Object.defineProperty(globalThis, name, { configurable: true, writable: true, value: dom.window[name] });
  }
  dom.window.HTMLElement.prototype.scrollIntoView = () => {};
  let chat = {
    messages: [],
    contextUsage: { usedTokens: 48000, windowTokens: 128000, percent: 38 },
    proposals: { job1: { type: "start", repo: "owner/repo", pipeline: "default", task: "Build the requested change" } },
  };
  let decision;
  let shifted = false;
  globalThis.fetch = async (url, options = {}) => {
    if (url === "/api/foreman") return { ok: true, status: 200, json: async () => chat };
    if (url === "/api/v1/tickets?limit=50") return { ok: true, status: 200, json: async () => ({ tickets: [] }) };
    if (url === "/api/foreman/decision" && options.method === "POST") {
      decision = JSON.parse(options.body);
      chat = { messages: [{ role: "assistant", text: "Job submitted." }], proposals: {} };
      return { ok: true, status: 200, json: async () => chat };
    }
    if (url === "/api/foreman/shift-change" && options.method === "POST") {
      shifted = true;
      chat = { messages: [], proposals: {}, contextUsage: null };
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
  for (let i = 0; i < 60 && !document.querySelector(".foreman-message button"); i++) await act(() => new Promise(resolve => setTimeout(resolve, 20)));

  assert.match(document.body.textContent, /Codex saves stable preferences in its local memory/);
  assert.match(document.body.textContent, /Build the requested change/);
  assert.match(document.body.textContent, /38%/);
  assert.doesNotMatch(document.body.textContent, /Proposed memory update/);
  await act(async () => document.querySelector(".foreman-approve").click());
  assert.deepEqual(decision, { id: "job1", approve: true });
  assert.match(document.body.textContent, /Job submitted/);
  await act(async () => document.querySelector(".foreman-shift-change").click());
  assert.equal(shifted, true);
  assert.doesNotMatch(document.body.textContent, /Job submitted/);
});

import assert from "node:assert/strict";
import test from "node:test";
import React, { act } from "react";
import { JSDOM } from "jsdom";
import { createServer } from "vite";

test("pipeline editor saves a draft before publishing and copies reusable steps", { timeout: 30000 }, async context => {
  const dom = new JSDOM('<div id="root"></div>', { url: "http://localhost/#/pipelines/p1" });
  const previous = new Map();
  for (const name of ["window", "document", "navigator", "Event", "MouseEvent", "HTMLElement", "fetch", "IS_REACT_ACT_ENVIRONMENT"]) {
    previous.set(name, Object.getOwnPropertyDescriptor(globalThis, name));
    if (name in dom.window) Object.defineProperty(globalThis, name, { configurable: true, writable: true, value: dom.window[name] });
  }
  let saved;
  let published = false;
  const current = { id: "p1", publishedVersion: 1, draft: { name: "Development", inputs: {}, start: "one", steps: [{ id: "one", name: "Review", type: "agent", agent: "reviewer" }] } };
  globalThis.fetch = async (url, options = {}) => {
    let response;
    if (url === "/api/pipelines") response = { pipelines: [current] };
    else if (url === "/api/pipeline-steps") response = { steps: [{ id: "t1", name: "Review", step: { ...current.draft.steps[0], next: "old", outcomes: { passed: "old" } } }] };
    else if (url === "/api/pipelines/p1" && options.method === "PUT") { saved = JSON.parse(options.body); response = { ...current, draft: saved }; }
    else if (url === "/api/pipelines/p1/publish") { published = true; response = { ...current, draft: saved, publishedVersion: 2 }; }
    else if (url === "/api/pipelines/p1") response = current;
    else throw new Error(`Unexpected ${url}`);
    return { ok: true, status: 200, json: async () => response };
  };
  const server = await createServer({ server: { middlewareMode: true, hmr: false }, appType: "custom", logLevel: "silent" });
  const { createRoot } = await import("react-dom/client");
  const root = createRoot(document.getElementById("root"));
  context.after(async () => {
    await act(async () => root.unmount()); await server.close(); dom.window.close();
    for (const [name, descriptor] of previous) {
      if (descriptor) Object.defineProperty(globalThis, name, descriptor); else delete globalThis[name];
    }
  });
  const { PipelineEditor } = await server.ssrLoadModule("/src/pipeline-editor.jsx");
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;
  await act(async () => root.render(React.createElement(PipelineEditor, { pipelineID: "p1" })));
  for (let i = 0; i < 50 && !document.body.textContent.includes("Review"); i++) await act(() => new Promise(resolve => setTimeout(resolve, 20)));
  const button = name => [...document.querySelectorAll("button")].find(item => item.textContent === name);
  const select = [...document.querySelectorAll("label")].find(item => item.textContent.startsWith("Reusable step")).querySelector("select");
  await act(async () => { select.value = "t1"; select.dispatchEvent(new Event("change", { bubbles: true })); });
  await act(async () => button("Add copy").click());
  const requireWorkItem = [...document.querySelectorAll("label")].find(item => item.textContent.includes("Require a work item number")).querySelector("input");
  await act(async () => requireWorkItem.click());
  assert.equal(button("Publish").disabled, true);
  await act(async () => button("Save draft").click());
  assert.equal(saved.steps.length, 2);
  assert.equal(saved.require_work_item, true);
  assert.equal(saved.steps[1].next, undefined);
  assert.deepEqual(saved.steps[1].outcomes, { passed: null });
  assert.equal(button("Publish").disabled, false);
  await act(async () => button("Publish").click());
  assert.equal(published, true);
});

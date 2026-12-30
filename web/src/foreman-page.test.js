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
    model: "gpt-6.1-terra", effort: "medium",
    messages: [],
    contextUsage: { usedTokens: 48000, windowTokens: 128000, percent: 38 },
    proposals: { job1: { type: "start", repo: "owner/repo", pipeline: "default", task: "Build the requested change", model: "test-model", effort: "high" } },
    questions: [{ id: "q1", text: "Which acceptance criteria?", job_id: "job3" }],
    gates: [{ id: "g1", job_id: "job4", run_id: "run4", gate: { index: 2, waiting_since: "2026-12-28T00:00:00Z", message: "Review changes" } }],
    recoveries: [
      { run_id: "run1", job_id: "job2", status: "needs_decision", failed_step: "prepare-diff", diagnosis: "No commit was found.", evidence: ["Working tree has changes."], recommendation: "Review the changes." },
      { run_id: "old-run", job_id: "job3", status: "needs_decision" },
    ],
  };
  let decision;
  let recoveryDecision;
  let investigated;
  let shifted = false;
  let gateDecision;
  let questionAnswer;
  globalThis.fetch = async (url, options = {}) => {
    if (url === "/api/foreman/settings" && options.method === "POST") {
      chat = { ...chat, ...JSON.parse(options.body) };
      return { ok: true, status: 200, json: async () => chat };
    }
    if (url === "/api/foreman/settings") return { ok: true, status: 200, json: async () => ({
      models: [{ id: "gpt-6.1-terra", efforts: ["medium", "high"] }, { id: "gpt-6-luna", efforts: ["high", "xhigh"] }],
    }) };
    if (url === "/api/foreman/briefing/visit") return { ok: true, status: 200, json: async () => ({ since: "2026-12-28T00:00:00Z" }) };
    if (url.startsWith("/api/foreman/briefing?")) return { ok: true, status: 200, json: async () => ({ since: "2026-12-28T00:00:00Z", generated_at: "2026-12-29T00:00:00Z", runs: [] }) };
    if (url === "/api/v1/tickets/job4/approve") {
      gateDecision = JSON.parse(options.body);
      chat = { ...chat, gates: [] };
      return { ok: true, status: 200, json: async () => ({}) };
    }
    if (url === "/api/foreman/questions/answer") {
      questionAnswer = JSON.parse(options.body);
      chat = { ...chat, questions: [] };
      return { ok: true, status: 200, json: async () => chat };
    }
    if (url === "/api/foreman") return { ok: true, status: 200, json: async () => chat };
    if (url === "/api/v1/tickets?limit=50") return { ok: true, status: 200, json: async () => ({ tickets: [{ id: "job3", title: "Older failure", state: "failed", current_run: "run3" }] }) };
    if (url === "/api/foreman/recoveries/decision" && options.method === "POST") {
      recoveryDecision = JSON.parse(options.body);
      chat = { ...chat, recoveries: [] };
      return { ok: true, status: 200, json: async () => chat };
    }
    if (url === "/api/foreman/recoveries" && options.method === "POST") {
      investigated = JSON.parse(options.body);
      chat = { ...chat, recoveries: [{ run_id: "run3", job_id: "job3", status: "investigating" }] };
      return { ok: true, status: 200, json: async () => chat };
    }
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
  await act(async () => root.render(React.createElement(ForemanPage, { role: "admin" })));
  for (let i = 0; i < 60 && !document.querySelector(".foreman-message button"); i++) await act(() => new Promise(resolve => setTimeout(resolve, 20)));
  assert.match(document.querySelector(".foreman-inbox").textContent, /Model: test-model/);
  assert.match(document.querySelector(".foreman-inbox").textContent, /Reasoning effort: high/);

  assert.match(document.body.textContent, /Codex saves stable preferences in its local memory/);
  assert.match(document.body.textContent, /Build the requested change/);
  assert.match(document.body.textContent, /38%/);
  const [model, effort] = document.querySelectorAll(".foreman-chat-controls select");
  assert.equal(model.value, "gpt-6.1-terra");
  assert.equal(effort.value, "medium");
  await act(async () => { model.value = "gpt-6-luna"; model.dispatchEvent(new Event("change", { bubbles: true })); });
  assert.equal(chat.model, "gpt-6-luna");
  assert.equal(chat.effort, "high");
  await act(async () => { effort.value = "xhigh"; effort.dispatchEvent(new Event("change", { bubbles: true })); });
  assert.equal(chat.effort, "xhigh");
  assert.match(document.body.textContent, /No commit was found/);
  assert.match(document.body.textContent, /Working tree has changes/);
  assert.match(document.body.textContent, /Decision inbox/);
  assert.match(document.body.textContent, /Which acceptance criteria/);
  await act(async () => document.querySelector(".foreman-inbox .foreman-approve").click());
  assert.deepEqual(gateDecision, { expected_run: "run4", expected_gate_waiting_since: "2026-12-28T00:00:00Z", expected_gate_index: 2 });
  const answer = document.querySelector("#answer-q1");
  await act(async () => {
    Object.getOwnPropertyDescriptor(dom.window.HTMLTextAreaElement.prototype, "value").set.call(answer, "The output must include the total.");
    answer.dispatchEvent(new dom.window.Event("input", { bubbles: true }));
  });
  await act(async () => answer.form.requestSubmit());
  assert.deepEqual(questionAnswer, { id: "q1", answer: "The output must include the total." });
  assert.ok(document.querySelector(".foreman-investigate"), "an older investigation does not hide a new failure");
  assert.equal(document.querySelector('.foreman-proposal a[href="#/jobs/job2"]').textContent.includes("Open job"), true);
  await act(async () => document.querySelector(".foreman-proposal .foreman-dismiss").click());
  assert.deepEqual(recoveryDecision, { run_id: "run1", action: "dismiss" });
  await act(async () => document.querySelector(".foreman-investigate").click());
  assert.deepEqual(investigated, { job_id: "job3" });
  assert.match(document.body.textContent, /Investigating job job3/);
  assert.equal(document.querySelector(".foreman-investigate"), null, "the current investigation hides the button");
  assert.doesNotMatch(document.body.textContent, /Proposed memory update/);
  await act(async () => document.querySelector(".foreman-approve").click());
  assert.deepEqual(decision, { id: "job1", approve: true });
  assert.match(document.body.textContent, /Job submitted/);
  await act(async () => document.querySelector(".foreman-shift-change").click());
  assert.equal(shifted, true);
  assert.doesNotMatch(document.body.textContent, /Job submitted/);
});

import assert from "node:assert/strict";
import test from "node:test";
import { jobHref, redirectFor, routeFromHash, settingsHref } from "./routes.js";

test("the dashboard, jobs, automations and runners are addressable", () => {
  for (const view of ["dashboard", "jobs", "automations", "runners"]) assert.deepEqual(routeFromHash(`#/${view}`), { view, jobID: "" });
});

test("legacy new job links open creation inside Jobs, including retry prefill", () => {
  assert.deepEqual(routeFromHash("#/new"), { view: "jobs", jobID: "", create: true, retryID: "" });
  assert.deepEqual(routeFromHash("#/new?retry=t_123"), { view: "jobs", jobID: "", create: true, retryID: "t_123" });
});

test("each Settings page has its own route", () => {
  for (const page of ["overview", "projects", "github", "tokens", "factory", "account"]) {
    assert.deepEqual(routeFromHash(settingsHref(page)), { view: "settings", jobID: "", page });
    assert.equal(redirectFor(settingsHref(page)), "");
  }
});

test("unsupported team and Linear settings routes return to the overview", () => {
  for (const page of ["team", "linear"]) {
    assert.deepEqual(routeFromHash(settingsHref(page)), { view: "settings", jobID: "", page: "overview" });
    assert.equal(redirectFor(settingsHref(page)), "#/settings/overview");
  }
});

test("#/settings/presets and #/settings/pipelines redirect cleanly to #/settings/factory", () => {
  for (const role of ["admin", "member", "viewer"]) {
    for (const legacy of ["#/settings/presets", "#/settings/pipelines"]) {
      assert.deepEqual(routeFromHash(legacy, role), { view: "settings", jobID: "", page: "factory" });
      assert.equal(redirectFor(legacy, role), "#/settings/factory");
    }
    assert.deepEqual(routeFromHash("#/settings/factory", role), { view: "settings", jobID: "", page: "factory" });
    assert.equal(redirectFor("#/settings/factory", role), "");
  }
});

test("Settings with no page, or one it does not have, opens the overview", () => {
  for (const hash of ["#/settings", "#/settings/", "#/settings/nope"]) {
    assert.deepEqual(routeFromHash(hash), { view: "settings", jobID: "", page: "overview" });
    assert.equal(redirectFor(hash), "#/settings/overview");
  }
});

test("the old setup page redirects to the Settings overview", () => {
  assert.equal(redirectFor("#/setup"), "#/settings/overview");
  assert.equal(redirectFor("#setup"), "#/settings/overview");
  for (const hash of ["", "#/", "#/jobs", "#/jobs/t_1", "#/dashboard"]) assert.equal(redirectFor(hash), "", hash);
});

test("the app opens on Foreman, and Dashboard remains reachable", () => {
  for (const hash of ["", "#/", "#/unknown", "#/home", "#/work"]) assert.deepEqual(routeFromHash(hash), { view: "foreman", jobID: "" });
  assert.deepEqual(routeFromHash("#/dashboard"), { view: "dashboard", jobID: "" });
  assert.deepEqual(routeFromHash("#/jobs/"), { view: "jobs", jobID: "" });
});

test("a job has its own route", () => {
  assert.deepEqual(routeFromHash("#/jobs/t_123"), { view: "job", jobID: "t_123" });
  assert.deepEqual(routeFromHash(jobHref("t/1")), { view: "job", jobID: "t/1" });
});

test("a malformed job route opens the list", () => {
  assert.deepEqual(routeFromHash("#/jobs/%E0%A4%A"), { view: "jobs", jobID: "" });
});

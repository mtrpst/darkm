import React, { useEffect, useRef, useState } from "react";
import { Activity, ArrowUp, CircleDot, Factory, LoaderCircle, MessageSquare, ShieldCheck, TriangleAlert } from "lucide-react";
import { api } from "./api.js";
import { jobHref } from "./routes.js";
import { jobState, stateLabels } from "./jobs.js";

export function ForemanPage({ role }) {
  const [messages, setMessages] = useState([]);
  const [proposals, setProposals] = useState({});
  const [recoveries, setRecoveries] = useState([]);
  const [questions, setQuestions] = useState([]);
  const [gates, setGates] = useState([]);
  const [inboxReady, setInboxReady] = useState(false);
  const [inboxError, setInboxError] = useState("");
  const [answers, setAnswers] = useState({});
  const [briefing, setBriefing] = useState(null);
  const [briefingSince, setBriefingSince] = useState("");
  const [briefingError, setBriefingError] = useState("");
  const [recoveryBusy, setRecoveryBusy] = useState("");
  const [busy, setBusy] = useState(false);
  const [models, setModels] = useState([]);
  const [settings, setSettings] = useState(null);
  const [saving, setSaving] = useState(false);
  const [contextUsage, setContextUsage] = useState(null);
  const [text, setText] = useState("");
  const [jobs, setJobs] = useState([]);
  const [error, setError] = useState("");
  const tail = useRef(null);
  const composer = useRef(null);
  function showChat(chat) {
    setInboxReady(true);
    setInboxError("");
    setMessages(chat.messages || []);
    setProposals(chat.proposals || {});
    setRecoveries(chat.recoveries || []);
    setQuestions(chat.questions || []);
    setGates(chat.gates || []);
    setBusy(Boolean(chat.busy));
    setSettings(chat);
    setContextUsage(chat.contextUsage || null);
  }
  async function saveSettings(model, effort) {
    setError(""); setSaving(true);
    try { setSettings(await api("/api/foreman/settings", { method: "POST", body: { model, effort } })); }
    catch (e) { setError(e.message); }
    finally { setSaving(false); }
  }
  function changeModel(id) {
    const { efforts } = models.find(model => model.id === id);
    saveSettings(id, efforts.includes(settings.effort) ? settings.effort : efforts[0]);
  }
  useEffect(() => {
    let stopped = false;
    if (role === "admin") {
      api("/api/foreman/settings").then(result => { if (!stopped) setModels(result.models); })
        .catch(e => { if (!stopped) setError(e.message); });
    }
    async function refresh() {
      try {
        const [chat, tickets] = await Promise.all([api("/api/foreman"), api("/api/v1/tickets?limit=50")]);
        if (!stopped) { showChat(chat); setJobs(tickets.tickets || []); }
      } catch (e) { if (!stopped) { setError(e.message); setInboxReady(false); setInboxError(e.message); } }
      if (!stopped) window.setTimeout(refresh, 2000);
    }
    refresh(); return () => { stopped = true; };
  }, [role]);
  useEffect(() => {
    let stopped = false;
    async function openBriefing() {
      try {
        const visit = await api("/api/foreman/briefing/visit", { method: "POST", body: {} });
        if (!stopped) setBriefingSince(visit.since);
        const result = await api(`/api/foreman/briefing?since=${encodeURIComponent(visit.since)}`);
        if (!stopped) setBriefing(result);
      } catch (e) { if (!stopped) setBriefingError(e.message); }
    }
    openBriefing(); return () => { stopped = true; };
  }, []);
  async function refreshBriefing() {
    setBriefingError("");
    try { setBriefing(await api(`/api/foreman/briefing?since=${encodeURIComponent(briefingSince)}`)); }
    catch (e) { setBriefingError(e.message); }
  }
  useEffect(() => { tail.current?.scrollIntoView({ behavior: "smooth" }); }, [messages.length]);
  async function submit(event) {
    event.preventDefault(); const value = text.trim(); if (!value || busy || saving) return;
    setError(""); setText(""); setBusy(true);
    try { const result = await api("/api/foreman", { method: "POST", body: { text: value } }); showChat(result); }
    catch (e) { setError(e.message); setBusy(false); setText(value); }
  }
  async function decide(id, approve) {
    setError(""); setBusy(true);
    try { showChat(await api("/api/foreman/decision", { method: "POST", body: { id, approve } })); }
    catch (e) { setError(e.message); setBusy(false); }
  }
  async function answerQuestion(event, id) {
    event.preventDefault();
    const answer = (answers[id] ?? questions.find(question => question.id === id)?.last_answer ?? "").trim();
    if (!answer || busy) return;
    setError(""); setBusy(true);
    try {
      showChat(await api("/api/foreman/questions/answer", { method: "POST", body: { id, answer } }));
      setAnswers(current => { const next = { ...current }; delete next[id]; return next; });
    } catch (e) { setError(e.message); setBusy(false); }
  }
  async function reviewItem(kind, id) {
    setError(""); setBusy(true);
    try { showChat(await api("/api/foreman/review", { method: "POST", body: { kind, id } })); }
    catch (e) { setError(e.message); setBusy(false); }
  }
  async function dismissQuestion(id) {
    setError(""); setRecoveryBusy(id);
    try { showChat(await api("/api/foreman/questions/dismiss", { method: "POST", body: { id } })); }
    catch (e) { setError(e.message); }
    finally { setRecoveryBusy(""); }
  }
  async function decideGate(gate, action) {
    setError(""); setRecoveryBusy(gate.id);
    try {
      await api(`/api/v1/tickets/${encodeURIComponent(gate.job_id)}/${action}`, { method: "POST", body: { expected_run: gate.run_id, expected_gate_waiting_since: gate.gate.waiting_since, expected_gate_index: gate.gate.index } });
      showChat(await api("/api/foreman"));
    } catch (e) { setError(e.message); }
    finally { setRecoveryBusy(""); }
  }
  async function dismissGate(id) {
    setError(""); setRecoveryBusy(id);
    try { showChat(await api("/api/foreman/gates/dismiss", { method: "POST", body: { id } })); }
    catch (e) { setError(e.message); }
    finally { setRecoveryBusy(""); }
  }
  async function shiftChange() {
    if (busy) return;
    setError(""); setBusy(true);
    try { showChat(await api("/api/foreman/shift-change", { method: "POST", body: {} })); }
    catch (e) { setError(e.message); setBusy(false); }
  }
  async function investigate(jobId) {
    setError(""); setRecoveryBusy(jobId);
    try {
      showChat(await api("/api/foreman/recoveries", { method: "POST", body: { job_id: jobId } }));
    } catch (e) { setError(e.message); }
    finally { setRecoveryBusy(""); }
  }
  async function dismissRecovery(runId) {
    setError(""); setRecoveryBusy(runId);
    try {
      showChat(await api("/api/foreman/recoveries/decision", { method: "POST", body: { run_id: runId, action: "dismiss" } }));
    } catch (e) { setError(e.message); }
    finally { setRecoveryBusy(""); }
  }
  const currentModel = models.find(model => model.id === settings?.model);
  const contextPercent = Number.isFinite(contextUsage?.percent) ? contextUsage.percent : null;
  const contextDetails = contextUsage ? `${Number(contextUsage.usedTokens).toLocaleString()} of ${Number(contextUsage.windowTokens).toLocaleString()} tokens used` : "Context usage will appear after Foreman responds";
  const relevant = jobs.filter(job => ["working", "waiting", "failed"].includes(job.state));
  const decisions = recoveries.filter(recovery => recovery.status === "needs_decision");
  const decisionCount = Object.keys(proposals).length + questions.length + decisions.length + gates.length;
  const floorStates = [
    { state: "queued", label: "Queued", icon: CircleDot },
    { state: "waiting", label: "Waiting", icon: Activity },
    { state: "failed", label: "Failed", icon: TriangleAlert },
  ].map(item => ({ ...item, count: relevant.filter(job => jobState(job) === item.state).length }));
  return <section className="page foreman-page">
    <header className="foreman-header">
      <div className="foreman-heading">
        <div className="foreman-kicker"><span className="foreman-signal" aria-hidden="true"/> DARKM <span>/</span> COMMAND ROOM</div>
        <h1>Talk to the Foreman.</h1>
        <p>You set the direction. He runs the factory and brings every job back for your approval.</p>
        <div className="foreman-memory"><span>Codex memory</span> Codex saves stable preferences in its local memory for future sessions; new memories may take a while to appear.</div>
      </div>
      <div className="foreman-orbit" aria-hidden="true"><span/><span/><span/></div>
    </header>
    {error && <div className="error-banner" role="alert">{error}</div>}
    <section className="foreman-briefing" aria-labelledby="briefing-title">
      <div className="foreman-panel-heading"><div><span className="foreman-section-label">YOUR BRIEFING</span><h2 id="briefing-title">Since your last visit</h2></div><button type="button" className="foreman-briefing-refresh" disabled={!briefingSince} onClick={refreshBriefing}>Refresh briefing</button></div>
      {briefingError ? <p role="alert">Briefing unavailable: {briefingError}</p> : !briefing ? <p>Loading briefing…</p> : <>
        <p>Activity since {new Date(briefing.since).toLocaleString()} · Updated {new Date(briefing.generated_at).toLocaleString()}</p>
        <ul><li>{(briefing.runs || []).filter(run => run.status === "succeeded").length} runs completed</li><li>{(briefing.runs || []).filter(run => ["failed", "timed_out"].includes(run.status)).length} runs failed</li><li>{inboxReady ? `${decisionCount} decisions need your attention` : "Decisions unavailable"}</li></ul>
        {(briefing.runs || []).length > 0 && <details><summary>Recent activity</summary><ul>{briefing.runs.map(run => <li key={run.id}><a href={jobHref(run.job_id)}>Job {run.job_id}</a> · {run.status}</li>)}</ul></details>}
        <button type="button" className="foreman-briefing-link" onClick={() => document.getElementById("foreman-inbox")?.scrollIntoView({ behavior: "smooth" })}>Review decisions</button>
      </>}
    </section>
    <section className="foreman-inbox" id="foreman-inbox" aria-labelledby="inbox-title">
      <div className="foreman-panel-heading"><div><span className="foreman-section-label">NEEDS YOUR ATTENTION</span><h2 id="inbox-title">Decision inbox</h2></div>{inboxReady && <span>{decisionCount} open</span>}</div>
      {!inboxReady ? <p>{inboxError ? `Decisions unavailable: ${inboxError}` : "Loading decisions…"}</p> : !decisionCount && <p>No decisions need your attention.</p>}
      {inboxReady && <>
      {gates.map(item => <article className="foreman-proposal foreman-message" key={item.id}>
        <div className="foreman-proposal-head"><span className="foreman-approval-icon"><ShieldCheck aria-hidden="true"/></span><div><span className="foreman-section-label">{item.stale ? "OUT OF DATE" : "WAITING FOR APPROVAL"}</span><strong>Job {item.job_id}{item.gate.step ? ` · ${item.gate.step}` : ""}</strong></div></div>
        {item.gate.message && <p>{item.gate.message}</p>}{item.gate.details && <pre className="gate-details">{item.gate.details}</pre>}
        {item.gate.timeout_at && <p>Timeout: {new Date(item.gate.timeout_at).toLocaleString()}</p>}
        {item.stale && <p>This approval no longer matches the current job. Ask Foreman to review it.</p>}
        <a href={jobHref(item.job_id)}>Open job {item.job_id} ↗</a>
        {role !== "viewer" && <div className="foreman-proposal-actions">{item.stale ? <><button disabled={busy} onClick={() => reviewItem("gate", item.id)}>Ask Foreman to review</button><button disabled={Boolean(recoveryBusy)} onClick={() => dismissGate(item.id)}>Dismiss</button></> : <><button className="foreman-approve" disabled={Boolean(recoveryBusy)} onClick={() => decideGate(item, "approve")}>Approve</button><button disabled={Boolean(recoveryBusy)} onClick={() => decideGate(item, "deny")}>Deny</button></>}</div>}
      </article>)}
      {questions.map(question => <article className="foreman-proposal foreman-message" key={question.id}>
        <div className="foreman-proposal-head"><span className="foreman-approval-icon"><MessageSquare aria-hidden="true"/></span><div><span className="foreman-section-label">{question.stale ? "OUT OF DATE" : "QUESTION"}</span><strong>Foreman needs an answer</strong></div></div>
        <p>{question.text}</p>{question.job_id && <a href={jobHref(question.job_id)}>Open job {question.job_id} ↗</a>}
        {question.stale ? <><p>This question no longer matches the current job. Ask Foreman to review it.</p><div className="foreman-proposal-actions"><button disabled={busy} onClick={() => reviewItem("question", question.id)}>Ask Foreman to review</button><button disabled={Boolean(recoveryBusy)} onClick={() => dismissQuestion(question.id)}>Dismiss</button></div></> : <form className="foreman-answer" onSubmit={event => answerQuestion(event, question.id)}><label htmlFor={`answer-${question.id}`}>Your answer</label><textarea id={`answer-${question.id}`} value={answers[question.id] ?? question.last_answer ?? ""} onChange={event => setAnswers(current => ({ ...current, [question.id]: event.target.value }))}/><div className="foreman-proposal-actions"><button className="foreman-approve" disabled={busy || !(answers[question.id] ?? question.last_answer ?? "").trim()}>Send answer</button></div></form>}
      </article>)}
          {decisions.map(recovery => <article className="foreman-proposal foreman-message" key={recovery.run_id}>
            <div className="foreman-proposal-head"><span className="foreman-approval-icon"><TriangleAlert aria-hidden="true"/></span><div><span className="foreman-section-label">{recovery.stale ? "OUT OF DATE" : "NEEDS YOUR DECISION"}</span><strong>Job {recovery.job_id}{recovery.failed_step ? ` · ${recovery.failed_step}` : ""}</strong></div></div>
            {recovery.stale && <p>This investigation no longer matches the current job. Ask Foreman to review it.</p>}
            {recovery.diagnosis && <p>{recovery.diagnosis}</p>}
            {recovery.recommendation && <p>{recovery.recommendation}</p>}
            {recovery.evidence?.length > 0 && <details className="foreman-recovery-evidence"><summary>View investigation</summary><ul>{recovery.evidence.map((item, index) => <li key={index}>{item}</li>)}</ul></details>}
            <a href={jobHref(recovery.job_id)}>Open job {recovery.job_id} <span aria-hidden="true">↗</span></a>
            {recovery.status === "needs_decision" && <div className="foreman-proposal-actions"><button disabled={busy} onClick={() => reviewItem("recovery", recovery.run_id)}>Ask Foreman to review</button><button className="foreman-dismiss" disabled={Boolean(recoveryBusy)} onClick={() => dismissRecovery(recovery.run_id)}>Dismiss investigation</button></div>}
          </article>)}
          {Object.entries(proposals).map(([id, action]) => <article className="foreman-proposal foreman-message" key={id}>
            <div className="foreman-proposal-head"><span className="foreman-approval-icon"><ShieldCheck aria-hidden="true"/></span><div><span className="foreman-section-label">{action.stale ? "OUT OF DATE" : "READY FOR YOUR APPROVAL"}</span><strong>{action.type === "retry" ? `Retry ${action.job_id} from ${action.step}` : `${action.provider === "azure_devops" ? `Azure DevOps · ${action.project}/${action.repo}` : action.repo} · ${action.pipeline}`}</strong></div></div>
            {action.work_item_number && <div className="foreman-work-item">Work item #{action.work_item_number}</div>}
            {action.type === "start" && action.model && <div>Model: {action.model}</div>}
            {action.type === "start" && action.effort && <div>Reasoning effort: {action.effort}</div>}
            <p>{action.type === "retry" ? action.feedback : action.task}</p>
            {action.stale && <p>{action.error || "This proposal needs review before it can be approved."}</p>}
            <div className="foreman-proposal-actions"><button className="foreman-approve" disabled={busy || action.stale} onClick={() => decide(id, true)}>{action.type === "retry" ? "Approve retry" : "Approve and start"}</button>{action.stale && <button disabled={busy} onClick={() => reviewItem("proposal", id)}>Ask Foreman to review</button>}<button className="foreman-dismiss" disabled={busy} onClick={() => decide(id, false)}>Dismiss</button></div>
          </article>)}
      </>}
    </section>
    <div className="foreman-layout">
      <section className="foreman-chat" aria-label="Foreman conversation">
        <div className="foreman-chat-head">
          <div className="foreman-chat-title"><span className="foreman-chat-icon"><MessageSquare aria-hidden="true"/></span><div><span className="foreman-section-label">DIRECT LINE</span><h2>Foreman</h2></div></div>
          <div className="foreman-chat-controls">
            {settings?.model && (role === "admin" && currentModel ? <>
              <label>Model<select disabled={busy || saving} value={settings.model} onChange={event => changeModel(event.target.value)}>
                {models.map(model => <option key={model.id}>{model.id}</option>)}
              </select></label>
              <label>Reasoning effort<select disabled={busy || saving} value={settings.effort} onChange={event => saveSettings(settings.model, event.target.value)}>
                {currentModel.efforts.map(effort => <option key={effort}>{effort}</option>)}
              </select></label>
            </> : <span>{settings.model} · {settings.effort}</span>)}
            <div className="foreman-context" title={contextDetails}>
              <div><span>Context</span><strong>{contextPercent === null ? "—" : `${contextPercent}%`}</strong></div>
              <div className="foreman-context-track" role="meter" aria-label="Foreman context used" aria-valuemin="0" aria-valuemax="100" aria-valuenow={contextPercent ?? 0}><span style={{ width: `${contextPercent ?? 0}%` }}/></div>
            </div>
            <button className="foreman-shift-change" type="button" disabled={busy || saving} onClick={shiftChange}>Foreman shift change</button>
            <span className={`foreman-presence${busy ? " is-busy" : ""}`}><i aria-hidden="true"/>{busy ? "At work" : saving ? "Saving…" : "Direct line"}</span>
          </div>
        </div>
        <div className="foreman-messages" aria-live="polite">
          {!messages.length && <div className="foreman-welcome"><div className="foreman-welcome-mark"><Factory aria-hidden="true"/><span/></div><span className="foreman-section-label">YOUR FACTORY, ON CALL</span><h2>What needs to get done?</h2><p>Describe an outcome, a change, or a problem. Foreman will work out the next steps and bring them to you.</p></div>}
          {recoveries.filter(recovery => recovery.status === "investigating").map(recovery => <div className="foreman-working" key={recovery.run_id} role="status"><LoaderCircle className="state-working"/> Investigating job {recovery.job_id}…</div>)}
          {messages.map((message, index) => <article className={`foreman-message foreman-${message.role}`} key={`${message.created_at || "message"}-${index}`}><div className="foreman-role"><span className="foreman-role-mark" aria-hidden="true">{message.role === "user" ? "Y" : "F"}</span>{message.role === "user" ? "You" : "Foreman"}</div><div className="foreman-message-text">{message.text}</div>{message.job_id && <a href={jobHref(message.job_id)}>Open job {message.job_id} <span aria-hidden="true">↗</span></a>}{message.pipeline_draft_id && <a href={`#/pipelines/${encodeURIComponent(message.pipeline_draft_id)}`}>Open pipeline draft <span aria-hidden="true">↗</span></a>}</article>)}
          {busy && <div className="foreman-working" role="status"><LoaderCircle className="state-working"/> Foreman is working…</div>}<div ref={tail}/>
        </div>
        <button type="button" className="foreman-briefing-link" onClick={() => { setText(current => current ? `Describe a pipeline: ${current}` : "Describe a pipeline: "); composer.current?.focus(); }}>Describe a pipeline</button>
        <form className="foreman-compose" onSubmit={submit}><textarea ref={composer} aria-label="Message Foreman" placeholder="Describe the outcome you want…" value={text} onChange={e => setText(e.target.value)} onKeyDown={e => { if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); e.currentTarget.form.requestSubmit(); } }}/><button type="submit" disabled={!text.trim() || busy || saving} aria-label="Send message"><ArrowUp aria-hidden="true"/></button><small>Enter to send · Shift + Enter for a new line</small></form>
      </section>
      <aside className="foreman-floor" aria-label="Factory status">
        <div className="foreman-floor-head"><div><span className="foreman-section-label">LIVE OPERATIONS</span><h2><Factory aria-hidden="true"/> Factory floor</h2></div><a className="foreman-all-jobs" href="#/jobs">All jobs <span aria-hidden="true">↗</span></a></div>
        <div className="foreman-telemetry" aria-label="Current job counts">{floorStates.map(({ state, label, icon: Icon, count }) => <div className="foreman-metric" data-state={state} key={state}><span><Icon aria-hidden="true"/>{label}</span><strong>{count}</strong></div>)}</div>
        <div className="foreman-recent-head"><h3>On the floor</h3><span>{relevant.length} {relevant.length === 1 ? "job" : "jobs"}</span></div>
        {relevant.length ? <div className="foreman-jobs">{relevant.map(job => {
          const state = jobState(job);
          return <div key={job.id}><a className="foreman-job" data-state={state} href={jobHref(job.id)}><span className="foreman-job-mark" aria-hidden="true"><i/></span><span className="foreman-job-copy"><strong>{job.title || job.id}</strong><span className="foreman-job-state">{stateLabels[state] || job.state}</span></span><span className="foreman-job-arrow" aria-hidden="true">↗</span></a>{state === "failed" && !recoveries.some(recovery => recovery.job_id === job.id && recovery.run_id === job.current_run && recovery.status !== "dismissed") && <button className="foreman-investigate" type="button" aria-label={`Investigate failure for ${job.title || job.id}`} disabled={Boolean(recoveryBusy)} onClick={() => investigate(job.id)}>{recoveryBusy === job.id ? "Starting investigation…" : "Investigate failure"}</button>}</div>;
        })}</div> : <div className="foreman-floor-empty"><span className="foreman-empty-mark"><Factory aria-hidden="true"/></span><strong>All quiet</strong><p>No active or failed jobs.</p></div>}
        <div className="foreman-floor-foot"><span className="foreman-signal" aria-hidden="true"/> Updates every 2 seconds</div>
      </aside>
    </div>
  </section>;
}

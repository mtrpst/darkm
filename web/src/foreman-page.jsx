import React, { useEffect, useRef, useState } from "react";
import { Activity, ArrowUp, CircleDot, Factory, LoaderCircle, MessageSquare, ShieldCheck, TriangleAlert } from "lucide-react";
import { api } from "./api.js";
import { jobHref } from "./routes.js";
import { jobState, stateLabels } from "./jobs.js";

export function ForemanPage() {
  const [messages, setMessages] = useState([]);
  const [proposals, setProposals] = useState({});
  const [busy, setBusy] = useState(false);
  const [contextUsage, setContextUsage] = useState(null);
  const [text, setText] = useState("");
  const [jobs, setJobs] = useState([]);
  const [error, setError] = useState("");
  const tail = useRef(null);
  function showChat(chat) {
    setMessages(chat.messages || []);
    setProposals(chat.proposals || {});
    setBusy(Boolean(chat.busy));
    setContextUsage(chat.contextUsage || null);
  }
  useEffect(() => {
    let stopped = false;
    async function refresh() {
      try {
        const [chat, tickets] = await Promise.all([api("/api/foreman"), api("/api/v1/tickets?limit=50")]);
        if (!stopped) { showChat(chat); setJobs(tickets.tickets || []); }
      } catch (e) { if (!stopped) setError(e.message); }
      if (!stopped) window.setTimeout(refresh, 2000);
    }
    refresh(); return () => { stopped = true; };
  }, []);
  useEffect(() => { tail.current?.scrollIntoView({ behavior: "smooth" }); }, [messages.length]);
  async function submit(event) {
    event.preventDefault(); const value = text.trim(); if (!value || busy) return;
    setError(""); setText(""); setBusy(true);
    try { const result = await api("/api/foreman", { method: "POST", body: { text: value } }); showChat(result); }
    catch (e) { setError(e.message); setBusy(false); setText(value); }
  }
  async function decide(id, approve) {
    setError(""); setBusy(true);
    try { showChat(await api("/api/foreman/decision", { method: "POST", body: { id, approve } })); }
    catch (e) { setError(e.message); setBusy(false); }
  }
  async function shiftChange() {
    if (busy) return;
    setError(""); setBusy(true);
    try { showChat(await api("/api/foreman/shift-change", { method: "POST", body: {} })); }
    catch (e) { setError(e.message); setBusy(false); }
  }
  const contextPercent = Number.isFinite(contextUsage?.percent) ? contextUsage.percent : null;
  const contextDetails = contextUsage ? `${Number(contextUsage.usedTokens).toLocaleString()} of ${Number(contextUsage.windowTokens).toLocaleString()} tokens used` : "Context usage will appear after Foreman responds";
  const relevant = jobs.filter(job => ["working", "waiting", "failed"].includes(job.state));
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
    <div className="foreman-layout">
      <section className="foreman-chat" aria-label="Foreman conversation">
        <div className="foreman-chat-head">
          <div className="foreman-chat-title"><span className="foreman-chat-icon"><MessageSquare aria-hidden="true"/></span><div><span className="foreman-section-label">DIRECT LINE</span><h2>Foreman</h2></div></div>
          <div className="foreman-chat-controls">
            <div className="foreman-context" title={contextDetails}>
              <div><span>Context</span><strong>{contextPercent === null ? "—" : `${contextPercent}%`}</strong></div>
              <div className="foreman-context-track" role="meter" aria-label="Foreman context used" aria-valuemin="0" aria-valuemax="100" aria-valuenow={contextPercent ?? 0}><span style={{ width: `${contextPercent ?? 0}%` }}/></div>
            </div>
            <button className="foreman-shift-change" type="button" disabled={busy} onClick={shiftChange}>Foreman shift change</button>
            <span className={`foreman-presence${busy ? " is-busy" : ""}`}><i aria-hidden="true"/>{busy ? "At work" : "Direct line"}</span>
          </div>
        </div>
        <div className="foreman-messages" aria-live="polite">
          {!messages.length && <div className="foreman-welcome"><div className="foreman-welcome-mark"><Factory aria-hidden="true"/><span/></div><span className="foreman-section-label">YOUR FACTORY, ON CALL</span><h2>What needs to get done?</h2><p>Describe an outcome, a change, or a problem. Foreman will work out the next steps and bring them to you.</p></div>}
          {messages.map((message, index) => <article className={`foreman-message foreman-${message.role}`} key={`${message.created_at || "message"}-${index}`}><div className="foreman-role"><span className="foreman-role-mark" aria-hidden="true">{message.role === "user" ? "Y" : "F"}</span>{message.role === "user" ? "You" : "Foreman"}</div><div className="foreman-message-text">{message.text}</div>{message.job_id && <a href={jobHref(message.job_id)}>Open job {message.job_id} <span aria-hidden="true">↗</span></a>}</article>)}
          {Object.entries(proposals).map(([id, action]) => <article className="foreman-proposal foreman-message" key={id}>
            <div className="foreman-proposal-head"><span className="foreman-approval-icon"><ShieldCheck aria-hidden="true"/></span><div><span className="foreman-section-label">READY FOR YOUR APPROVAL</span><strong>{action.type === "retry" ? `Retry ${action.job_id} from ${action.step}` : `${action.provider === "azure_devops" ? `Azure DevOps · ${action.project}/${action.repo}` : action.repo} · ${action.pipeline}`}</strong></div></div>
            {action.work_item_number && <div className="foreman-work-item">Work item #{action.work_item_number}</div>}
            <p>{action.type === "retry" ? action.feedback : action.task}</p>
            <div className="foreman-proposal-actions"><button className="foreman-approve" disabled={busy} onClick={() => decide(id, true)}>{action.type === "retry" ? "Approve retry" : "Approve and start"}</button><button className="foreman-dismiss" disabled={busy} onClick={() => decide(id, false)}>Dismiss</button></div>
          </article>)}
          {busy && <div className="foreman-working" role="status"><LoaderCircle className="state-working"/> Foreman is working…</div>}<div ref={tail}/>
        </div>
        <form className="foreman-compose" onSubmit={submit}><textarea aria-label="Message Foreman" placeholder="Describe the outcome you want…" value={text} onChange={e => setText(e.target.value)} onKeyDown={e => { if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); e.currentTarget.form.requestSubmit(); } }}/><button type="submit" disabled={!text.trim() || busy} aria-label="Send message"><ArrowUp aria-hidden="true"/></button><small>{Object.keys(proposals).length ? "Sending a message replaces pending proposals" : "Enter to send · Shift + Enter for a new line"}</small></form>
      </section>
      <aside className="foreman-floor" aria-label="Factory status">
        <div className="foreman-floor-head"><div><span className="foreman-section-label">LIVE OPERATIONS</span><h2><Factory aria-hidden="true"/> Factory floor</h2></div><a className="foreman-all-jobs" href="#/jobs">All jobs <span aria-hidden="true">↗</span></a></div>
        <div className="foreman-telemetry" aria-label="Current job counts">{floorStates.map(({ state, label, icon: Icon, count }) => <div className="foreman-metric" data-state={state} key={state}><span><Icon aria-hidden="true"/>{label}</span><strong>{count}</strong></div>)}</div>
        <div className="foreman-recent-head"><h3>On the floor</h3><span>{relevant.length} {relevant.length === 1 ? "job" : "jobs"}</span></div>
        {relevant.length ? <div className="foreman-jobs">{relevant.map(job => {
          const state = jobState(job);
          return <a className="foreman-job" data-state={state} href={jobHref(job.id)} key={job.id}><span className="foreman-job-mark" aria-hidden="true"><i/></span><span className="foreman-job-copy"><strong>{job.title || job.id}</strong><span className="foreman-job-state">{stateLabels[state] || job.state}</span></span><span className="foreman-job-arrow" aria-hidden="true">↗</span></a>;
        })}</div> : <div className="foreman-floor-empty"><span className="foreman-empty-mark"><Factory aria-hidden="true"/></span><strong>All quiet</strong><p>No active or failed jobs.</p></div>}
        <div className="foreman-floor-foot"><span className="foreman-signal" aria-hidden="true"/> Updates every 2 seconds</div>
      </aside>
    </div>
  </section>;
}

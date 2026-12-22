import React, { useEffect, useRef, useState } from "react";
import { ArrowUp, LoaderCircle, MessageSquare } from "lucide-react";
import { api } from "./api.js";
import { jobHref } from "./routes.js";
import { jobState, stateLabels } from "./jobs.js";

export function ForemanPage() {
  const [messages, setMessages] = useState([]);
  const [proposals, setProposals] = useState({});
  const [memory, setMemory] = useState("");
  const [busy, setBusy] = useState(false);
  const [text, setText] = useState("");
  const [jobs, setJobs] = useState([]);
  const [error, setError] = useState("");
  const tail = useRef(null);
  function showChat(chat) {
    setMessages(chat.messages || []);
    setProposals(chat.proposals || {});
    setMemory(chat.memory || "");
    setBusy(Boolean(chat.busy));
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
  const relevant = jobs.filter(job => ["working", "waiting", "failed"].includes(job.state));
  return <section className="page foreman-page">
    <header className="page-head"><div><div className="page-eyebrow">DARKM / FOREMAN</div><h1>What should we work on?</h1><p>Tell Foreman what you need. It will plan the work and keep you updated. Approved preferences carry into a fresh Codex session every 20 exchanges.</p></div></header>
    {error && <div className="error-banner" role="alert">{error}</div>}
    <div className="foreman-layout"><section className="foreman-chat" aria-label="Foreman conversation"><div className="foreman-messages" aria-live="polite">
      {!messages.length && <div className="foreman-welcome"><MessageSquare aria-hidden="true"/><h2>Start with a goal</h2><p>Describe a change, a bug, or a question about your project.</p></div>}
      {messages.map((message, index) => <article className={`foreman-message foreman-${message.role}`} key={`${message.created_at || "message"}-${index}`}><div className="foreman-role">{message.role === "user" ? "You" : "Foreman"}</div><div style={{ whiteSpace: "pre-wrap" }}>{message.text}</div>{message.job_id && <a href={jobHref(message.job_id)}>Open job {message.job_id} →</a>}</article>)}
      {Object.entries(proposals).map(([id, action]) => <article className="foreman-message" key={id}>
        <strong>{action.type === "memory" ? "Proposed memory update" : action.type === "retry" ? `Retry ${action.job_id} from ${action.step}` : `${action.provider === "azure_devops" ? `Azure DevOps · ${action.project}/${action.repo}` : action.repo} · ${action.pipeline}`}</strong>
        {action.work_item_number && <div>Work item #{action.work_item_number}</div>}
        <p style={{ whiteSpace: "pre-wrap" }}>{action.type === "memory" ? (action.text || "This will clear Foreman’s saved memory.") : action.type === "retry" ? action.feedback : action.task}</p>
        <button disabled={busy} onClick={() => decide(id, true)}>{action.type === "memory" ? "Save memory" : action.type === "retry" ? "Approve retry" : "Approve and start"}</button>{" "}
        <button disabled={busy} onClick={() => decide(id, false)}>Dismiss</button>
      </article>)}
      {busy && <div className="foreman-working"><LoaderCircle className="state-working"/> Foreman is working…</div>}<div ref={tail}/>
    </div><form className="foreman-compose" onSubmit={submit}><textarea aria-label="Message Foreman" placeholder="Describe what you want to get done…" value={text} onChange={e => setText(e.target.value)} onKeyDown={e => { if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); e.currentTarget.form.requestSubmit(); } }}/><button type="submit" disabled={!text.trim() || busy} aria-label="Send message"><ArrowUp/></button><small>{Object.keys(proposals).length ? "Sending a message replaces pending proposals" : "Enter to send · Shift + Enter for a new line"}</small></form></section>
    <aside className="foreman-jobs"><section className="foreman-memory" aria-label="Foreman memory"><h2>What Foreman remembers</h2><p style={{ whiteSpace: "pre-wrap" }}>{memory || "No approved preferences saved yet."}</p><small>Foreman only saves changes you approve.</small></section><h2 className="foreman-recent-heading">Recent work</h2>{relevant.length ? relevant.map(job => <a className="foreman-job" href={jobHref(job.id)} key={job.id}><strong>{job.title || job.id}</strong><span>{stateLabels[jobState(job)] || job.state}</span></a>) : <p>No active or failed jobs.</p>}<a className="foreman-all-jobs" href="#/jobs">View all jobs →</a></aside></div>
  </section>;
}

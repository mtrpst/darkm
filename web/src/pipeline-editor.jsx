import React, { useEffect, useState } from "react";
import { api, SignedOutError } from "./api.js";
import "./pipeline-editor.css";

const emptyPipeline = () => ({ name: "", inputs: {}, steps: [], start: "" });
const stepTypes = [["agent", "Agent"], ["command", "Command"], ["approval", "Approval"], ["parallel", "Parallel"]];

function newStep(steps, source = {}) {
  let number = steps.length + 1;
  while (steps.some(step => step.id === `step-${number}`)) number++;
  const copy = structuredClone(source);
  delete copy.next;
  if (copy.outcomes) copy.outcomes = Object.fromEntries(Object.keys(copy.outcomes).map(name => [name, null]));
  if (copy.branches) copy.branches = [];
  return { ...copy, id: `step-${number}`, name: source.name || `Step ${number}`, type: source.type || "agent" };
}

function StepSelect({ value, steps, onChange, label, disabled, exclude }) {
  return <label>{label}<select value={value || ""} disabled={disabled} onChange={event => onChange(event.target.value)}>
    <option value="">End</option>
    {steps.filter(step => step.id !== exclude).map(step => <option key={step.id} value={step.id}>{step.name || step.id}</option>)}
  </select></label>;
}

export function PipelineEditor({ pipelineID, role = "admin", onSignedOut }) {
  const [pipelines, setPipelines] = useState([]);
  const [templates, setTemplates] = useState([]);
  const [record, setRecord] = useState(null);
  const [draft, setDraft] = useState(emptyPipeline);
  const [selected, setSelected] = useState("");
  const [templateID, setTemplateID] = useState("");
  const [outcomeName, setOutcomeName] = useState("");
  const [inputName, setInputName] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const [dirty, setDirty] = useState(false);
  const editable = role !== "viewer";

  useEffect(() => {
    let active = true;
    async function load() {
      setError("");
      try {
        const [list, library, current] = await Promise.all([
          api("/api/pipelines"), api("/api/pipeline-steps"),
          pipelineID ? api(`/api/pipelines/${encodeURIComponent(pipelineID)}`) : Promise.resolve(null),
        ]);
        if (!active) return;
        setPipelines(list.pipelines || []); setTemplates(library.steps || []); setRecord(current);
        const value = current?.draft || emptyPipeline();
        setDraft(value); setSelected(value.steps?.[0]?.id || ""); setDirty(false);
      } catch (failure) {
        if (!active) return;
        if (failure instanceof SignedOutError) onSignedOut?.(); else setError(failure.message);
      }
    }
    load(); return () => { active = false; };
  }, [pipelineID, onSignedOut]);

  function update(next) { setDraft(next); setDirty(true); setNotice(""); }
  const steps = draft.steps || [];
  const step = steps.find(item => item.id === selected);
  const isBranch = steps.some(item => item.type === "parallel" && (item.branches || []).includes(selected));
  function editStep(patch) { update({ ...draft, steps: steps.map(item => item.id === selected ? { ...item, ...patch } : item) }); }
  function addStep(source = {}) {
    const added = newStep(steps, source);
    update({ ...draft, start: draft.start || added.id, steps: [...steps, added] }); setSelected(added.id);
  }
  function removeStep() {
    const remaining = steps.filter(item => item.id !== selected).map(item => ({
      ...item,
      ...(item.next === selected ? { next: null } : {}),
      ...(item.branches ? { branches: item.branches.filter(id => id !== selected) } : {}),
      ...(item.outcomes ? { outcomes: Object.fromEntries(Object.entries(item.outcomes).map(([name, target]) => [name, target === selected ? null : target])) } : {}),
    }));
    update({ ...draft, start: draft.start === selected ? "" : draft.start, steps: remaining }); setSelected(remaining[0]?.id || "");
  }
  function editInput(name, patch) { update({ ...draft, inputs: { ...draft.inputs, [name]: { ...draft.inputs[name], ...patch } } }); }
  function addInput() {
    const name = inputName.trim();
    if (!name || Object.hasOwn(draft.inputs || {}, name)) return;
    update({ ...draft, inputs: { ...draft.inputs, [name]: {} } }); setInputName("");
  }
  async function save() {
    setBusy(true); setError(""); setNotice("");
    try {
      const saved = await api(pipelineID ? `/api/pipelines/${encodeURIComponent(pipelineID)}` : "/api/pipelines", { method: pipelineID ? "PUT" : "POST", body: draft });
      setRecord(saved); setDraft(saved.draft || draft); setDirty(false); setNotice("Draft saved.");
      if (!pipelineID) window.location.hash = `#/pipelines/${encodeURIComponent(saved.id)}`;
      return saved;
    } catch (failure) { if (failure instanceof SignedOutError) onSignedOut?.(); else setError(failure.message); return null; }
    finally { setBusy(false); }
  }
  async function publish() {
    setBusy(true); setError(""); setNotice("");
    try {
      const saved = await api(`/api/pipelines/${encodeURIComponent(pipelineID)}/publish`, { method: "POST", body: {} });
      setRecord(saved); setNotice("Pipeline published. New jobs can use this version.");
    } catch (failure) { if (failure instanceof SignedOutError) onSignedOut?.(); else setError(failure.message); }
    finally { setBusy(false); }
  }
  async function saveTemplate() {
    setBusy(true); setError("");
    try {
      const saved = await api("/api/pipeline-steps", { method: "POST", body: { name: step.name, step } });
      setTemplates(current => [...current, saved]); setNotice("Step saved for reuse.");
    } catch (failure) { if (failure instanceof SignedOutError) onSignedOut?.(); else setError(failure.message); }
    finally { setBusy(false); }
  }

  return <section className="page pipeline-editor">
    <header className="page-head"><div><h1>Pipelines</h1><p>Create a draft, connect its steps, and publish it when it is ready.</p></div></header>
    {error && <div className="error-banner" role="alert">{error}</div>}{notice && <p role="status">{notice}</p>}
    <div className="pipeline-editor-layout">
      <aside className="pipeline-editor-list"><div className="pipeline-editor-title"><h2>Saved pipelines</h2>{editable && <a href="#/pipelines">New</a>}</div>
        {pipelines.length ? <ul>{pipelines.map(item => <li key={item.id}><a aria-current={item.id === pipelineID ? "page" : undefined} href={`#/pipelines/${encodeURIComponent(item.id)}`}>{item.draft?.name || item.name || item.id}</a></li>)}</ul> : <p>No saved pipelines yet.</p>}
      </aside>
      <div className="pipeline-editor-workspace">
        <div className="pipeline-editor-heading"><div><h2>{pipelineID ? "Edit pipeline" : "New pipeline"}</h2><p>{record?.publishedVersion ? `Published version ${record.publishedVersion}` : "Draft"}{dirty ? " · Unsaved changes" : ""}</p></div>
          {editable && <div className="pipeline-editor-actions"><button type="button" disabled={busy || !draft.name?.trim()} onClick={save}>Save draft</button><button type="button" disabled={busy || !pipelineID || dirty} onClick={publish}>Publish</button></div>}</div>
        <fieldset disabled={!editable || busy} className="pipeline-editor-fields">
          <label>Pipeline name<input value={draft.name || ""} onChange={event => update({ ...draft, name: event.target.value })} /></label>
          <label>Description<textarea value={draft.description || ""} onChange={event => update({ ...draft, description: event.target.value })} /></label>
          <label className="pipeline-editor-check"><input type="checkbox" checked={draft.require_work_item === true} onChange={event => update({ ...draft, require_work_item: event.target.checked })} />Require a work item number</label>
          <details><summary>Inputs</summary><p>Inputs are requested when a job starts.</p>
            {Object.entries(draft.inputs || {}).map(([name, spec]) => <div className="pipeline-editor-input" key={name}><strong>{name}</strong><label>Description<input value={spec?.description || ""} onChange={event => editInput(name, { description: event.target.value })} /></label><label>Default<input value={spec?.default ?? ""} disabled={spec?.default === undefined} onChange={event => editInput(name, { default: event.target.value })} /><span><input type="checkbox" checked={spec?.default === undefined} onChange={event => { const updated = { ...spec }; if (event.target.checked) delete updated.default; else updated.default = ""; update({ ...draft, inputs: { ...draft.inputs, [name]: updated } }); }} /> Required</span></label><button type="button" onClick={() => { const inputs = { ...draft.inputs }; delete inputs[name]; update({ ...draft, inputs }); }}>Remove</button></div>)}
            <div className="pipeline-editor-inline"><label>Input name<input value={inputName} onChange={event => setInputName(event.target.value)} /></label><button type="button" onClick={addInput} disabled={!inputName.trim()}>Add input</button></div>
          </details>
          <div className="pipeline-editor-title"><h3>Pipeline flow</h3><button type="button" onClick={() => addStep()}>Add step</button></div>
          {templates.length > 0 && <div className="pipeline-editor-inline"><label>Reusable step<select value={templateID} onChange={event => setTemplateID(event.target.value)}><option value="">Choose a step</option>{templates.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label><button type="button" disabled={!templateID} onClick={() => { const template = templates.find(item => item.id === templateID); if (template) addStep(template.step); }}>Add copy</button></div>}
          <StepSelect label="First step" value={draft.start} steps={steps} onChange={value => update({ ...draft, start: value })} />
          <div className="pipeline-editor-flow" aria-label="Pipeline steps">{steps.length ? steps.map(item => <button type="button" key={item.id} className="pipeline-editor-node" aria-pressed={item.id === selected} onClick={() => { setSelected(item.id); setOutcomeName(""); }}><strong>{item.name || item.id}</strong><span>{stepTypes.find(([value]) => value === item.type)?.[1] || item.type}</span><small>{item.next ? `Next: ${steps.find(candidate => candidate.id === item.next)?.name || item.next}` : "End"}</small>{Object.entries(item.outcomes || {}).map(([outcome, target]) => <small key={outcome}>{outcome} → {steps.find(candidate => candidate.id === target)?.name || target || "End"}</small>)}</button>) : <p>Add a step to start designing the pipeline.</p>}</div>
          {step && <section className="pipeline-editor-inspector" aria-label="Selected step"><div className="pipeline-editor-title"><h3>Edit step</h3><div className="pipeline-editor-actions"><button type="button" onClick={saveTemplate} disabled={!step.name?.trim()}>Save for reuse</button><button type="button" onClick={removeStep}>Remove step</button></div></div>
            <label>Step name<input value={step.name || ""} onChange={event => editStep({ name: event.target.value })} /></label>
            <label>Step type<select value={step.type || "agent"} disabled={isBranch} onChange={event => { const type = event.target.value; editStep({ type, ...(type === "approval" ? { outcomes: { approved: null, changes: null, stop: null }, next: null } : {}) }); }}>{stepTypes.map(([value, name]) => <option value={value} key={value}>{name}</option>)}</select></label>
            {step.type === "agent" && <label>Agent<input value={step.agent || ""} onChange={event => editStep({ agent: event.target.value })} /></label>}
            {step.type === "agent" && <label>Step instructions<textarea value={step.instructions || ""} onChange={event => editStep({ instructions: event.target.value })} /></label>}
            {step.type === "agent" && !isBranch && <label className="pipeline-editor-check"><input type="checkbox" checked={!!step.integrate} onChange={event => editStep({ integrate: event.target.checked })} />Integrate parallel workspaces</label>}
            {step.type === "command" && <label>Command<textarea value={step.run || ""} onChange={event => editStep({ run: event.target.value })} /></label>}
            {["agent", "command"].includes(step.type) && <label className="pipeline-editor-check"><input type="checkbox" checked={Boolean(step.expectChanges)} onChange={event => editStep({ expectChanges: event.target.checked })} />Expect changes to review</label>}
            {!isBranch && step.type !== "approval" && <StepSelect label="Next step" value={step.next} steps={steps} exclude={step.id} onChange={value => editStep({ next: value || null })} />}
            <label>Maximum attempts<input type="number" min="1" value={step.maxAttempts ?? ""} onChange={event => editStep({ maxAttempts: event.target.value ? Number(event.target.value) : undefined })} /></label>
            {!isBranch && ["agent", "command"].includes(step.type) && <div><h4>Outcomes</h4>{Object.entries(step.outcomes || {}).map(([name, target]) => <div className="pipeline-editor-inline" key={name}><StepSelect label={name} value={target} steps={steps} onChange={value => editStep({ outcomes: { ...step.outcomes, [name]: value || null } })} /><button type="button" onClick={() => { const outcomes = { ...step.outcomes }; delete outcomes[name]; editStep({ outcomes }); }}>Remove</button></div>)}<div className="pipeline-editor-inline"><label>Outcome name<input value={outcomeName} onChange={event => setOutcomeName(event.target.value)} /></label><button type="button" disabled={!outcomeName.trim() || Object.hasOwn(step.outcomes || {}, outcomeName.trim())} onClick={() => { editStep({ outcomes: { ...step.outcomes, [outcomeName.trim()]: null } }); setOutcomeName(""); }}>Add outcome</button></div></div>}
            {step.type === "approval" && <div><h4>Approval paths</h4>{[["approved", "Approved"], ["changes", "Changes requested"]].map(([name, label]) => <StepSelect key={name} label={label} value={step.outcomes?.[name]} steps={steps} onChange={value => editStep({ outcomes: { approved: null, changes: null, stop: null, ...step.outcomes, [name]: value || null } })} />)}<p>Stopping an approval ends the job.</p></div>}
            {step.type === "parallel" && <div><h4>Parallel steps</h4><p>Choose the steps that run together. Their individual paths are cleared.</p>{steps.filter(item => item.id !== step.id && ["agent", "command"].includes(item.type)).map(item => <label className="pipeline-editor-check" key={item.id}><input type="checkbox" checked={(step.branches || []).includes(item.id)} onChange={event => { const checked = event.target.checked; update({ ...draft, steps: steps.map(candidate => { if (candidate.id === step.id) return { ...candidate, branches: checked ? [...(candidate.branches || []), item.id] : (candidate.branches || []).filter(id => id !== item.id) }; if (checked && candidate.id === item.id) { const child = { ...candidate }; delete child.next; delete child.outcomes; return child; } return candidate; }) }); }} />{item.name}</label>)}</div>}
          </section>}
        </fieldset>
      </div>
    </div>
  </section>;
}

import React, { useCallback, useEffect, useRef, useState } from "react";
import { Check, ChevronRight, CircleAlert, ExternalLink, LoaderCircle, Play, Plus, RefreshCw, Trash2 } from "lucide-react";
import { Button } from "@/components/ui/button";
import { ErrorBanner } from "@/components/ui/error-banner";
import { api, SignedOutError } from "./api.js";
import { checkLink } from "./settings.js";
import { repoName, setupLine } from "./setup.js";

const refreshMillis = 10_000;

// sentence starts a server message with a capital letter and ends it with a stop.
export const sentence = text => text.charAt(0).toUpperCase() + text.slice(1).replace(/([^.])$/, "$1.");

// SettingsHead keeps the heading, subtitle line and right-side action geometry
// steady across cold skeleton loads, background refreshes, and resolved states.
export function SettingsHead({ title, sub, loading = false, refreshing = false, actionPlaceholder = null, children }) {
  const actions = loading ? actionPlaceholder : children;
  return <header className="page-head settings-head">
    <div className="settings-head-main">
      <div className="settings-head-title">
        <h1>{title}</h1>
        {refreshing && <span className="settings-refresh" role="status" aria-label={`Refreshing ${title}`} title="Refreshing"><RefreshCw className="size-3.5 state-working" aria-hidden="true" /></span>}
      </div>
      {sub
        ? <p className="page-sub">{sub}</p>
        : loading
          ? <p className="page-sub" aria-hidden="true"><span className="skeleton skeleton-sub" /></p>
          : <p className="page-sub settings-sub-spacer" aria-hidden="true">&nbsp;</p>}
    </div>
    {actions && <div className="settings-head-actions">{actions}</div>}
  </header>;
}

const overviewSkeletonRows = [
  ["76px", "64%"],
  ["70px", "54%"],
  ["84px", "72%"],
  ["68px", "48%"],
  ["90px", "58%"],
];

function OverviewSkeleton() {
  return <div className="settings-skeleton" role="status" aria-busy="true">
    <span className="sr-only">Checking setup</span>
    <ul className="list setup-checks" aria-hidden="true">
      {overviewSkeletonRows.map(([titleWidth, detailWidth], index) => <li key={index} className="setup-check">
        <span className="skeleton skeleton-pill" />
        <div className="skeleton-stack">
          <span className="skeleton skeleton-title" style={{ width: titleWidth }} />
          <span className="skeleton skeleton-text" style={{ width: detailWidth }} />
        </div>
        <span className="skeleton skeleton-icon" />
      </li>)}
    </ul>
  </div>;
}

function ProjectsSkeleton() {
  return <div className="settings-skeleton setup-projects" role="status" aria-busy="true">
    <span className="sr-only">Loading projects</span>
    <div className="skeleton-stack" aria-hidden="true">
      <span className="skeleton skeleton-text" style={{ width: "74%" }} />
    </div>
    <div className="project-add" aria-hidden="true">
      <span className="skeleton skeleton-label skeleton-field-label" />
      <div className="project-add-row">
        <span className="skeleton skeleton-input" />
        <span className="skeleton skeleton-button skeleton-add-button" />
      </div>
    </div>
    <ul className="list" aria-hidden="true">
      {[["180px", "132px"], ["144px", "116px"]].map(([titleWidth, metaWidth], index) => <li key={index} className="project-row">
        <div className="skeleton-stack skeleton-grow">
          <span className="skeleton skeleton-title" style={{ width: titleWidth }} />
          <span className="skeleton skeleton-text" style={{ width: metaWidth }} />
        </div>
        <span className="skeleton skeleton-button-sm" />
      </li>)}
    </ul>
  </div>;
}

function CheckRow({ check }) {
  const tone = check.ok ? "pill-success" : (check.required || check.warning) ? "pill-warning" : "";
  const Icon = check.ok ? Check : CircleAlert;
  const [href, label] = checkLink(check.name);
  const badge = check.ok ? "Done" : check.required ? "Needed" : check.warning ? "Out of date" : "Optional";
  return <li className="setup-check">
    <span className={`pill ${tone}`}><Icon className="size-3.5" aria-hidden="true" />{badge}</span>
    <div>
      <strong>{check.name}</strong>
      <p className="ticket-meta">{check.detail}</p>
      {!check.ok && check.fix && <p className="setup-fix">{check.fix}{check.link && <> <a href={check.link} target="_blank" rel="noreferrer">Read how<ExternalLink className="size-3" aria-hidden="true" /></a></>}</p>}
      {check.ok && check.fix && check.link && <p className="ticket-meta"><a href={check.link} target="_blank" rel="noreferrer">{check.fix}</a></p>}
    </div>
    {href && <a className="setup-check-open" href={href} aria-label={label}><ChevronRight className="size-4" aria-hidden="true" /></a>}
  </li>;
}

function ProjectRow({ project, onRemove, busy, removing = false }) {
  const isAzure = project.provider === "azure_devops";
  const name = isAzure ? `${project.project}/${project.repo}` : project.repo;
  return <li className="project-row">
    <div>
      <strong>{name}</strong>
      <p className="ticket-meta">{isAzure ? "Azure DevOps · " : ""}{project.source === "config" ? "From config.yaml" : `Added by ${project.added_by}`}</p>
      {project.problem && <p className="form-error">{sentence(project.problem)}</p>}
    </div>
    {project.source === "app"
      ? <Button variant="ghost" size="sm" onClick={() => onRemove(project)} disabled={busy} aria-busy={removing || undefined} aria-label={`Remove ${name}`}>
        {removing
          ? <LoaderCircle className="size-3.5 state-working" aria-hidden="true" />
          : <Trash2 className="size-3.5" aria-hidden="true" />}
        {removing ? "Removing" : "Remove"}
      </Button>
      : <span className="ticket-meta">Edit config.yaml to remove</span>}
  </li>;
}

// useSetup loads the checklist and the projects. Runners start and the app
// gets installed outside the app, so it checks again every few seconds while
// a page is open, and when the window comes back into focus.
function useSetup({ initialSetup = null, onSignedOut, onChange }) {
  const [setup, setSetup] = useState(initialSetup);
  const [loadError, setLoadError] = useState("");
  const [actionError, setActionError] = useState("");
  const [busyAction, setBusyAction] = useState("");
  const [refreshing, setRefreshing] = useState(false);
  const [retrying, setRetrying] = useState(false);
  const version = useRef(0);
  const mounted = useRef(true);

  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);

  useEffect(() => {
    if (initialSetup) setSetup(current => current ?? initialSetup);
  }, [initialSetup]);

  const handle = useCallback(async (action, request) => {
    setBusyAction(action);
    setActionError("");
    try {
      const next = await request();
      version.current += 1;
      setSetup(next);
      setLoadError("");
      setActionError("");
      setRefreshing(false);
      onChange?.(next);
      return true;
    } catch (failure) {
      if (failure instanceof SignedOutError) onSignedOut();
      else setActionError(sentence(failure.message));
      return false;
    } finally {
      setBusyAction("");
    }
  }, [onSignedOut, onChange]);

  const retry = useCallback(async () => {
    const requestVersion = version.current;
    setRetrying(true);
    try {
      const next = await api("/api/v1/setup");
      if (!mounted.current || requestVersion !== version.current) return;
      setSetup(next);
      setLoadError("");
      onChange?.(next);
    } catch (failure) {
      if (!mounted.current || requestVersion !== version.current) return;
      if (failure instanceof SignedOutError) onSignedOut();
      else setLoadError(sentence(failure.message));
    } finally {
      if (mounted.current) setRetrying(false);
    }
  }, [onChange, onSignedOut]);

  useEffect(() => {
    let cancelled = false;
    const requestVersion = version.current;
    setRefreshing(true);
    api("/api/v1/setup")
      .then(next => {
        if (cancelled || requestVersion !== version.current) return;
        setSetup(next);
        setLoadError("");
        onChange?.(next);
      })
      .catch(failure => {
        if (cancelled || requestVersion !== version.current) return;
        if (failure instanceof SignedOutError) onSignedOut();
        else setLoadError(sentence(failure.message));
      })
      .finally(() => {
        if (!cancelled && requestVersion === version.current) setRefreshing(false);
      });
    const timer = window.setInterval(refresh, refreshMillis);
    window.addEventListener("focus", refresh);
    return () => {
      cancelled = true;
      window.clearInterval(timer);
      window.removeEventListener("focus", refresh);
    };
    async function refresh() {
      const refreshVersion = version.current;
      try {
        const next = await api("/api/v1/setup");
        if (cancelled || refreshVersion !== version.current) return;
        setSetup(next);
        setLoadError("");
        onChange?.(next);
      } catch (failure) {
        if (cancelled || refreshVersion !== version.current) return;
        if (failure instanceof SignedOutError) onSignedOut();
      }
    }
  }, [onChange, onSignedOut]);
  return { setup, loadError, actionError, busy: Boolean(busyAction), busyAction, refreshing, retrying, retry, handle };
}

// OverviewPage is the setup checklist. A new install opens here until every
// required step is done.
export function OverviewPage({ setup: initialSetup = null, onSignedOut, onChange }) {
  const { setup, loadError, refreshing, retrying, retry } = useSetup({ initialSetup, onSignedOut, onChange });
  const loading = !setup && !loadError;
  return <>
    <SettingsHead title="Overview" sub={setup && setupLine(setup)} loading={loading} refreshing={Boolean(setup && refreshing)} />
    {loadError && <ErrorBanner message={loadError} onRetry={retry} retrying={retrying} />}
    {loading && <OverviewSkeleton />}
    {setup?.ready && <section className="panel setup-ready" aria-label="Ready to start">
      <div className="setup-ready-copy">
        <strong>All required setup steps are complete</strong>
        <p className="ticket-meta">Everything is connected and ready for your first run.</p>
      </div>
      <Button asChild>
        <a href="#/new">
          <Play className="size-4" aria-hidden="true" />
          Start your first job
        </a>
      </Button>
    </section>}
    {setup && <ul className="list setup-checks" aria-label="Checklist">{setup.checks.map(check => <CheckRow key={check.name} check={check} />)}</ul>}
  </>;
}

// ProjectsPage lists the repositories DarkM works on, and adds and removes them.
export function ProjectsPage({ setup: initialSetup = null, onSignedOut, onChange }) {
  const { setup, loadError, actionError, busy, busyAction, refreshing, retrying, retry, handle } = useSetup({ initialSetup, onSignedOut, onChange });
  const [repo, setRepo] = useState("");
  const [azureOrganization, setAzureOrganization] = useState(initialSetup?.azure_organization || "");
  const [azureProject, setAzureProject] = useState("");
  const [azureRepository, setAzureRepository] = useState("");
  const [azureProjects, setAzureProjects] = useState([]);
  const [azureRepositories, setAzureRepositories] = useState([]);
  const [azureProjectsLoaded, setAzureProjectsLoaded] = useState(false);
  const [loadingAzureProjects, setLoadingAzureProjects] = useState(false);
  const [loadingAzureRepositories, setLoadingAzureRepositories] = useState(false);
  const [azureLookupError, setAzureLookupError] = useState("");

  useEffect(() => {
    if (!azureOrganization && setup?.azure_organization) setAzureOrganization(setup.azure_organization);
  }, [azureOrganization, setup?.azure_organization]);

  async function add(event) {
    event.preventDefault();
    if (await handle("add", () => api("/api/v1/projects", { method: "POST", body: { repo: repoName(repo) } }))) setRepo("");
  }
  async function addAzure(event) {
    event.preventDefault();
    const added = await handle("add-azure", () => api("/api/v1/azure-targets", {
      method: "POST",
      body: { organization: azureOrganization, project: azureProject, repo: azureRepository },
    }));
    if (added) { setAzureProject(""); setAzureRepository(""); }
  }
  function changeAzureOrganization(value) {
    setAzureOrganization(value);
    setAzureProject("");
    setAzureRepository("");
    setAzureProjects([]);
    setAzureRepositories([]);
    setAzureProjectsLoaded(false);
    setAzureLookupError("");
  }
  async function loadAzureProjects() {
    setLoadingAzureProjects(true);
    setAzureProjectsLoaded(false);
    setAzureProject("");
    setAzureRepository("");
    setAzureProjects([]);
    setAzureRepositories([]);
    setAzureLookupError("");
    try {
      const result = await api(`/api/v1/azure-organizations/${encodeURIComponent(azureOrganization.trim())}/projects`);
      setAzureProjects(result.projects || []);
      setAzureProjectsLoaded(true);
    } catch (failure) {
      if (failure instanceof SignedOutError) onSignedOut();
      else setAzureLookupError(sentence(failure.message));
    } finally {
      setLoadingAzureProjects(false);
    }
  }
  async function loadAzureRepositories(project) {
    setAzureProject(project);
    setAzureRepository("");
    setAzureRepositories([]);
    setAzureLookupError("");
    if (!project) return;
    setLoadingAzureRepositories(true);
    try {
      const organization = encodeURIComponent(azureOrganization.trim());
      const name = encodeURIComponent(project);
      const result = await api(`/api/v1/azure-organizations/${organization}/projects/${name}/repositories`);
      setAzureRepositories(result.repositories || []);
    } catch (failure) {
      if (failure instanceof SignedOutError) onSignedOut();
      else setAzureLookupError(sentence(failure.message));
    } finally {
      setLoadingAzureRepositories(false);
    }
  }
  const remove = project => {
    const name = project.provider === "azure_devops" ? `${project.project}/${project.repo}` : project.repo;
    const path = project.provider === "azure_devops"
      ? `/api/v1/azure-targets/${encodeURIComponent(project.project)}/${encodeURIComponent(project.repo)}`
      : `/api/v1/projects/${project.repo.split("/").map(encodeURIComponent).join("/")}`;
    return handle(`remove:${name}`, () => api(path, { method: "DELETE" }));
  };
  const name = repoName(repo);
  const count = setup?.projects.length || 0;
  const loading = !setup && !loadError;
  const adding = busyAction === "add";
  const addingAzure = busyAction === "add-azure";
  const azureTargetReady = Boolean(azureOrganization.trim() && azureProject.trim() && azureRepository.trim());

  return <>
    <SettingsHead
      title="Projects"
      sub={setup && (count ? `${count} ${count === 1 ? "repository" : "repositories"} connected.` : "No repository is connected yet.")}
      loading={loading}
      refreshing={Boolean(setup && refreshing)}
    >
      {setup?.install_url && <a className="settings-link" href={setup.install_url} target="_blank" rel="noreferrer">Install the GitHub App on more repositories<ExternalLink className="size-3" aria-hidden="true" /></a>}
    </SettingsHead>
    {loadError && <ErrorBanner message={loadError} onRetry={retry} retrying={retrying} />}
    {loading && <ProjectsSkeleton />}
    {setup && <section className="setup-projects" aria-label="Projects">
      <p className="page-note">A project is a repository DarkM can work on. {setup.install_url ? "The GitHub App must be installed on it first." : ""}</p>
      <form className="project-add" onSubmit={add}>
        <label className="field-label" htmlFor="project-repo">Repository</label>
        <div className="project-add-row">
          <input id="project-repo" className="field-control" value={repo} onChange={event => setRepo(event.target.value)} placeholder="owner/name or a GitHub link" autoComplete="off" disabled={busy} />
          <Button type="submit" disabled={!name || busy} aria-busy={adding || undefined}>
            {adding
              ? <LoaderCircle className="size-4 state-working" aria-hidden="true" />
              : <Plus className="size-4" aria-hidden="true" />}
            {adding ? "Adding" : "Add"}
          </Button>
        </div>
        {repo && !name && <p className="field-hint">Type it as owner/name, such as octocat/hello-world.</p>}
      </form>
      <form className="project-add azure-project-add" onSubmit={addAzure}>
        <div>
          <strong>Azure DevOps</strong>
          <p className="page-note">Load projects and repositories using Azure CLI. Only repositories you add here are available to jobs.</p>
        </div>
        <div className="azure-org-row">
          <label className="field-label" htmlFor="azure-organization">Organization
            <input id="azure-organization" className="field-control" value={azureOrganization} onChange={event => changeAzureOrganization(event.target.value)} placeholder="example-org" autoComplete="off" disabled={busy || loadingAzureProjects || loadingAzureRepositories} />
          </label>
          <Button type="button" variant="outline" onClick={loadAzureProjects} disabled={!azureOrganization.trim() || busy || loadingAzureProjects || loadingAzureRepositories} aria-busy={loadingAzureProjects || undefined}>
            {loadingAzureProjects && <LoaderCircle className="size-4 state-working" aria-hidden="true" />}
            {loadingAzureProjects ? "Loading projects" : "Load projects"}
          </Button>
        </div>
        <div className="azure-target-add-row">
          <label className="field-label" htmlFor="azure-project">Project
            <select id="azure-project" className="field-control" value={azureProject} onChange={event => loadAzureRepositories(event.target.value)} disabled={!azureProjectsLoaded || busy || loadingAzureRepositories}>
              <option value="">{azureProjectsLoaded ? "Select a project" : "Load projects first"}</option>
              {azureProjects.map(project => <option key={project} value={project}>{project}</option>)}
            </select>
          </label>
          <label className="field-label" htmlFor="azure-repository">Repository
            <select id="azure-repository" className="field-control" value={azureRepository} onChange={event => setAzureRepository(event.target.value)} disabled={!azureProject || busy || loadingAzureRepositories}>
              <option value="">{loadingAzureRepositories ? "Loading repositories" : "Select a repository"}</option>
              {azureRepositories.map(repository => <option key={repository} value={repository}>{repository}</option>)}
            </select>
          </label>
          <Button type="submit" disabled={!azureTargetReady || busy} aria-busy={addingAzure || undefined}>
            {addingAzure
              ? <LoaderCircle className="size-4 state-working" aria-hidden="true" />
              : <Plus className="size-4" aria-hidden="true" />}
            {addingAzure ? "Adding" : "Add"}
          </Button>
        </div>
      </form>
      {azureProjectsLoaded && !azureProjects.length && <p className="field-hint">No Azure DevOps projects were found for this organization.</p>}
      {azureProject && !loadingAzureRepositories && !azureLookupError && !azureRepositories.length && <p className="field-hint">No repositories were found in this project.</p>}
      {azureLookupError && <ErrorBanner message={azureLookupError} />}
      {actionError && <ErrorBanner message={actionError} />}
      {count > 0
        ? <ul className="list">{setup.projects.map(project => {
          const projectName = project.provider === "azure_devops" ? `${project.project}/${project.repo}` : project.repo;
          return <ProjectRow key={`${project.provider || "github"}:${projectName}`} project={project} onRemove={remove} busy={busy} removing={busyAction === `remove:${projectName}`} />;
        })}</ul>
        : <p className="empty">No projects yet. Add a repository above.</p>}
    </section>}
  </>;
}

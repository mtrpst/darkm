package darkm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.automation.Automations;
import darkm.config.DarkMConfig;
import darkm.web.ConfigEndpoints;
import darkm.web.Statistics;
import darkm.web.WebServer;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;

public final class Main {
    public static void main(String[] args) throws Exception {
        Path configFile = Path.of("config.yaml");
        Path runnerFile = Path.of("runner.yaml");
        Path state = Path.of(".darkm").toAbsolutePath();
        Path web = Path.of("web", "dist");
        Integer port = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--config" -> configFile = Path.of(args[++i]);
                case "--runner" -> runnerFile = Path.of(args[++i]);
                case "--data-dir" -> state = Path.of(args[++i]).toAbsolutePath();
                case "--web-dir" -> web = Path.of(args[++i]);
                case "--port" -> port = Integer.parseInt(args[++i]);
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        DarkMConfig config = DarkMConfig.load(configFile, runnerFile);
        if (port == null) {
            String listen = config.config().path("server").path("listen").asText("127.0.0.1:7332");
            int colon = listen.lastIndexOf(':');
            if (colon < 0) throw new IllegalArgumentException("server.listen must include a port");
            port = Integer.parseInt(listen.substring(colon + 1));
        }
        Store store = new Store(state.resolve("darkm.db"));
        PipelineLibrary pipelines = new PipelineLibrary(store, name -> config.factory().agent(name) != null);
        pipelines.seedExample();
        Jobs jobs = new Jobs(store, config, state);
        Foreman foreman = new Foreman(store, new ForemanActions(jobs));
        Briefing briefing = new Briefing(store);
        Automations automations = new Automations(store, config.factory(), jobs::start);
        ConfigEndpoints settings = new ConfigEndpoints(config, store);
        Statistics statistics = new Statistics(store);
        ObjectMapper json = new ObjectMapper();
        WebServer server = new WebServer(port, web, store, (method, path, query, body) -> {
            if (path.equals("/api/foreman/settings")) {
                if (method.equals("GET")) return WebServer.Response.ok(foreman.settings());
                if (method.equals("POST")) return WebServer.Response.ok(foreman.configure(body.path("model").asText(), body.path("effort").asText()));
            }
            if (method.equals("POST") && path.equals("/api/foreman/shift-change"))
                return WebServer.Response.ok(foreman.shiftChange());
            if (method.equals("POST") && path.equals("/api/foreman/decision"))
                return WebServer.Response.ok(foreman.decide(body.path("id").asText(), body.path("approve").isBoolean() && body.path("approve").asBoolean()));
            if (method.equals("POST") && path.equals("/api/foreman/questions/answer"))
                return WebServer.Response.ok(foreman.answerQuestion(body.path("id").asText(), body.path("answer").asText()));
            if (method.equals("POST") && path.equals("/api/foreman/questions/dismiss"))
                return WebServer.Response.ok(foreman.dismissQuestion(body.path("id").asText()));
            if (method.equals("POST") && path.equals("/api/foreman/review"))
                return WebServer.Response.ok(foreman.review(body.path("kind").asText(), body.path("id").asText(), body.path("text").asText()));
            if (method.equals("POST") && path.equals("/api/foreman/gates/dismiss"))
                return WebServer.Response.ok(foreman.dismissGate(body.path("id").asText()));
            if (method.equals("POST") && path.equals("/api/foreman/recoveries"))
                return WebServer.Response.ok(foreman.investigate(body.path("job_id").asText()));
            if (method.equals("POST") && path.equals("/api/foreman/recoveries/decision"))
                return WebServer.Response.ok(foreman.recoveryDecision(body.path("run_id").asText(), body.path("action").asText()));
            if (path.equals("/api/foreman")) {
                if (method.equals("GET")) return WebServer.Response.ok(foreman.get());
                if (method.equals("POST")) return WebServer.Response.ok(foreman.post(body.path("text").asText()));
            }
            WebServer.Response response = pipelines.handle(method, path, body);
            if (response != null) return response;
            response = briefing.handle(method, path, query);
            if (response != null) return response;
            response = jobs.handle(method, path, query, body);
            if (response != null) return response;
            response = automations.handle(method, path, body);
            if (response != null) return response;
            response = settings.handle(method, path, body);
            if (response != null) return response;
            response = statistics.handle(method, path, query);
            if (response != null) return response;
            if (method.equals("GET") && path.equals("/api/v1/runners")) {
                ObjectNode result = json.createObjectNode();
                if (config.workerCount() > 0) {
                    ObjectNode runner = result.putArray("runners").addObject();
                    runner.put("name", "local").put("kind", "local").put("slots", config.workerCount()).put("last_contact", Instant.now().toString());
                    runner.putArray("harnesses").add("codex");
                    var active = runner.putArray("jobs");
                    for (ObjectNode run : store.list("run")) {
                        if (!run.path("status").asText().equals("running")) continue;
                        ObjectNode job = active.addObject().put("ticket_id", run.path("job_id").asText()).put("run_id", run.path("id").asText());
                        if (run.hasNonNull("current_step")) job.put("step", run.path("current_step").asText());
                        if (run.hasNonNull("started_at")) job.put("started_at", run.path("started_at").asText());
                    }
                } else result.putArray("runners");
                long waiting = store.list("run").stream().filter(run -> run.path("status").asText().equals("queued")).count();
                result.putObject("queue").put("waiting", waiting);
                return WebServer.Response.ok(result);
            }
            return null;
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close(); automations.close(); foreman.close(); jobs.close();
            try { store.close(); } catch (Exception e) { System.err.println("Could not close storage: " + e); }
        }));
        server.start();
        System.out.println("DarkM is running at http://localhost:" + server.port());
        new CountDownLatch(1).await();
    }
}

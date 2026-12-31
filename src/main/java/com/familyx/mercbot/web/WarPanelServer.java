package com.familyx.mercbot.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A small HTTP API for the war panel userscript, on Railway's PORT (off when it isn't set). It uses
 * the JDK's built-in server rather than a web framework, to keep the bot's memory as it was.
 *
 * <pre>
 * GET  /api/war-panel/me                          who you are and your war contracts
 * GET  /api/war-panel/targets                     every target on your war contracts, for marking the war lists
 * GET  /api/war-panel/contracts/{id}              the control panel
 * GET  /api/war-panel/contracts/{id}/form/{what}  what a modal shows
 * POST /api/war-panel/contracts/{id}/{action}     pause, resume, end, cancel, conditions, start, tier,
 *                                                 attack, endtime, members, override, unoverride, delegate
 * GET  /api/war-panel/merc-me                     what Merc Me would do
 * POST /api/war-panel/merc-me                     do it ({"expect": "override" | "hitme"})
 * GET  /api/war-panel/request                     New contract: what can be requested
 * POST /api/war-panel/request/start               Protect Faction or Attack Faction ({"kind", "faction"})
 * POST /api/war-panel/request/update              a change on the form, then a fresh quote
 * POST /api/war-panel/request/accept              accept the quote last shown
 * POST /api/war-panel/request/cancel              drop the draft
 * </pre>
 *
 * Every call carries the player's Torn API key in the X-Torn-Key header. Only www.torn.com pages can
 * call it from a browser.
 */
@Component
public class WarPanelServer {

    private static final Logger log = LoggerFactory.getLogger(WarPanelServer.class);
    static final Set<String> ORIGINS = Set.of("https://www.torn.com", "https://torn.com");
    /** Calls a player can make a minute (the script polls every 10 s, plus clicks). */
    static final int PER_MINUTE = 60;
    private static final Pattern PANEL = Pattern.compile("^/api/war-panel/contracts/(\\d{1,12})$");
    private static final Pattern FORM = Pattern.compile("^/api/war-panel/contracts/(\\d{1,12})/form/([a-z]{1,20})$");
    private static final Pattern ACTION = Pattern.compile("^/api/war-panel/contracts/(\\d{1,12})/([a-z]{1,20})$");

    private final int port;
    private final TornKeyAuth auth;
    private final WarPanelService service;
    private final WarPanelRequests requests;
    private final ObjectMapper json;
    private final Map<Long, Window> calls = new ConcurrentHashMap<>();
    private HttpServer server;

    private record Window(long minute, AtomicInteger count) { }

    public WarPanelServer(@Value("${mercbot.web-port:0}") int port, TornKeyAuth auth, WarPanelService service,
                          WarPanelRequests requests, ObjectMapper json) {
        this.port = port;
        this.auth = auth;
        this.service = service;
        this.requests = requests;
        this.json = json;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() throws IOException {
        if (port <= 0) {
            log.info("War panel API is off (no PORT).");
            return;
        }
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
        log.info("War panel API listening on port {}", port);
    }

    @PreDestroy
    public void stop() {
        if (server != null) {
            server.stop(1);
        }
    }

    void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String origin = ex.getRequestHeaders().getFirst("Origin");
            if (origin != null && ORIGINS.contains(origin)) {
                ex.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
                ex.getResponseHeaders().set("Vary", "Origin");
                ex.getResponseHeaders().set("Access-Control-Allow-Headers", "X-Torn-Key, X-Outsider-Test, Content-Type");
                ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
                ex.getResponseHeaders().set("Access-Control-Max-Age", "600");
            }
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            if ("OPTIONS".equals(method)) {
                ex.sendResponseHeaders(204, -1);
                return;
            }
            if ("/health".equals(path)) {
                send(ex, 200, Map.of("ok", true));
                return;
            }
            if (!path.startsWith("/api/war-panel/")) {
                send(ex, 404, Map.of("error", "Not found."));
                return;
            }
            try {
                TornKeyAuth.TornUser u = auth.check(ex.getRequestHeaders().getFirst("X-Torn-Key"));
                if (!allow(u.tornId())) {
                    send(ex, 429, Map.of("error", "Too many requests. Slow down a little."));
                    return;
                }
                // Testers can act as outside Family X to check its rules (the script's Testing settings).
                WarPanelService.OUTSIDER.set("1".equals(ex.getRequestHeaders().getFirst("X-Outsider-Test")) && service.tester(u));
                try {
                    send(ex, 200, route(method, path, ex, u));
                } finally {
                    WarPanelService.OUTSIDER.remove();
                }
            } catch (TornKeyAuth.Refused r) {
                send(ex, r.status(), Map.of("error", r.getMessage()));
            } catch (WarPanelService.WebError e) {
                send(ex, e.status, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                log.warn("War panel {} {} failed: {}", method, path, e.toString());
                send(ex, 500, Map.of("error", "Something went wrong. Try again in a minute."));
            }
        }
    }

    /** The query string as name → value (last one wins). */
    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> out = new java.util.HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                out.put(java.net.URLDecoder.decode(part.substring(0, eq), java.nio.charset.StandardCharsets.UTF_8),
                        java.net.URLDecoder.decode(part.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private Object route(String method, String path, HttpExchange ex, TornKeyAuth.TornUser u) throws Exception {
        boolean get = "GET".equals(method);
        boolean post = "POST".equals(method);
        if (get && "/api/war-panel/me".equals(path)) {
            Map<String, String> q = query(ex);
            Long id = null;
            try {
                id = q.containsKey("id") ? Long.valueOf(q.get("id")) : null;
            } catch (NumberFormatException ignored) {
                throw new WarPanelService.WebError(400, "Bad page id.");
            }
            return service.me(u, q.getOrDefault("page", "war"), id);
        }
        if (get && "/api/war-panel/targets".equals(path)) {
            return service.targets(u);
        }
        if ("/api/war-panel/merc-me".equals(path)) {
            if (get) {
                return service.mercMe(u, "1".equals(query(ex).get("test")));
            }
            if (post) {
                JsonNode b = body(ex);
                return Map.of("message", service.mercMeGo(u, b.path("expect").asText(""), b.path("test").asBoolean(false)));
            }
        }
        if (path.startsWith("/api/war-panel/request")) {
            String step = path.substring("/api/war-panel/request".length());
            if (get && step.isEmpty()) {
                return requests.options(u);
            }
            if (post) {
                JsonNode b = body(ex);
                switch (step) {
                    case "/start" -> {
                        return requests.start(u, b.path("kind").asText(""), b.path("faction").asText(""));
                    }
                    case "/update" -> {
                        return requests.update(u, b);
                    }
                    case "/accept" -> {
                        return requests.accept(u);
                    }
                    case "/cancel" -> {
                        requests.cancel(u);
                        return Map.of("ok", true);
                    }
                    default -> { }
                }
            }
        }
        Matcher m = PANEL.matcher(path);
        if (get && m.matches()) {
            return service.panel(Long.parseLong(m.group(1)), u);
        }
        m = FORM.matcher(path);
        if (get && m.matches()) {
            return service.form(Long.parseLong(m.group(1)), m.group(2), u);
        }
        m = ACTION.matcher(path);
        if (post && m.matches()) {
            long id = Long.parseLong(m.group(1));
            String message = service.act(id, m.group(2), body(ex), u);
            return Map.of("message", message, "panel", service.panel(id, u));
        }
        throw new WarPanelService.WebError(404, "Not found.");
    }

    boolean allow(long tornId) {
        long minute = Instant.now().getEpochSecond() / 60;
        Window w = calls.compute(tornId, (k, old) -> old == null || old.minute() != minute
                ? new Window(minute, new AtomicInteger()) : old);
        if (calls.size() > 5000) {
            calls.values().removeIf(x -> x.minute() != minute);
        }
        return w.count().incrementAndGet() <= PER_MINUTE;
    }

    private JsonNode body(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] bytes = in.readNBytes(64 * 1024);
            return bytes.length == 0 ? json.createObjectNode() : json.readTree(bytes);
        }
    }

    private void send(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }
}

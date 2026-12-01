package permitmill.grant.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import permitmill.grant.ApiFailure;
import permitmill.grant.Authority;
import permitmill.inventory.Units;
import permitmill.lease.ExpiryCursor;
import permitmill.lease.ExpiryLog;
import permitmill.lease.FixtureClock;
import permitmill.queue.Ticket;
import permitmill.worker.Supervisor;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import static permitmill.grant.http.Json.object;

public final class HttpGateway implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(HttpGateway.class.getName());
    private static final Pattern SAFE_PATH = Pattern.compile("/[a-z0-9/-]{1,127}");
    private static final Set<String> SUBMIT = Set.of("key", "units", "priority", "duration");
    private static final Set<String> RENEW = Set.of("key", "extension");
    private static final Set<String> RELEASE = Set.of("key");
    private static final Set<String> START = Set.of("payload");
    private static final Set<String> CAPACITY = Set.of("resource", "quantity");
    private static final Set<String> QUOTA = Set.of("tenant", "resource", "limit");
    private static final Set<String> REVOKE = Set.of("term", "key", "reason");
    private static final Set<String> CLOCK = Set.of("millis");

    private final HttpServer http;
    private final ExecutorService requests;
    private final Authority authority;
    private final Supervisor worker;
    private final IdentityFile identities;
    private final FixtureClock fixtureClock;

    public HttpGateway(InetSocketAddress address, Authority authority, Supervisor worker,
                       IdentityFile identities, FixtureClock fixtureClock) throws IOException {
        if (address.getAddress() == null || !address.getAddress().isLoopbackAddress()) {
            throw new IllegalArgumentException("server must bind to a loopback address");
        }
        this.authority = authority;
        this.worker = worker;
        this.identities = identities;
        this.fixtureClock = fixtureClock;
        http = HttpServer.create(address, 64);
        requests = Executors.newVirtualThreadPerTaskExecutor();
        http.setExecutor(requests);
        http.createContext("/", this::handle);
    }

    public void start() {
        http.start();
    }

    public int port() {
        return http.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) {
        try (exchange) {
            Response reply;
            try {
                reply = route(exchange);
            } catch (WireFailure badRequest) {
                reply = failure(badRequest.status(), badRequest.code(), badRequest.getMessage());
            } catch (ApiFailure rejected) {
                reply = switch (rejected.kind()) {
                    case NOT_FOUND -> failure(404, "not_found", rejected.getMessage());
                    case CONFLICT -> failure(409, "conflict", rejected.getMessage());
                    case LIMIT -> failure(429, "limit", rejected.getMessage());
                };
            } catch (IllegalArgumentException badRequest) {
                reply = failure(400, "invalid_input", badRequest.getMessage());
            } catch (IOException unavailable) {
                LOG.log(Level.WARNING, "service operation failed", unavailable);
                reply = failure(503, "unavailable", "service operation failed");
            } catch (RuntimeException unexpected) {
                LOG.log(Level.SEVERE, "unexpected service error", unexpected);
                reply = failure(500, "internal", "unexpected service problem");
            }
            write(exchange, reply);
        } catch (IOException disconnected) {
            LOG.log(Level.FINE, "client disconnected while receiving a response", disconnected);
        }
    }

    private Response route(HttpExchange exchange) throws IOException {
        String raw = exchange.getRequestURI().getRawPath();
        String rawQuery = exchange.getRequestURI().getRawQuery();
        boolean paged = raw != null && raw.equals("/v1/admin/expiries");
        if ((rawQuery != null && !paged) || raw == null || !SAFE_PATH.matcher(raw).matches()) {
            throw new WireFailure(404, "not_found", "route was not found");
        }
        if (raw.equals("/health")) {
            method(exchange, "GET");
            return authority.ready() ? ok(object("status", "ready", "format", 1))
                : failure(503, "unavailable", "authority must be reopened");
        }
        List<String> values = exchange.getRequestHeaders().get("Authorization");
        var principal = identities.authenticate(values != null && values.size() == 1 ? values.getFirst() : null);
        if (principal == null) {
            throw new WireFailure(401, "unauthenticated", "missing or invalid bearer token");
        }
        String[] path = raw.split("/", -1);
        if (path.length < 3 || !path[1].equals("v1")) {
            throw notFound();
        }
        if (path[2].equals("admin")) {
            if (!principal.admin()) {
                throw new WireFailure(403, "forbidden", "administrator is required");
            }
            return admin(exchange, path);
        }
        if (principal.admin()) {
            throw new WireFailure(403, "forbidden", "tenant credentials are required");
        }
        return switch (path[2]) {
            case "requests" -> requests(exchange, path, principal.tenant());
            case "leases" -> leases(exchange, path, principal.tenant());
            case "attempts" -> attempts(exchange, path, principal.tenant());
            default -> throw notFound();
        };
    }

    private Response requests(HttpExchange exchange, String[] path, String tenant) throws IOException {
        if (path.length == 3) {
            method(exchange, "POST");
            Form form = Form.read(exchange, SUBMIT);
            int priority = form.optionalInt("priority", 0, Ticket.LOWEST_PRIORITY, Ticket.HIGHEST_PRIORITY);
            long duration = form.number("duration", Ticket.MIN_DURATION, Ticket.MAX_DURATION);
            return ok(Representation.request(authority.submit(tenant, form.required("key"),
                Units.parse(form.required("units")), priority, duration)));
        }
        long id = id(path);
        if (path.length == 4) {
            method(exchange, "GET");
            return ok(Representation.request(authority.request(tenant, id)));
        }
        if (path.length == 5 && path[4].equals("claim")) {
            method(exchange, "POST");
            if (exchange.getRequestBody().read() != -1) {
                throw new IllegalArgumentException("claim has no request body");
            }
            return ok(Representation.request(authority.claim(tenant, id)));
        }
        throw notFound();
    }

    private Response leases(HttpExchange exchange, String[] path, String tenant) throws IOException {
        long term = id(path);
        if (path.length == 4) {
            method(exchange, "GET");
            return ok(Representation.lease(authority.lease(tenant, term)));
        }
        if (path.length != 5) {
            throw notFound();
        }
        return switch (path[4]) {
            case "proof" -> {
                method(exchange, "GET");
                yield ok(Representation.proof(authority.proof(tenant, term)));
            }
            case "renew" -> {
                method(exchange, "POST");
                Form form = Form.read(exchange, RENEW);
                long extension = form.number("extension", Ticket.MIN_DURATION, Ticket.MAX_DURATION);
                yield ok(Representation.receipt(authority.renew(tenant, term, form.required("key"), extension)));
            }
            case "release" -> {
                method(exchange, "POST");
                Form form = Form.read(exchange, RELEASE);
                yield ok(Representation.receipt(authority.release(tenant, term, form.required("key"))));
            }
            case "work" -> {
                method(exchange, "POST");
                Form form = Form.read(exchange, START);
                yield new Response(202, Representation.attempt(worker.start(tenant, term, form.required("payload"))));
            }
            default -> throw notFound();
        };
    }

    private Response attempts(HttpExchange exchange, String[] path, String tenant) throws IOException {
        if (path.length != 4) {
            throw notFound();
        }
        method(exchange, "GET");
        return ok(Representation.attempt(authority.attempt(tenant, id(path))));
    }

    private Response admin(HttpExchange exchange, String[] path) throws IOException {
        if (path.length < 4) {
            throw notFound();
        }
        if (path[3].equals("expiries")) {
            return expiries(exchange, path);
        }
        if (path.length != 4) {
            throw notFound();
        }
        return switch (path[3]) {
            case "audit" -> {
                method(exchange, "GET");
                yield ok(Representation.audit(authority.audit()));
            }
            case "capacity" -> {
                method(exchange, "POST");
                Form form = Form.read(exchange, CAPACITY);
                authority.capacity(form.required("resource"), form.number("quantity", 0, Units.MAX_QUANTITY));
                yield ok(Representation.audit(authority.audit()));
            }
            case "quota" -> {
                method(exchange, "POST");
                Form form = Form.read(exchange, QUOTA);
                String tenant = form.required("tenant");
                if (!identities.hasTenant(tenant)) {
                    throw new IllegalArgumentException("unknown tenant");
                }
                authority.quota(tenant, form.required("resource"), form.number("limit", -1, Units.MAX_QUANTITY));
                yield ok(Representation.audit(authority.audit()));
            }
            case "revoke" -> {
                method(exchange, "POST");
                Form form = Form.read(exchange, REVOKE);
                var receipt = authority.revoke(form.number("term", 1, Long.MAX_VALUE),
                    form.required("key"), form.required("reason"));
                worker.cancelFenced(authority.tick());
                yield ok(Representation.revocation(receipt));
            }
            case "clock" -> {
                if (fixtureClock == null) {
                    throw notFound();
                }
                method(exchange, "POST");
                Form form = Form.read(exchange, CLOCK);
                long time = form.number("millis", 0, FixtureClock.MAX_EPOCH_MILLIS);
                var snapshot = authority.advanceFixtureClock(time);
                worker.cancelFenced(snapshot.attempts());
                yield ok(Representation.audit(snapshot));
            }
            default -> throw notFound();
        };
    }

    private Response expiries(HttpExchange exchange, String[] path) throws IOException {
        if (path.length != 4) {
            throw notFound();
        }
        method(exchange, "GET");
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        ExpiryCursor after = ExpiryCursor.parse(query.get("after"));
        int limit = query.containsKey("limit")
            ? (int) Form.parseNumber(query.get("limit"), "limit", 1, ExpiryLog.maxLimit())
            : ExpiryLog.defaultLimit();
        return ok(Representation.expiries(authority.expiries(after, limit)));
    }

    /** Parses a strict query string without repeating or unknown fields. */
    private static Map<String, String> query(String raw) {
        var values = new java.util.LinkedHashMap<String, String>();
        if (raw == null || raw.isEmpty()) {
            return values;
        }
        for (String entry : raw.split("&", -1)) {
            int equals = entry.indexOf('=');
            if (equals <= 0) {
                throw new IllegalArgumentException("malformed query");
            }
            String key = java.net.URLDecoder.decode(entry.substring(0, equals), StandardCharsets.UTF_8);
            String value = java.net.URLDecoder.decode(entry.substring(equals + 1), StandardCharsets.UTF_8);
            if (!Set.of("after", "limit").contains(key)) {
                throw new IllegalArgumentException("unexpected query field");
            }
            if (values.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("repeated query field: " + key);
            }
        }
        return values;
    }

    private static long id(String[] path) {
        if (path.length < 4) {
            throw notFound();
        }
        return Form.parseNumber(path[3], "id", 1, Long.MAX_VALUE);
    }

    private static void method(HttpExchange exchange, String expected) {
        if (!exchange.getRequestMethod().equals(expected)) {
            exchange.getResponseHeaders().set("Allow", expected);
            throw new WireFailure(405, "method_not_allowed", "expected " + expected);
        }
    }

    private static WireFailure notFound() {
        return new WireFailure(404, "not_found", "route was not found");
    }

    private static Response ok(Map<String, Object> body) {
        return new Response(200, body);
    }

    private static Response failure(int status, String code, String message) {
        return new Response(status, object("error", code, "message", message));
    }

    private static void write(HttpExchange exchange, Response reply) throws IOException {
        byte[] bytes = (Json.stringify(reply.body()) + "\n").getBytes(StandardCharsets.UTF_8);
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/json; charset=utf-8");
        headers.set("Cache-Control", "no-store");
        if (reply.status() == 401) {
            headers.set("WWW-Authenticate", "Bearer");
        }
        exchange.sendResponseHeaders(reply.status(), bytes.length);
        try (var body = exchange.getResponseBody()) {
            body.write(bytes);
        }
    }

    @Override
    public void close() {
        http.stop(0);
        requests.shutdownNow();
    }

    private record Response(int status, Map<String, Object> body) {
    }
}

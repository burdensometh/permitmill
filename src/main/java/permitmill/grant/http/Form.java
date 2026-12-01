package permitmill.grant.http;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class Form {
    private static final int MAX_BYTES = 8_192;
    private static final int MAX_FIELDS = 12;
    private final Map<String, String> entries;
    private final Map<String, List<String>> repeated;

    private Form(Map<String, String> entries, Map<String, List<String>> repeated) {
        this.entries = entries;
        this.repeated = repeated;
    }

    static Form read(HttpExchange exchange, Set<String> fields) throws IOException {
        return parse(exchange, fields, false);
    }

    static Form readRepeated(HttpExchange exchange, Set<String> fields) throws IOException {
        return parse(exchange, fields, true);
    }

    private static Form parse(HttpExchange exchange, Set<String> fields, boolean allowRepeats) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.split(";", 2)[0].strip().toLowerCase(Locale.ROOT)
                .equals("application/x-www-form-urlencoded")) {
            throw new WireFailure(415, "unsupported_media_type", "expected an URL-encoded form");
        }
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            throw new WireFailure(413, "body_too_large", "request body exceeds limit");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new IllegalArgumentException("request body is not UTF-8");
        }
        var entries = new LinkedHashMap<String, String>();
        var repeated = new LinkedHashMap<String, List<String>>();
        if (!text.isEmpty()) {
            for (String entry : text.split("&", -1)) {
                int equals = entry.indexOf('=');
                if (equals <= 0) {
                    throw new IllegalArgumentException("malformed form");
                }
                String key = URLDecoder.decode(entry.substring(0, equals), StandardCharsets.UTF_8);
                String value = URLDecoder.decode(entry.substring(equals + 1), StandardCharsets.UTF_8);
                if (!fields.contains(key)) {
                    throw new IllegalArgumentException("unexpected form field");
                }
                if (entries.containsKey(key)) {
                    if (!allowRepeats) {
                        throw new IllegalArgumentException("repeated field: " + key);
                    }
                    repeated.computeIfAbsent(key, ignored -> new ArrayList<>(List.of(entries.get(key)))).add(value);
                } else {
                    if (entries.size() == MAX_FIELDS) {
                        throw new IllegalArgumentException("malformed form");
                    }
                    entries.put(key, value);
                }
            }
        }
        return new Form(entries, repeated);
    }

    String required(String name) {
        String value = entries.get(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("missing field: " + name);
        }
        return value;
    }

    /** All values for a repeated field in request order; a single occurrence returns a one-element list. */
    List<String> values(String name) {
        List<String> values = repeated.get(name);
        if (values != null) {
            return List.copyOf(values);
        }
        String value = entries.get(name);
        return value == null ? List.of() : List.of(value);
    }

    long number(String name, long min, long max) {
        return parseNumber(required(name), name, min, max);
    }

    int optionalInt(String name, int fallback, int min, int max) {
        String value = entries.get(name);
        return value == null ? fallback : (int) parseNumber(value, name, min, max);
    }

    static long parseNumber(String value, String name, long min, long max) {
        try {
            if (!value.matches("-?(0|[1-9][0-9]{0,18})")) {
                throw new NumberFormatException();
            }
            long parsed = Long.parseLong(value);
            if (parsed < min || parsed > max) {
                throw new NumberFormatException();
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("numeric field out of range: " + name);
        }
    }
}

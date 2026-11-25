package permitmill.grant.http;

import java.util.LinkedHashMap;
import java.util.Map;

public final class Json {
    private Json() {
    }

    public static Map<String, Object> object(Object... pairs) {
        if (pairs.length % 2 != 0) {
            throw new IllegalArgumentException("expected key/value pairs");
        }
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }

    public static String stringify(Object value) {
        var output = new StringBuilder();
        append(output, value);
        return output.toString();
    }

    private static void append(StringBuilder output, Object value) {
        switch (value) {
            case null -> output.append("null");
            case String text -> string(output, text);
            case Boolean flag -> output.append(flag);
            case Integer number -> output.append(number);
            case Long number -> output.append(number);
            case Map<?, ?> map -> {
                output.append('{');
                boolean separator = false;
                for (var entry : map.entrySet()) {
                    if (separator) {
                        output.append(',');
                    }
                    string(output, (String) entry.getKey());
                    output.append(':');
                    append(output, entry.getValue());
                    separator = true;
                }
                output.append('}');
            }
            case Iterable<?> list -> {
                output.append('[');
                boolean separator = false;
                for (Object item : list) {
                    if (separator) {
                        output.append(',');
                    }
                    append(output, item);
                    separator = true;
                }
                output.append(']');
            }
            default -> throw new IllegalArgumentException("unsupported JSON value: " + value.getClass().getName());
        }
    }

    private static void string(StringBuilder output, String value) {
        output.append('"');
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            switch (character) {
                case '"' -> output.append("\\\"");
                case '\\' -> output.append("\\\\");
                case '\n' -> output.append("\\n");
                case '\r' -> output.append("\\r");
                case '\t' -> output.append("\\t");
                default -> {
                    if (character < 0x20 || Character.isSurrogate(character)) {
                        output.append(String.format("\\u%04x", (int) character));
                    } else {
                        output.append(character);
                    }
                }
            }
        }
        output.append('"');
    }
}

package permitmill.grant;

public final class ApiFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public enum Kind {
        NOT_FOUND, CONFLICT, LIMIT
    }

    private final Kind kind;

    public ApiFailure(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }

    public static ApiFailure notFound(String message) {
        return new ApiFailure(Kind.NOT_FOUND, message);
    }

    public static ApiFailure conflict(String message) {
        return new ApiFailure(Kind.CONFLICT, message);
    }

    public static ApiFailure limit(String message) {
        return new ApiFailure(Kind.LIMIT, message);
    }
}

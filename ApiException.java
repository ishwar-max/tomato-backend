package tomato;

/** Every API failure is one of these; Http turns it into the single error envelope. */
public class ApiException extends RuntimeException {
    public final int status;
    public final String code;
    public final Object details;

    public ApiException(int status, String code, String message, Object details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }
    public static ApiException bad(String m, Object details) { return new ApiException(400, "VALIDATION_ERROR", m, details); }
    public static ApiException notFound(String what) { return new ApiException(404, "NOT_FOUND", what + " not found", null); }
    public static ApiException forbidden(String m) { return new ApiException(403, "FORBIDDEN", m, null); }
    public static ApiException conflict(String code, String m, Object details) { return new ApiException(409, code, m, details); }
    public static ApiException unauth(String m) { return new ApiException(401, "UNAUTHENTICATED", m, null); }
}

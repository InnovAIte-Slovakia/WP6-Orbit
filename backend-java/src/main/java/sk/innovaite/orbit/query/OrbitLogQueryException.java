package sk.innovaite.orbit.query;

/** Invalid query parameters; mapped to HTTP 400. The message is safe to return to the caller. */
public class OrbitLogQueryException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public OrbitLogQueryException(String message) {
        super(message);
    }
}

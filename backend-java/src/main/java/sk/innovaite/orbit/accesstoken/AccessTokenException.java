package sk.innovaite.orbit.accesstoken;

import org.springframework.http.HttpStatus;

/**
 * Business error of the access token feature, mapped to an HTTP status by the controller.
 */
public class AccessTokenException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final HttpStatus status;

    public AccessTokenException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public AccessTokenException(HttpStatus status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public static AccessTokenException invalid(String message) {
        return new AccessTokenException(HttpStatus.BAD_REQUEST, message);
    }

    public static AccessTokenException conflict(String message) {
        return new AccessTokenException(HttpStatus.CONFLICT, message);
    }

    public static AccessTokenException notFound() {
        return new AccessTokenException(HttpStatus.NOT_FOUND, "Access token not found");
    }

    public static AccessTokenException storage(String message, Throwable cause) {
        return new AccessTokenException(HttpStatus.SERVICE_UNAVAILABLE, message, cause);
    }
}

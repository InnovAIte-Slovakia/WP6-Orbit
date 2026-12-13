package sk.innovaite.orbit.accesstoken;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import sk.innovaite.orbit.accesstoken.dto.AccessTokenDtos.CreateRequest;
import sk.innovaite.orbit.accesstoken.dto.AccessTokenDtos.IssuedTokenView;
import sk.innovaite.orbit.accesstoken.dto.AccessTokenDtos.Options;
import sk.innovaite.orbit.accesstoken.dto.AccessTokenDtos.RotateRequest;
import sk.innovaite.orbit.accesstoken.dto.AccessTokenDtos.ScopeOption;
import sk.innovaite.orbit.accesstoken.dto.AccessTokenDtos.TokenView;
import sk.innovaite.orbit.controller.dto.ErrorResponse;

import java.util.List;

/**
 * Self-service management of the caller's own personal access tokens.
 *
 * <p>Only reachable with a Keycloak login (a token can never manage tokens) and only exists when
 * Keycloak is configured. A token id that belongs to someone else answers 404.
 */
@RestController
@RequestMapping("/api/access-tokens")
@Tag(name = "Access Tokens", description = "Create, rotate and delete your personal access tokens")
@SecurityRequirement(name = "bearerAuth")
@ConditionalOnExpression("!'${spring.security.oauth2.resourceserver.jwt.jwk-set-uri:}'.isEmpty()"
        + " and '${orbit.access-tokens.enabled:true}'=='true'")
public class AccessTokenController {

    private final AccessTokenService service;

    public AccessTokenController(AccessTokenService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(summary = "List my access tokens", description = "Metadata only; the token value is never returned again.")
    public List<TokenView> list(@AuthenticationPrincipal Jwt jwt) {
        CurrentUser user = CurrentUser.from(jwt);
        return service.list(user.sub()).stream().map(this::view).toList();
    }

    @GetMapping("/options")
    @Operation(summary = "Limits and scopes available to me")
    public Options options(@AuthenticationPrincipal Jwt jwt) {
        CurrentUser user = CurrentUser.from(jwt);
        AccessTokenProperties p = service.getProperties();
        List<ScopeOption> scopes = service.allowedScopes(user.roles()).stream()
                .map(s -> new ScopeOption(s.getValue(), s.getDescription()))
                .toList();
        return new Options(p.getMaxLifetimeDays(), p.getDefaultLifetimeDays(), p.getMaxPerUser(),
                p.isUnlimitedLifetimeAllowed(), service.isPersistent(), service.isAvailable(), scopes);
    }

    @PostMapping
    @Operation(summary = "Create an access token",
            description = "The token value is returned once, in this response only.")
    public ResponseEntity<IssuedTokenView> create(@AuthenticationPrincipal Jwt jwt,
                                                  @Valid @RequestBody CreateRequest request) {
        CurrentUser user = CurrentUser.from(jwt);
        AccessTokenService.IssuedToken issued = service.create(user.sub(), user.username(), user.roles(),
                request.name(), request.scopes(), request.expiresInDays(), request.unlimited());
        return ResponseEntity.status(HttpStatus.CREATED).body(issuedView(issued));
    }

    @PostMapping("/{id}/rotate")
    @Operation(summary = "Rotate an access token",
            description = "Issues a new secret for the same token. The old secret stops working immediately.")
    public IssuedTokenView rotate(@AuthenticationPrincipal Jwt jwt, @PathVariable String id,
                                  @RequestBody(required = false) RotateRequest request) {
        CurrentUser user = CurrentUser.from(jwt);
        Integer days = request != null ? request.expiresInDays() : null;
        Boolean unlimited = request != null ? request.unlimited() : null;
        return issuedView(service.rotate(user.sub(), user.roles(), id, days, unlimited));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Delete an access token")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
        service.delete(CurrentUser.from(jwt).sub(), id);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(AccessTokenException.class)
    public ResponseEntity<ErrorResponse> handle(AccessTokenException e) {
        return ResponseEntity.status(e.getStatus()).body(ErrorResponse.of(e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e) {
        return ResponseEntity.badRequest().body(ErrorResponse.of("Name must be 3 to 60 characters"));
    }

    private TokenView view(AccessTokenRecord r) {
        return new TokenView(r.getId(), r.getName(), r.getDisplayPrefix(), r.getScopes(), r.getCreatedAt(),
                r.getExpiresAt(), r.getLastUsedAt(), r.getRotatedAt(), service.statusOf(r).name());
    }

    private IssuedTokenView issuedView(AccessTokenService.IssuedToken issued) {
        return new IssuedTokenView(view(issued.record()), issued.token());
    }
}

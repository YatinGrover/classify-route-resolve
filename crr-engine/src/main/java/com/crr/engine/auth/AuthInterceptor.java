package com.crr.engine.auth;

import com.crr.engine.api.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.UUID;

/**
 * Runs before every /v1/** request (registered in WebConfig).
 *
 *   1. Gives the request a traceId, returned in error bodies and the X-Trace-Id header.
 *   2. Reads "Authorization: Bearer &lt;token&gt;" and resolves it through {@link Identity}.
 *   3. Stores the accountId on the request. Controllers only ever trust this value, never an
 *      account typed into a URL, which is how one user can never read another's data.
 *
 * The role split the flow builder relies on: business users reach only /v1/admin/**, and
 * customers get 403 on /v1/admin/flows/** (they cannot change how the assistant answers).
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    /** Request attribute holding the signed-in account ID. */
    public static final String ACCOUNT_ID = "accountId";
    /** Request attribute holding the role: CUSTOMER or BUSINESS. */
    public static final String ROLE = "role";
    /** Request attribute holding the acting user's id: the account ID, or the staff id. */
    public static final String ACTOR = "actor";
    /** Request attribute holding the trace ID. */
    public static final String TRACE_ID = "traceId";

    private final Identity identity;

    public AuthInterceptor(Identity identity) {
        this.identity = identity;
    }

    private static ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", message, null);
    }

    /** Assigns a traceId and resolves the bearer token; throws 401 if it is missing or unknown. */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String traceId = UUID.randomUUID().toString();
        request.setAttribute(TRACE_ID, traceId);
        response.setHeader("X-Trace-Id", traceId);

        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw ApiException.unauthenticated();
        }
        String token = header.substring("Bearer ".length()).trim();
        Identity.Principal principal = identity.byToken(token).orElseThrow(ApiException::unauthenticated);
        String path = request.getRequestURI();
        if (principal.business() && !path.startsWith("/v1/admin")) {
            throw forbidden("Business users can only use the admin APIs");
        }
        if (!principal.business() && path.startsWith("/v1/admin/flows")) {
            throw forbidden("Only business users can change how the assistant answers");
        }
        request.setAttribute(ROLE, principal.role());
        request.setAttribute(ACTOR, principal.id());
        request.setAttribute(ACCOUNT_ID, principal.accountId());
        return true;
    }
}

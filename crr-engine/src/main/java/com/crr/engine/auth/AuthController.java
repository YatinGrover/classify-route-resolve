package com.crr.engine.auth;

import com.crr.engine.api.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Sign-in and "who am I". Login is the only /v1/auth call that works without a token (WebConfig). */
@RestController
@RequestMapping("/v1")
public class AuthController {

    /** The login form's JSON body. */
    public record LoginRequest(String username, String password) {
    }

    private final Identity identity;

    public AuthController(Identity identity) {
        this.identity = identity;
    }

    /** POST /v1/auth/login { username, password } → { token, role, name, accountId }. */
    @PostMapping("/auth/login")
    public Map<String, String> login(@RequestBody LoginRequest request) {
        Identity.Principal p = identity.login(request.username(), request.password())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "BAD_CREDENTIALS",
                        "Wrong username or password", null));
        return Map.of("token", p.token(), "role", p.role(), "name", p.name(), "accountId", p.accountId());
    }

    /** GET /v1/me: the signed-in customer. Business users get 403 here (AuthInterceptor). */
    @GetMapping("/me")
    public Map<String, String> me(@RequestAttribute(AuthInterceptor.ACCOUNT_ID) String accountId) {
        Identity.Principal p = identity.customers().stream().filter(c -> c.accountId().equals(accountId)).findFirst()
                .orElseThrow(ApiException::unauthenticated);
        return Map.of("accountId", p.accountId(), "name", p.name(), "role", p.role());
    }
}

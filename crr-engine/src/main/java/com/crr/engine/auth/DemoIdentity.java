package com.crr.engine.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Demo sign-in: users come from {@code classpath:crr/users.json}, every one shares the password
 * {@code crr.auth.password}, and a user's token is the fixed string {@code token-<username>}.
 * Registered by CrrAutoConfiguration only when the domain brings no Identity of its own.
 *
 * <pre>
 *   [{"username": "yatin", "name": "Yatin", "accountId": "ACC1001"},
 *    {"username": "admin", "name": "Business admin", "role": "BUSINESS"}]
 * </pre>
 */
public class DemoIdentity implements Identity {

    /** One entry of users.json. Role defaults to CUSTOMER. */
    record User(String username, String name, String accountId, String role) {
    }

    private final Map<String, Principal> byUsername = new LinkedHashMap<>();
    private final Map<String, Principal> byToken = new LinkedHashMap<>();
    private final String password;

    public DemoIdentity(ObjectMapper json, @Value("${crr.auth.password:1234}") String password) {
        this.password = password;
        try {
            List<User> users = json.readValue(new ClassPathResource("crr/users.json").getInputStream(), new TypeReference<>() {
            });
            for (User u : users) {
                String role = u.role() == null ? ROLE_CUSTOMER : u.role();
                String id = ROLE_BUSINESS.equals(role) ? "STAFF-" + u.username() : u.accountId();
                // A business user's accountId matches no customer account, so customer data stays out of reach.
                Principal p = new Principal(id, id, role, u.name(), "token-" + u.username());
                byUsername.put(u.username().toLowerCase(Locale.ROOT), p);
                byToken.put(p.token(), p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read crr/users.json", e);
        }
    }

    @Override
    public Optional<Principal> byToken(String token) {
        return Optional.ofNullable(byToken.get(token));
    }

    @Override
    public Optional<Principal> login(String username, String password) {
        if (username == null || !this.password.equals(password)) {
            return Optional.empty();
        }
        return Optional.ofNullable(byUsername.get(username.trim().toLowerCase(Locale.ROOT)));
    }

    @Override
    public List<Principal> customers() {
        return byUsername.values().stream().filter(p -> !p.business()).toList();
    }
}

package com.crr.engine.auth;

import java.util.List;
import java.util.Optional;

/**
 * Who is signed in. The engine only needs three things from a domain's identity system: turn a
 * bearer token into a principal, sign a demo user in, and list the demo customers the flow
 * builder's "Try it" can run against.
 *
 * The default ({@link DemoIdentity}) reads demo users from {@code crr/users.json}; a real
 * deployment replaces this bean with its own SSO or token check.
 */
public interface Identity {

    String ROLE_CUSTOMER = "CUSTOMER";
    String ROLE_BUSINESS = "BUSINESS";

    /**
     * A signed-in user. Customers act as {@code accountId}; business users only reach the admin
     * APIs, and their accountId matches no customer account.
     */
    record Principal(String id, String accountId, String role, String name, String token) {

        public boolean business() {
            return ROLE_BUSINESS.equals(role);
        }
    }

    Optional<Principal> byToken(String token);

    /** Signs a user in; empty when the username or password is wrong. */
    Optional<Principal> login(String username, String password);

    /** The demo customers, for the flow builder's "Try it". */
    List<Principal> customers();
}

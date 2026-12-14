package vn.edu.sales.api.system;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.support.MemberAApiTestSupport;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TokenBlacklistAndRevocationApiIntegrationTest extends MemberAApiTestSupport {

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    @Test
    void logoutBlacklistsOnlyCurrentTokenWhileOtherSessionRemainsActive() throws Exception {
        createUser("logout-multi@example.test", Role.CUSTOMER);
        String deviceA = login("logout-multi@example.test", ORIGINAL);
        String deviceB = login("logout-multi@example.test", ORIGINAL);

        mvc.perform(get("/api/users/me").header("Authorization", bearer(deviceA))).andExpect(status().isOk());
        mvc.perform(get("/api/users/me").header("Authorization", bearer(deviceB))).andExpect(status().isOk());

        mvc.perform(post("/api/auth/logout").header("Authorization", bearer(deviceA)))
                .andExpect(status().isNoContent());

        // Token A is immediately rejected (blacklisted).
        var rejected = mvc.perform(get("/api/users/me").header("Authorization", bearer(deviceA)))
                .andExpect(status().isUnauthorized()).andReturn();
        assertError(rejected, 401, "UNAUTHORIZED", "/api/users/me");

        // Re-using logged-out token on logout itself is rejected.
        mvc.perform(post("/api/auth/logout").header("Authorization", bearer(deviceA)))
                .andExpect(status().isUnauthorized());

        // Device B's token still works.
        mvc.perform(get("/api/users/me").header("Authorization", bearer(deviceB)))
                .andExpect(status().isOk());
    }

    @Test
    void logoutAndRevokeAllRequireAuthentication() throws Exception {
        var logoutResult = mvc.perform(post("/api/auth/logout"))
                .andExpect(status().isUnauthorized()).andReturn();
        assertError(logoutResult, 401, "UNAUTHORIZED", "/api/auth/logout");

        var revokeAllResult = mvc.perform(post("/api/auth/revoke-all"))
                .andExpect(status().isUnauthorized()).andReturn();
        assertError(revokeAllResult, 401, "UNAUTHORIZED", "/api/auth/revoke-all");
    }

    @Test
    void revokeAllInvalidatesEverySessionAcrossDevicesAndAllowsFreshLogin() throws Exception {
        createUser("revoke-all@example.test", Role.CUSTOMER);
        String session1 = login("revoke-all@example.test", ORIGINAL);
        String session2 = login("revoke-all@example.test", ORIGINAL);

        mvc.perform(post("/api/auth/revoke-all").header("Authorization", bearer(session1)))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/users/me").header("Authorization", bearer(session1)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/users/me").header("Authorization", bearer(session2)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/cart").header("Authorization", bearer(session2)))
                .andExpect(status().isUnauthorized());

        String fresh = login("revoke-all@example.test", ORIGINAL);
        mvc.perform(get("/api/users/me").header("Authorization", bearer(fresh)))
                .andExpect(status().isOk());
    }

    @Test
    void adminCanForceRevokeAllTokensOfTargetUserWithoutLockingAccount() throws Exception {
        createUser("admin-revoker@example.test", Role.ADMIN);
        Long targetId = createUser("revoke-target@example.test", Role.CUSTOMER);
        String adminToken = login("admin-revoker@example.test", ORIGINAL);
        String targetSession1 = login("revoke-target@example.test", ORIGINAL);
        String targetSession2 = login("revoke-target@example.test", ORIGINAL);

        mvc.perform(post("/api/admin/users/{id}/revoke-tokens", targetId)
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/users/me").header("Authorization", bearer(targetSession1)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/cart").header("Authorization", bearer(targetSession2)))
                .andExpect(status().isUnauthorized());

        // Account is not locked: user can sign in again and get a working token.
        String freshTargetToken = login("revoke-target@example.test", ORIGINAL);
        mvc.perform(get("/api/users/me").header("Authorization", bearer(freshTargetToken)))
                .andExpect(status().isOk());
    }

    @Test
    void nonAdminCannotForceRevokeAnotherUsersTokensAndUnknownTargetReturns404() throws Exception {
        createUser("admin-revoker2@example.test", Role.ADMIN);
        createUser("staff-revoker@example.test", Role.STAFF);
        Long customerId = createUser("customer-revokee@example.test", Role.CUSTOMER);

        String adminToken = login("admin-revoker2@example.test", ORIGINAL);
        String staffToken = login("staff-revoker@example.test", ORIGINAL);
        String customerToken = login("customer-revokee@example.test", ORIGINAL);

        mvc.perform(post("/api/admin/users/{id}/revoke-tokens", customerId))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/users/{id}/revoke-tokens", customerId)
                        .header("Authorization", bearer(customerToken)))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/users/{id}/revoke-tokens", customerId)
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/users/{id}/revoke-tokens", 999_999L)
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isNotFound());

        // Customer's token was untouched.
        mvc.perform(get("/api/users/me").header("Authorization", bearer(customerToken)))
                .andExpect(status().isOk());
    }
}

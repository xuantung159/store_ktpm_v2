package vn.edu.sales.api.system;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.support.MemberAApiTestSupport;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Admin lock/unlock with the cache off (the Phase 1 wiring). Each test uses its own accounts. */
class AdminUserStatusApiIntegrationTest extends MemberAApiTestSupport {
    private static final String LOCKED = "{\"status\":\"LOCKED\"}";
    private static final String ACTIVE = "{\"status\":\"ACTIVE\"}";

    private String bearer(String token) {
        return "Bearer " + token;
    }

    private void changeStatus(String adminToken, Long id, String body, int expected) throws Exception {
        mvc.perform(patch("/api/admin/users/{id}/status", id).header("Authorization", bearer(adminToken))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().is(expected));
    }

    @Test
    void lockingRejectsTheOldTokenAtOnceAndUnlockingDoesNotReviveIt() throws Exception {
        createUser("admin-lock-1@example.test", Role.ADMIN);
        Long targetId = createUser("lock-target-1@example.test", Role.CUSTOMER);
        String admin = login("admin-lock-1@example.test", ORIGINAL);
        String target = login("lock-target-1@example.test", ORIGINAL);
        mvc.perform(get("/api/users/me").header("Authorization", bearer(target))).andExpect(status().isOk());

        mvc.perform(patch("/api/admin/users/{id}/status", targetId).header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON).content(LOCKED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("LOCKED"))
                .andExpect(jsonPath("$.email").value("lock-target-1@example.test"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist());

        mvc.perform(get("/api/users/me").header("Authorization", bearer(target))).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("email", "lock-target-1@example.test", "password", ORIGINAL))))
                .andExpect(status().isUnauthorized());

        changeStatus(admin, targetId, ACTIVE, 200);

        mvc.perform(get("/api/users/me").header("Authorization", bearer(target))).andExpect(status().isUnauthorized());
        String fresh = login("lock-target-1@example.test", ORIGINAL);
        mvc.perform(get("/api/users/me").header("Authorization", bearer(fresh))).andExpect(status().isOk());
    }

    @Test
    void settingTheCurrentStatusAgainIsHarmless() throws Exception {
        createUser("admin-lock-2@example.test", Role.ADMIN);
        Long targetId = createUser("lock-target-2@example.test", Role.CUSTOMER);
        String admin = login("admin-lock-2@example.test", ORIGINAL);
        String target = login("lock-target-2@example.test", ORIGINAL);

        changeStatus(admin, targetId, ACTIVE, 200);

        mvc.perform(get("/api/users/me").header("Authorization", bearer(target))).andExpect(status().isOk());
    }

    @Test
    void anAdministratorCannotLockThemselves() throws Exception {
        Long adminId = createUser("admin-lock-3@example.test", Role.ADMIN);
        String admin = login("admin-lock-3@example.test", ORIGINAL);

        var result = mvc.perform(patch("/api/admin/users/{id}/status", adminId).header("Authorization", bearer(admin))
                .contentType(MediaType.APPLICATION_JSON).content(LOCKED)).andExpect(status().isConflict()).andReturn();

        assertError(result, 409, "BUSINESS_CONFLICT", "/api/admin/users/" + adminId + "/status");
        mvc.perform(get("/api/users/me").header("Authorization", bearer(admin))).andExpect(status().isOk());
    }

    @Test
    void onlyAdministratorsMayChangeStatusAndInputIsValidated() throws Exception {
        createUser("admin-lock-4@example.test", Role.ADMIN);
        Long customerId = createUser("lock-target-4@example.test", Role.CUSTOMER);
        String admin = login("admin-lock-4@example.test", ORIGINAL);
        String customer = login("lock-target-4@example.test", ORIGINAL);

        mvc.perform(patch("/api/admin/users/{id}/status", customerId).contentType(MediaType.APPLICATION_JSON)
                .content(LOCKED)).andExpect(status().isUnauthorized());
        changeStatus(customer, customerId, LOCKED, 403);
        changeStatus(admin, 999_999L, LOCKED, 404);
        changeStatus(admin, customerId, "{\"status\":\"FROZEN\"}", 400);
        changeStatus(admin, customerId, "{}", 400);

        mvc.perform(get("/api/users/me").header("Authorization", bearer(customer))).andExpect(status().isOk());
        assertThat(users.findById(customerId).orElseThrow().status().name()).isEqualTo("ACTIVE");
    }
}
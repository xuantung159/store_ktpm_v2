package vn.edu.sales.api.system;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.support.MemberAApiTestSupport;

import java.util.Map;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RbacAuthorizationApiIntegrationTest extends MemberAApiTestSupport {

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    @Test
    void meReturnsExactRolesAndPermissionsForCustomerStaffAndAdmin() throws Exception {
        createUser("rbac-customer@example.test", Role.CUSTOMER);
        createUser("rbac-staff@example.test", Role.STAFF);
        createUser("rbac-admin@example.test", Role.ADMIN);

        String customerToken = login("rbac-customer@example.test", ORIGINAL);
        String staffToken = login("rbac-staff@example.test", ORIGINAL);
        String adminToken = login("rbac-admin@example.test", ORIGINAL);

        mvc.perform(get("/api/users/me").header("Authorization", bearer(customerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles", containsInAnyOrder("CUSTOMER")))
                .andExpect(jsonPath("$.permissions", hasItem("CART_MANAGE")))
                .andExpect(jsonPath("$.permissions", hasItem("TOKEN_REVOKE_SELF")))
                .andExpect(jsonPath("$.permissions", not(hasItem("PRODUCT_WRITE"))));

        mvc.perform(get("/api/users/me").header("Authorization", bearer(staffToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles", containsInAnyOrder("STAFF")))
                .andExpect(jsonPath("$.permissions", hasItem("PRODUCT_WRITE")))
                .andExpect(jsonPath("$.permissions", hasItem("ORDER_UPDATE_STATUS")))
                .andExpect(jsonPath("$.permissions", hasItem("INVENTORY_ADJUST")))
                .andExpect(jsonPath("$.permissions", not(hasItem("USER_ROLE_WRITE"))))
                .andExpect(jsonPath("$.permissions", not(hasItem("CART_MANAGE"))));

        mvc.perform(get("/api/users/me").header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles", containsInAnyOrder("ADMIN")))
                .andExpect(jsonPath("$.permissions", hasItem("USER_ROLE_WRITE")))
                .andExpect(jsonPath("$.permissions", hasItem("USER_STATUS_WRITE")))
                .andExpect(jsonPath("$.permissions", hasItem("USER_TOKEN_REVOKE")))
                .andExpect(jsonPath("$.permissions", hasItem("SYSTEM_MONITOR")))
                .andExpect(jsonPath("$.permissions", not(hasItem("CART_MANAGE"))));
    }

    @Test
    void staffCanManageCatalogInventoryAndOrdersButCannotManageUsersActuatorOrCustomerCart() throws Exception {
        createUser("staff-ops@example.test", Role.STAFF);
        Long customerId = createUser("staff-cust@example.test", Role.CUSTOMER);
        String staffToken = login("staff-ops@example.test", ORIGINAL);
        String customerToken = login("staff-cust@example.test", ORIGINAL);

        // Staff CAN create, update, stock-adjust, and view inventory for products.
        var createdProduct = mvc.perform(post("/api/products")
                        .header("Authorization", bearer(staffToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of(
                                "sku", "RBAC-STAFF-001", "name", "Staff Product",
                                "description", "Created by staff", "price", 100000, "stockQuantity", 10))))
                .andExpect(status().isCreated()).andReturn();
        long productId = payload(createdProduct).get("id").asLong();

        mvc.perform(put("/api/products/{id}", productId)
                        .header("Authorization", bearer(staffToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of(
                                "name", "Staff Product Updated", "description", "Updated",
                                "price", 110000, "stockQuantity", 10))))
                .andExpect(status().isOk());

        mvc.perform(post("/api/admin/products/{productId}/inventory/adjustments", productId)
                        .header("Authorization", bearer(staffToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("quantityChange", 5, "note", "Restock by staff"))))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/admin/products/{productId}/inventory", productId)
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isOk());

        // Customer places an order; Staff CAN inspect and advance order status.
        var createdOrder = mvc.perform(post("/api/orders")
                        .header("Authorization", bearer(customerToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of(
                                "recipientName", "Khach", "recipientPhone", "0901234567",
                                "shippingAddress", "123 Le Loi",
                                "items", java.util.List.of(Map.of("productId", productId, "quantity", 2))))))
                .andExpect(status().isCreated()).andReturn();
        long orderId = payload(createdOrder).get("id").asLong();

        mvc.perform(get("/api/admin/orders").header("Authorization", bearer(staffToken)))
                .andExpect(status().isOk());
        mvc.perform(patch("/api/admin/orders/{id}/status", orderId)
                        .header("Authorization", bearer(staffToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CONFIRMED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        // Staff CANNOT administer users, roles, revoke others' tokens, view actuator, or use customer cart/orders.
        mvc.perform(patch("/api/admin/users/{id}/status", customerId)
                        .header("Authorization", bearer(staffToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"LOCKED\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/admin/users/{id}/role", customerId)
                        .header("Authorization", bearer(staffToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/users/{id}/revoke-tokens", customerId)
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/actuator/circuitbreakers").header("Authorization", bearer(staffToken)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/cart").header("Authorization", bearer(staffToken)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/orders/me").header("Authorization", bearer(staffToken)))
                .andExpect(status().isForbidden());

        // Staff CAN soft-delete product.
        mvc.perform(delete("/api/products/{id}", productId).header("Authorization", bearer(staffToken)))
                .andExpect(status().isNoContent());
    }

    @Test
    void adminChangingUserRoleRevokesOldTokensAndAppliesNewPermissionsImmediately() throws Exception {
        Long adminId = createUser("rbac-role-admin@example.test", Role.ADMIN);
        Long targetId = createUser("rbac-promoted@example.test", Role.CUSTOMER);
        String adminToken = login("rbac-role-admin@example.test", ORIGINAL);
        String oldCustomerToken = login("rbac-promoted@example.test", ORIGINAL);

        // Before promotion: customer cannot access admin orders.
        mvc.perform(get("/api/admin/orders").header("Authorization", bearer(oldCustomerToken)))
                .andExpect(status().isForbidden());

        // Admin promotes CUSTOMER -> STAFF.
        mvc.perform(patch("/api/admin/users/{id}/role", targetId)
                        .header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"STAFF\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("STAFF"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist());

        // Old token is revoked immediately due to tokenVersion increment.
        mvc.perform(get("/api/users/me").header("Authorization", bearer(oldCustomerToken)))
                .andExpect(status().isUnauthorized());

        // Fresh login receives STAFF permissions.
        String staffToken = login("rbac-promoted@example.test", ORIGINAL);
        mvc.perform(get("/api/admin/orders").header("Authorization", bearer(staffToken)))
                .andExpect(status().isOk());
        mvc.perform(get("/api/cart").header("Authorization", bearer(staffToken)))
                .andExpect(status().isForbidden());

        // Admin demotes STAFF -> CUSTOMER: staffToken is immediately revoked.
        mvc.perform(patch("/api/admin/users/{id}/role", targetId)
                        .header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"CUSTOMER\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("CUSTOMER"));

        mvc.perform(get("/api/admin/orders").header("Authorization", bearer(staffToken)))
                .andExpect(status().isUnauthorized());

        // Admin cannot change their own role (409).
        var selfResult = mvc.perform(patch("/api/admin/users/{id}/role", adminId)
                        .header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"STAFF\"}"))
                .andExpect(status().isConflict()).andReturn();
        assertError(selfResult, 409, "BUSINESS_CONFLICT", "/api/admin/users/" + adminId + "/role");
    }
}

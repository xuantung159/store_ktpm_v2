package vn.edu.sales.domain.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RolePermissionsTest {
    @Test
    void customerHasShoppingAndSelfAccountPermissionsOnly() {
        assertThat(RolePermissions.of(Role.CUSTOMER)).containsExactlyInAnyOrder(
                Permission.ACCOUNT_READ,
                Permission.ACCOUNT_CHANGE_PASSWORD,
                Permission.TOKEN_REVOKE_SELF,
                Permission.CART_MANAGE,
                Permission.ORDER_CREATE,
                Permission.ORDER_READ_OWN,
                Permission.ORDER_CANCEL_OWN,
                Permission.ORDER_PAY_OWN
        );
        assertThat(RolePermissions.hasPermission(Role.CUSTOMER, Permission.PRODUCT_WRITE)).isFalse();
        assertThat(RolePermissions.hasPermission(Role.CUSTOMER, Permission.USER_ROLE_WRITE)).isFalse();
    }

    @Test
    void staffCanManageCatalogInventoryAndOrdersButNotUsersOrSystemOrCustomerCart() {
        assertThat(RolePermissions.of(Role.STAFF)).containsExactlyInAnyOrder(
                Permission.ACCOUNT_READ,
                Permission.ACCOUNT_CHANGE_PASSWORD,
                Permission.TOKEN_REVOKE_SELF,
                Permission.PRODUCT_WRITE,
                Permission.INVENTORY_READ,
                Permission.INVENTORY_ADJUST,
                Permission.ORDER_READ_ALL,
                Permission.ORDER_UPDATE_STATUS
        );
        assertThat(RolePermissions.hasPermission(Role.STAFF, Permission.USER_STATUS_WRITE)).isFalse();
        assertThat(RolePermissions.hasPermission(Role.STAFF, Permission.USER_ROLE_WRITE)).isFalse();
        assertThat(RolePermissions.hasPermission(Role.STAFF, Permission.USER_TOKEN_REVOKE)).isFalse();
        assertThat(RolePermissions.hasPermission(Role.STAFF, Permission.SYSTEM_MONITOR)).isFalse();
        assertThat(RolePermissions.hasPermission(Role.STAFF, Permission.CART_MANAGE)).isFalse();
    }

    @Test
    void adminHasAllStaffAndUserAdminAndSystemPermissionsWithoutCustomerCartPermissions() {
        assertThat(RolePermissions.of(Role.ADMIN)).containsAll(RolePermissions.of(Role.STAFF));
        assertThat(RolePermissions.of(Role.ADMIN)).contains(
                Permission.USER_STATUS_WRITE,
                Permission.USER_ROLE_WRITE,
                Permission.USER_TOKEN_REVOKE,
                Permission.SYSTEM_MONITOR
        );
        assertThat(RolePermissions.hasPermission(Role.ADMIN, Permission.CART_MANAGE)).isFalse();
        assertThat(RolePermissions.hasPermission(Role.ADMIN, Permission.ORDER_CREATE)).isFalse();
    }

    @Test
    void nullInputsReturnEmptyOrFalse() {
        assertThat(RolePermissions.of(null)).isEmpty();
        assertThat(RolePermissions.hasPermission(null, Permission.ACCOUNT_READ)).isFalse();
        assertThat(RolePermissions.hasPermission(Role.ADMIN, null)).isFalse();
    }
}

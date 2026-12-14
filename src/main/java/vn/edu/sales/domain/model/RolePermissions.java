package vn.edu.sales.domain.model;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Maps each {@link Role} to its granted {@link Permission} set (RBAC policy matrix).
 */
public final class RolePermissions {
    private static final Map<Role, Set<Permission>> MATRIX;

    static {
        EnumMap<Role, Set<Permission>> map = new EnumMap<>(Role.class);
        map.put(Role.CUSTOMER, Collections.unmodifiableSet(EnumSet.of(
                Permission.ACCOUNT_READ,
                Permission.ACCOUNT_CHANGE_PASSWORD,
                Permission.TOKEN_REVOKE_SELF,
                Permission.CART_MANAGE,
                Permission.ORDER_CREATE,
                Permission.ORDER_READ_OWN,
                Permission.ORDER_CANCEL_OWN,
                Permission.ORDER_PAY_OWN
        )));
        map.put(Role.STAFF, Collections.unmodifiableSet(EnumSet.of(
                Permission.ACCOUNT_READ,
                Permission.ACCOUNT_CHANGE_PASSWORD,
                Permission.TOKEN_REVOKE_SELF,
                Permission.PRODUCT_WRITE,
                Permission.INVENTORY_READ,
                Permission.INVENTORY_ADJUST,
                Permission.ORDER_READ_ALL,
                Permission.ORDER_UPDATE_STATUS
        )));
        map.put(Role.ADMIN, Collections.unmodifiableSet(EnumSet.of(
                Permission.ACCOUNT_READ,
                Permission.ACCOUNT_CHANGE_PASSWORD,
                Permission.TOKEN_REVOKE_SELF,
                Permission.PRODUCT_WRITE,
                Permission.INVENTORY_READ,
                Permission.INVENTORY_ADJUST,
                Permission.ORDER_READ_ALL,
                Permission.ORDER_UPDATE_STATUS,
                Permission.USER_STATUS_WRITE,
                Permission.USER_ROLE_WRITE,
                Permission.USER_TOKEN_REVOKE,
                Permission.SYSTEM_MONITOR
        )));
        MATRIX = Collections.unmodifiableMap(map);
    }

    private RolePermissions() {
    }

    public static Set<Permission> of(Role role) {
        if (role == null) {
            return Set.of();
        }
        return MATRIX.getOrDefault(role, Set.of());
    }

    public static boolean hasPermission(Role role, Permission permission) {
        if (role == null || permission == null) {
            return false;
        }
        return of(role).contains(permission);
    }
}

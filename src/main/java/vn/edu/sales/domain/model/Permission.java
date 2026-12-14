package vn.edu.sales.domain.model;

/**
 * Fine-grained permissions enforced across both HTTP endpoints and application services.
 */
public enum Permission {
    ACCOUNT_READ,
    ACCOUNT_CHANGE_PASSWORD,
    TOKEN_REVOKE_SELF,
    CART_MANAGE,
    ORDER_CREATE,
    ORDER_READ_OWN,
    ORDER_CANCEL_OWN,
    ORDER_PAY_OWN,
    PRODUCT_WRITE,
    INVENTORY_READ,
    INVENTORY_ADJUST,
    ORDER_READ_ALL,
    ORDER_UPDATE_STATUS,
    USER_STATUS_WRITE,
    USER_ROLE_WRITE,
    USER_TOKEN_REVOKE,
    SYSTEM_MONITOR
}

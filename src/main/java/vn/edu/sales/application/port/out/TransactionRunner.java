package vn.edu.sales.application.port.out;

import java.util.function.Supplier;

public interface TransactionRunner {
    <T> T execute(Supplier<T> work);
    /** Transaction READ COMMITTED (job nền: tránh gap lock chặn checkout). */
    default <T> T executeReadCommitted(Supplier<T> work) {
        return execute(work);
    }
}

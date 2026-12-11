package vn.edu.sales.infrastructure.persistence;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import vn.edu.sales.application.port.out.TransactionRunner;

import java.util.function.Supplier;

@Component
public class SpringTransactionRunner implements TransactionRunner {
    private final TransactionTemplate transactionTemplate;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public SpringTransactionRunner(TransactionTemplate transactionTemplate) {
        this(transactionTemplate, DatabaseCircuitBreakerGuard.noop());
    }

    @Autowired
    public SpringTransactionRunner(TransactionTemplate transactionTemplate, DatabaseCircuitBreakerGuard dbGuard) {
        this.transactionTemplate = transactionTemplate;
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public <T> T execute(Supplier<T> work) {
        return dbGuard.execute(() -> transactionTemplate.execute(status -> work.get()));
    }
}

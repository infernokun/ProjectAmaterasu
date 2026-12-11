package com.infernokun.amaterasu.services.entity.lab;

import org.springframework.boot.autoconfigure.transaction.TransactionManagerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;

/**
 * Code that runs without a transaction (NOT_SUPPORTED, SUPPORTS) also runs without a bound entity manager. With
 * Spring's default, such a scope keeps one entity manager for its whole length, and that holds its database
 * connection from its first query to the end: through every server call a lab action makes. Now each query outside a
 * transaction gets its own entity manager and gives the connection back at once.
 */
@Configuration
public class LabActionTransactions {
    @Bean
    TransactionManagerCustomizer<AbstractPlatformTransactionManager> synchronizeOnlyRealTransactions() {
        return manager -> manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_ON_ACTUAL_TRANSACTION);
    }
}

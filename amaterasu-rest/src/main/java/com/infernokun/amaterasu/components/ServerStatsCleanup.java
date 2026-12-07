package com.infernokun.amaterasu.components;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.orm.jpa.EntityManagerFactoryDependsOnPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * A server has one stats row. Older databases may hold two for a server, which broke loading
 * servers and kept Hibernate from adding the unique key on remote_server_id. This runs before
 * Hibernate updates the schema (the entity manager factory depends on it) and keeps each server's
 * newest row, so the key is created on the same start. Later starts find nothing to remove.
 */
@Slf4j
@Component(ServerStatsCleanup.NAME)
@RequiredArgsConstructor
public class ServerStatsCleanup implements InitializingBean {
    static final String NAME = "serverStatsCleanup";

    private final JdbcTemplate jdbc;

    @Bean
    static EntityManagerFactoryDependsOnPostProcessor serverStatsCleanupFirst() {
        return new EntityManagerFactoryDependsOnPostProcessor(NAME);
    }

    @Override
    public void afterPropertiesSet() {
        removeDuplicateStats();
    }

    public int removeDuplicateStats() {
        Integer tables = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE LOWER(table_name) = 'remote_server_stats'", Integer.class);
        if (tables == null || tables == 0) {
            return 0;
        }
        int removed = jdbc.update("DELETE FROM remote_server_stats WHERE id IN (SELECT id FROM ("
                + "SELECT id, ROW_NUMBER() OVER (PARTITION BY remote_server_id"
                + " ORDER BY updated_at DESC NULLS LAST, created_at DESC NULLS LAST, id DESC) AS n"
                + " FROM remote_server_stats WHERE remote_server_id IS NOT NULL) ranked WHERE n > 1)");
        if (removed > 0) {
            log.warn("Removed {} duplicate server stats rows, keeping each server's newest", removed);
        }
        return removed;
    }
}

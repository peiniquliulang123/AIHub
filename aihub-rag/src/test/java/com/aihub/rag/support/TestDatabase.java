package com.aihub.rag.support;

import java.util.UUID;

import com.aihub.rag.store.JdbcRecordStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** An isolated SQL database per fixture; production always uses configured PostgreSQL. */
public final class TestDatabase {
    private TestDatabase() { }

    public static JdbcTemplate jdbc() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        source.setUser("sa");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql"),
                new ClassPathResource("memory-schema.sql")).execute(source);
        return new JdbcTemplate(source);
    }

    public static JdbcRecordStore records() {
        return new JdbcRecordStore(jdbc(), new ObjectMapper().findAndRegisterModules());
    }
}

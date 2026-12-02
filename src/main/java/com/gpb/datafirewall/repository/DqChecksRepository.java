package com.gpb.datafirewall.repository;

import com.gpb.datafirewall.model.DqChecks;

import java.util.List;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class DqChecksRepository {

    private static final Pattern SCHEMA_NAME = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    private final JdbcTemplate jdbcTemplate;

    public DqChecksRepository(
            @Qualifier("jdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<DqChecks> findAll() {
        return findAll("datafirewall");
    }

    public List<DqChecks> findAll(String databaseSchema) {
        if (databaseSchema == null || !SCHEMA_NAME.matcher(databaseSchema).matches()) {
            throw new IllegalArgumentException("Invalid databaseSchema");
        }
        String sql = """
            SELECT c.id, c.sql_query
            FROM "%s".dqchecks c
            WHERE status = 'enabled'
            """.formatted(databaseSchema);

        return jdbcTemplate.query(sql, (rs, rowNum) -> new DqChecks(
            rs.getObject("id", Integer.class),
            rs.getString("sql_query")
        ));
    }
}

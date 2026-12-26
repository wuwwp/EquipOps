package com.equipops.wp1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * WP1 compatibility probe only: verifies the MyBatis-Plus starter, XML
 * mapping, and mixed Spring transaction behavior against a real MySQL 8.4
 * instance. It does not modify production code or business tables.
 *
 * <p>Set WP1_MYSQL_JDBC_URL (and optionally WP1_MYSQL_USER /
 * WP1_MYSQL_PASSWORD) to a disposable MySQL 8.4 database to run it.
 */
@EnabledIfEnvironmentVariable(named = "WP1_MYSQL_JDBC_URL", matches = ".+")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "JWT_SECRET=wp1-probe-jwt-secret-at-least-32-bytes-long")
class Wp1MyBatisCompatibilityTest {

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("WP1_MYSQL_JDBC_URL"));
        registry.add("spring.datasource.username", () -> envOrDefault("WP1_MYSQL_USER", "equipops"));
        registry.add("spring.datasource.password", () -> envOrDefault("WP1_MYSQL_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
    }

    private static String envOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    @Autowired
    private Wp1ProbeMapper mapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SqlSessionFactory sqlSessionFactory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void prepareProbeTables() {
        jdbcTemplate.execute("create table if not exists wp1_probe ("
                + "id bigint not null auto_increment, "
                + "label varchar(64) not null, "
                + "primary key (id))");
        jdbcTemplate.execute("create table if not exists wp1_audit_probe ("
                + "id bigint not null auto_increment, "
                + "note varchar(64) not null, "
                + "primary key (id))");
        jdbcTemplate.update("delete from wp1_probe");
        jdbcTemplate.update("delete from wp1_audit_probe");
    }

    @Test
    void mapperInjectionMyBatisPlusCrudAndXmlMappingWork() {
        assertThat(sqlSessionFactory).isNotNull();

        Wp1ProbeRecord first = new Wp1ProbeRecord();
        first.setLabel("alpha");
        assertThat(mapper.insert(first)).isEqualTo(1);
        assertThat(first.getId()).isNotNull();

        Wp1ProbeRecord second = new Wp1ProbeRecord();
        second.setLabel("beta");
        assertThat(mapper.insert(second)).isEqualTo(1);

        Wp1ProbeRecord loaded = mapper.selectById(first.getId());
        assertThat(loaded).isNotNull();
        assertThat(loaded.getLabel()).isEqualTo("alpha");
        assertThat(mapper.selectLabelById(first.getId())).isEqualTo("alpha");

        List<Wp1ProbeRecord> limited = mapper.selectLimited(1);
        assertThat(limited).hasSize(1);
        assertThat(limited.get(0).getId()).isEqualTo(first.getId());
    }

    @Test
    void mixedMyBatisPlusAndJdbcTemplateTransactionCommitsTogether() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        transaction.executeWithoutResult(status -> {
            Wp1ProbeRecord record = new Wp1ProbeRecord();
            record.setLabel("commit-probe");
            mapper.insert(record);
            jdbcTemplate.update("insert into wp1_audit_probe(note) values (?)", "commit-audit");
        });

        assertThat(mapper.selectList(null)).extracting(Wp1ProbeRecord::getLabel)
                .containsExactly("commit-probe");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from wp1_audit_probe", Long.class)).isEqualTo(1L);
    }

    @Test
    void mixedMyBatisPlusAndJdbcTemplateTransactionRollsBackTogether() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            Wp1ProbeRecord record = new Wp1ProbeRecord();
            record.setLabel("rollback-probe");
            mapper.insert(record);
            jdbcTemplate.update("insert into wp1_audit_probe(note) values (?)", "rollback-audit");
            throw new IllegalStateException("wp1 rollback probe");
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("wp1 rollback probe");

        assertThat(mapper.selectList(null)).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from wp1_audit_probe", Long.class)).isZero();
    }
}
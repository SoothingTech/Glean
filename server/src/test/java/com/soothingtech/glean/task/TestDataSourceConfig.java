package com.soothingtech.glean.task;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import javax.sql.DataSource;

/**
 * 让集成测试连真实 PostgreSQL，并且**绝不静默跳过、绝不回落到维护库**。
 *
 * <p>数据源地址解析顺序：
 * <ol>
 *   <li><b>显式配置优先</b>：{@code -Dglean.test.datasource.url} → 环境变量 {@code GLEAN_TEST_DB_URL}。
 *       一旦设置就只认它；连不上直接让构建失败，不会退回去自动发现。</li>
 *   <li>自动发现（仅当没有显式配置）：{@code GLEAN_TEST_DB_PORTS} 指定的端口，或本机 5432 /
 *       ���前 Docker Desktop 会话映射出的端口。</li>
 *   <li>都找不到 → 抛异常并打印排障指引。<b>不会</b>退回 5432 默认值、<b>不会</b>连 postgres 维护库。</li>
 * </ol>
 *
 * <p>目标库 {@code glean_task_test} 不存在时同样直接失败，并打印建库命令——
 * 曾经这里回落到 {@code postgres} 库，等于把 task 表迁进维护库（见返修记录 T2）。
 */
@Configuration
@Profile("test")
public class TestDataSourceConfig {

    static final String TARGET_DATABASE = "glean_task_test";
    private static final String USER = "glean";
    private static final String PASSWORD = "glean_dev_pwd";

    static final String CREATE_DB_COMMAND =
            "docker exec glean-postgres psql -U glean -d postgres -c \"CREATE DATABASE " + TARGET_DATABASE + ";\"";

    private static volatile String resolvedUrl;

    @Bean
    @Primary
    public DataSource dataSource() {
        HikariDataSource ds = new HikariDataSource();
        ds.setDriverClassName("org.postgresql.Driver");
        ds.setJdbcUrl(resolveUrl());
        ds.setUsername(USER);
        ds.setPassword(PASSWORD);
        ds.setPoolName("glean-task-test-pool");
        // 连接池必须在这里设置：本 Bean 是手工 new 的，Spring Boot 的
        // spring.datasource.hikari.* 只作用于自动配置创建的 DataSource（评审 P75-1 实测）。
        // 池越小，多个缓存上下文并存时越不容易打满 PostgreSQL 的 max_connections。
        ds.setMaximumPoolSize(3);
        ds.setMinimumIdle(1);
        ds.setConnectionTimeout(5000);
        return ds;
    }

    /** 解析一次并缓存：同一 JVM 内多个测试上下文共用同一个库 */
    public static synchronized String resolveUrl() {
        if (resolvedUrl != null) {
            return resolvedUrl;
        }
        resolvedUrl = computeUrl();
        return resolvedUrl;
    }

    private static String computeUrl() {
        String explicit = explicitUrl();
        if (explicit != null) {
            // 显式配置：连不上就失败，不静默跳过、不退回去猜
            requireReachable(explicit);
            return explicit;
        }

        String base = discoverBase();
        if (base == null) {
            throw new IllegalStateException(
                    "找不到可用的测试用 PostgreSQL。\n"
                            + "请二选一：\n"
                            + "  1) 启动依赖：docker compose -f infra/docker-compose.yml up -d\n"
                            + "  2) 显式指定：-Dglean.test.datasource.url=jdbc:postgresql://127.0.0.1:<port>/"
                            + TARGET_DATABASE + "  或环境变量 GLEAN_TEST_DB_URL\n"
                            + "（不会自动跳过测试，也不会回落到 postgres 维护库）");
        }
        if (!databaseExists(base, TARGET_DATABASE)) {
            throw new IllegalStateException(
                    "测试库 " + TARGET_DATABASE + " 不存在（已连上 " + base + "）。\n"
                            + "请先建库：" + CREATE_DB_COMMAND + "\n"
                            + "（不会回落到 postgres 维护库，避免把 task 表迁进维护库）");
        }
        return "jdbc:postgresql://" + base + "/" + TARGET_DATABASE;
    }

    /** {@code -Dglean.test.datasource.url} 或 {@code GLEAN_TEST_DB_URL}；未设置为 null */
    static String explicitUrl() {
        String url = System.getProperty("glean.test.datasource.url");
        if (url == null || url.isBlank()) {
            url = System.getenv("GLEAN_TEST_DB_URL");
        }
        if (url == null || url.isBlank()) {
            return null;
        }
        return url.trim();
    }

    /** 显式 URL 必须能连上，否则抛异常让构建失败 */
    private static void requireReachable(String jdbcUrl) {
        HikariDataSource ds = new HikariDataSource();
        try {
            ds.setDriverClassName("org.postgresql.Driver");
            ds.setJdbcUrl(jdbcUrl);
            ds.setUsername(USER);
            ds.setPassword(PASSWORD);
            ds.setMaximumPoolSize(1);
            ds.setConnectionTimeout(3000);
            ds.setInitializationFailTimeout(3000);
            try (var conn = ds.getConnection(); var st = conn.createStatement()) {
                st.execute("select 1");
            }
        } catch (Exception e) {
            throw new IllegalStateException(
                    "显式指定的测试数据源连不上：" + jdbcUrl
                            + "\n请检查该地址是否可访问、库 " + TARGET_DATABASE + " 是否已创建（"
                            + CREATE_DB_COMMAND + "）", e);
        } finally {
            ds.close();
        }
    }

    /** 返回 {@code host:port}；找不到返回 null */
    static String discoverBase() {
        Integer mapped = DockerPortDiscovery.findPostgresPort();
        if (mapped != null && canConnect(mapped)) {
            return "127.0.0.1:" + mapped;
        }
        if (canConnect(5432)) {
            return "127.0.0.1:5432";
        }
        return null;
    }

    /**
     * 测试是否具备运行条件。
     *
     * <p><b>不再用于 assumeTrue 跳过</b>：显式配置了就直接返回 true（连不上由 {@link #resolveUrl()} 抛错）；
     * 没有显式配置时只回答"能不能发现库"，由调用方决定——但测试类不允许据此跳过。
     *
     * @deprecated 用 {@link #resolveUrl()} 直接拿地址；连不上就该失败而不是跳过。
     */
    @Deprecated
    public static boolean isAvailable() {
        try {
            resolveUrl();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean canConnect(int port) {
        return canConnectHostPort("127.0.0.1:" + port);
    }

    private static boolean canConnectHostPort(String hostPort) {
        HikariDataSource ds = new HikariDataSource();
        try {
            ds.setDriverClassName("org.postgresql.Driver");
            ds.setJdbcUrl("jdbc:postgresql://" + hostPort + "/postgres?connectTimeout=2&socketTimeout=2");
            ds.setUsername(USER);
            ds.setPassword(PASSWORD);
            ds.setMaximumPoolSize(1);
            ds.setConnectionTimeout(2500);
            ds.setInitializationFailTimeout(2500);
            try (var conn = ds.getConnection(); var st = conn.createStatement()) {
                st.execute("select 1");
            }
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            ds.close();
        }
    }

    static boolean databaseExists(String hostPort, String database) {
        HikariDataSource ds = new HikariDataSource();
        try {
            ds.setDriverClassName("org.postgresql.Driver");
            ds.setJdbcUrl("jdbc:postgresql://" + hostPort + "/postgres?connectTimeout=2&socketTimeout=2");
            ds.setUsername(USER);
            ds.setPassword(PASSWORD);
            ds.setMaximumPoolSize(1);
            ds.setConnectionTimeout(2500);
            ds.setInitializationFailTimeout(2500);
            try (var conn = ds.getConnection();
                 var ps = conn.prepareStatement("select 1 from pg_database where datname = ?")) {
                ps.setString(1, database);
                try (var rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (Exception e) {
            return false;
        } finally {
            ds.close();
        }
    }

    /** 从 JDBC URL 取出库名，供测试断言"连的不是维护库" */
    static String databaseOf(String jdbcUrl) {
        if (jdbcUrl == null) {
            return null;
        }
        int slash = jdbcUrl.lastIndexOf('/');
        if (slash < 0 || slash == jdbcUrl.length() - 1) {
            return null;
        }
        String db = jdbcUrl.substring(slash + 1);
        int q = db.indexOf('?');
        return q >= 0 ? db.substring(0, q) : db;
    }

    /** 测试用：清空缓存，便于验证不同配置下的解析结果 */
    static void resetForTest() {
        resolvedUrl = null;
    }
}

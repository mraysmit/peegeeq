package dev.mars.peegeeq.db.setup;

import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;

import dev.mars.peegeeq.api.info.PeeGeeQInfoCodes;
import dev.mars.peegeeq.api.setup.DatabaseCreationConflictException;
import dev.mars.peegeeq.db.util.PostgreSqlIdentifierValidator;

public class DatabaseTemplateManager {

    private static final Logger logger = LoggerFactory.getLogger(DatabaseTemplateManager.class);

    private static final Set<String> ALLOWED_ENCODINGS = Set.of(
        "UTF8", "SQL_ASCII", "LATIN1", "LATIN2", "LATIN3", "LATIN4", "LATIN5",
        "LATIN6", "LATIN7", "LATIN8", "LATIN9", "LATIN10",
        "WIN1250", "WIN1251", "WIN1252", "WIN1253", "WIN1254",
        "WIN1255", "WIN1256", "WIN1257", "WIN1258",
        "EUC_JP", "EUC_CN", "EUC_KR", "EUC_TW",
        "SJIS", "BIG5", "GBK", "GB18030",
        "JOHAB", "KOI8R", "KOI8U", "ISO_8859_5", "ISO_8859_6",
        "ISO_8859_7", "ISO_8859_8", "MULE_INTERNAL"
    );

    private final Vertx vertx;
    private final PgAdminPool admin;

    public DatabaseTemplateManager(Vertx vertx) {
        this(vertx, new PgAdminPool(vertx, PeeGeeQConfiguration.defaults()));
    }

    DatabaseTemplateManager(Vertx vertx, PgAdminPool admin) {
        this.admin = admin;
        this.vertx = vertx;
    }

    public Future<Void> createDatabaseFromTemplate(String host, int port, String username, String password,
                                                   String newDatabaseName,
                                                   String templateName,
                                                   String encoding,
                                                   Map<String, String> options) {
        return createDatabaseFromTemplate(host, port, username, password, newDatabaseName, templateName,
                encoding, options, false);
    }

    Future<Void> createDatabaseFromTemplate(String host, int port, String username, String password,
                                             String newDatabaseName, String templateName, String encoding,
                                             Map<String, String> options, boolean sslEnabled) {
        // Validate identifiers to prevent SQL injection (C1 remediation)
        validateDatabaseIdentifier(newDatabaseName, "database");
        if (templateName != null) {
            validateDatabaseIdentifier(templateName, "template");
        }
        if (encoding != null) {
            validateEncoding(encoding);
        }

        logger.info("DatabaseTemplateManager.createDatabaseFromTemplate called for database: {}", newDatabaseName);

        // Connect to postgres system database for admin operations
        PgConnectOptions adminOptions = new PgConnectOptions()
            .setHost(host)
            .setPort(port)
            .setDatabase("postgres")  // System database
            .setUser(username)
            .setPassword(password)
            .setSslMode(sslEnabled ? io.vertx.pgclient.SslMode.REQUIRE : io.vertx.pgclient.SslMode.DISABLE);

        return admin.maintenance(adminOptions, connection -> {
            return databaseExists(connection, newDatabaseName)
                .compose(exists -> {
                    if (exists) {
                        // Create is NON-DESTRUCTIVE: it must never drop or overwrite an existing database.
                        // Dropping a database is a separate, explicitly-guarded operation — refuse clearly
                        // here rather than silently destroying data in a system of record.
                        logger.warn("Refusing to create database {}: it already exists. Create never overwrites; "
                                + "drop it explicitly (a separate, guarded operation) to recreate.", newDatabaseName);
                        return Future.<Void>failedFuture(new DatabaseCreationConflictException(
                                "Database already exists: " + newDatabaseName
                                + " — create will not overwrite it. Drop it explicitly (a separate, guarded "
                                + "operation) to recreate."));
                    }
                    logger.info("Database {} does not exist, proceeding with creation", newDatabaseName);
                    return Future.<Void>succeededFuture();
                })
                .compose(v -> {
                    String sql = buildCreateDatabaseSql(newDatabaseName, templateName, encoding, options);
                    logger.info("Creating database with SQL: {}", sql);

                    return connection.query(sql).execute()
                        .map(rowSet -> (Void) null)
                        .onSuccess(v2 -> logger.info("[{}] Database {} created successfully", PeeGeeQInfoCodes.DATABASE_CREATED, newDatabaseName))
                        .transform(ar -> {
                            if (ar.failed()) {
                                if (isDatabaseConflictError(ar.cause())) {
                                    logger.debug("Database creation conflict - {}", ar.cause().getMessage());
                                    return Future.<Void>succeededFuture();
                                } else {
                                    logger.error("Failed to execute SQL: {} - Error: {}", sql, ar.cause().getMessage());
                                    return Future.<Void>failedFuture(ar.cause());
                                }
                            }
                            return Future.<Void>succeededFuture();
                        });
                });
        });
    }

    /**
     * Check if the error is a database conflict error (expected in concurrent scenarios).
     */
    private boolean isDatabaseConflictError(Throwable e) {
        if (e == null) return false;

        String message = e.getMessage();
        return message != null &&
               (message.contains("duplicate key value violates unique constraint \"pg_database_datname_index\"") ||
                message.contains("already exists"));
    }

    public Future<Void> dropDatabase(SqlConnection connection, String databaseName) {
        // Validate identifier to prevent SQL injection (H5 remediation)
        validateDatabaseIdentifier(databaseName, "database");

        logger.info("Dropping database: {}", databaseName);

        // Poll pg_stat_activity until all connections are confirmed gone, then drop.
        // pg_terminate_backend() is asynchronous: it signals backends to exit but returns
        // before they have fully disconnected. A fixed delay is not a correctness guarantee.
        // Each poll iteration also re-terminates any new connections that appeared since
        // the previous iteration, handling pools that auto-reconnect.
        return dropWhenDrained(connection, databaseName, 0);
    }

    /**
     * Terminate all remaining sessions on {@code dbName}, confirm via {@code pg_stat_activity}
     * that the count has reached zero, then issue {@code DROP DATABASE}.
     *
     * <p>Retries up to 20 times with a 100 ms pause between attempts (~2 s total).
     * Re-terminates on every attempt so that auto-reconnecting connection pools are handled.
     *
     * @param conn    admin connection to the {@code postgres} system database
     * @param dbName  identifier already validated against SQL injection
     * @param attempt current retry count (starts at 0)
     */
    private Future<Void> dropWhenDrained(SqlConnection conn, String dbName, int attempt) {
        if (attempt > 20) {
            return Future.failedFuture(
                "Timed out waiting for connections to drain from database: " + dbName);
        }

        String terminateSql =
            "SELECT pg_terminate_backend(pid) FROM pg_stat_activity " +
            "WHERE datname = $1 AND pid <> pg_backend_pid()";

        String checkSql =
            "SELECT COUNT(*) AS n FROM pg_stat_activity " +
            "WHERE datname = $1 AND pid <> pg_backend_pid()";

        return conn.preparedQuery(terminateSql)
            .execute(Tuple.of(dbName))
            .compose(terminated -> {
                if (terminated.size() > 0) {
                    logger.info("Terminated {} active connections to database {}",
                        terminated.size(), dbName);
                }
                return conn.preparedQuery(checkSql).execute(Tuple.of(dbName));
            })
            .compose(rows -> {
                long remaining = rows.iterator().next().getLong("n");
                if (remaining == 0) {
                    // All connections confirmed gone (or nearly so); use WITH (FORCE) to handle
                    // any connection that appeared between the count check and the DROP.
                    // WITH (FORCE) is available in PostgreSQL 13+ and terminates remaining
                    // connections atomically as part of the DROP, eliminating the TOCTOU race.
                    String dropSql = "DROP DATABASE IF EXISTS \"" + dbName + "\" WITH (FORCE)";
                    logger.info("All connections drained from {}, issuing DROP DATABASE", dbName);
                    return conn.query(dropSql).execute()
                        .map(rs -> {
                            logger.info("Database {} dropped successfully", dbName);
                            return (Void) null;
                        });
                }
                logger.debug("Database {} still has {} connection(s), retrying (attempt {})",
                    dbName, remaining, attempt + 1);
                return Future.<Void>future(p -> vertx.setTimer(100, id -> p.complete()))
                    .compose(ignored -> dropWhenDrained(conn, dbName, attempt + 1));
            });
    }

    public Future<Boolean> databaseExists(SqlConnection connection, String databaseName) {
        String checkSql = "SELECT 1 FROM pg_database WHERE datname = $1";
        return connection.preparedQuery(checkSql)
            .execute(Tuple.of(databaseName))
            .map(rowSet -> rowSet.size() > 0);
    }

    public Future<Void> dropDatabaseFromAdmin(String host, int port, String username, String password, String databaseName) {
        return dropDatabaseFromAdmin(host, port, username, password, databaseName, false);
    }

    Future<Void> dropDatabaseFromAdmin(String host, int port, String username, String password,
                                       String databaseName, boolean sslEnabled) {
        logger.info("Dropping database: {}", databaseName);

        // Connect to postgres system database for admin operations
        PgConnectOptions adminOptions = new PgConnectOptions()
            .setHost(host)
            .setPort(port)
            .setDatabase("postgres")  // System database
            .setUser(username)
            .setPassword(password)
            .setSslMode(sslEnabled ? io.vertx.pgclient.SslMode.REQUIRE : io.vertx.pgclient.SslMode.DISABLE);

        return admin.maintenance(adminOptions, connection -> {
            return dropDatabase(connection, databaseName);
        });
    }

    private String buildCreateDatabaseSql(String dbName, String template,
                                        String encoding, Map<String, String> options) {
        // Identifiers and encoding already validated in createDatabaseFromTemplate()
        StringBuilder sql = new StringBuilder();
        sql.append("CREATE DATABASE \"").append(dbName).append("\"");

        if (template != null) {
            sql.append(" TEMPLATE \"").append(template).append("\"");
        }

        if (encoding != null) {
            sql.append(" ENCODING '").append(encoding).append("'");
        }

        return sql.toString();
    }

    private static void validateDatabaseIdentifier(String identifier, String identifierType) {
        PostgreSqlIdentifierValidator.validate(identifier, identifierType);
    }

    private static void validateEncoding(String encoding) {
        if (!ALLOWED_ENCODINGS.contains(encoding.toUpperCase())) {
            throw new IllegalArgumentException(
                "Unsupported encoding: '" + encoding + "'. Allowed encodings: " + ALLOWED_ENCODINGS);
        }
    }
}

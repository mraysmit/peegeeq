package dev.mars.peegeeq.failover;

/**
 * The local server's configuration could not be observed or reloaded, or a configuration file holds an error (plan
 * §9.33, contract 1). No caller may treat this result as a reload that took effect.
 */
public final class PgConfigurationException extends RuntimeException {
    private final boolean beforeReload;

    public PgConfigurationException(String message) { this(message, null); }

    public PgConfigurationException(String message, Throwable cause) { this(message, cause, false); }

    private PgConfigurationException(String message, Throwable cause, boolean beforeReload) {
        super(message, cause);
        this.beforeReload = beforeReload;
    }

    static PgConfigurationException rejected(String message) {
        return new PgConfigurationException(message, null, true);
    }

    /** True only when preflight refused the file before PostgreSQL received a reload. */
    boolean beforeReload() { return beforeReload; }
}

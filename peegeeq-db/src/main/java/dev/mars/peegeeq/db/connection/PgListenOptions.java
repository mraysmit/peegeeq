package dev.mars.peegeeq.db.connection;

import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import io.vertx.pgclient.PgConnectOptions;
import java.net.URI;
import java.util.concurrent.ThreadLocalRandom;

/** Deployment inputs for dedicated PostgreSQL connections. Credentials stay in the referenced file. */
public record PgListenOptions(String host, int port, int interval, int probe, int connect, int initialization,
                              int catchUp, int poll, int maximum, URI url, String reference,
                              String cluster, String incarnation, String profile, String trustFile) {
    private static final String PREFIX = "peegeeq.database.listen.";
    private static final String AUTH = "peegeeq.database.eligibility.";

    public static PgListenOptions from(PeeGeeQConfiguration config) {
        if (config == null) return new PgListenOptions("", 0, 5000, 1000, 5000, 10000, 30000, 1000, 5000,
            null, "", "", "", "", "");
        String host = config.getString(PREFIX + "host", "").strip();
        String port = config.getString(PREFIX + "port", "").strip();
        if (!port.isEmpty() && Integer.parseInt(port) <= 0) throw new IllegalArgumentException("Invalid LISTEN port");
        String address = config.getString(AUTH + "url", "").strip();
        return new PgListenOptions(host, port.isEmpty() ? 0 : Integer.parseInt(port),
            duration(config,"probe-interval-ms",5000), duration(config,"probe-timeout-ms",1000),
            duration(config,"connect-timeout-ms",5000), duration(config,"initialization-timeout-ms",10000),
            duration(config,"catch-up-timeout-ms",30000), duration(config,"replay-poll-interval-ms",1000),
            duration(config,"reconnect-max-delay-ms",5000), address.isEmpty() ? null : URI.create(address),
            config.getString(AUTH + "auth-reference", ""), config.getString(AUTH + "cluster-id", ""),
            config.getString(AUTH + "incarnation", ""), config.getString(AUTH + "profile", ""),
            config.getString(AUTH + "trust-file", ""));
    }

    private static int duration(PeeGeeQConfiguration config, String name, int fallback) {
        return Integer.parseInt(config.getString(PREFIX + name, Integer.toString(fallback)).strip());
    }

    public PgListenOptions {
        if (host.isEmpty() != (port == 0) || port < 0 || port > 65535) {
            throw new IllegalArgumentException("Configure both LISTEN host and port");
        }
        if (probe <= 0 || probe >= interval || connect <= 0 || connect > initialization
                || poll <= 0 || poll >= catchUp || maximum <= 0) {
            throw new IllegalArgumentException("Invalid LISTEN deadlines or retry intervals");
        }
        if (url != null || !reference.isEmpty() || !cluster.isEmpty() || !incarnation.isEmpty()
                || !profile.isEmpty() || !trustFile.isEmpty()) {
            if (url == null || !"https".equals(url.getScheme()) || url.getHost() == null
                    || !"/writer".equals(url.getRawPath()) || url.getRawUserInfo() != null
                    || url.getRawQuery() != null || url.getRawFragment() != null
                    || url.getPort() == 0 || url.getPort() > 65535 || reference.isBlank()
                    || !cluster.matches("[A-Za-z0-9._-]+") || !incarnation.matches("[A-Za-z0-9._-]+")
                    || !("A".equals(profile) || "B".equals(profile) || "C".equals(profile))) {
                throw new IllegalArgumentException("Incomplete or invalid HTTPS writer eligibility settings");
            }
        }
    }

    public PgConnectOptions endpoint(PgConnectOptions original) {
        var dedicated = new PgConnectOptions(original);
        return port == 0 ? dedicated : dedicated.setHost(host).setPort(port);
    }

    long delay(int failures) {
        long base = Math.min(maximum, 1000L << Math.min(22, failures));
        return ThreadLocalRandom.current().nextLong(base - base / 5, base + 1);
    }
}

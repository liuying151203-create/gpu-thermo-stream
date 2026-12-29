package com.thermostream.pipeline;

import com.thermostream.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

@Service
public class PartitionMaintenanceService {
    private static final Logger log = LoggerFactory.getLogger(PartitionMaintenanceService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter SUFFIX = DateTimeFormatter.ofPattern("uuuu_MM", Locale.ROOT);
    private static final long LOCK_KEY = 0x54484D50415254L;
    private final JdbcTemplate jdbc;
    private final AppProperties props;

    public PartitionMaintenanceService(JdbcTemplate jdbc, AppProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron = "0 10 2 * * *", zone = "Asia/Shanghai")
    public void maintainPartitions() {
        try {
            // Session advisory locks must be released on the same pooled connection.
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                try (var statement = connection.createStatement()) {
                    try (var lock = statement.executeQuery("SELECT pg_try_advisory_lock(" + LOCK_KEY + ")")) {
                        if (!lock.next() || !lock.getBoolean(1)) return null;
                    }
                    try {
                        LocalDate today = LocalDate.now(ZONE);
                        YearMonth month = YearMonth.from(today);
                        for (int i = 0; i < 3; i++) {
                            YearMonth target = month.plusMonths(i);
                            try {
                                ensurePartition(connection, target);
                            } catch (SQLException ex) {
                                log.warn("Could not prepare telemetry partition for {}", target, ex);
                            }
                        }
                        dropExpiredPartitions(connection, today);
                    } finally {
                        statement.execute("SELECT pg_advisory_unlock(" + LOCK_KEY + ")");
                    }
                }
                return null;
            });
        } catch (DataAccessException ex) {
            log.warn("Telemetry partition maintenance failed, will retry on the next run", ex);
        }
    }

    private void dropExpiredPartitions(Connection connection, LocalDate today) throws SQLException {
        int retentionDays = props.getRetention().getRawTelemetryDays();
        if (retentionDays < 0) {
            log.warn("Skipping telemetry retention because raw-telemetry-days is negative");
            return;
        }
        LocalDate cutoff = today.minusDays(retentionDays);
        // Only direct leaf partitions with the exact Shanghai month bounds are eligible.
        // PostgreSQL renders both the actual and expected bounds in the same session time zone.
        try (var query = connection.createStatement();
             var rows = query.executeQuery("""
                     SELECT c.relname, format('%I.%I', n.nspname, c.relname) AS qualified_name
                     FROM pg_inherits i
                     JOIN pg_class c ON c.oid = i.inhrelid
                     JOIN pg_namespace n ON n.oid = c.relnamespace
                     CROSS JOIN LATERAL regexp_matches(c.relname, '^telemetry_([0-9]{4})_(0[1-9]|1[0-2])$') m(parts)
                     CROSS JOIN LATERAL (SELECT make_date(m.parts[1]::int, m.parts[2]::int, 1) AS start_date) d
                     WHERE i.inhparent = 'telemetry'::regclass AND c.relispartition AND c.relkind = 'r'
                       AND pg_get_expr(c.relpartbound, c.oid) = format('FOR VALUES FROM (%L) TO (%L)',
                           d.start_date::timestamp AT TIME ZONE 'Asia/Shanghai',
                           (d.start_date + interval '1 month') AT TIME ZONE 'Asia/Shanghai')
                     """);
             var ddl = connection.createStatement()) {
            ddl.setQueryTimeout(10);
            while (rows.next()) {
                String name = rows.getString("relname");
                YearMonth month = YearMonth.parse(name.substring("telemetry_".length()), SUFFIX);
                if (!month.isBefore(YearMonth.from(today)) || !month.atEndOfMonth().isBefore(cutoff)) continue;
                ddl.execute("DROP TABLE " + rows.getString("qualified_name"));
                log.info("Dropped expired telemetry partition {}", name);
            }
        }
    }

    private void ensurePartition(Connection connection, YearMonth month) throws SQLException {
        String name = "telemetry_" + month.format(SUFFIX);
        var start = month.atDay(1).atStartOfDay(ZONE).toOffsetDateTime();
        var end = month.plusMonths(1).atDay(1).atStartOfDay(ZONE).toOffsetDateTime();
        try (var check = connection.prepareStatement("""
                SELECT EXISTS (SELECT 1 FROM telemetry_default WHERE sampled_at >= ? AND sampled_at < ?)
                """)) {
            check.setObject(1, start);
            check.setObject(2, end);
            try (var rows = check.executeQuery()) {
                if (rows.next() && rows.getBoolean(1)) {
                    log.warn("Skipping {} because telemetry_default already contains rows in [{}, {})", name, start, end);
                    return;
                }
            }
        }
        // Partition bounds in DDL require literals. All three values come from YearMonth.
        try (var ddl = connection.createStatement()) {
            ddl.setQueryTimeout(10);
            ddl.execute("CREATE TABLE IF NOT EXISTS " + name
                    + " PARTITION OF telemetry FOR VALUES FROM ('" + start + "') TO ('" + end + "')");
        }
    }
}

package app.fintracker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
@EnableScheduling
public class FinTracker {
    private static final List<String> MIGRATIONS = List.of("0001", "0002", "0003", "0004", "0005", "0006");
    static final String SCHEMA_VERSION = MIGRATIONS.getLast();

    public static void main(String[] args) {
        SpringApplication.run(FinTracker.class, args);
    }

    @Bean
    ApplicationRunner migrate(JdbcTemplate jdbc, TransactionTemplate transaction) {
        return args -> transaction.executeWithoutResult(ignored -> {
            jdbc.execute("SELECT pg_advisory_xact_lock(762839471)");
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS schema_migrations (
                       version TEXT PRIMARY KEY, applied_at TIMESTAMPTZ NOT NULL DEFAULT now())
                    """);
            for (String version : MIGRATIONS) {
                if (Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM schema_migrations WHERE version=?)", Boolean.class, version))) {
                    continue;
                }
                if (version.equals("0001") && Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT to_regclass('profiles') IS NOT NULL", Boolean.class))) {
                    throw new IllegalStateException("Existing unversioned schema");
                }
                try {
                    jdbc.execute(new ClassPathResource("schema/" + version + ".sql")
                            .getContentAsString(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    throw new IllegalStateException("Cannot read migration " + version, e);
                }
                jdbc.update("INSERT INTO schema_migrations(version) VALUES (?)", version);
            }
        });
    }
}

@RestController
class HealthApi {
    private final JdbcTemplate jdbc;

    HealthApi(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/health/live")
    Map<String, String> live() {
        return Map.of("status", "ok");
    }

    @GetMapping("/health/ready")
    Map<String, String> ready() {
        try {
            if (Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM schema_migrations WHERE version=?)",
                    Boolean.class, FinTracker.SCHEMA_VERSION))) {
                return live();
            }
        } catch (Exception e) {
            throw ApiProblem.unavailable("База данных недоступна");
        }
        throw ApiProblem.unavailable("Хранилище не готово");
    }
}

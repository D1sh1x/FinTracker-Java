package app.fintracker;

import static app.fintracker.ApiProblem.*;

import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class Data {
    static final String PROFILE = "id,name,timezone,currency,created_at,updated_at";
    static final String WALLET = "id,profile_id,name,opening_balance_minor::text AS opening_balance_minor,tracking_start_date,version";
    static final String CATEGORY = "id,profile_id,type,name,icon,color,is_archived";
    static final String OPERATION = """
            t.id,t.profile_id,t.wallet_id,t.category_id,t.type,t.amount_minor::text AS amount_minor,
            t.occurred_on,t.note,t.source,t.version,t.created_at,t.updated_at,t.deleted_at
            """;
    static final String BUDGET = "id,profile_id,to_char(month,'YYYY-MM') AS month,limit_minor::text AS limit_minor,version";
    static final String ACCOUNTS = """
            SELECT w.id,w.profile_id,w.name,w.kind,w.is_primary,w.is_archived,
                   w.opening_balance_minor::text AS opening_balance_minor,w.tracking_start_date,w.version,
                   COALESCE((SELECT sum(e.delta_minor) FROM account_entries e
                             WHERE e.profile_id=w.profile_id AND e.account_id=w.id),0)::text AS balance_minor
            FROM wallets w WHERE w.profile_id=?
            """;
    static final long MAX = 99_999_999_999L;
    final JdbcTemplate jdbc;

    Data(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Map<String, Object> one(String sql, Object... args) {
        Map<String, Object> row = optional(sql, args);
        if (row == null) {
            throw missing();
        }
        return row;
    }

    Map<String, Object> optional(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    Map<String, Object> profile(UUID profile, boolean lock) {
        return one("SELECT " + PROFILE + " FROM profiles WHERE id=?" + (lock ? " FOR UPDATE" : ""), profile);
    }

    Map<String, Object> wallet(UUID profile) {
        return one("SELECT " + WALLET + " FROM wallets WHERE profile_id=? AND is_primary", profile);
    }

    Map<String, Object> account(UUID profile, UUID id) {
        return one(ACCOUNTS + " AND w.id=?", profile, id);
    }

    Map<String, Object> category(UUID profile, UUID id) {
        return one("SELECT " + CATEGORY + " FROM categories WHERE profile_id=? AND id=?", profile, id);
    }

    void lockId(UUID id) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(?)", id.getMostSignificantBits());
    }

    boolean exists(String sql, Object... args) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(" + sql + ")", Boolean.class, args));
    }

    static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }

    static Map<String, Object> items(List<?> items) {
        return Map.of("items", items);
    }

    static String value(Map<String, Object> row, String key) {
        return row.get(key).toString();
    }

    static LocalDate today(Map<String, Object> profile) {
        return LocalDate.now(ZoneId.of(value(profile, "timezone")));
    }

    static String text(JsonNode body, String field, String fallback) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            if (fallback == null) {
                throw invalid(field, "Укажите значение");
            }
            return fallback;
        }
        if (!node.isTextual()) {
            throw invalid(field, "Ожидается строка");
        }
        return node.textValue();
    }

    static String limited(String value, String field, int min, int max) {
        int length = value.codePointCount(0, value.length());
        if (length < min || length > max || value.indexOf(0) >= 0) {
            throw invalid(field, "Допустимая длина: от " + min + " до " + max + " символов");
        }
        return value;
    }

    static String name(String value) {
        return limited(value.strip(), "name", 1, 50);
    }

    static String categoryName(String value) {
        return name(value).toLowerCase(Locale.ROOT);
    }

    static String zone(String value) {
        try {
            if (!ZoneId.getAvailableZoneIds().contains(value) && !value.equals("UTC")) {
                throw new DateTimeException("unknown zone");
            }
            return value;
        } catch (DateTimeException e) {
            throw invalid("timezone", "Неизвестный часовой пояс");
        }
    }

    static String type(String value) {
        if (!value.equals("income") && !value.equals("expense")) {
            throw invalid("type", "Неизвестный тип операции");
        }
        return value;
    }

    static UUID uuid(String field, String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value) || id.equals(new UUID(0, 0))) {
                throw new IllegalArgumentException("Invalid UUID");
            }
            return id;
        } catch (IllegalArgumentException e) {
            throw invalid(field, "Ожидается UUID");
        }
    }

    static UUID optionalId(JsonNode input) {
        return input.hasNonNull("id") ? uuid("id", text(input, "id", null)) : UUID.randomUUID();
    }

    static LocalDate date(String field, String value) {
        try {
            if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                throw new DateTimeException("date format");
            }
            LocalDate result = LocalDate.parse(value);
            if (result.getYear() < 1 || result.getYear() > 9998) {
                throw new DateTimeException("date range");
            }
            return result;
        } catch (DateTimeException e) {
            throw invalid(field, "Ожидается дата в формате ГГГГ-ММ-ДД");
        }
    }

    static YearMonth month(String value) {
        return YearMonth.from(date("month", value + "-01"));
    }

    static long money(JsonNode body, String field, String fallback, long min) {
        String raw = text(body, field, fallback);
        try {
            if (!raw.matches("-?(0|[1-9][0-9]{0,10})")) {
                throw new NumberFormatException("money format");
            }
            long result = Long.parseLong(raw);
            if (result < min || result > MAX) {
                throw new NumberFormatException("money range");
            }
            return result;
        } catch (NumberFormatException e) {
            throw invalid(field, "Укажите целое число копеек в допустимом диапазоне");
        }
    }

    static BigInteger exact(Map<String, Object> row, String key) {
        return new BigInteger(value(row, key));
    }

    static int version(JsonNode input) {
        JsonNode value = input.path("version");
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() <= 0) {
            throw invalid("version", "Укажите положительный номер версии");
        }
        return value.intValue();
    }

    static int version(String input) {
        try {
            int current = Integer.parseInt(input);
            if (current > 0) {
                return current;
            }
        } catch (NumberFormatException ignored) {
            // Return the same structured error for all malformed versions.
        }
        throw invalid("version", "Укажите положительный номер версии");
    }

    static void checkVersion(Map<String, Object> row, int expected) {
        if (((Number) row.get("version")).intValue() != expected) {
            throw stale();
        }
    }

    static boolean bool(JsonNode input, String field, boolean fallback) {
        JsonNode node = input.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        if (!node.isBoolean()) {
            throw invalid(field, "Ожидается логическое значение");
        }
        return node.booleanValue();
    }

    static void match(Map<String, Object> row, Object... pairs) {
        for (int i = 0; i < pairs.length; i += 2) {
            if (!value(row, (String) pairs[i]).equals(pairs[i + 1].toString())) {
                throw duplicate();
            }
        }
    }

    static void validOperationDate(LocalDate date, Map<String, Object> profile, Map<String, Object> account) {
        if (date.isAfter(today(profile)) || date.isBefore(LocalDate.parse(value(account, "tracking_start_date")))) {
            throw rule("occurred_on", "Дата должна быть между началом учёта и сегодняшним днём");
        }
    }

    record Filter(String where, List<Object> values) {
        static Filter parse(UUID profile, Map<String, String> query) {
            StringBuilder where = new StringBuilder("t.profile_id=? AND t.deleted_at IS NULL");
            List<Object> arguments = new ArrayList<>();
            arguments.add(profile);
            String from = query.getOrDefault("date_from", "");
            String to = query.getOrDefault("date_to", "");
            if (!from.isEmpty()) {
                where.append(" AND t.occurred_on>=?");
                arguments.add(date("date_from", from));
            }
            if (!to.isEmpty()) {
                where.append(" AND t.occurred_on<?");
                arguments.add(date("date_to", to));
            }
            if (!from.isEmpty() && !to.isEmpty() && from.compareTo(to) >= 0) {
                throw invalid("date_to", "Конец периода должен быть позже начала");
            }
            if (!query.getOrDefault("type", "").isEmpty()) {
                where.append(" AND t.type=?");
                arguments.add(type(query.get("type")));
            }
            if (!query.getOrDefault("category_id", "").isEmpty()) {
                where.append(" AND t.category_id=?");
                arguments.add(uuid("category_id", query.get("category_id")));
            }
            if (!query.getOrDefault("q", "").isEmpty()) {
                String value = limited(query.get("q"), "q", 0, 100);
                where.append(" AND strpos(lower(t.note),lower(?))>0");
                arguments.add(value);
            }
            return new Filter(where.toString(), arguments);
        }
    }
}

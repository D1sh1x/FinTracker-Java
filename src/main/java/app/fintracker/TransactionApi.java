package app.fintracker;

import static app.fintracker.ApiProblem.*;
import static app.fintracker.Data.*;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping("/api/v1/profiles/{p}")
class TransactionApi {
    private final Data db;
    private final Ledger ledger;
    private final TransactionTemplate transaction;

    TransactionApi(Data db, Ledger ledger, TransactionTemplate transaction) {
        this.db = db;
        this.ledger = ledger;
        this.transaction = transaction;
    }

    @GetMapping("/transactions")
    Map<String, Object> list(@PathVariable UUID p, @RequestParam Map<String, String> query) {
        db.profile(p, false);
        Filter filter = Filter.parse(p, query);
        int limit = version(query.getOrDefault("limit", "50"));
        if (limit > 200) {
            throw invalid("limit", "Размер страницы должен быть от 1 до 200");
        }
        String context = sha256(filter.values().toString());
        String where = filter.where();
        List<Object> parameters = new ArrayList<>(filter.values());
        String cursor = query.getOrDefault("cursor", "");
        if (!cursor.isEmpty()) {
            if (cursor.length() > 1000) {
                throw invalid("cursor", "Недействительный курсор");
            }
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("/", -1);
                if (parts.length != 3 || !context.equals(parts[0])) {
                    throw new IllegalArgumentException("Invalid cursor");
                }
                parameters.add(date("cursor", parts[1]));
                parameters.add(uuid("cursor", parts[2]));
                where += " AND (t.occurred_on,t.id)<(?,?)";
            } catch (IllegalArgumentException | ApiProblem e) {
                throw new ApiProblem(400, "invalid_cursor", "Обновите список операций", Map.of());
            }
        }
        parameters.add(limit + 1);
        var rows = db.jdbc.queryForList("SELECT " + OPERATION + " FROM transactions t WHERE "
                + where + " ORDER BY t.occurred_on DESC,t.id DESC LIMIT ?", parameters.toArray());
        boolean more = rows.size() > limit;
        String next = null;
        if (more) {
            rows = rows.subList(0, limit);
            var last = rows.getLast();
            String position = context + "/" + value(last, "occurred_on") + "/" + value(last, "id");
            next = Base64.getUrlEncoder().encodeToString(position.getBytes(StandardCharsets.UTF_8));
        }
        rows.forEach(row -> row.remove("deleted_at"));
        return fields("items", rows, "has_more", more, "next_cursor", next);
    }

    @GetMapping("/transactions/{id}")
    Map<String, Object> get(@PathVariable UUID p, @PathVariable UUID id) {
        return ledger.visible(p, id);
    }

    @PostMapping("/transactions")
    @Transactional
    ResponseEntity<Map<String, Object>> create(@PathVariable UUID p, @RequestBody JsonNode input) {
        var person = db.profile(p, true);
        UUID id = optionalId(input);
        Ledger.Entry entry = entry(p, id, input, null);
        var existing = db.optional("SELECT " + OPERATION + " FROM transactions t WHERE t.id=?", id);
        if (existing != null) {
            match(existing, "profile_id", p);
            if (existing.remove("deleted_at") != null) {
                throw gone();
            }
            match(existing, "wallet_id", entry.wallet(), "category_id", entry.category(), "type", entry.type(),
                    "amount_minor", entry.amount(), "occurred_on", entry.date(), "note", entry.note(), "source", "manual");
            return ResponseEntity.ok(existing);
        }
        ledger.validate(p, person, entry, null);
        ledger.insert(p, entry, "manual");
        return ResponseEntity.created(URI.create("/api/v1/profiles/" + p + "/transactions/" + id))
                .body(ledger.visible(p, id));
    }

    @PatchMapping("/transactions/{id}")
    @Transactional
    Map<String, Object> patch(@PathVariable UUID p, @PathVariable UUID id, @RequestBody JsonNode input) {
        var person = db.profile(p, true);
        var previous = ledger.visible(p, id);
        checkVersion(previous, version(input));
        var entry = entry(p, id, input, previous);
        ledger.validate(p, person, entry, previous);
        ledger.update(p, entry);
        return ledger.visible(p, id);
    }

    @DeleteMapping("/transactions/{id}")
    @Transactional
    ResponseEntity<Void> delete(@PathVariable UUID p, @PathVariable UUID id, @RequestParam String version) {
        db.profile(p, true);
        var row = ledger.operation(p, id);
        int expected = version(version);
        if (row.get("deleted_at") != null) {
            if (((Number) row.get("version")).intValue() - 1 != expected) {
                throw gone();
            }
        } else {
            checkVersion(row, expected);
            db.jdbc.update("UPDATE transactions SET deleted_at=now(),updated_at=now(),version=version+1 WHERE id=?", id);
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/exports/transactions.csv")
    ResponseEntity<StreamingResponseBody> export(@PathVariable UUID p, @RequestParam Map<String, String> query) {
        var profile = db.profile(p, false);
        Filter filter = Filter.parse(p, query);
        StreamingResponseBody csv = out -> {
            var writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
            writer.write('\ufeff');
            csvRow(writer, "ID", "Профиль", "Тип", "Дата", "Категория", "Сумма", "Валюта", "Комментарий", "Источник");
            try {
                transaction.executeWithoutResult(ignored -> db.jdbc.query(connection -> {
                    var statement = connection.prepareStatement("""
                            SELECT t.id,t.type,t.occurred_on,c.name,t.amount_minor,t.note,t.source
                            FROM transactions t JOIN categories c ON c.id=t.category_id WHERE
                            """ + filter.where() + " ORDER BY t.occurred_on DESC,t.id DESC");
                    statement.setFetchSize(256);
                    for (int i = 0; i < filter.values().size(); i++) {
                        statement.setObject(i + 1, filter.values().get(i));
                    }
                    return statement;
                }, (RowCallbackHandler) row -> {
                    long amount = row.getLong("amount_minor");
                    try {
                        csvRow(writer, row.getString("id"), safeCsv(value(profile, "name")),
                                row.getString("type").equals("expense") ? "Расход" : "Доход",
                                row.getString("occurred_on"), safeCsv(row.getString("name")),
                                String.format(Locale.ROOT, "%d,%02d", amount / 100, amount % 100),
                                "RUB", safeCsv(row.getString("note")), row.getString("source"));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }));
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
            writer.flush();
        };
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "text/csv; charset=utf-8")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"fintrack-transactions.csv\"").body(csv);
    }

    private Ledger.Entry entry(UUID profile, UUID id, JsonNode input, Map<String, Object> previous) {
        UUID wallet = input.hasNonNull("wallet_id") ? uuid("wallet_id", text(input, "wallet_id", null))
                : (UUID) (previous == null ? db.wallet(profile) : previous).get(previous == null ? "id" : "wallet_id");
        String category = text(input, "category_id", fallback(previous, "category_id"));
        String note = text(input, "note", previous == null ? "" : value(previous, "note"));
        return new Ledger.Entry(id, wallet, uuid("category_id", category),
                type(text(input, "type", fallback(previous, "type"))),
                money(input, "amount_minor", fallback(previous, "amount_minor"), 1),
                date("occurred_on", text(input, "occurred_on", fallback(previous, "occurred_on"))),
                limited(note.strip(), "note", 0, 500));
    }

    private static String fallback(Map<String, Object> previous, String field) {
        return previous == null ? null : value(previous, field);
    }

    static String sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256(byte[] input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String safeCsv(String value) {
        String trimmed = value.stripLeading();
        boolean formula = !trimmed.isEmpty() && "=+-@".indexOf(trimmed.charAt(0)) >= 0;
        return formula || value.startsWith("\t") || value.startsWith("\r") || value.startsWith("\n") ? "'" + value : value;
    }

    private static void csvRow(BufferedWriter writer, String... columns) throws IOException {
        for (int i = 0; i < columns.length; i++) {
            if (i > 0) {
                writer.write(';');
            }
            writer.write('"');
            writer.write(columns[i].replace("\"", "\"\""));
            writer.write('"');
        }
        writer.write("\r\n");
    }
}

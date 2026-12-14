package app.fintracker;

import static app.fintracker.ApiProblem.*;
import static app.fintracker.Data.*;

import java.math.BigInteger;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/profiles/{p}")
class CapitalApi {
    private static final Set<String> KINDS = Set.of("cash", "savings", "deposit", "investment");
    private static final String TRANSFER = """
            id,profile_id,from_account_id,to_account_id,amount_minor::text AS amount_minor,occurred_on,note,version
            """;
    private static final String VALUATION = """
            id,profile_id,account_id,amount_minor::text AS amount_minor,previous_minor::text AS previous_minor,
            delta_minor::text AS delta_minor,occurred_on,request_version
            """;
    private final Data db;

    CapitalApi(Data db) {
        this.db = db;
    }

    @GetMapping("/accounts")
    Map<String, Object> list(@PathVariable UUID p) {
        db.profile(p, false);
        return items(accounts(p));
    }

    @PostMapping("/accounts")
    @Transactional
    ResponseEntity<Map<String, Object>> create(@PathVariable UUID p, @RequestBody JsonNode input) {
        var person = db.profile(p, true);
        UUID id = optionalId(input);
        String kind = text(input, "kind", null);
        if (!KINDS.contains(kind)) {
            throw invalid("kind", "Неизвестный вид счёта");
        }
        String name = name(text(input, "name", null));
        long opening = money(input, "opening_balance_minor", null, kind.equals("investment") ? 0 : -MAX);
        LocalDate start = date("tracking_start_date", text(input, "tracking_start_date", null));
        if (start.isAfter(today(person))) {
            throw rule("tracking_start_date", "Начало учёта не может быть в будущем");
        }
        var existing = db.optional(ACCOUNTS + " AND w.id=?", p, id);
        if (existing != null) {
            match(existing, "name", name, "kind", kind, "opening_balance_minor", opening, "tracking_start_date", start);
            return ResponseEntity.ok(existing);
        }
        db.jdbc.update("""
                INSERT INTO wallets(id,profile_id,name,kind,opening_balance_minor,tracking_start_date,
                                    version,created_at,updated_at) VALUES (?,?,?,?,?,?,1,now(),now())
                """, id, p, name, kind, opening, start);
        return created(p, "accounts", id, db.account(p, id));
    }

    @PatchMapping("/accounts/{id}")
    @Transactional
    Map<String, Object> patch(@PathVariable UUID p, @PathVariable UUID id, @RequestBody JsonNode input) {
        db.profile(p, true);
        var row = db.account(p, id);
        checkVersion(row, version(input));
        boolean archived = bool(input, "is_archived", (boolean) row.get("is_archived"));
        if (archived && (boolean) row.get("is_primary")) {
            throw conflict("primary_account", "Основной счёт нельзя архивировать");
        }
        db.jdbc.update("UPDATE wallets SET name=?,is_archived=?,version=version+1,updated_at=now() WHERE id=?",
                name(text(input, "name", value(row, "name"))), archived, id);
        return db.account(p, id);
    }

    @GetMapping("/capital")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> capital(@PathVariable UUID p) {
        db.profile(p, false);
        var accounts = accounts(p);
        BigInteger cash = BigInteger.ZERO;
        BigInteger investment = BigInteger.ZERO;
        for (var row : accounts) {
            if (value(row, "kind").equals("investment")) {
                investment = investment.add(exact(row, "balance_minor"));
            } else {
                cash = cash.add(exact(row, "balance_minor"));
            }
        }
        var history = db.jdbc.queryForList("""
                SELECT occurred_on AS date,sum(sum(delta_minor)) OVER(ORDER BY occurred_on)::text AS balance_minor
                FROM account_entries WHERE profile_id=? GROUP BY occurred_on ORDER BY occurred_on
                """, p);
        var valuations = db.jdbc.queryForList("SELECT " + VALUATION
                + " FROM account_valuations WHERE profile_id=? ORDER BY created_at DESC,id LIMIT 50", p);
        return fields("currency", "RUB", "total_minor", cash.add(investment).toString(), "cash_minor", cash.toString(),
                "investment_minor", investment.toString(), "accounts", accounts, "history", history, "valuations", valuations);
    }

    @GetMapping("/transfers")
    Map<String, Object> transfers(@PathVariable UUID p) {
        db.profile(p, false);
        return items(db.jdbc.queryForList("SELECT " + TRANSFER + """
                FROM account_transfers WHERE profile_id=? AND deleted_at IS NULL
                ORDER BY occurred_on DESC,created_at DESC,id LIMIT 100
                """, p));
    }

    @PostMapping("/transfers")
    @Transactional
    ResponseEntity<Map<String, Object>> transfer(@PathVariable UUID p, @RequestBody JsonNode input) {
        var person = db.profile(p, true);
        UUID id = optionalId(input);
        UUID from = uuid("from_account_id", text(input, "from_account_id", null));
        UUID to = uuid("to_account_id", text(input, "to_account_id", null));
        long amount = money(input, "amount_minor", null, 1);
        LocalDate when = date("occurred_on", text(input, "occurred_on", null));
        String note = limited(text(input, "note", "").strip(), "note", 0, 500);
        var existing = db.optional("SELECT " + TRANSFER + ",deleted_at FROM account_transfers WHERE id=?", id);
        if (existing != null) {
            match(existing, "profile_id", p);
            if (existing.remove("deleted_at") != null) {
                throw gone();
            }
            match(existing, "from_account_id", from, "to_account_id", to, "amount_minor", amount,
                    "occurred_on", when, "note", note);
            return ResponseEntity.ok(existing);
        }
        if (from.equals(to)) {
            throw rule("to_account_id", "Выберите другой счёт");
        }
        var origin = db.account(p, from);
        var target = db.account(p, to);
        if ((boolean) origin.get("is_archived") || (boolean) target.get("is_archived")) {
            throw conflict("account_archived", "Переводы на архивные счета запрещены");
        }
        validOperationDate(when, person, origin);
        validOperationDate(when, person, target);
        db.jdbc.update("""
                INSERT INTO account_transfers(id,profile_id,from_account_id,to_account_id,amount_minor,occurred_on,note)
                VALUES (?,?,?,?,?,?,?)
                """, id, p, from, to, amount, when, note);
        return created(p, "transfers", id,
                db.one("SELECT " + TRANSFER + " FROM account_transfers WHERE id=?", id));
    }

    @DeleteMapping("/transfers/{id}")
    @Transactional
    ResponseEntity<Void> cancelTransfer(@PathVariable UUID p, @PathVariable UUID id, @RequestParam String version) {
        db.profile(p, true);
        var row = db.one("SELECT version,deleted_at FROM account_transfers WHERE profile_id=? AND id=?", p, id);
        int expected = version(version);
        if (row.get("deleted_at") == null) {
            checkVersion(row, expected);
            db.jdbc.update("UPDATE account_transfers SET deleted_at=now(),updated_at=now(),version=version+1 WHERE id=?", id);
        } else if (((Number) row.get("version")).intValue() - 1 != expected) {
            throw gone();
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/accounts/{id}/valuations")
    @Transactional
    ResponseEntity<Map<String, Object>> valueAccount(@PathVariable UUID p, @PathVariable UUID id,
                                                     @RequestBody JsonNode input) {
        var person = db.profile(p, true);
        UUID valuation = optionalId(input);
        long amount = money(input, "amount_minor", null, 0);
        String expected = text(input, "expected_balance_minor", null);
        if (!expected.matches("-?(0|[1-9][0-9]{0,39})")) {
            throw invalid("expected_balance_minor", "Передайте текущий остаток счёта");
        }
        int version = version(input);
        var existing = db.optional("SELECT " + VALUATION + " FROM account_valuations WHERE id=?", valuation);
        if (existing != null) {
            match(existing, "profile_id", p, "account_id", id, "amount_minor", amount,
                    "previous_minor", expected, "request_version", version);
            return ResponseEntity.ok(existing);
        }
        var account = db.account(p, id);
        if (!value(account, "kind").equals("investment")) {
            throw rule("account_id", "Переоценка доступна для инвестиционного счёта");
        }
        if ((boolean) account.get("is_archived")) {
            throw conflict("account_archived", "Портфель в архиве");
        }
        checkVersion(account, version);
        BigInteger previous = exact(account, "balance_minor");
        if (!previous.equals(new BigInteger(expected))) {
            throw conflict("balance_conflict", "Остаток изменился. Обновите данные перед переоценкой");
        }
        var delta = BigInteger.valueOf(amount).subtract(previous);
        db.jdbc.update("""
                INSERT INTO account_valuations(id,profile_id,account_id,amount_minor,previous_minor,delta_minor,
                                               occurred_on,request_version) VALUES (?,?,?,?,?,?,?,?)
                """, valuation, p, id, amount, previous, delta, today(person), version);
        return created(p, "accounts/" + id + "/valuations", valuation,
                db.one("SELECT " + VALUATION + " FROM account_valuations WHERE id=?", valuation));
    }

    private List<Map<String, Object>> accounts(UUID profile) {
        return db.jdbc.queryForList(ACCOUNTS + " ORDER BY w.is_primary DESC,w.created_at,w.id", profile);
    }

    private static ResponseEntity<Map<String, Object>> created(UUID profile, String resource, UUID id,
                                                                Map<String, Object> body) {
        return ResponseEntity.created(URI.create("/api/v1/profiles/" + profile + "/" + resource + "/" + id)).body(body);
    }
}

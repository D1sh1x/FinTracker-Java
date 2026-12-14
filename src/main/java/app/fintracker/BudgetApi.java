package app.fintracker;

import static app.fintracker.ApiProblem.*;
import static app.fintracker.Data.*;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/profiles/{p}")
class BudgetApi {
    private final Data db;

    BudgetApi(Data db) {
        this.db = db;
    }

    @GetMapping("/summary")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> summary(@PathVariable UUID p, @RequestParam String month) {
        var profile = db.profile(p, false);
        YearMonth period = month(month);
        var rows = db.jdbc.queryForList("""
                SELECT c.id AS category_id,c.type,c.name,c.icon,c.color,sum(t.amount_minor)::text AS amount_minor
                FROM transactions t JOIN categories c ON c.id=t.category_id
                WHERE t.profile_id=? AND t.deleted_at IS NULL AND t.occurred_on>=? AND t.occurred_on<?
                GROUP BY c.id ORDER BY sum(t.amount_minor) DESC,c.name
                """, p, period.atDay(1), period.plusMonths(1).atDay(1));
        BigInteger income = BigInteger.ZERO;
        BigInteger expense = BigInteger.ZERO;
        List<Map<String, Object>> categories = new ArrayList<>();
        for (var row : rows) {
            BigInteger amount = exact(row, "amount_minor");
            if (row.remove("type").equals("income")) {
                income = income.add(amount);
            } else {
                expense = expense.add(amount);
                categories.add(row);
            }
        }
        String balance = db.jdbc.queryForObject("""
                SELECT COALESCE(sum(e.delta_minor),0)::text FROM account_entries e
                JOIN wallets w ON w.id=e.account_id WHERE e.profile_id=? AND w.kind<>'investment'
                """, String.class, p);
        var monthly = budget(p, period, null);
        BigInteger overall = active(monthly) ? exact(monthly, "limit_minor") : null;
        return fields("month", month, "currency", "RUB", "balance_minor", balance,
                "income_minor", income.toString(), "expense_minor", expense.toString(),
                "net_minor", income.subtract(expense).toString(), "categories", categories,
                "budget", overall == null ? null : overview(overall, expense, period, today(profile)),
                "category_budgets", categorySummary(p, period, overall));
    }

    @GetMapping("/budgets/{period}")
    Map<String, Object> get(@PathVariable UUID p, @PathVariable String period) {
        db.profile(p, false);
        var row = budget(p, month(period), null);
        if (!active(row)) {
            throw missing();
        }
        row.remove("deleted_at");
        return row;
    }

    @GetMapping("/category-budgets/{period}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> categories(@PathVariable UUID p, @PathVariable String period) {
        db.profile(p, false);
        YearMonth month = month(period);
        var overall = budget(p, month, null);
        return categorySummary(p, month, active(overall) ? exact(overall, "limit_minor") : null);
    }

    @PutMapping({"/budgets/{period}", "/category-budgets/{period}/{category}"})
    @Transactional
    ResponseEntity<Map<String, Object>> put(@PathVariable UUID p, @PathVariable String period,
                                            @PathVariable(required = false) UUID category, @RequestBody JsonNode input) {
        db.profile(p, true);
        YearMonth month = month(period);
        long amount = money(input, "limit_minor", null, 1);
        var current = budget(p, month, category);
        boolean active = active(current);
        if (category != null) {
            var row = db.category(p, category);
            if (!value(row, "type").equals("expense") || (!active && (boolean) row.get("is_archived"))) {
                throw rule("category_id", "Новый лимит задаётся для активной категории расходов");
            }
        }
        if (active) {
            if (!input.hasNonNull("version")) {
                throw stale();
            }
            checkVersion(current, version(input));
        } else if (input.hasNonNull("version")) {
            throw stale();
        }
        String table = table(category);
        if (current != null) {
            db.jdbc.update("UPDATE " + table
                    + " SET limit_minor=?,deleted_at=NULL,version=version+1,updated_at=now() WHERE id=?",
                    amount, current.get("id"));
        } else if (category == null) {
            db.jdbc.update("""
                    INSERT INTO monthly_budgets(id,profile_id,month,limit_minor,version,created_at,updated_at)
                    VALUES (?,?,?,?,1,now(),now())
                    """, UUID.randomUUID(), p, month.atDay(1), amount);
        } else {
            db.jdbc.update("""
                    INSERT INTO category_budgets(id,profile_id,month,category_id,limit_minor,version,created_at,updated_at)
                    VALUES (?,?,?,?,?,1,now(),now())
                    """, UUID.randomUUID(), p, month.atDay(1), category, amount);
        }
        var response = budget(p, month, category);
        response.remove("deleted_at");
        return ResponseEntity.status(active ? 200 : 201).body(response);
    }

    @DeleteMapping({"/budgets/{period}", "/category-budgets/{period}/{category}"})
    @Transactional
    ResponseEntity<Void> delete(@PathVariable UUID p, @PathVariable String period,
                                @PathVariable(required = false) UUID category, @RequestParam String version) {
        db.profile(p, true);
        var row = budget(p, month(period), category);
        if (row == null) {
            throw missing();
        }
        int expected = version(version);
        if (active(row)) {
            checkVersion(row, expected);
            db.jdbc.update("UPDATE " + table(category)
                    + " SET deleted_at=now(),updated_at=now(),version=version+1 WHERE id=?", row.get("id"));
        } else if (((Number) row.get("version")).intValue() - 1 != expected) {
            throw stale();
        }
        return ResponseEntity.noContent().build();
    }

    private Map<String, Object> budget(UUID profile, YearMonth month, UUID category) {
        if (category == null) {
            return db.optional("SELECT " + BUDGET
                    + ",deleted_at FROM monthly_budgets WHERE profile_id=? AND month=?", profile, month.atDay(1));
        }
        return db.optional("SELECT " + BUDGET
                + ",deleted_at,category_id FROM category_budgets WHERE profile_id=? AND month=? AND category_id=?",
                profile, month.atDay(1), category);
    }

    private Map<String, Object> categorySummary(UUID profile, YearMonth period, BigInteger overall) {
        var rows = db.jdbc.queryForList("""
                SELECT c.id AS category_id,c.name,c.icon,c.color,c.is_archived,
                       b.limit_minor::text AS limit_minor,b.version,COALESCE(s.spent,0)::text AS spent_minor
                FROM categories c
                LEFT JOIN category_budgets b ON b.profile_id=c.profile_id AND b.category_id=c.id
                                              AND b.month=? AND b.deleted_at IS NULL
                LEFT JOIN (
                    SELECT category_id,sum(amount_minor) spent FROM transactions
                    WHERE profile_id=? AND type='expense' AND deleted_at IS NULL AND occurred_on>=? AND occurred_on<?
                    GROUP BY category_id
                ) s ON s.category_id=c.id
                WHERE c.profile_id=? AND c.type='expense'
                  AND (NOT c.is_archived OR b.id IS NOT NULL OR s.spent IS NOT NULL)
                ORDER BY c.normalized_name,c.id
                """, period.atDay(1), profile, period.atDay(1), period.plusMonths(1).atDay(1), profile);
        BigInteger allocated = BigInteger.ZERO;
        for (var row : rows) {
            BigInteger limit = row.get("limit_minor") == null ? null : exact(row, "limit_minor");
            BigInteger spent = exact(row, "spent_minor");
            row.put("remaining_minor", limit == null ? null : limit.subtract(spent).toString());
            row.put("overspent_minor", limit == null ? "0" : spent.subtract(limit).max(BigInteger.ZERO).toString());
            row.put("used_percent", limit == null ? null : percent(limit, spent));
            if (limit != null) {
                allocated = allocated.add(limit);
            }
        }
        return fields("month", period.toString(), "items", rows, "allocated_minor", allocated.toString(),
                "overall_limit_minor", overall == null ? null : overall.toString(),
                "exceeds_overall", overall != null && allocated.compareTo(overall) > 0);
    }

    static Map<String, Object> overview(BigInteger limit, BigInteger spent, YearMonth period, LocalDate today) {
        BigInteger remaining = limit.subtract(spent);
        Integer days = YearMonth.from(today).equals(period) ? period.lengthOfMonth() - today.getDayOfMonth() + 1 : null;
        String daily = days == null ? null : remaining.max(BigInteger.ZERO).divide(BigInteger.valueOf(days)).toString();
        return fields("limit_minor", limit.toString(), "spent_minor", spent.toString(),
                "remaining_minor", remaining.toString(), "used_percent", percent(limit, spent),
                "daily_available_minor", daily, "days_remaining", days);
    }

    private static String percent(BigInteger limit, BigInteger spent) {
        return new BigDecimal(spent.multiply(BigInteger.valueOf(100)))
                .divide(new BigDecimal(limit), 1, RoundingMode.HALF_UP).toPlainString();
    }

    private static boolean active(Map<String, Object> budget) {
        return budget != null && budget.get("deleted_at") == null;
    }

    private static String table(UUID category) {
        return category == null ? "monthly_budgets" : "category_budgets";
    }
}

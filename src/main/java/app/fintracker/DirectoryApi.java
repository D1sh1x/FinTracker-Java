package app.fintracker;

import static app.fintracker.ApiProblem.*;
import static app.fintracker.Data.*;

import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/profiles")
class DirectoryApi {
    private static final List<Seed> CATEGORIES = List.of(
            new Seed("expense", "Продукты", "shopping", "#69805D"),
            new Seed("expense", "Кафе", "coffee", "#BC8761"),
            new Seed("expense", "Транспорт", "car", "#7398AE"),
            new Seed("expense", "Дом", "home", "#9690AF"),
            new Seed("expense", "Здоровье", "heart", "#BD7D83"),
            new Seed("expense", "Покупки", "bag", "#BEA067"),
            new Seed("expense", "Развлечения", "sparkles", "#8D9C79"),
            new Seed("expense", "Другое", "circle", "#91948E"),
            new Seed("income", "Зарплата", "briefcase", "#69805D"),
            new Seed("income", "Подработка", "wallet", "#7398AE"),
            new Seed("income", "Другой доход", "gift", "#9690AF"),
            new Seed("income", "Не определено", "circle", "#9690AF"),
            new Seed("expense", "Не определено", "circle", "#9690AF"));

    private final Data db;

    DirectoryApi(Data db) {
        this.db = db;
    }

    @GetMapping
    Map<String, Object> profiles() {
        return items(db.jdbc.queryForList("SELECT " + PROFILE + " FROM profiles ORDER BY created_at,id"));
    }

    @PostMapping
    @Transactional
    ResponseEntity<Map<String, Object>> createProfile(@RequestBody JsonNode input) {
        UUID id = optionalId(input);
        String title = name(text(input, "name", null));
        String timezone = zone(text(input, "timezone", "Europe/Moscow"));
        db.lockId(id);
        Map<String, Object> existing = db.optional("SELECT " + PROFILE + " FROM profiles WHERE id=?", id);
        if (existing != null) {
            match(existing, "name", title, "timezone", timezone);
            return ResponseEntity.ok(existing);
        }
        db.jdbc.update("""
                INSERT INTO profiles(id,name,timezone,currency,created_at,updated_at)
                VALUES (?,?,?,'RUB',now(),now())
                """, id, title, timezone);
        Map<String, Object> profile = db.profile(id, false);
        db.jdbc.update("""
                INSERT INTO wallets(id,profile_id,name,opening_balance_minor,tracking_start_date,
                                    version,created_at,updated_at,is_primary)
                VALUES (?,?,'Общий баланс',0,?,1,now(),now(),true)
                """, UUID.randomUUID(), id, today(profile).withDayOfMonth(1));
        for (Seed category : CATEGORIES) {
            insertCategory(id, UUID.randomUUID(), category.type(), category.name(), category.icon(), category.color());
        }
        return ResponseEntity.created(URI.create("/api/v1/profiles/" + id)).body(profile);
    }

    @GetMapping("/{p}")
    Map<String, Object> profile(@PathVariable UUID p) {
        return db.profile(p, false);
    }

    @PatchMapping("/{p}")
    @Transactional
    Map<String, Object> patchProfile(@PathVariable UUID p, @RequestBody JsonNode input) {
        Map<String, Object> current = db.profile(p, true);
        db.jdbc.update("UPDATE profiles SET name=?,timezone=?,updated_at=now() WHERE id=?",
                name(text(input, "name", value(current, "name"))),
                zone(text(input, "timezone", value(current, "timezone"))), p);
        return db.profile(p, false);
    }

    @GetMapping("/{p}/wallet")
    Map<String, Object> wallet(@PathVariable UUID p) {
        return db.wallet(p);
    }

    @PatchMapping("/{p}/wallet")
    @Transactional
    Map<String, Object> patchWallet(@PathVariable UUID p, @RequestBody JsonNode input) {
        Map<String, Object> profile = db.profile(p, true);
        Map<String, Object> wallet = db.wallet(p);
        checkVersion(wallet, version(input));
        LocalDate start = date("tracking_start_date", text(input, "tracking_start_date",
                value(wallet, "tracking_start_date")));
        if (start.isAfter(today(profile))) {
            throw rule("tracking_start_date", "Начало учёта не может быть в будущем");
        }
        Object id = wallet.get("id");
        if (db.exists("""
                SELECT 1 FROM transactions WHERE profile_id=? AND wallet_id=? AND deleted_at IS NULL AND occurred_on<?
                UNION ALL SELECT 1 FROM account_transfers
                WHERE profile_id=? AND (from_account_id=? OR to_account_id=?) AND deleted_at IS NULL AND occurred_on<?
                """, p, id, start, p, id, id, start)) {
            throw conflict("tracking_start_date", "До выбранной даты есть операции");
        }
        db.jdbc.update("""
                UPDATE wallets SET opening_balance_minor=?,tracking_start_date=?,version=version+1,updated_at=now()
                WHERE id=?
                """, money(input, "opening_balance_minor", value(wallet, "opening_balance_minor"), -MAX),
                start, id);
        return db.wallet(p);
    }

    @GetMapping("/{p}/categories")
    Map<String, Object> categories(@PathVariable UUID p,
                                   @RequestParam(required = false) String type,
                                   @RequestParam(name = "include_archived", defaultValue = "false") boolean archived) {
        db.profile(p, false);
        if (type != null) {
            Data.type(type);
        }
        return items(db.jdbc.queryForList("SELECT " + CATEGORY + """
                 FROM categories WHERE profile_id=? AND (CAST(? AS text) IS NULL OR type=?)
                   AND (? OR NOT is_archived) ORDER BY normalized_name,id
                """, p, type, type, archived));
    }

    @PostMapping("/{p}/categories")
    @Transactional
    ResponseEntity<Map<String, Object>> createCategory(@PathVariable UUID p, @RequestBody JsonNode input) {
        db.profile(p, true);
        UUID id = optionalId(input);
        String type = type(text(input, "type", null));
        String name = name(text(input, "name", null));
        String icon = icon(text(input, "icon", "circle"));
        String color = color(text(input, "color", "#9690AF"));
        var existing = db.optional("SELECT " + CATEGORY + " FROM categories WHERE id=?", id);
        if (existing != null) {
            match(existing, "profile_id", p, "type", type, "name", name, "icon", icon, "color", color);
            return ResponseEntity.ok(existing);
        }
        insertCategory(p, id, type, name, icon, color);
        return ResponseEntity.created(URI.create("/api/v1/profiles/" + p + "/categories/" + id))
                .body(db.category(p, id));
    }

    @PatchMapping("/{p}/categories/{id}")
    @Transactional
    Map<String, Object> patchCategory(@PathVariable UUID p, @PathVariable UUID id, @RequestBody JsonNode input) {
        db.profile(p, true);
        var row = db.category(p, id);
        String name = name(text(input, "name", value(row, "name")));
        checkName(p, id, value(row, "type"), name);
        db.jdbc.update("""
                UPDATE categories SET name=?,normalized_name=?,icon=?,color=?,is_archived=?,updated_at=now()
                WHERE id=? AND profile_id=?
                """, name, categoryName(name), icon(text(input, "icon", value(row, "icon"))),
                color(text(input, "color", value(row, "color"))),
                bool(input, "is_archived", (boolean) row.get("is_archived")), id, p);
        return db.category(p, id);
    }

    private void insertCategory(UUID profile, UUID id, String type, String name, String icon, String color) {
        checkName(profile, id, type, name);
        db.jdbc.update("""
                INSERT INTO categories(id,profile_id,type,name,normalized_name,icon,color,is_archived,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,false,now(),now())
                """, id, profile, type, name, categoryName(name), icon, color);
    }

    private void checkName(UUID profile, UUID id, String type, String name) {
        if (db.exists("SELECT 1 FROM categories WHERE profile_id=? AND type=? AND normalized_name=? AND id<>?",
                profile, type, categoryName(name), id)) {
            throw conflict("category_name", "Категория с таким названием уже существует");
        }
    }

    private static String icon(String value) {
        if (!value.matches("[a-z][a-z0-9_-]{0,29}")) {
            throw invalid("icon", "Недопустимый значок");
        }
        return value;
    }

    private static String color(String value) {
        if (!value.matches("#[0-9a-fA-F]{6}")) {
            throw invalid("color", "Ожидается цвет в формате #RRGGBB");
        }
        return value.toUpperCase(java.util.Locale.ROOT);
    }

    private record Seed(String type, String name, String icon, String color) {}
}

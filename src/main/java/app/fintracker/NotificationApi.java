package app.fintracker;

import static app.fintracker.ApiProblem.*;
import static app.fintracker.Data.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/profiles/{p}/notification-imports")
class NotificationApi {
    static final String BANK_PACKAGE = "ru.wildberries.bank";
    private static final String AMOUNT = "[0-9]+(?: [0-9]{3})*(?:[,.][0-9]{1,2})?";
    private static final String RUB = "(?:₽|руб\\.?)";
    private static final Pattern PURCHASE = Pattern.compile(
            "^Покупка (" + AMOUNT + ") *" + RUB + " по карте [*•·]+[0-9]{4} (.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern AVAILABLE = Pattern.compile(
            "\\.? Доступно " + AMOUNT + " *" + RUB + "\\.?$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private final Data db;
    private final Ledger ledger;
    private final ObjectMapper json;

    NotificationApi(Data db, Ledger ledger, ObjectMapper json) {
        this.db = db;
        this.ledger = ledger;
        this.json = json;
    }

    @PostMapping
    @Transactional
    ResponseEntity<Map<String, Object>> importPurchase(@PathVariable UUID p, @RequestBody JsonNode input)
            throws JsonProcessingException {
        UUID id = uuid("id", text(input, "id", null));
        UUID wallet = uuid("wallet_id", text(input, "wallet_id", null));
        String sourcePackage = text(input, "package_name", null);
        if (!BANK_PACKAGE.equals(sourcePackage)) {
            throw invalid("package_name", "Поддерживается только приложение WB Банка");
        }
        String notification = limited(text(input, "text", null), "text", 1, 2000);
        String timestamp = text(input, "posted_at", null);
        OffsetDateTime posted;
        try {
            posted = OffsetDateTime.parse(timestamp);
            if (posted.toInstant().isAfter(Instant.now().plusSeconds(300))) {
                throw new DateTimeParseException("Future notification", timestamp, 0);
            }
        } catch (DateTimeParseException e) {
            throw invalid("posted_at", "Проверьте время уведомления");
        }
        Purchase purchase = parse(notification);
        var profile = db.profile(p, true);
        String hash = TransactionApi.sha256(json.writeValueAsString(fields("id", id, "wallet_id", wallet,
                        "package_name", sourcePackage, "text", notification, "posted_at", timestamp))
                .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
                .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029"));
        var previous = db.optional("SELECT profile_id,request_sha256,transaction_id FROM notification_receipts WHERE id=?", id);
        if (previous != null) {
            match(previous, "profile_id", p, "request_sha256", hash);
            return ResponseEntity.ok(receipt(id, previous.get("transaction_id")));
        }
        UUID category = category(p, purchase.description());
        UUID operation = UUID.randomUUID();
        var entry = new Ledger.Entry(operation, wallet, category, "expense", purchase.amount(),
                posted.atZoneSameInstant(ZoneId.of(value(profile, "timezone"))).toLocalDate(), purchase.description());
        ledger.validate(p, profile, entry, null);
        ledger.insert(p, entry, "notification");
        db.jdbc.update("""
                INSERT INTO notification_receipts(id,profile_id,request_sha256,transaction_id) VALUES (?,?,?,?)
                """, id, p, hash, operation);
        return ResponseEntity.status(201).body(receipt(id, operation));
    }

    static Purchase parse(String notification) {
        var match = PURCHASE.matcher(notification.replaceAll("(?U)\\s+", " ").strip());
        if (match.matches()) {
            String description = AVAILABLE.matcher(match.group(2)).replaceFirst("").strip().replaceFirst("\\.$", "");
            if (!description.isBlank() && description.codePointCount(0, description.length()) <= 500
                    && !description.contains("₽") && !description.toLowerCase(Locale.ROOT).contains("доступно")) {
                try {
                    long amount = new BigDecimal(match.group(1).replace(" ", "").replace(',', '.'))
                            .movePointRight(2).longValueExact();
                    if (amount > 0 && amount <= MAX) {
                        return new Purchase(amount, description);
                    }
                } catch (ArithmeticException ignored) {
                    // Report the same validation error for malformed and out-of-range purchases.
                }
            }
        }
        throw new ApiProblem(422, "notification_unrecognized", "Уведомление не похоже на покупку WB Банка", Map.of());
    }

    private UUID category(UUID profile, String description) {
        var row = db.optional("""
                SELECT id FROM categories WHERE profile_id=? AND type='expense' AND NOT is_archived
                  AND normalized_name IN (?,'не определено') ORDER BY (normalized_name=?) DESC LIMIT 1
                """, profile, merchantCategory(description), merchantCategory(description));
        if (row == null) {
            throw conflict("unknown_category_missing", "Восстановите категорию расходов «Не определено»");
        }
        return (UUID) row.get("id");
    }

    static String merchantCategory(String description) {
        String merchant = description.toLowerCase(Locale.ROOT);
        if (startsWithMerchant(merchant, List.of("транспорт краснодара", "яндекс go", "яндекс такси", "yandex go"))) {
            return "транспорт";
        }
        if (startsWithMerchant(merchant, List.of("магнит", "пятёрочка", "пятерочка", "перекрёсток", "перекресток"))) {
            return "продукты";
        }
        return "не определено";
    }

    private static boolean startsWithMerchant(String merchant, List<String> names) {
        return names.stream().anyMatch(name -> merchant.equals(name) || merchant.startsWith(name + " "));
    }

    private static Map<String, Object> receipt(UUID id, Object operation) {
        return fields("id", id, "transaction_id", operation, "status", "imported");
    }

    record Purchase(long amount, String description) {}
}

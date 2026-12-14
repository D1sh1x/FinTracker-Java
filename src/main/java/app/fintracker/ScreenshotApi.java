package app.fintracker;

import static app.fintracker.ApiProblem.*;
import static app.fintracker.Data.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.UUID;
import javax.imageio.ImageIO;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/profiles/{p}/imports")
class ScreenshotApi {
    private static final String PROJECTION = """
            id,profile_id,account_id AS wallet_id,capture_date,status,version,created_at,updated_at,
            result::text AS result,error,receipt::text AS receipt,confirmed_hash
            """;
    private final Data db;
    private final Ledger ledger;
    private final ObjectMapper json;

    ScreenshotApi(Data db, Ledger ledger, ObjectMapper json) {
        this.db = db;
        this.ledger = ledger;
        this.json = json;
    }

    @GetMapping
    Map<String, Object> list(@PathVariable UUID p) {
        db.profile(p, false);
        var rows = db.jdbc.queryForList("SELECT " + PROJECTION + """
                FROM screenshot_imports WHERE profile_id=? ORDER BY created_at DESC,id LIMIT 20
                """, p);
        return items(rows.stream().map(row -> expose(p, row, false)).toList());
    }

    @GetMapping("/{id}")
    Map<String, Object> get(@PathVariable UUID p, @PathVariable UUID id) {
        return expose(p, read(p, id, false), true);
    }

    @PostMapping(consumes = "multipart/form-data")
    @Transactional(rollbackFor = IOException.class)
    ResponseEntity<Map<String, Object>> upload(@PathVariable UUID p, @RequestParam("capture_date") String capture,
                                                @RequestParam("image") MultipartFile upload) throws IOException {
        var person = db.profile(p, false);
        LocalDate date = date("capture_date", capture);
        if (date.isAfter(today(person))) {
            throw rule("capture_date", "Дата съёмки не может быть в будущем");
        }
        byte[] image = upload.getBytes();
        validateImage(image);
        db.profile(p, true);
        String hash = TransactionApi.sha256(image);
        var previous = db.optional("SELECT " + PROJECTION + " FROM screenshot_imports WHERE profile_id=? AND file_sha256=? FOR UPDATE", p, hash);
        if (previous != null) {
            if (Set.of("failed", "cancelled").contains(value(previous, "status"))) {
                db.jdbc.update("""
                        UPDATE screenshot_imports SET status='queued',image=?,capture_date=?,result='{}',error='',
                            version=version+1,updated_at=now() WHERE id=?
                        """, image, date, previous.get("id"));
                return ResponseEntity.accepted().body(get(p, (UUID) previous.get("id")));
            }
            return ResponseEntity.ok(expose(p, previous, true));
        }
        UUID id = UUID.randomUUID();
        db.jdbc.update("""
                INSERT INTO screenshot_imports(id,profile_id,file_sha256,capture_date,status,image,account_id)
                VALUES (?,?,?,?,'queued',?,?)
                """, id, p, hash, date, image, db.wallet(p).get("id"));
        return ResponseEntity.accepted().body(get(p, id));
    }

    @PatchMapping("/{id}/rows")
    @Transactional(rollbackFor = JsonProcessingException.class)
    Map<String, Object> edit(@PathVariable UUID p, @PathVariable UUID id, @RequestBody JsonNode input)
            throws JsonProcessingException {
        db.profile(p, true);
        var job = read(p, id, true);
        mutable(job, version(input));
        UUID account = account(input, job);
        requireCashAccount(p, account);
        ObjectNode result = result(job);
        var previous = index(result.path("rows"));
        List<Map<String, Object>> edited = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode row : inputRows(input, 0)) {
            String rowId = uuid("id", text(row, "id", null)).toString();
            if (!seen.add(rowId)) {
                throw invalid("rows", "ID строк должны быть различными");
            }
            String description = limited(text(row, "description", "").strip(), "description", 0, 500);
            String direction = text(row, "type", "unknown");
            if (!direction.equals("unknown")) {
                type(direction);
            }
            String amount = row.hasNonNull("amount_minor") ? Long.toString(money(row, "amount_minor", null, 1)) : null;
            String date = row.hasNonNull("date") ? date("date", text(row, "date", null)).toString() : null;
            String categoryId = text(row, "category_id", "");
            String categoryName = "Не определено";
            if (!categoryId.isEmpty()) {
                var category = db.category(p, uuid("category_id", categoryId));
                if (!value(category, "type").equals(direction)) {
                    throw rule("category_id", "Категория должна соответствовать направлению");
                }
                categoryName = value(category, "name");
            }
            var old = previous.get(rowId);
            List<String> issues = new ArrayList<>();
            if (amount == null) issues.add("Укажите сумму");
            if (date == null) issues.add("Укажите дату");
            if (description.isEmpty()) issues.add("Укажите название");
            if (direction.equals("unknown")) issues.add("Укажите направление");
            edited.add(fields("id", rowId, "description", description, "type", direction, "amount_minor", amount,
                    "date", date, "category_id", categoryId, "category_name", categoryName,
                    "source", old == null ? "" : old.path("source").asText(),
                    "bank_category", old == null ? "" : old.path("bank_category").asText(),
                    "reason", "Поля проверены и исправлены пользователем", "issues", issues));
        }
        result.set("rows", json.valueToTree(edited));
        db.jdbc.update("""
                UPDATE screenshot_imports SET account_id=?,result=CAST(? AS jsonb),version=version+1,updated_at=now()
                WHERE id=?
                """, account, json.writeValueAsString(result), id);
        return get(p, id);
    }

    @PostMapping("/{id}/confirm")
    @Transactional(rollbackFor = JsonProcessingException.class)
    JsonNode confirm(@PathVariable UUID p, @PathVariable UUID id, @RequestBody JsonNode input) throws JsonProcessingException {
        var selected = inputRows(input, 1);
        var person = db.profile(p, true);
        var job = read(p, id, true);
        int version = version(input);
        var normalized = json.createObjectNode();
        String requested = text(input, "wallet_id", "");
        if (!requested.isEmpty()) normalized.put("wallet_id", uuid("wallet_id", requested).toString());
        normalized.put("version", version);
        var confirmation = normalized.putArray("rows");
        for (JsonNode selection : selected) {
            confirmation.addObject().put("id", uuid("id", text(selection, "id", null)).toString())
                    .put("allow_duplicate", bool(selection, "allow_duplicate", false));
        }
        String hash = TransactionApi.sha256(json.writeValueAsString(normalized));
        if (value(job, "status").equals("confirmed")) {
            if (!hash.equals(job.get("confirmed_hash"))) {
                throw conflict("import_confirmed", "Этот импорт уже подтверждён с другим набором строк");
            }
            return parse(job.get("receipt"));
        }
        mutable(job, version);
        UUID account = account(input, job);
        requireCashAccount(p, account);
        var draft = index(result(job).path("rows"));
        List<Ledger.Entry> operations = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode selection : confirmation) {
            String selectionId = selection.path("id").asText();
            JsonNode row = draft.get(selectionId);
            if (row == null || !seen.add(selectionId)) {
                throw invalid("rows", "Выбрана неизвестная или повторная строка");
            }
            String direction = type(text(row, "type", null));
            UUID category = row.path("category_id").asText().isEmpty()
                    ? (UUID) db.one("""
                        SELECT id FROM categories WHERE profile_id=? AND type=? AND NOT is_archived
                          AND normalized_name='не определено'
                        """, p, direction).get("id")
                    : uuid("category_id", text(row, "category_id", null));
            var entry = new Ledger.Entry(UUID.randomUUID(), account, category, direction,
                    money(row, "amount_minor", null, 1), date("date", text(row, "date", null)),
                    limited(text(row, "description", null).strip(), "description", 1, 500));
            ledger.validate(p, person, entry, null);
            if (!selection.path("allow_duplicate").asBoolean() && !duplicates(p, row).isEmpty()) {
                throw conflict("possible_duplicate", "Есть похожая операция. Подтвердите, что это отдельная запись.");
            }
            operations.add(entry);
        }
        List<Map<String, Object>> saved = new ArrayList<>();
        for (var entry : operations) {
            ledger.insert(p, entry, "screenshot");
            // JSON receipts contain the same date and amount representations as the regular transaction endpoint.
            saved.add(ledger.visible(p, entry.id()));
        }
        JsonNode receipt = json.valueToTree(items(saved));
        db.jdbc.update("""
                UPDATE screenshot_imports SET status='confirmed',version=version+1,updated_at=now(),
                    account_id=?,image=NULL,confirmed_hash=?,receipt=CAST(? AS jsonb) WHERE id=?
                """, account, hash, json.writeValueAsString(receipt), id);
        return receipt;
    }

    @PostMapping("/{id}/cancel")
    @Transactional
    Map<String, Object> cancel(@PathVariable UUID p, @PathVariable UUID id, @RequestBody JsonNode input) {
        db.profile(p, true);
        var job = read(p, id, true);
        int version = version(input);
        if (value(job, "status").equals("confirmed")) {
            throw conflict("import_confirmed", "Импорт уже подтверждён");
        }
        if (!value(job, "status").equals("cancelled")) {
            checkVersion(job, version);
            db.jdbc.update("""
                    UPDATE screenshot_imports SET status='cancelled',image=NULL,lease_until=NULL,lease_token=NULL,
                        version=version+1,updated_at=now() WHERE id=?
                    """, id);
        }
        return get(p, id);
    }

    private Map<String, Object> read(UUID p, UUID id, boolean lock) {
        return db.one("SELECT " + PROJECTION + " FROM screenshot_imports WHERE profile_id=? AND id=?"
                + (lock ? " FOR UPDATE" : ""), p, id);
    }

    private Map<String, Object> expose(UUID p, Map<String, Object> job, boolean includeDuplicates) {
        var draft = result(job);
        job.put("result", draft);
        job.put("receipt", parse(job.get("receipt")));
        job.remove("confirmed_hash");
        Map<String, Object> matches = new LinkedHashMap<>();
        if (includeDuplicates && value(job, "status").equals("ready")) {
            for (JsonNode row : draft.path("rows")) {
                var similar = duplicates(p, row);
                if (!similar.isEmpty()) {
                    matches.put(row.path("id").asText(), similar);
                }
            }
        }
        job.put("duplicates", matches);
        return job;
    }

    private List<Map<String, Object>> duplicates(UUID p, JsonNode row) {
        if (!row.hasNonNull("amount_minor") || !row.hasNonNull("date")
                || !Set.of("income", "expense").contains(row.path("type").asText())) {
            return List.of();
        }
        var rows = db.jdbc.queryForList("SELECT " + OPERATION + """
                 FROM transactions t WHERE t.profile_id=? AND t.deleted_at IS NULL
                   AND t.occurred_on=? AND t.type=? AND t.amount_minor=? ORDER BY t.id LIMIT 5
                """, p, date("date", text(row, "date", null)), row.path("type").asText(), money(row, "amount_minor", null, 1));
        rows.forEach(transaction -> transaction.remove("deleted_at"));
        return rows;
    }

    private ObjectNode result(Map<String, Object> job) {
        var draft = (ObjectNode) parse(job.get("result"));
        if (!draft.has("rows")) draft.putArray("rows");
        if (!draft.has("lines")) draft.putArray("lines");
        if (!draft.has("warnings")) draft.putArray("warnings");
        if (!draft.has("metrics")) draft.putObject("metrics");
        if (!draft.has("text")) draft.put("text", "");
        if (!draft.has("ocr")) draft.put("ocr", "");
        if (!draft.has("model")) draft.put("model", "");
        return draft;
    }

    private JsonNode parse(Object value) {
        try {
            return value == null ? null : json.readTree(value.toString());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid stored screenshot metadata", e);
        }
    }

    private static Map<String, JsonNode> index(JsonNode rows) {
        Map<String, JsonNode> index = new LinkedHashMap<>();
        rows.forEach(row -> index.put(row.path("id").asText(), row));
        return index;
    }

    private static JsonNode inputRows(JsonNode input, int minimum) {
        var rows = input.path("rows");
        if (!rows.isArray() || rows.size() < minimum || rows.size() > 30) {
            throw invalid("rows", "Допускается от " + minimum + " до 30 строк");
        }
        return rows;
    }

    private static UUID account(JsonNode input, Map<String, Object> job) {
        String selected = text(input, "wallet_id", "");
        return selected.isEmpty() ? (UUID) job.get("wallet_id") : uuid("wallet_id", selected);
    }

    private void requireCashAccount(UUID p, UUID id) {
        var account = db.account(p, id);
        if (value(account, "kind").equals("investment") || (boolean) account.get("is_archived")) {
            throw rule("wallet_id", "Выберите активный денежный счёт");
        }
    }

    private static void mutable(Map<String, Object> job, int version) {
        if (!value(job, "status").equals("ready")) {
            throw conflict("import_not_ready", "Черновик недоступен для изменения");
        }
        checkVersion(job, version);
    }

    private static void validateImage(byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > 10 * 1024 * 1024) {
            throw invalid("image", "Загрузите PNG или JPEG размером до 10 МиБ");
        }
        try (var stream = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (readers.hasNext()) {
                var reader = readers.next();
                try {
                    reader.setInput(stream);
                    if (Set.of("png", "jpeg").contains(reader.getFormatName().toLowerCase(java.util.Locale.ROOT))
                            && (long) reader.getWidth(0) * reader.getHeight(0) <= 20_000_000) {
                        return;
                    }
                } finally {
                    reader.dispose();
                }
            }
        } catch (IOException e) {
            throw invalid("image", "Не удалось открыть PNG или JPEG");
        }
        throw invalid("image", "Загрузите PNG или JPEG размером до 20 мегапикселей");
    }
}

package app.fintracker;

import static app.fintracker.Data.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class ScreenshotWorker {
    private static final Logger LOG = LoggerFactory.getLogger(ScreenshotWorker.class);
    private static final String AMOUNT = "\\s*([0-9]{1,3}(?:[ \\u00a0\\u202f][0-9]{3})+|[0-9]+)(?:[,.]([0-9]{1,2}))?";
    private static final Pattern CURRENCY = Pattern.compile("([+−-]?)" + AMOUNT + "\\s*(?:₽|руб\\.?|RUB)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern SIGNED = Pattern.compile("([+−-])" + AMOUNT + "(?![.,0-9])");
    private static final Pattern HEADER = Pattern.compile("([0-9]{1,2})(?:[./ ]+)([0-9]{1,2}|[а-яё]+)(?:[./ ]+([0-9]{4}))?");
    private static final List<String> MONTHS = List.of("января", "февраля", "марта", "апреля", "мая", "июня",
            "июля", "августа", "сентября", "октября", "ноября", "декабря");
    private static final List<String> TOTALS = List.of("баланс", "остаток", "итого", "потрачено за",
            "всего за", "доступно", "расходы за", "доходы за");
    private final Data db;
    private final ObjectMapper json;
    private final String tesseract;
    private final String languages;

    ScreenshotWorker(Data db, ObjectMapper json,
                     @Value("${FINTRACK_TESSERACT:tesseract}") String tesseract,
                     @Value("${FINTRACK_OCR_LANG:rus+eng}") String languages) {
        this.db = db;
        this.json = json;
        this.tesseract = tesseract;
        this.languages = languages;
    }

    @Scheduled(initialDelay = 3000, fixedDelay = 1500)
    void processNext() {
        UUID lease = UUID.randomUUID();
        var job = db.optional("""
                UPDATE screenshot_imports SET status='processing',lease_token=?,lease_until=now()+interval '3 minutes',
                    version=version+1,updated_at=now()
                WHERE id=(
                    SELECT id FROM screenshot_imports
                    WHERE status='queued' OR (status='processing' AND lease_until<now())
                    ORDER BY created_at,id FOR UPDATE SKIP LOCKED LIMIT 1
                )
                RETURNING id,profile_id,capture_date,image
                """, lease);
        if (job == null) {
            return;
        }
        try {
            String text = recognize((byte[]) job.get("image"));
            var rows = parse(text, LocalDate.parse(value(job, "capture_date")));
            assignCategories((UUID) job.get("profile_id"), rows);
            List<String> warnings = rows.isEmpty()
                    ? List.of("Распознанных операций нет. Добавьте строки вручную после сверки.") : List.of();
            var result = fields("ocr", "tesseract", "text", text, "rows", rows, "warnings", warnings,
                    "lines", List.of(), "model", "category-rules", "metrics", Map.of());
            finish(job.get("id"), lease, "ready", "", json.writeValueAsString(result));
        } catch (IOException | InterruptedException e) {
            LOG.warn("Screenshot task {} failed: {}", job.get("id"), e.getClass().getSimpleName());
            finish(job.get("id"), lease, "failed", "Не удалось выполнить OCR. Повторите загрузку или внесите операцию вручную.", "{}");
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void finish(Object id, UUID lease, String status, String error, String result) {
        db.jdbc.update("""
                UPDATE screenshot_imports SET status=?,error=?,result=CAST(? AS jsonb),image=NULL,
                    lease_token=NULL,lease_until=NULL,version=version+1,updated_at=now()
                WHERE id=? AND status='processing' AND lease_token=?
                """, status, error, result, id, lease);
    }

    private String recognize(byte[] image) throws IOException, InterruptedException {
        var directory = Files.createTempDirectory("fintracker-ocr-");
        var input = directory.resolve("image");
        var output = directory.resolve("ocr.txt");
        Process process = null;
        try {
            Files.write(input, image);
            process = new ProcessBuilder(tesseract, input.toString(), "stdout", "-l", languages, "--psm", "6")
                    .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(90, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("OCR process failed");
            }
            try (var stream = Files.newInputStream(output)) {
                return new String(stream.readNBytes(64_000), StandardCharsets.UTF_8);
            }
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            Files.deleteIfExists(output);
            Files.deleteIfExists(input);
            Files.deleteIfExists(directory);
        }
    }

    static List<Map<String, Object>> parse(String text, LocalDate capture) {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate date = null;
        String pending = "";
        for (String line : text.lines().toList()) {
            String source = line.strip();
            if (source.isEmpty()) {
                continue;
            }
            String lower = source.toLowerCase(Locale.ROOT);
            if (lower.equals("сегодня") || lower.equals("вчера") || lower.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                    || HEADER.matcher(lower).matches()) {
                date = dateHeader(lower, capture);
                pending = "";
                continue;
            }
            if (TOTALS.stream().anyMatch(lower::contains)) {
                pending = "";
                continue;
            }
            var matcher = CURRENCY.matcher(source);
            if (!matcher.find()) {
                matcher = SIGNED.matcher(source);
                if (!matcher.find()) {
                    pending = source;
                    continue;
                }
            }
            String sign = matcher.group(1);
            String amount = minor(matcher.group(2), matcher.group(3));
            String description = (source.substring(0, matcher.start()) + " "
                    + source.substring(matcher.end())).strip().replaceAll("(?U)\\s+", " ");
            if (description.isEmpty()) {
                description = pending;
            }
            String type = sign.equals("+") ? "income" : (sign.isEmpty() ? "unknown" : "expense");
            List<String> issues = new ArrayList<>();
            if (matcher.find()) {
                description = source;
                amount = null;
                type = "unknown";
                issues.add("В строке несколько сумм. Уточните операцию.");
            }
            if (date == null) {
                issues.add("Укажите дату");
            }
            if (type.equals("unknown")) {
                issues.add("Укажите направление");
            }
            if (description.length() > 500) {
                int end = description.offsetByCodePoints(0, Math.min(500, description.codePointCount(0, description.length())));
                description = description.substring(0, end);
            }
            rows.add(fields("id", UUID.randomUUID().toString(), "description", description, "type", type,
                    "date", date == null ? null : date.toString(), "amount_minor", amount, "source", source,
                    "category_id", "", "category_name", "Не определено", "reason", "Сверьте с оригиналом", "issues", issues));
            if (rows.size() == 30) {
                break;
            }
            pending = "";
        }
        return rows;
    }

    private void assignCategories(UUID profile, List<Map<String, Object>> rows) {
        for (var row : rows) {
            String type = value(row, "type");
            String named = type.equals("expense") ? NotificationApi.merchantCategory(value(row, "description")) : "не определено";
            var category = db.optional("""
                    SELECT id,name FROM categories WHERE profile_id=? AND type=? AND NOT is_archived
                      AND normalized_name IN (?,'не определено') ORDER BY (normalized_name=?) DESC LIMIT 1
                    """, profile, type, named, named);
            if (category != null) {
                row.put("category_id", value(category, "id"));
                row.put("category_name", value(category, "name"));
            }
        }
    }

    private static String minor(String whole, String fraction) {
        try {
            var amount = new BigDecimal(whole.replaceAll("(?U)\\s", "") + "." + (fraction == null ? "00" : fraction))
                    .movePointRight(2).longValueExact();
            return amount >= 1 && amount <= MAX ? Long.toString(amount) : null;
        } catch (ArithmeticException e) {
            return null;
        }
    }

    private static LocalDate dateHeader(String name, LocalDate capture) {
        if (name.equals("сегодня") || name.equals("вчера")) {
            return name.equals("сегодня") ? capture : capture.minusDays(1);
        }
        try {
            var match = HEADER.matcher(name);
            if (!match.matches()) {
                return LocalDate.parse(name);
            }
            int month = match.group(2).matches("[0-9]+") ? Integer.parseInt(match.group(2)) : MONTHS.indexOf(match.group(2)) + 1;
            int year = match.group(3) == null ? capture.getYear() : Integer.parseInt(match.group(3));
            return LocalDate.of(year, month, Integer.parseInt(match.group(1)));
        } catch (DateTimeException e) {
            return null;
        }
    }
}

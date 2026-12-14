package app.fintracker;

import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

final class ApiProblem extends RuntimeException {
    final int status;
    final String code;
    final Map<String, String> fields;

    ApiProblem(int status, String code, String message, Map<String, String> fields) {
        super(message);
        this.status = status;
        this.code = code;
        this.fields = fields;
    }

    static ApiProblem invalid(String field, String message) {
        return new ApiProblem(400, "validation_error", message, Map.of(field, message));
    }

    static ApiProblem rule(String field, String message) {
        return new ApiProblem(422, "validation_error", message, Map.of(field, message));
    }

    static ApiProblem missing() {
        return new ApiProblem(404, "not_found", "Запись не найдена", Map.of());
    }

    static ApiProblem gone() {
        return new ApiProblem(410, "gone", "Запись удалена", Map.of());
    }

    static ApiProblem conflict(String code, String message) {
        return new ApiProblem(409, code, message, Map.of());
    }

    static ApiProblem duplicate() {
        return conflict("duplicate_id", "Этот идентификатор уже использован для других данных");
    }

    static ApiProblem stale() {
        return conflict("stale_version", "Запись изменилась. Обновите данные и повторите действие");
    }

    static ApiProblem unavailable(String message) {
        return new ApiProblem(503, "not_ready", message, Map.of());
    }
}

@RestControllerAdvice
class ApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ApiProblem.class)
    ResponseEntity<Map<String, Object>> problem(ApiProblem problem) {
        String requestId = UUID.randomUUID().toString();
        return ResponseEntity.status(problem.status).header("X-Request-ID", requestId)
                .body(Map.of("error", Map.of("code", problem.code, "message", problem.getMessage(),
                        "fields", problem.fields, "request_id", requestId)));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class, MissingServletRequestPartException.class})
    ResponseEntity<Map<String, Object>> badRequest() {
        return problem(ApiProblem.invalid("request", "Проверьте параметры запроса"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<Map<String, Object>> tooLarge() {
        return problem(new ApiProblem(413, "file_too_large", "Размер файла превышает 10 МиБ", Map.of()));
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<Map<String, Object>> duplicate() {
        return problem(ApiProblem.duplicate());
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, Object>> database(DataAccessException failure, HttpServletResponse response) {
        String kind = failure.getMostSpecificCause() instanceof java.sql.SQLException sql
                ? sql.getSQLState() : failure.getClass().getSimpleName();
        LOG.warn("Database request failed: {}", kind);
        return response.isCommitted() ? null : problem(ApiProblem.unavailable("Ошибка обращения к хранилищу"));
    }
}

package app.fintracker;

import static app.fintracker.ApiProblem.*;
import static app.fintracker.Data.*;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;

@Service
class Ledger {
    private final Data db;

    Ledger(Data db) {
        this.db = db;
    }

    record Entry(UUID id, UUID wallet, UUID category, String type, long amount, LocalDate date, String note) {}

    Map<String, Object> operation(UUID profile, UUID id) {
        return db.one("SELECT " + OPERATION + " FROM transactions t WHERE t.profile_id=? AND t.id=?", profile, id);
    }

    Map<String, Object> visible(UUID profile, UUID id) {
        var row = operation(profile, id);
        if (row.remove("deleted_at") != null) {
            throw gone();
        }
        return row;
    }

    void validate(UUID profile, Map<String, Object> person, Entry input, Map<String, Object> previous) {
        var account = db.account(profile, input.wallet());
        var category = db.category(profile, input.category());
        if (value(account, "kind").equals("investment")
                || ((boolean) account.get("is_archived")
                && (previous == null || !input.wallet().equals(previous.get("wallet_id"))))) {
            throw rule("wallet_id", "Выберите активный денежный счёт");
        }
        if (!input.type().equals(value(category, "type"))
                || ((boolean) category.get("is_archived")
                && (previous == null || !input.category().equals(previous.get("category_id"))))) {
            throw rule("category_id", "Выберите активную категорию нужного типа");
        }
        validOperationDate(input.date(), person, account);
    }

    void insert(UUID profile, Entry input, String source) {
        db.jdbc.update("""
                INSERT INTO transactions(id,profile_id,wallet_id,category_id,type,amount_minor,occurred_on,note,
                                         source,version,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,1,now(),now())
                """, input.id(), profile, input.wallet(), input.category(), input.type(),
                input.amount(), input.date(), input.note(), source);
    }

    void update(UUID profile, Entry input) {
        db.jdbc.update("""
                UPDATE transactions SET wallet_id=?,category_id=?,type=?,amount_minor=?,occurred_on=?,note=?,
                                        version=version+1,updated_at=now()
                WHERE profile_id=? AND id=?
                """, input.wallet(), input.category(), input.type(), input.amount(), input.date(), input.note(),
                profile, input.id());
    }
}

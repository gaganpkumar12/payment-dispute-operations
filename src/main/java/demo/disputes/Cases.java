package demo.disputes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class Cases {
    record Event(String eventId, String kind, String entity, String payment, long revision, JsonNode body) {}
    record Approval(String reviewer, JsonNode evidence) {}
    static final Set<String> KINDS = Set.of("dispute", "order", "payment", "refund", "delivery");
    private final JdbcTemplate db;
    private final ObjectMapper json;

    Cases(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    static void require(boolean condition, HttpStatus status, String message) {
        if (!condition) throw new ResponseStatusException(status, message);
    }

    static boolean present(String s) {
        return s != null && !s.isBlank() && s.length() <= 200;
    }

    void lockPayment(String payment) {
        db.queryForList("select pg_advisory_xact_lock(hashtextextended(?,0))", payment);
    }

    @Transactional
    @PostMapping("/events")
    public Map<String, String> ingest(@RequestBody Event event) {
        require(present(event.eventId) && present(event.entity) && present(event.payment)
                && event.kind != null && KINDS.contains(event.kind) && event.revision > 0
                && event.body != null && event.body.isObject(), HttpStatus.BAD_REQUEST, "Invalid event");
        String envelope = json.valueToTree(event).toString();
        int inserted = db.update("insert into inbox values (?,?::jsonb,now()) on conflict do nothing",
                event.eventId, envelope);
        if (inserted == 0) {
            require(Boolean.TRUE.equals(db.queryForObject("select envelope=?::jsonb from inbox where event_id=?",
                    Boolean.class, envelope, event.eventId)), HttpStatus.CONFLICT, "Event ID reused with different payload");
            return Map.of("result", "duplicate");
        }
        lockPayment(event.payment);
        if (event.kind.equals("dispute")) {
            Instant deadline;
            try {
                deadline = Instant.parse(event.body.path("deadline").asText());
            } catch (DateTimeParseException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use an ISO UTC deadline");
            }
            int created = db.update("insert into dispute(id,payment,deadline,state) values(?,?,?::timestamptz,'OPEN') on conflict do nothing",
                    event.entity, event.payment, deadline.toString());
            if (created == 1) audit(event.entity, "OPEN", event.eventId);
            else require(Boolean.TRUE.equals(db.queryForObject(
                    "select payment=? and deadline=?::timestamptz from dispute where id=?", Boolean.class,
                    event.payment, deadline.toString(), event.entity)), HttpStatus.CONFLICT, "Dispute identity differs");
        } else {
            validateFact(event);
            int applied = db.update("""
                insert into fact(kind,entity,payment,revision,body) values(?,?,?,?,?::jsonb)
                on conflict(kind,entity) do update set revision=excluded.revision,body=excluded.body
                where fact.payment=excluded.payment and fact.revision<excluded.revision
                """, event.kind, event.entity, event.payment, event.revision, event.body.toString());
            if (applied == 0) {
                boolean consistent = Boolean.TRUE.equals(db.queryForObject("""
                    select payment=? and (revision>? or body=?::jsonb) from fact where kind=? and entity=?
                    """, Boolean.class, event.payment, event.revision, event.body.toString(), event.kind, event.entity));
                require(consistent, HttpStatus.CONFLICT, "Fact identity or version collision");
                return Map.of("result", "unchanged");
            }
            // The payment lock orders this check against the first dispatch claim.
            db.update("""
                insert into audit(case_id,action,detail)
                select d.id,'FOLLOW_UP_REQUIRED',? from dispute d
                left join submission_job j on j.case_id=d.id
                where d.payment=? and (d.state='SUBMITTED' or (d.state='QUEUED' and j.attempts>0))
                """, event.kind + "/" + event.entity + " revision " + event.revision, event.payment);
        }
        return Map.of("result", "recorded");
    }

    private void validateFact(Event event) {
        String field = switch (event.kind) {
            case "order" -> "description";
            case "delivery" -> "proof";
            default -> "status";
        };
        require(present(event.body.path(field).textValue()), HttpStatus.BAD_REQUEST, "Missing " + field);
        if (Set.of("payment", "refund").contains(event.kind)) {
            JsonNode amount = event.body.path("amountMinor");
            require(amount.isIntegralNumber() && amount.canConvertToLong() && amount.longValue() >= 0
                    && event.body.path("currency").asText().matches("[A-Z]{3}"), HttpStatus.BAD_REQUEST, "Invalid money fields");
        }
        if (event.kind.equals("payment")) require(event.entity.equals(event.payment), HttpStatus.BAD_REQUEST, "Payment ID mismatch");
    }

    void audit(String id, String action, String detail) {
        db.update("insert into audit(case_id,action,detail) values(?,?,?)", id, action, detail);
    }

    @GetMapping("/cases")
    public List<Map<String,Object>> list() {
        return db.queryForList("select id,payment,state,deadline,deadline<=now() as past_deadline from dispute order by deadline,id");
    }

    private Map<String,Object> row(String id) {
        var rows = db.queryForList("select id,payment,state,deadline,reviewer,receipt from dispute where id=?", id);
        require(!rows.isEmpty(), HttpStatus.NOT_FOUND, "Unknown case");
        return rows.getFirst();
    }

    JsonNode evidence(String payment) {
        String packet = db.queryForObject("""
            select coalesce(jsonb_agg(jsonb_build_object('kind',kind,'entity',entity,'revision',revision,'body',body)
                order by kind,entity),'[]')::text from fact where payment=?
            """, String.class, payment);
        return packet(packet);
    }

    JsonNode packet(String text) {
        try { return json.readTree(text); }
        catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }

    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ, readOnly=true)
    @GetMapping("/cases/{id}")
    public Map<String,Object> detail(@PathVariable String id) {
        var result = row(id);
        JsonNode current = evidence((String)result.get("payment"));
        result.put("evidence",current);
        String approved = db.queryForObject("select approved::text from dispute where id=?",String.class,id);
        if (approved!=null) {
            JsonNode frozen = packet(approved);
            result.put("approved_evidence",frozen);
            result.put("evidence_changed",!current.equals(frozen));
        }
        var history=db.queryForList("select seq,approved_at,reviewer,packet::text from approval_history where case_id=? order by seq", id);
        history.forEach(h -> h.put("packet",packet((String)h.get("packet"))));
        result.put("approvals",history);
        var pending=db.queryForList("select attempts,next_run,parked_reason from submission_job where case_id=?",id);
        if (!pending.isEmpty()) result.put("delivery",pending.getFirst());
        result.put("audit", db.queryForList("select seq,at,action,detail from audit where case_id=? order by seq", id));
        return result;
    }

    @PostMapping("/cases/{id}/approve")
    @Transactional
    public Map<String,String> approve(@PathVariable String id, @RequestBody Approval approval) {
        require(present(approval.reviewer), HttpStatus.BAD_REQUEST, "Reviewer required");
        String payment = (String)row(id).get("payment");
        lockPayment(payment);
        JsonNode current = evidence(payment);
        require(current.equals(approval.evidence), HttpStatus.CONFLICT, "Evidence changed. Refresh and review again");
        var kinds = new java.util.HashSet<String>();
        current.forEach(f -> kinds.add(f.path("kind").asText()));
        require(kinds.containsAll(Set.of("payment","order","delivery")), HttpStatus.CONFLICT, "Evidence incomplete");
        int changed = db.update("""
            update dispute set state='QUEUED',approved=?::jsonb,reviewer=?
            where id=? and state='OPEN' and deadline>clock_timestamp()
            """, current.toString(), approval.reviewer, id);
        require(changed == 1, HttpStatus.CONFLICT, "Case closed, queued or past deadline");
        db.update("insert into approval_history(case_id, reviewer, packet) values(?,?,?::jsonb)",id,approval.reviewer,current.toString());
        db.update("insert into submission_job(case_id) values(?)", id);
        audit(id,"QUEUED",approval.reviewer);
        return Map.of("state","QUEUED");
    }
}

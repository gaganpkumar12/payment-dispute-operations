package demo.disputes;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/simulator")
public class Processor {
    private final JdbcTemplate db;
    Processor(JdbcTemplate db) { this.db = db; }

    @PostMapping("/responses/{id}")
    @Transactional
    public Map<String,String> accept(@PathVariable String id, @RequestBody JsonNode packet) {
        // The simulated processor owns this ledger. A replay can retrieve an existing receipt past the deadline.
        db.queryForList("select pg_advisory_xact_lock(hashtextextended(?,1))", id);
        var prior = db.queryForList("select receipt::text,packet=?::jsonb as matches from processor_acceptance where idempotency_key=?",
                packet.toString(), id);
        if (!prior.isEmpty()) {
            Cases.require(Boolean.TRUE.equals(prior.getFirst().get("matches")), HttpStatus.CONFLICT, "Key payload changed");
            return Map.of("receipt",(String)prior.getFirst().get("receipt"));
        }
        var cases = db.queryForList("""
            select deadline>clock_timestamp() as timely, state='QUEUED' and approved=?::jsonb as reviewed
            from dispute where id=?
            """,packet.toString(),id);
        Cases.require(!cases.isEmpty(), HttpStatus.NOT_FOUND,"Unknown dispute");
        Cases.require(Boolean.TRUE.equals(cases.getFirst().get("timely")),HttpStatus.GONE,"Response deadline elapsed");
        Cases.require(Boolean.TRUE.equals(cases.getFirst().get("reviewed")),HttpStatus.CONFLICT,"Packet requires review");
        UUID receipt = UUID.randomUUID();
        db.update("insert into processor_acceptance(idempotency_key,receipt,packet) values(?,?,?::jsonb)",
                id,receipt,packet.toString());
        return Map.of("receipt",receipt.toString());
    }

    @GetMapping("/receipts/{id}")
    public Map<String,Object> lookup(@PathVariable String id) {
        var found=db.queryForList("select receipt::text,packet::text as evidence from processor_acceptance where idempotency_key=?",id);
        Cases.require(!found.isEmpty(),HttpStatus.NOT_FOUND,"No recorded receipt");
        return found.getFirst();
    }

    @GetMapping("/receipts")
    public List<Map<String,Object>> receipts() {
        return db.queryForList("select idempotency_key,receipt,packet::text as evidence,accepted_at from processor_acceptance order by accepted_at");
    }
}

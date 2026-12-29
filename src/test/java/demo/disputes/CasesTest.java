package demo.disputes;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class CasesTest {
    static final PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        pg.start();
        registry.add("spring.datasource.url",pg::getJdbcUrl);
        registry.add("spring.datasource.username",pg::getUsername);
        registry.add("spring.datasource.password",pg::getPassword);
    }
    @Autowired Cases cases;
    @Autowired ObjectMapper json;
    @Autowired Jobs jobs;
    @Autowired Processor processor;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;

    private String queued() {
        String id = UUID.randomUUID().toString();
        var body = json.createObjectNode().put("deadline","2100-01-01T00:00:00Z")
                .put("description","Service").put("proof","Signature")
                .put("status","captured").put("currency","INR").put("amountMinor",8000);
        for (var kind : java.util.List.of("dispute","payment","order","delivery")) {
            cases.ingest(new Cases.Event(kind+id,kind,id,id,1,body));
        }
        cases.approve(id,new Cases.Approval("first", cases.evidence(id)));
        return id;
    }

    private void refund(String id) {
        var body = json.createObjectNode().put("status","settled").put("amountMinor",1200).put("currency","INR");
        cases.ingest(new Cases.Event("refund"+id,"refund",id,id,1,body));
    }

    @Test void refundBeforeClaimRequiresFreshApproval() {
        String id = queued();
        refund(id);
        assertTrue(jobs.claim().isEmpty());
        var detail = cases.detail(id);
        assertEquals("OPEN",detail.get("state"));
        assertEquals(true,detail.get("evidence_changed"));
        assertFalse(detail.containsKey("delivery"));
        assertEquals(0,db.queryForObject("select count(*) from processor_acceptance where idempotency_key=?",Integer.class,id));
    }

    @Test void refundAfterClaimPreservesReceiptPastExpiryAndFencesOldWorker() throws Exception {
        String id = queued();
        var first = jobs.claim().orElseThrow();
        refund(id);
        var frozen = json.readTree(first.packet());
        assertEquals(3,frozen.size());
        assertEquals(4,cases.evidence(id).size());
        String receipt = processor.accept(id,frozen).get("receipt");
        db.update("update dispute set deadline=now()-interval '1 second' where id=?",id);
        db.update("update submission_job set next_run=now() where case_id=?",id);
        var second = jobs.claim().orElseThrow();
        jobs.finish(first,"EXPIRED",null);
        jobs.park(first,"late response");
        assertEquals("QUEUED",cases.detail(id).get("state"));
        assertEquals(receipt,processor.lookup(id).get("receipt"));
        assertEquals(receipt,processor.accept(id,frozen).get("receipt"));
        assertThrows(ResponseStatusException.class,()->processor.accept(id,cases.evidence(id)));
        jobs.finish(second,"SUBMITTED",receipt);
        assertEquals(receipt,cases.detail(id).get("receipt"));
        assertEquals(1,db.queryForObject("select count(*) from audit where case_id=? and action='FOLLOW_UP_REQUIRED'",Integer.class,id));
        assertEquals(1,db.queryForObject("select count(*) from processor_acceptance where idempotency_key=?",Integer.class,id));
    }

    @Test void boundedFailuresStopClaiming() {
        String id = queued();
        for (int n=1;n<=DeliveryPolicy.MAX_ATTEMPTS;n++) {
            db.update("update submission_job set next_run=now() where case_id=?",id);
            Jobs.Claim claim = jobs.claim().orElseThrow();
            assertEquals(n,claim.attempt());
            jobs.retry(claim,"timeout");
        }
        db.update("update submission_job set next_run=now() where case_id=?",id);
        assertTrue(jobs.claim().isEmpty());
        assertTrue(cases.detail(id).get("delivery").toString().contains("Unconfirmed after retry limit"));
    }

    @Test
    void collisionsRollBackAndExpiredCasesCannotQueue() {
        String id = UUID.randomUUID().toString();
        var body = json.createObjectNode().put("deadline","2000-01-01T00:00:00Z");
        var event = new Cases.Event(id,"dispute",id,"pay",1,body);
        assertEquals("recorded",cases.ingest(event).get("result"));
        assertEquals("duplicate",cases.ingest(event).get("result"));
        assertThrows(ResponseStatusException.class,()->cases.ingest(new Cases.Event(id,"dispute",id,"other",1,body)));
        jobs.expireOpen();
        assertEquals("EXPIRED",cases.detail(id).get("state"));
        assertThrows(ResponseStatusException.class,()->cases.approve(id,new Cases.Approval("reviewer",json.createArrayNode())));
        assertTrue(jobs.claim().isEmpty());
    }
}

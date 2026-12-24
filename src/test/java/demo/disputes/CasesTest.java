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

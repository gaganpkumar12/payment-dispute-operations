package demo.disputes;

import java.net.http.HttpClient;
import java.time.Duration;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
@ConditionalOnProperty(name="worker.enabled", havingValue="true")
class Worker {
    private final Jobs jobs;
    private final RestClient client;
    private final ObjectMapper json;
    private final boolean crash;

    Worker(Jobs jobs, ObjectMapper json, @Value("${processor.url:http://localhost:8081}") String url,
           @Value("${worker.crash-after-accept:false}") boolean crash) {
        this.jobs=jobs;
        this.json=json;
        this.crash=crash;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(4));
        client=RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    @Scheduled(fixedDelay=400)
    public void poll() {
        jobs.expireOpen();
        jobs.claim().ifPresent(this::send);
    }

    private void send(Jobs.Claim c) {
        try {
            String response = client.post().uri("/simulator/responses/{id}",c.id())
                    .contentType(MediaType.APPLICATION_JSON).body(c.packet()).retrieve().body(String.class);
            String receipt = json.readTree(response).required("receipt").textValue();
            if (crash) Runtime.getRuntime().halt(73);
            jobs.finish(c,"SUBMITTED",receipt);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value()==410) jobs.finish(c,"EXPIRED",null);
            else jobs.retry(c,"HTTP " + e.getStatusCode().value());
        } catch (Exception e) {
            jobs.retry(c,e.getClass().getSimpleName());
        }
    }
}

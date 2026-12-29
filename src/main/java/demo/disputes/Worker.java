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
            if (c.attempt()>1) {
                try {
                    var saved=json.readTree(client.get().uri("/simulator/receipts/{id}",c.id())
                            .retrieve().body(String.class));
                    if (!json.readTree(saved.required("evidence").asText()).equals(json.readTree(c.packet()))) {
                        jobs.park(c,"Receipt packet differs from approval");
                        return;
                    }
                    jobs.finish(c,"SUBMITTED",receipt(saved));
                    return;
                } catch (RestClientResponseException e) {
                    if (e.getStatusCode().value()!=404) {
                        jobs.retry(c,"Receipt lookup HTTP "+e.getStatusCode().value());
                        return;
                    }
                }
            }
            String response = client.post().uri("/simulator/responses/{id}",c.id())
                    .contentType(MediaType.APPLICATION_JSON).body(c.packet()).retrieve().body(String.class);
            String receipt = receipt(json.readTree(response));
            if (crash) Runtime.getRuntime().halt(73);
            jobs.finish(c,"SUBMITTED",receipt);
        } catch (RestClientResponseException e) {
            int status=e.getStatusCode().value();
            switch (DeliveryPolicy.failure(status)) {
                case EXPIRE -> jobs.finish(c,"EXPIRED",null);
                case PARK -> jobs.park(c,"Processor HTTP "+status);
                case RETRY -> jobs.retry(c,"HTTP "+status);
            }
        } catch (Exception e) {
            jobs.retry(c,e.getClass().getSimpleName());
        }
    }

    private String receipt(com.fasterxml.jackson.databind.JsonNode body) {
        String value=body.required("receipt").textValue();
        if (value==null || value.isBlank()) throw new IllegalArgumentException("Missing receipt");
        return value;
    }
}

package demo.disputes;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DeliveryPolicyTest {
    @Test void temporaryFailuresRetry() {
        for (int code : new int[]{408, 429, 500, 502, 503, 504})
            assertEquals(DeliveryPolicy.RETRY, DeliveryPolicy.failure(code));
    }

    @Test void permanentFailuresNeedReview() {
        for (int code : new int[]{400, 401, 403, 404, 409, 422})
            assertEquals(DeliveryPolicy.PARK, DeliveryPolicy.failure(code));
    }

    @Test void onlyExpiredDeadlineClosesCase() {
        assertEquals(DeliveryPolicy.EXPIRE, DeliveryPolicy.failure(410));
    }
}

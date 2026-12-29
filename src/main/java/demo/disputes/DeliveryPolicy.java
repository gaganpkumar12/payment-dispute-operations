package demo.disputes;

enum DeliveryPolicy {
    EXPIRE, PARK, RETRY;
    static final int MAX_ATTEMPTS=5;

    static DeliveryPolicy failure(int status) {
        if (status==410) return EXPIRE;
        if (status==408 || status==429 || status>=500) return RETRY;
        return PARK;
    }
}

package com.sparta.platform.web;

import java.util.concurrent.atomic.AtomicInteger;

/** How many HTTP requests are running now; logged when the service stops. */
public class InFlightRequests {

    private final AtomicInteger count = new AtomicInteger();

    void started() {
        count.incrementAndGet();
    }

    void finished() {
        count.decrementAndGet();
    }

    public int current() {
        return count.get();
    }
}

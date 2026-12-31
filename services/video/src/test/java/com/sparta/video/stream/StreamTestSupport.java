package com.sparta.video.stream;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** A clock the tests move, and the settings with a key file. */
final class StreamTestSupport {

    private StreamTestSupport() {
    }

    static final class MovingClock extends Clock {
        Instant now;

        MovingClock(Instant now) {
            this.now = now;
        }

        void plusSeconds(long seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    static ObjectProvider<Clock> provider(Clock clock) {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("clock", clock);
        return beans.getBeanProvider(Clock.class);
    }

    static StreamSettings settings(Path keyFile, String domain) {
        return new StreamSettings(new StreamSettings.Stream(60, 40, domain, keyFile), new StreamSettings.Secrets(300));
    }
}

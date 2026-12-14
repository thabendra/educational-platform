package com.sparta.platform.lifecycle;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SIGTERM ends the process with exit code 0 (PLT-01 main flow step 8). By default the JVM reports
 * 143 (128 + SIGTERM) even after a clean shutdown, which Kubernetes and the Flyway Job would read as a
 * failure. The handler calls System.exit(0), which still runs every shutdown hook: Spring's graceful
 * shutdown and the OpenTelemetry flush happen exactly as before.
 *
 * sun.misc.Signal is reached by reflection: it is a supported JDK API (jdk.unsupported) but using it
 * directly is a compiler warning, and warnings fail the build.
 */
final class TermSignalExit {

    private static final Logger log = LoggerFactory.getLogger(TermSignalExit.class);
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private TermSignalExit() {
    }

    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) {
            return;
        }
        try {
            Class<?> signalClass = Class.forName("sun.misc.Signal");
            Class<?> handlerClass = Class.forName("sun.misc.SignalHandler");
            Object term = signalClass.getConstructor(String.class).newInstance("TERM");
            Object handler = Proxy.newProxyInstance(handlerClass.getClassLoader(), new Class<?>[] {handlerClass},
                    (proxy, method, args) -> {
                        if ("handle".equals(method.getName())) {
                            // exit() blocks until the shutdown hooks finish, so leave the signal thread.
                            Thread.ofPlatform().name("sparta-sigterm").start(() -> System.exit(0));
                            return null;
                        }
                        return switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> "SpartaTermHandler";
                        };
                    });
            signalClass.getMethod("handle", signalClass, handlerClass).invoke(null, term, handler);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log.atWarn().addKeyValue("event", "sigterm.handler.unavailable")
                    .log("SIGTERM handler not installed; the exit code after SIGTERM stays 143");
        }
    }
}

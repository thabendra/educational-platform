package com.sparta.platform.jobs;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.EmbeddedValueResolverAware;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.util.StringValueResolver;

/**
 * Runs the scheduled jobs of a service (PLT-07, §6.3, §8.12, §9.2: inside the service, no Kubernetes
 * CronJobs). Every pod has this scheduler; {@link JobLock} lets one pod run each job at a time.
 * <ul>
 *   <li>Jobs: every bean method with {@link SpartaJob}, every {@link ScheduledJob} bean, and every
 *       {@link PurgeRegistration} bean (run by {@link PurgeRunner} at shared.purge.daily-cron). Names are unique;
 *       a wrong name, cron or method shape stops start-up.</li>
 *   <li>At each cron time (UTC) the run is placed a random 0 to min(start-jitter-max, period / 10) later;
 *       no thread waits meanwhile. Jobs every minute or more often start at once.</li>
 *   <li>Each run gets its own virtual thread, so a long purge never delays another job.</li>
 *   <li>Results go to {@link JobMetrics}: ok, skipped (another run holds the lease) or failed (the job
 *       threw, or the lease could not be read). A failure never stops the schedule.</li>
 *   <li>Shutdown (SIGTERM): waiting runs are dropped, running jobs are told to stop after their current
 *       batch, and Spring waits for them up to the shutdown grace time (PLT-01) (AC-12).</li>
 * </ul>
 * Dependencies are taken lazily, when the context starts: as a BeanPostProcessor this bean is made before
 * the others, and must not pull the data source in early.
 */
public final class JobScheduler implements BeanPostProcessor, EmbeddedValueResolverAware, SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(JobScheduler.class);

    /** Same rule as job_lock_name_ck, checked at start-up rather than at the first run. */
    private static final Pattern JOB_NAME = Pattern.compile("^[a-z]+\\.[a-z0-9-]+$");

    private final ObjectProvider<JobLock> lock;
    private final ObjectProvider<PurgeRunner> purgeRunner;
    private final ObjectProvider<JobMetrics> metrics;
    private final ObjectProvider<JobsProperties> properties;
    private final RandomGenerator random;

    private final List<Declared> methodJobs = Collections.synchronizedList(new ArrayList<>());
    private final List<PurgeRegistration> purges = Collections.synchronizedList(new ArrayList<>());
    private final List<ScheduledJob> scheduledJobs = Collections.synchronizedList(new ArrayList<>());
    /** Filled at start; read by the jobs endpoint from web threads. */
    private final SortedMap<String, Job> jobs = new ConcurrentSkipListMap<>();
    private final Set<Thread> running = ConcurrentHashMap.newKeySet();
    private StringValueResolver resolver;
    private ThreadPoolTaskScheduler timer;
    private volatile boolean started;

    public JobScheduler(ObjectProvider<JobLock> lock, ObjectProvider<PurgeRunner> purgeRunner,
            ObjectProvider<JobMetrics> metrics, ObjectProvider<JobsProperties> properties, RandomGenerator random) {
        this.lock = lock;
        this.purgeRunner = purgeRunner;
        this.metrics = metrics;
        this.properties = properties;
        this.random = random;
    }

    /** A job ready to run: its name, its cron (UTC) and what it does. */
    private record Job(String name, String cron, CronExpression expression, Consumer<JobContext> body) {
    }

    /** A {@link SpartaJob} method found on a bean, with its cron already resolved. */
    private record Declared(String name, String cron, Object bean, Method method) {
    }

    @Override
    public void setEmbeddedValueResolver(StringValueResolver resolver) {
        this.resolver = resolver;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof PurgeRegistration purge) {
            purges.add(purge);
            return bean;
        }
        if (bean instanceof ScheduledJob job) {
            scheduledJobs.add(job);
        }
        Class<?> type = AopUtils.getTargetClass(bean);
        Map<Method, SpartaJob> found = MethodIntrospector.selectMethods(type,
                (MethodIntrospector.MetadataLookup<SpartaJob>) m ->
                        AnnotatedElementUtils.findMergedAnnotation(m, SpartaJob.class));
        found.forEach((method, job) -> methodJobs.add(declare(bean, beanName, method, job)));
        return bean;
    }

    private Declared declare(Object bean, String beanName, Method method, SpartaJob job) {
        String where = beanName + "." + method.getName();
        boolean takesContext = method.getParameterCount() == 1 && method.getParameterTypes()[0] == JobContext.class;
        if (method.getReturnType() != void.class || Modifier.isStatic(method.getModifiers())
                || !(method.getParameterCount() == 0 || takesContext)) {
            throw new IllegalStateException("@SpartaJob " + where
                    + " must be a void instance method with no argument or one JobContext");
        }
        String cron = resolver == null ? job.cron() : resolver.resolveStringValue(job.cron());
        Method invocable = AopUtils.selectInvocableMethod(method, bean.getClass());
        invocable.setAccessible(true);
        return new Declared(job.name(), cron, bean, invocable);
    }

    // --- start ---------------------------------------------------------------------------------

    @Override
    public void start() {
        JobsProperties settings = properties.getObject();
        jobs.clear();
        for (Declared d : List.copyOf(methodJobs)) {
            add(d.name(), d.cron(), context -> invoke(d, context));
        }
        for (ScheduledJob job : List.copyOf(scheduledJobs)) {
            add(job.name(), job.cron(), job::run);
        }
        if (!purges.isEmpty()) {
            PurgeRunner runner = purgeRunner.getObject();
            for (PurgeRegistration p : List.copyOf(purges)) {
                add(p.name(), settings.purge().dailyCron(), context -> runner.run(p, context));
            }
        }
        if (jobs.isEmpty()) {
            started = true;
            return;
        }
        timer = new ThreadPoolTaskScheduler();
        timer.setPoolSize(1);
        timer.setThreadNamePrefix("job-timer-");
        timer.setDaemon(true);
        timer.initialize();
        // On shutdown, runs placed later (the random offset) are dropped, not run.
        timer.getScheduledThreadPoolExecutor().setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        JobMetrics meters = metrics.getObject();
        Duration jitterMax = settings.jobs().startJitterMax();
        for (Job job : jobs.values()) {
            meters.register(job.name());
            Duration maxWait = JobTiming.maxJitter(
                    JobTiming.period(job.expression(), ZonedDateTime.now(ZoneOffset.UTC)), jitterMax);
            timer.schedule(() -> fire(job, maxWait), JobTiming.trigger(job.cron()));
        }
        started = true;
        log.atInfo().addKeyValue("event", "jobs.scheduled").addKeyValue("jobs", jobs.keySet())
                .log("jobs.scheduled");
    }

    private void add(String name, String cron, Consumer<JobContext> body) {
        if (name == null || name.length() > 80 || !JOB_NAME.matcher(name).matches()) {
            throw new IllegalStateException("job name must look like 'service.lowercase-words': " + name);
        }
        if (jobs.containsKey(name)) {
            throw new IllegalStateException("two jobs are named " + name);
        }
        CronExpression expression;
        try {
            expression = CronExpression.parse(cron);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("job " + name + " has a wrong cron '" + cron + "': " + e.getMessage(), e);
        }
        jobs.put(name, new Job(name, cron, expression, body));
    }

    // --- one run -------------------------------------------------------------------------------

    /** The cron time came: start now, or place the start a random moment later. */
    private void fire(Job job, Duration maxWait) {
        if (!started) {
            return;
        }
        Duration wait = JobTiming.pick(maxWait, random);
        if (wait.isZero()) {
            launch(job);
        } else {
            timer.schedule(() -> launch(job), Instant.now().plus(wait));
        }
    }

    private void launch(Job job) {
        if (started) {
            startThread(job.name(), () -> runOnce(job));
        }
    }

    /** Each run gets its own virtual thread; shutdown waits for the threads still in {@link #running}. */
    private void startThread(String name, Runnable work) {
        Thread thread = Thread.ofVirtual().name("job-" + name).unstarted(() -> {
            try {
                work.run();
            } finally {
                running.remove(Thread.currentThread());
            }
        });
        running.add(thread);
        thread.start();
    }

    /** The answer of {@link #runNow}. */
    public enum ManualRun {
        /** This pod took the lease; the job runs in the background. */
        STARTED,
        /** Another run holds the lease (or this pod is stopping). */
        ALREADY_RUNNING,
        /** No job has this name. */
        UNKNOWN_JOB
    }

    /**
     * Runs a job now, without waiting for its time and without a random offset (the manual run of
     * POST /actuator/jobs/{name}/run). The lease is taken before this returns; the job then runs in the
     * background and is counted like a scheduled run.
     *
     * @throws org.springframework.dao.DataAccessException if the lease could not be read (database down)
     */
    public ManualRun runNow(String name) {
        Job job = jobs.get(name);
        if (job == null) {
            return ManualRun.UNKNOWN_JOB;
        }
        JobMetrics meters = metrics.getObject();
        boolean took = lock.getObject().tryStart(name, context -> job.body().accept(new Counting(context, meters)),
                held -> startThread(name, () -> {
                    long start = System.nanoTime();
                    try {
                        held.run();
                        meters.ok(name, since(start));
                    } catch (RuntimeException | Error e) {
                        meters.failed(name, since(start));     // JobLock logged job.failed
                        if (e instanceof Error error) {
                            throw error;
                        }
                    }
                }));
        if (!took) {
            meters.skipped(name);
            return ManualRun.ALREADY_RUNNING;
        }
        log.atInfo().addKeyValue("event", "job.manual-run").addKeyValue("job", name).log("job.manual-run");
        return ManualRun.STARTED;
    }

    private void runOnce(Job job) {
        JobMetrics meters = metrics.getObject();
        JobLock jobLock = lock.getObject();
        AtomicBoolean began = new AtomicBoolean();
        long start = System.nanoTime();
        try {
            boolean ran = jobLock.tryRunWithContext(job.name(), context -> {
                began.set(true);
                job.body().accept(new Counting(context, meters));
            });
            if (ran) {
                meters.ok(job.name(), since(start));
            } else {
                meters.skipped(job.name());
            }
        } catch (RuntimeException | Error e) {
            meters.failed(job.name(), since(start));
            if (!began.get()) {
                // The lease could not be read (database down): the job runs at its next time (§8.12).
                log.atWarn().addKeyValue("event", "job.lock-unavailable").addKeyValue("job", job.name())
                        .addKeyValue("error", e.getClass().getName() + ": " + e.getMessage())
                        .log("job.lock-unavailable");
            }
            // A job's own failure was logged by JobLock (job.failed). Either way the schedule goes on.
            if (e instanceof Error error) {
                throw error;
            }
        }
    }

    private static void invoke(Declared d, JobContext context) {
        try {
            if (d.method().getParameterCount() == 0) {
                d.method().invoke(d.bean());
            } else {
                d.method().invoke(d.bean(), context);
            }
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException r) {
                throw r;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("job " + d.name() + " failed", cause);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("job " + d.name() + " can't be called", e);
        }
    }

    private static Duration since(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos);
    }

    /** Passes the job's reports on and counts the rows in job_rows_deleted_total. */
    private record Counting(JobContext context, JobMetrics meters) implements JobContext {

        @Override
        public String jobName() {
            return context.jobName();
        }

        @Override
        public boolean shouldStop() {
            return context.shouldStop();
        }

        @Override
        public void reportProgress(long rows) {
            context.reportProgress(rows);
            meters.rowsDeleted(context.jobName(), rows);
        }
    }

    // --- what is scheduled -------------------------------------------------------------------

    /** Every job and its cron (UTC), by name. Empty before the context has started. */
    public SortedMap<String, String> crons() {
        SortedMap<String, String> result = new TreeMap<>();
        jobs.forEach((name, job) -> result.put(name, job.cron()));
        return Collections.unmodifiableSortedMap(result);
    }

    // --- stop ----------------------------------------------------------------------------------

    @Override
    public void stop() {
        stop(() -> { });
    }

    /**
     * Shutdown: no new run starts, waiting runs are dropped, running jobs are told to stop after their
     * current batch (they then release the lease). Spring waits for {@code callback} up to
     * spring.lifecycle.timeout-per-shutdown-phase, which PLT-01 sets to the shutdown grace time.
     */
    @Override
    public void stop(Runnable callback) {
        started = false;
        if (timer != null) {
            timer.shutdown();
        }
        JobLock jobLock = lock.getIfAvailable();
        if (jobLock != null) {
            jobLock.stop();
        }
        List<Thread> stillRunning = List.copyOf(running);
        log.atInfo().addKeyValue("event", "jobs.stopping").addKeyValue("running", stillRunning.size())
                .log("jobs.stopping");
        Thread.ofVirtual().name("jobs-stop").start(() -> {
            for (Thread t : stillRunning) {
                try {
                    t.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            callback.run();
        });
    }

    @Override
    public boolean isRunning() {
        return started;
    }

    /** Stops first (highest phase), before the web server and long before the data source closes. */
    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }

    /** For tests: how many runs are going on now on this pod. */
    int runningCount() {
        return running.size();
    }

}

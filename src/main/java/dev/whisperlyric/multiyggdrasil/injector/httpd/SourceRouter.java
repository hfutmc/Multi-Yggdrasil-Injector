package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.Settings;

/**
 * Routes a lookup (hasJoined, profile, UUID by name) to the configured Yggdrasil sources.
 * <p>
 * Three things keep one source's problems from spilling over onto the others:
 * <ul>
 * <li>Every request goes through {@link UpstreamClient}, so it is bounded by a timeout.</li>
 * <li>A player's source is remembered after a successful lookup. The next lookup only asks
 * that source instead of every source, and fans out to the others only when it doesn't help.</li>
 * <li>Sources that keep failing are paused for a while (with exponential back-off) and probed
 * occasionally, instead of being asked, and waited for, on every lookup.</li>
 * </ul>
 * A fan-out sends its requests concurrently and returns as soon as the answer can no longer
 * change.
 */
public final class SourceRouter {

    private static final long STICKY_TTL_MS = 30L * 24 * 60 * 60 * 1000;
    private static final int MAX_STICKY_ENTRIES = 100_000;

    private static final ExecutorService POOL = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "MultiYggdrasil-Upstream");
        thread.setDaemon(true);
        return thread;
    });

    /** What a single source answered. */
    public static final class Answer<T> {
        private final T value;
        private final boolean negative;

        private Answer(T value, boolean negative) {
            this.value = value;
            this.negative = negative;
        }

        /** The source has what we are looking for. */
        public static <T> Answer<T> found(T value) {
            return new Answer<>(Objects.requireNonNull(value), false);
        }

        /** The source answered, and definitely does not have it (e.g. HTTP 204). */
        public static <T> Answer<T> notFound() {
            return new Answer<>(null, true);
        }

        /** The source answered something unusable (HTTP 5xx, malformed body), so the truth is unknown. */
        public static <T> Answer<T> invalid() {
            return new Answer<>(null, false);
        }

        public boolean isFound() {
            return value != null;
        }

        public boolean isNegative() {
            return negative;
        }
    }

    /** What a lookup across the sources came back with. */
    public static final class Result<T> {
        private final T value;
        private final BaseYggdrasilSource source;
        private final boolean complete;

        Result(T value, BaseYggdrasilSource source, boolean complete) {
            this.value = value;
            this.source = source;
            this.complete = complete;
        }

        /** The match, or empty if no source has it. */
        public Optional<T> value() {
            return Optional.ofNullable(value);
        }

        /** The source the match came from, or empty if there is no match. */
        public Optional<BaseYggdrasilSource> source() {
            return Optional.ofNullable(source);
        }

        /**
         * Whether the answer is final. When there is no match, this means every source
         * answered (so "not found" is a fact rather than a side effect of a source being down).
         */
        public boolean isComplete() {
            return complete;
        }
    }

    @FunctionalInterface
    public interface Lookup<T> {
        /**
         * @param source the source to ask
         * @return what the source answered
         * @throws IOException the source could not be reached or did not answer in time
         */
        Answer<T> query(BaseYggdrasilSource source) throws IOException;
    }

    private final List<BaseYggdrasilSource> sources;
    private final UpstreamClient http;
    private final Map<BaseYggdrasilSource, Health> health = new ConcurrentHashMap<>();
    private final Map<String, Sticky> sticky = new ConcurrentHashMap<>();
    private final long fanOutWaitMs;
    private final long openBaseMs;
    private final long openMaxMs;
    private final long probeIntervalMs;

    public SourceRouter(List<BaseYggdrasilSource> sources, Settings settings) {
        this(sources, settings, 30_000, 300_000, 1_000);
    }

    SourceRouter(List<BaseYggdrasilSource> sources, Settings settings,
            long openBaseMs, long openMaxMs, long probeIntervalMs) {
        this.sources = new ArrayList<>(sources);
        Collections.sort(this.sources);
        this.http = new UpstreamClient(settings.getConnectTimeoutMs(), settings.getReadTimeoutMs());
        // a request can take at most connect + read; the rest is scheduling slack
        this.fanOutWaitMs = (long) settings.getConnectTimeoutMs() + settings.getReadTimeoutMs() + 2000;
        this.openBaseMs = openBaseMs;
        this.openMaxMs = openMaxMs;
        this.probeIntervalMs = probeIntervalMs;
    }

    public UpstreamClient getHttp() {
        return http;
    }

    public List<BaseYggdrasilSource> getSources() {
        return Collections.unmodifiableList(sources);
    }

    /** Cache key shared by every lookup that starts from a player name. */
    public static String nameKey(String name) {
        return "name:" + name.toLowerCase(Locale.ROOT);
    }

    public static String uuidKey(UUID uuid) {
        return "uuid:" + uuid;
    }

    /**
     * Looks up something that belongs to a single source: the first match wins, whatever the
     * priority order, because no other source can come up with a different one.
     *
     * @param key what is looked up, from {@link #nameKey(String)} (hasJoined) or {@link #uuidKey(UUID)}
     * @param trustNegativeFromRemembered whether "not found" from the remembered source is final.
     *        True for a UUID, which identifies the player. False for hasJoined, where the same
     *        name may now be logging in through another source.
     */
    public <T> Result<T> lookup(String key, boolean trustNegativeFromRemembered, Lookup<T> lookup) {
        return lookup(key, trustNegativeFromRemembered, false, lookup);
    }

    /**
     * Looks up a player name, which may be registered on several sources: a match from a
     * higher-priority source outranks an earlier match from a lower-priority one, so the latter
     * is only settled once the former has answered.
     */
    public <T> Result<T> lookupName(String name, Lookup<T> lookup) {
        return lookup(nameKey(name), false, true, lookup);
    }

    private <T> Result<T> lookup(String key, boolean trustNegativeFromRemembered, boolean preferPriority,
            Lookup<T> lookup) {
        long now = System.currentTimeMillis();
        boolean skipped = false; // some source is paused and could not be asked
        boolean uncertain = false; // some source we asked did not give a usable answer

        // The source that answered for this player last time: one request instead of a fan-out
        BaseYggdrasilSource remembered = remembered(key, now);
        if (remembered != null) {
            if (health(remembered).acquire(now)) {
                Answer<T> answer = ask(remembered, lookup);
                if (answer.isFound()) {
                    remember(key, remembered);
                    return new Result<>(answer.value, remembered, true);
                }
                forget(key);
                if (answer.isNegative() && trustNegativeFromRemembered) {
                    return new Result<>(null, null, true);
                }
                uncertain = !answer.isNegative();
            } else {
                skipped = true;
            }
        }

        List<BaseYggdrasilSource> targets = new ArrayList<>();
        for (BaseYggdrasilSource source : sources) {
            if (source != remembered) {
                if (health(source).acquire(now)) {
                    targets.add(source);
                } else {
                    skipped = true;
                }
            }
        }
        if (targets.isEmpty()) {
            // nobody else to ask: "not found" is only final if the remembered source said so
            return new Result<>(null, null, !skipped && !uncertain);
        }
        Result<T> result = fanOut(key, targets, preferPriority, lookup);
        if (!result.value().isPresent() && (skipped || uncertain)) {
            // a source was never asked, or did not answer: "nobody has it" is not ours to claim
            return new Result<>(null, null, false);
        }
        return result;
    }

    /**
     * Asks the sources one after another, in priority order, until one returns a match.
     * Used where the requests have side effects upstream (join), so they must not be duplicated.
     */
    public <T> Result<T> firstMatch(Lookup<T> lookup) {
        long now = System.currentTimeMillis();
        boolean answered = false;
        for (BaseYggdrasilSource source : sources) {
            if (!health(source).acquire(now)) {
                continue;
            }
            Answer<T> answer = ask(source, lookup);
            if (answer.isFound()) {
                return new Result<>(answer.value, source, true);
            }
            answered |= answer.isNegative();
        }
        return new Result<>(null, null, answered);
    }

    /** Notes that whatever {@code key} stands for was found on {@code source}. */
    public void remember(String key, BaseYggdrasilSource source) {
        long now = System.currentTimeMillis();
        if (sticky.size() >= MAX_STICKY_ENTRIES && !sticky.containsKey(key)) {
            sticky.entrySet().removeIf(entry -> entry.getValue().expiresAt < now);
        }
        sticky.put(key, new Sticky(source, now + STICKY_TTL_MS));
    }

    private <T> Result<T> fanOut(String key, List<BaseYggdrasilSource> targets, boolean preferPriority,
            Lookup<T> lookup) {
        List<CompletableFuture<Answer<T>>> futures = new ArrayList<>(targets.size());
        Semaphore settled = new Semaphore(0);
        for (BaseYggdrasilSource source : targets) {
            CompletableFuture<Answer<T>> future = CompletableFuture.supplyAsync(() -> ask(source, lookup), POOL);
            // one permit per finished request, so the waiter wakes on each of them (a CountDownLatch
            // would only wake it once every request is done, i.e. when the slowest one is)
            future.whenComplete((answer, error) -> settled.release());
            futures.add(future);
        }
        return await(key, targets, futures, settled, preferPriority);
    }

    private <T> Result<T> await(String key, List<BaseYggdrasilSource> targets,
            List<CompletableFuture<Answer<T>>> futures, Semaphore settled, boolean preferPriority) {
        long deadline = System.currentTimeMillis() + fanOutWaitMs;
        while (true) {
            // One reading of the requests per round (null: no answer yet). Everything below is
            // decided on this reading. A request that completes while we are looking at the
            // others must not count as unanswered in one check and as answered in the next:
            // that is how a match was once reported as "nobody has it".
            List<Answer<T>> answers = new ArrayList<>(futures.size());
            int unanswered = 0;
            for (CompletableFuture<Answer<T>> future : futures) {
                Answer<T> answer = future.isDone() ? outcome(future) : null;
                if (answer == null) {
                    unanswered++;
                }
                answers.add(answer);
            }

            // targets and futures are in priority order, so the first match found is the best one
            int best = -1;
            for (int i = 0; i < answers.size() && best < 0; i++) {
                if (answers.get(i) != null && answers.get(i).isFound()) {
                    best = i;
                }
            }
            int outranking = 0; // unanswered requests that may still deliver a higher-priority match
            boolean uncertain = false;
            for (int i = 0; i < answers.size(); i++) {
                Answer<T> answer = answers.get(i);
                if (answer == null) {
                    if (i < best) {
                        outranking++;
                    }
                } else if (!answer.isFound() && !answer.isNegative()) {
                    uncertain = true;
                }
            }

            if (best >= 0 && (!preferPriority || outranking == 0)) {
                // No unanswered request can change the outcome any more. Those still in flight
                // are left to finish on their own: their result keeps the health bookkeeping honest.
                BaseYggdrasilSource source = targets.get(best);
                remember(key, source);
                return new Result<>(answers.get(best).value, source, true);
            }
            if (unanswered == 0) {
                return new Result<>(null, null, !uncertain);
            }

            long wait = deadline - System.currentTimeMillis();
            if (wait <= 0) {
                // Requests should have timed out by now; a straggler means something is badly off
                MultiYggdrasilInjector.log("WARNING", "Giving up on " + unanswered
                        + " request(s) that exceeded " + fanOutWaitMs + "ms");
                return new Result<>(null, null, false);
            }
            try {
                settled.tryAcquire(wait, MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Result<>(null, null, false);
            }
        }
    }

    private <T> Answer<T> ask(BaseYggdrasilSource source, Lookup<T> lookup) {
        try {
            Answer<T> answer = lookup.query(source);
            health(source).recordSuccess();
            return answer;
        } catch (IOException | RuntimeException e) {
            health(source).recordFailure(System.currentTimeMillis());
            MultiYggdrasilInjector.log("WARNING", "Request to [" + source.getName() + "] failed: " + e);
            return Answer.invalid();
        }
    }

    private static <T> Answer<T> outcome(CompletableFuture<Answer<T>> future) {
        try {
            return future.join();
        } catch (CompletionException | CancellationException e) {
            return Answer.invalid();
        }
    }

    // ── Remembered sources ──

    private static final class Sticky {
        final BaseYggdrasilSource source;
        final long expiresAt;

        Sticky(BaseYggdrasilSource source, long expiresAt) {
            this.source = source;
            this.expiresAt = expiresAt;
        }
    }

    private BaseYggdrasilSource remembered(String key, long now) {
        Sticky entry = sticky.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAt < now) {
            sticky.remove(key, entry);
            return null;
        }
        return entry.source;
    }

    private void forget(String key) {
        sticky.remove(key);
    }

    // ── Per-source health ──

    private Health health(BaseYggdrasilSource source) {
        return health.computeIfAbsent(source, s -> new Health(s.getName(), openBaseMs, openMaxMs, probeIntervalMs));
    }

    /** Whether the source is currently paused. */
    boolean isPaused(BaseYggdrasilSource source) {
        Health state = health.get(source);
        return state != null && state.isPaused(System.currentTimeMillis());
    }

    /**
     * Circuit breaker for one source: after {@link #FAILURE_THRESHOLD} consecutive failures the
     * source is paused; the pause doubles each time it opens again, up to a maximum.
     */
    static final class Health {
        static final int FAILURE_THRESHOLD = 3;

        private final String name;
        private final long openBaseMs;
        private final long openMaxMs;
        private final long probeIntervalMs;

        private int failures;
        private int openings;
        private long openUntil;
        private long lastProbe;

        Health(String name, long openBaseMs, long openMaxMs, long probeIntervalMs) {
            this.name = name;
            this.openBaseMs = openBaseMs;
            this.openMaxMs = openMaxMs;
            this.probeIntervalMs = probeIntervalMs;
        }

        /**
         * Whether a request may be sent now. A paused source admits one probe per interval:
         * it is retried often enough to notice its recovery, without every lookup waiting on it.
         */
        synchronized boolean acquire(long now) {
            if (openUntil == 0) {
                return true;
            }
            if (now < openUntil) {
                return false;
            }
            long sinceProbe = now - lastProbe;
            if (sinceProbe >= 0 && sinceProbe < probeIntervalMs) {
                return false;
            }
            lastProbe = now;
            return true;
        }

        synchronized boolean isPaused(long now) {
            return openUntil > now;
        }

        synchronized void recordSuccess() {
            if (openUntil != 0) {
                MultiYggdrasilInjector.log("INFO", "Source [" + name + "] is reachable again");
            }
            failures = 0;
            openings = 0;
            openUntil = 0;
        }

        synchronized void recordFailure(long now) {
            if (++failures < FAILURE_THRESHOLD) {
                return;
            }
            if (openUntil > now) {
                // already paused; this is a straggler from before the pause
                return;
            }
            openings++;
            long pause = Math.min(openBaseMs << Math.min(openings - 1, 16), openMaxMs);
            openUntil = now + pause;
            MultiYggdrasilInjector.log("WARNING", "Source [" + name + "] failed " + failures
                    + " times in a row, pausing it for " + pause + "ms");
        }
    }
}

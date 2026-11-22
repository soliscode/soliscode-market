/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.fixp;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.perf.fixp.Lane.Reply;

/// Feature 042 PERF-2 (design §11, T-0450): FIXP/SBE order entry against FIX 4.4, each protocol on one
/// warm session of the same venue, driven by the same harness with the same order mix.
///
/// The order mix is a cycle of five requests: a buy that rests, a replace (quantity 2 to 1), a
/// cancel, a sell that rests, and a buy that crosses it. The replace is of the resting buy of a cycle
/// [#SPACING] before, and the cancel of the replace of a cycle a spacing before, so that neither is
/// sent while its order's last request is still in flight (the venue rejects a cancel
/// of an order whose replace is pending, as FIX allows); the cycles of the first spacings send only
/// what has an order to act on. After each step a mass cancel, untimed, leaves the book empty.
///
/// Each request is timed to the client's read of the first reply naming its ClOrdID, twice: from just
/// before the client builds it, and from the time its schedule gave it. That reply must be the one
/// the mix expects (New, Replaced, Canceled, New, New), and each crossing buy must also trade, or the
/// step fails. Requests are sent open-loop at the step's rate, each on its schedule. A sender held up
/// (by a pause of the JVM, or a socket that does not take its write) sends late, and its requests'
/// latencies from the send leave the hold-up out; their latencies from the schedule keep it, so a
/// step is passed on its p99 from the schedule, and a sender that ends the step behind its schedule
/// fails it. A sender more than [#MAX_LATE] behind stops there and fails the step: a protocol past its
/// saturation would otherwise take the step's requests at the rate it can (once 80 minutes for one
/// 5-second step).
///
/// A run warms each protocol, measures each at a fixed rate below saturation, then steps each up the
/// rates until a rate fails: the highest rate passed is the protocol's sustained rate. Each rate is
/// run as several trials (three by default), the protocols alternating trial by trial so that
/// neither runs on a warmer or a colder machine than the other. A trial passes when every request
/// is answered as expected, its sender keeps the schedule, and its p99 from the schedule is within
/// the target (N-01's development target, 5 ms); a rate passes when most of its trials do, so that
/// one pause of the machine does not decide it, and it is reported by its median trial. A sweep's
/// protocol runs no more trials at a rate once the rate can no longer pass (a trial not intact, or too
/// many failed); a rate that can still pass runs every trial, so that its median is of them all.
final class FixpVsFixBenchmark {

    /// The phase that warms each protocol, unreported.
    static final String WARMUP = "warmup";
    /// The phase at the fixed rate.
    static final String FIXED = "fixed";
    /// The phase that steps the rate up.
    static final String SWEEP = "sweep";

    /// How long before its replace or cancel the order it acts on was sent, at least, once the mix runs
    /// whole cycles (four times N-01's p99 target); in the first cycles, which send only what has an
    /// order to act on, at least three fifths of it.
    static final Duration SPACING = Duration.ofMillis(20);
    /// How far behind its schedule the sender may fall before it stops the step.
    static final Duration MAX_LATE = Duration.ofSeconds(1);

    private static final Logger LOG = LoggerFactory.getLogger(FixpVsFixBenchmark.class);
    private static final int CYCLE = 5;
    private static final int BUY = 0;
    private static final int REPLACE = 1;
    private static final int CANCEL = 2;
    private static final int SELL = 3;
    private static final int CROSS = 4;
    private static final char[] SUFFIX = {'B', 'R', 'C', 'S', 'X'};
    /// The first reply each request of the cycle must get: New, Replaced, Canceled, New, New (and a
    /// Trade after it).
    private static final String[] EXPECTED = {"0", "5", "4", "0", "0"};
    private static final Duration REPLY_TIMEOUT = Duration.ofSeconds(30);
    private static final long FIRST_COLLECT_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    private static final long PAUSE_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long SPIN_NANOS = TimeUnit.MICROSECONDS.toNanos(200);
    private static final int EMPTY_ATTEMPTS = 10;
    private static final long EMPTY_PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final double NANOS_PER_SECOND = 1e9;

    private final Settings settings;
    private int stepNumber;

    /// A benchmark.
    ///
    /// @param settingsArg its rates and durations
    FixpVsFixBenchmark(final Settings settingsArg) {
        this.settings = settingsArg;
    }

    /// Runs the benchmark over the lanes, which it leaves open.
    ///
    /// @param lanes one per protocol
    /// @return the steps measured, warm-up left out, in the order run
    List<Rate> run(final List<Lane> lanes) {
        for (final Lane lane : lanes) {
            step(lane, WARMUP, settings.warmupRate(), settings.warmupSeconds());
        }
        List<Rate> rates = new ArrayList<>(trials(lanes, FIXED, settings.fixedRate(), settings.fixedSeconds()));
        List<Lane> running = new ArrayList<>(lanes);
        for (final int rate : settings.rates()) {
            if (running.isEmpty()) {
                break;
            }
            List<Rate> measured = trials(running, SWEEP, rate, settings.stepSeconds());
            rates.addAll(measured);
            for (final Rate result : measured) {
                if (!result.passed(settings.p99TargetNanos())) {
                    running.removeIf(lane -> lane.protocol().equals(result.protocol()));
                }
            }
        }
        // the last step's late messages examined too
        LockSupport.parkNanos(PAUSE_NANOS);
        for (final Lane lane : lanes) {
            lane.clear();
        }
        return rates;
    }

    /// Runs each lane's trials at a rate, the lanes alternating trial by trial.
    private List<Rate> trials(final List<Lane> lanes, final String phase, final int rate, final int seconds) {
        List<List<Step>> trials = new ArrayList<>();
        for (int i = 0; i < lanes.size(); i++) {
            trials.add(new ArrayList<>());
        }
        for (int trial = 0; trial < settings.trials(); trial++) {
            for (int i = 0; i < lanes.size(); i++) {
                if (SWEEP.equals(phase) && cannotPass(trials.get(i))) {
                    continue;
                }
                trials.get(i).add(step(lanes.get(i), phase, rate, seconds));
            }
        }
        List<Rate> rates = new ArrayList<>();
        for (int i = 0; i < lanes.size(); i++) {
            if (trials.get(i).size() < settings.trials()) {
                LOG.info("PERF fixp-vs-fix {} at {} req/s failed after {} of {} trials", lanes.get(i).protocol(),
                        rate, trials.get(i).size(), settings.trials());
            }
            rates.add(new Rate(lanes.get(i).protocol(), phase, rate, List.copyOf(trials.get(i))));
        }
        return rates;
    }

    /// Whether a rate whose trials so far are these can no longer pass, whatever its other trials do: a
    /// trial not intact, or no majority of the trials left to pass.
    private boolean cannotPass(final List<Step> run) {
        long failed = run.stream().filter(trial -> !trial.passed(settings.p99TargetNanos())).count();
        return run.stream().anyMatch(trial -> !trial.intact()) || failed * 2 >= settings.trials();
    }

    private Step step(final Lane lane, final String phase, final int rate, final int seconds) {
        String prefix = "S" + ++stepNumber + "-";
        Plan plan = Plan.of(prefix, rate, Math.max(CYCLE, rate * seconds));
        int count = plan.ids().length;
        long[] sentNanos = new long[count];
        long[] dueNanos = new long[count];
        LockSupport.parkNanos(PAUSE_NANOS);
        lane.clear();

        long interval = TimeUnit.SECONDS.toNanos(1) / rate;
        long start = System.nanoTime();
        long due = start;
        int sent = 0;
        while (sent < count) {
            awaitDue(due);
            if (System.nanoTime() - due > MAX_LATE.toNanos()) {
                break;
            }
            dueNanos[sent] = due;
            due += interval;
            sentNanos[sent] = System.nanoTime();
            send(lane, plan, sent++);
        }
        long end = System.nanoTime();
        double behind = (double) (end - (start + sent * interval)) / (sent * interval);

        Map<String, Reply> replies = await(lane, plan.awaited(sent));
        Step step = measure(lane.protocol(), phase, rate, plan, sent, sentNanos, dueNanos, replies,
                sent / ((end - start) / NANOS_PER_SECOND), behind);
        LOG.info("PERF fixp-vs-fix {}", step);

        emptyBook(lane, prefix);
        return step;
    }

    /// Waits until `due`, never returning before it: parked until shortly before it, then spinning, so
    /// that a park's late wake-up (tens to hundreds of microseconds on macOS) is not counted in the
    /// latency from the schedule as if the venue had held the request up.
    private static void awaitDue(final long due) {
        checkInterrupted();
        for (long wait = due - System.nanoTime() - SPIN_NANOS; wait > 0;
                wait = due - System.nanoTime() - SPIN_NANOS) {
            LockSupport.parkNanos(wait);
        }
        while (System.nanoTime() < due) {
            Thread.onSpinWait();
        }
    }

    /// Mass cancels the lane's orders until a mass cancel affects none, so that the next step meets an
    /// empty book: the venue can refuse some of a mass cancel's cancels (its queue to matching full),
    /// leaving those orders open.
    private static void emptyBook(final Lane lane, final String prefix) {
        for (int attempt = 0; attempt < EMPTY_ATTEMPTS; attempt++) {
            String massCancel = prefix + "MC" + attempt;
            lane.massCancel(massCancel);
            Reply cleared = await(lane, new String[] {massCancel}).get(massCancel);
            if (cleared == null || !cleared.outcome().startsWith(Lane.MASS_CANCEL)) {
                throw new IllegalStateException(lane.protocol() + ": no mass cancel report after " + prefix + ": "
                        + cleared);
            }
            if (cleared.outcome().equals(Lane.MASS_CANCEL + " 0")) {
                return;
            }
            if (attempt > 0) {
                // the venue refused some of the previous mass cancel's cancels
                LOG.warn("PERF fixp-vs-fix {} after {}: mass cancel {} still found orders ({})", lane.protocol(),
                        prefix, attempt + 1, cleared.outcome());
            }
            // the cancels already queued are applied before the next mass cancel counts what is left
            LockSupport.parkNanos(EMPTY_PAUSE_NANOS);
        }
        throw new IllegalStateException(lane.protocol() + ": the book not emptied after " + prefix + " in "
                + EMPTY_ATTEMPTS + " mass cancels");
    }

    /// Stops the run once its test has timed out: the timeout interrupts this thread, after which
    /// every park would return at once and the run spin on.
    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("the benchmark interrupted (its test timed out)");
        }
    }

    private static void send(final Lane lane, final Plan plan, final int i) {
        String id = plan.ids()[i];
        switch (plan.ops()[i]) {
            case BUY -> lane.newOrder(id, '1', 2, "90");
            case REPLACE -> lane.replace(id, plan.origIds()[i], '1', 1, "90");
            case CANCEL -> lane.cancel(id, plan.origIds()[i], '1');
            case SELL -> lane.newOrder(id, '2', 1, "100");
            default -> lane.newOrder(id, '1', 1, "100");
        }
    }

    private static Map<String, Reply> await(final Lane lane, final String[] keys) {
        Map<String, Reply> replies = new HashMap<>(keys.length * 2);
        long deadline = System.nanoTime() + REPLY_TIMEOUT.toNanos();
        LockSupport.parkNanos(FIRST_COLLECT_NANOS);
        int next = 0;
        while (true) {
            checkInterrupted();
            lane.collect(replies);
            while (next < keys.length && replies.containsKey(keys[next])) {
                next++;
            }
            if (next == keys.length || System.nanoTime() > deadline) {
                return replies;
            }
            LockSupport.parkNanos(POLL_NANOS);
        }
    }

    private Step measure(final String protocol, final String phase, final int rate, final Plan plan,
            final int sent, final long[] sentNanos, final long[] dueNanos, final Map<String, Reply> replies,
            final double achieved, final double behind) {
        String[] ids = plan.ids();
        long[] latencies = new long[sent];
        long[] fromSchedule = new long[sent];
        int negative = 0;
        int answered = 0;
        for (int i = 0; i < sent; i++) {
            Reply reply = replies.get(ids[i]);
            if (reply == null) {
                continue;
            }
            if (reply.nanos() < sentNanos[i]) {
                negative++;
            }
            fromSchedule[answered] = reply.nanos() - dueNanos[i];
            latencies[answered++] = reply.nanos() - sentNanos[i];
        }
        Arrays.sort(latencies, 0, answered);
        Arrays.sort(fromSchedule, 0, answered);
        Outcomes outcomes = Outcomes.of(plan, sent, replies);
        String failure = null;
        boolean intact = negative == 0 && answered == sent && outcomes.lostTrades() == 0;
        if (negative > 0) {
            failure = negative + " replies stamped before their requests were sent";
        } else if (answered < sent) {
            failure = (sent - answered) + " of " + sent + " unanswered within " + REPLY_TIMEOUT;
        } else if (outcomes.lostTrades() > 0) {
            failure = outcomes.lostTrades() + " crossing buys acknowledged, their trades not reported within "
                    + REPLY_TIMEOUT;
        } else if (outcomes.otherwise() > 0) {
            failure = outcomes.otherwise() + " answered otherwise than expected, first " + outcomes.first();
        } else {
            failure = late(sent, ids.length, behind);
        }
        return new Step(protocol, phase, rate, sent, achieved, percentile(latencies, answered, 0.50),
                percentile(latencies, answered, 0.99), percentile(latencies, answered, 0.999),
                answered == 0 ? 0L : latencies[answered - 1], percentile(fromSchedule, answered, 0.99),
                percentile(fromSchedule, answered, 0.999), intact, failure);
    }

    /// Why a sender that sent `sent` of `planned` requests, ending `behind` its schedule, failed the
    /// step, or `null` if it kept the schedule.
    private @Nullable String late(final int sent, final int planned, final double behind) {
        if (sent < planned) {
            return String.format(Locale.ROOT, "sender stopped %s behind schedule, %,d of %,d sent", MAX_LATE, sent,
                    planned);
        }
        return behind > settings.maxBehind()
                ? String.format(Locale.ROOT, "sent %.1f%% behind schedule", behind * 100) : null;
    }

    private static long percentile(final long[] sorted, final int n, final double p) {
        return n == 0 ? 0L : sorted[Math.min(n - 1, (int) Math.ceil(p * n) - 1)];
    }

    /// The machine, the JVM and its collectors, for the results.
    ///
    /// @return a line
    static String environment() {
        Runtime runtime = Runtime.getRuntime();
        String collectors = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .map(GarbageCollectorMXBean::getName).collect(Collectors.joining(", "));
        return String.format(Locale.ROOT, "%s %s (%s), %d processors; %s %s, heap %d MB, GC %s",
                System.getProperty("os.name"), System.getProperty("os.version"), System.getProperty("os.arch"),
                runtime.availableProcessors(), System.getProperty("java.vm.name"),
                System.getProperty("java.runtime.version"), runtime.maxMemory() / (1024 * 1024), collectors);
    }

    /// The results as a Markdown table, each rate by its median trial, then each protocol's summary.
    ///
    /// @param topology the topology's name
    /// @param rates the rates run
    /// @param p99TargetNanos the p99 from the schedule a passed trial stays within
    /// @param plannedTrials the trials a rate runs unless it stops early, once it can no longer pass
    /// @return the text
    static String table(final String topology, final List<Rate> rates, final long p99TargetNanos,
            final int plannedTrials) {
        StringBuilder out = new StringBuilder();
        out.append("Topology ").append(topology).append(": ").append(environment()).append("\n\n");
        out.append("| Protocol | Phase | Rate (req/s) | Requests | p50 µs | p99 µs | p99.9 µs | max µs "
                + "| p99 µs, schedule | p99.9 µs, schedule | p99 µs, schedule, trials | Trials passed | Result |\n");
        out.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|---:|---|\n");
        for (final Rate rate : rates) {
            Step median = rate.median(p99TargetNanos);
            String range = rate.trials().stream().map(trial -> micros(trial.scheduleP99()))
                    .collect(Collectors.joining(", "));
            out.append(String.format(Locale.ROOT,
                    "| %s | %s | %,d | %,d | %s | %s | %s | %s | %s | %s | %s | %d of %d | %s |%n",
                    rate.protocol(), rate.phase(), rate.rate(), median.requests(), micros(median.p50()),
                    micros(median.p99()), micros(median.p999()), micros(median.max()), micros(median.scheduleP99()),
                    micros(median.scheduleP999()), range, rate.passedTrials(p99TargetNanos), rate.trials().size(),
                    rate.passed(p99TargetNanos) ? "passed" : rate.reason(p99TargetNanos)
                            + (rate.trials().size() < plannedTrials
                                    ? String.format(Locale.ROOT, " (stopped, %d of %d trials run)",
                                            rate.trials().size(), plannedTrials) : "")));
        }
        out.append('\n');
        for (final String protocol : rates.stream().map(Rate::protocol).distinct().toList()) {
            int sustained = rates.stream().filter(r -> r.protocol().equals(protocol) && r.passed(p99TargetNanos))
                    .mapToInt(Rate::rate).max().orElse(0);
            out.append(String.format(Locale.ROOT,
                    "- %s: highest sustained rate %,d req/s (most trials' p99 from the schedule within %.1f ms)%n",
                    protocol, sustained, p99TargetNanos / 1e6));
        }
        return out.toString();
    }

    private static String micros(final long nanos) {
        return String.format(Locale.ROOT, "%.1f", nanos / 1_000.0);
    }

    /// A step's requests, in the order sent.
    ///
    /// @param ids each request's ClOrdID
    /// @param ops each request's place in the cycle ([#BUY] to [#CROSS])
    /// @param origIds a replace's or a cancel's order's ClOrdID, `null` for a new order
    record Plan(String[] ids, int[] ops, @Nullable String[] origIds) {

        /// The plan of a step.
        ///
        /// @param prefix what every ClOrdID of the step begins with
        /// @param rate the step's rate, requests a second
        /// @param count about how many requests to send: whole cycles, at least this many
        /// @return the plan
        static Plan of(final String prefix, final int rate, final int count) {
            int spacing = (int) Math.max(1L, Math.ceil(rate * (SPACING.toNanos() / NANOS_PER_SECOND) / CYCLE));
            List<String> ids = new ArrayList<>(count + CYCLE);
            List<Integer> ops = new ArrayList<>(count + CYCLE);
            List<@Nullable String> origIds = new ArrayList<>(count + CYCLE);
            for (int cycle = 0; ids.size() < count; cycle++) {
                for (int op = BUY; op <= CROSS; op++) {
                    @Nullable String orig = switch (op) {
                        case REPLACE -> cycle >= spacing ? id(prefix, cycle - spacing, BUY) : null;
                        case CANCEL -> cycle >= 2 * spacing ? id(prefix, cycle - spacing, REPLACE) : null;
                        default -> "";
                    };
                    if (orig == null) {
                        continue;
                    }
                    String id = id(prefix, cycle, op);
                    ids.add(id);
                    ops.add(op);
                    origIds.add(orig.isEmpty() ? null : orig);
                }
            }
            return new Plan(ids.toArray(String[]::new), ops.stream().mapToInt(Integer::intValue).toArray(),
                    origIds.toArray(new String[0]));
        }

        /// The ClOrdIDs whose replies a step that sent the first requests waits for: each request's, then
        /// each crossing buy's trade.
        ///
        /// @param sent how many of the requests were sent
        /// @return them
        String[] awaited(final int sent) {
            List<String> awaited = new ArrayList<>(sent + sent / CYCLE + 1);
            awaited.addAll(Arrays.asList(ids).subList(0, sent));
            for (int i = 0; i < sent; i++) {
                if (ops[i] == CROSS) {
                    awaited.add(ids[i] + Lane.FILL);
                }
            }
            return awaited.toArray(String[]::new);
        }

        private static String id(final String prefix, final int cycle, final int op) {
            return prefix + cycle + SUFFIX[op];
        }
    }

    /// What a step's replies came to, beside their latencies.
    ///
    /// @param otherwise the requests not answered as the mix expects, with the crossing buys a refused
    ///        sell left with nothing to trade against
    /// @param lostTrades the crossing buys acknowledged New whose trade was not reported, beyond those
    /// @param first the first request answered otherwise, and how, or `null`
    record Outcomes(int otherwise, int lostTrades, @Nullable String first) {

        /// The outcomes of the first `sent` requests of a plan. A crossing buy acknowledged New rests
        /// against the step's sells and must trade; a sell the venue refused leaves one crossing buy of
        /// the step resting with nothing to trade against, so only the untraded buys beyond the
        /// refused sells are lost trades.
        ///
        /// @param plan the step's plan
        /// @param sent how many of its requests were sent
        /// @param replies the replies received
        /// @return them
        static Outcomes of(final Plan plan, final int sent, final Map<String, Reply> replies) {
            int otherwise = 0;
            int refusedSells = 0;
            int untraded = 0;
            String first = null;
            for (int i = 0; i < sent; i++) {
                Reply reply = replies.get(plan.ids()[i]);
                int op = plan.ops()[i];
                if (reply == null) {
                    continue;
                }
                if (!EXPECTED[op].equals(reply.outcome())) {
                    otherwise++;
                    refusedSells += op == SELL ? 1 : 0;
                    first = first == null ? plan.ids()[i] + " answered " + reply.outcome() : first;
                } else if (op == CROSS && !replies.containsKey(plan.ids()[i] + Lane.FILL)) {
                    untraded++;
                }
            }
            int lost = Math.max(0, untraded - refusedSells);
            return new Outcomes(otherwise + untraded - lost, lost, first);
        }
    }

    /// The rates and durations of a run, each overridable by a system property.
    ///
    /// @param warmupRate the warm-up's rate, requests a second (`market.perf.fixp.warmup-rate`)
    /// @param warmupSeconds how long each protocol warms (`market.perf.fixp.warmup-seconds`)
    /// @param fixedRate the fixed rate (`market.perf.fixp.fixed-rate`)
    /// @param fixedSeconds how long each protocol runs at it (`market.perf.fixp.fixed-seconds`)
    /// @param rates the sweep's rates, ascending (`market.perf.fixp.rates`, comma-separated)
    /// @param stepSeconds how long each sweep step runs (`market.perf.fixp.step-seconds`)
    /// @param p99TargetMillis the p99 a sustained step stays within (`market.perf.fixp.p99-target-ms`)
    /// @param trials how many trials each rate runs (`market.perf.fixp.trials`)
    /// @param maxBehind how far behind its schedule the sender may end a step, a fraction of the step
    record Settings(int warmupRate, int warmupSeconds, int fixedRate, int fixedSeconds, List<Integer> rates,
            int stepSeconds, double p99TargetMillis, int trials, double maxBehind) {

        /// Checks the trials.
        Settings {
            if (trials < 1) {
                throw new IllegalArgumentException("market.perf.fixp.trials must be at least 1: " + trials);
            }
            // the sweep drops a protocol at its first failed rate, so a rate after a higher one would
            // never be tried
            for (int i = 0; i < rates.size(); i++) {
                if (rates.get(i) <= 0 || i > 0 && rates.get(i) <= rates.get(i - 1)) {
                    throw new IllegalArgumentException("market.perf.fixp.rates must be positive and ascending: "
                            + rates);
                }
            }
        }

        /// The settings from the system properties, defaulted.
        ///
        /// @return them
        static Settings fromSystemProperties() {
            List<Integer> rates = Arrays.stream(
                    System.getProperty("market.perf.fixp.rates", "2000,5000,10000,20000,50000,100000").split(","))
                    .map(String::trim).map(Integer::valueOf).toList();
            return new Settings(Integer.getInteger("market.perf.fixp.warmup-rate", 2_000),
                    Integer.getInteger("market.perf.fixp.warmup-seconds", 10),
                    Integer.getInteger("market.perf.fixp.fixed-rate", 1_000),
                    Integer.getInteger("market.perf.fixp.fixed-seconds", 10), rates,
                    Integer.getInteger("market.perf.fixp.step-seconds", 5),
                    Double.parseDouble(System.getProperty("market.perf.fixp.p99-target-ms", "5")),
                    Integer.getInteger("market.perf.fixp.trials", 3), 0.05);
        }

        /// The p99 target in nanoseconds.
        ///
        /// @return it
        long p99TargetNanos() {
            return (long) (p99TargetMillis * 1_000_000);
        }
    }

    /// One protocol's trials at a rate.
    ///
    /// @param protocol the protocol
    /// @param phase [#FIXED] or [#SWEEP]
    /// @param rate the rate asked for, requests a second
    /// @param trials its trials, in the order run
    record Rate(String protocol, String phase, int rate, List<Step> trials) {

        /// The trial of the median p99 from the schedule: of the trials that passed, if the rate did, so
        /// that a passed rate is never reported by a failed trial; of an even number, the worse of the
        /// middle two, so that a rate passed by two trials of three is not reported by the better one.
        ///
        /// @param p99TargetNanos the target
        /// @return it
        Step median(final long p99TargetNanos) {
            boolean passed = passed(p99TargetNanos);
            List<Step> sorted = trials.stream().filter(trial -> !passed || trial.passed(p99TargetNanos))
                    .sorted(Comparator.comparingLong(Step::scheduleP99)).toList();
            return sorted.get(sorted.size() / 2);
        }

        /// How many trials passed.
        ///
        /// @param p99TargetNanos the target
        /// @return the count
        int passedTrials(final long p99TargetNanos) {
            return (int) trials.stream().filter(trial -> trial.passed(p99TargetNanos)).count();
        }

        /// Whether the rate passed: every trial intact (each request answered, no reply before its
        /// request) and most trials passed. A reject or a late sender is the venue's or the machine's
        /// limit, which one trial in a few may meet; a request lost is not, whichever trial loses it.
        ///
        /// @param p99TargetNanos the target
        /// @return `true` if it did
        boolean passed(final long p99TargetNanos) {
            return trials.stream().allMatch(Step::intact) && passedTrials(p99TargetNanos) * 2 > trials.size();
        }

        /// Why the rate failed: the first trial not intact, or else the first that failed.
        ///
        /// @param p99TargetNanos the target
        /// @return the reason
        String reason(final long p99TargetNanos) {
            return trials.stream().filter(trial -> !trial.intact()).findFirst()
                    .or(() -> trials.stream().filter(trial -> !trial.passed(p99TargetNanos)).findFirst())
                    .map(trial -> trial.failure() != null ? trial.failure() : "p99 over target").orElse("");
        }
    }

    /// One protocol's step.
    ///
    /// @param protocol the protocol
    /// @param phase [#FIXED] or [#SWEEP]
    /// @param rate the rate asked for, requests a second
    /// @param requests how many were sent
    /// @param achieved the rate they were sent at
    /// @param p50 the median latency, nanoseconds
    /// @param p99 the 99th percentile
    /// @param p999 the 99.9th percentile
    /// @param max the longest
    /// @param scheduleP99 the 99th percentile of the latencies from each request's scheduled time
    /// @param scheduleP999 their 99.9th percentile
    /// @param intact whether every request was answered, and no reply stamped before its request
    /// @param failure why the step failed, or `null`
    record Step(String protocol, String phase, int rate, int requests, double achieved, long p50, long p99,
            long p999, long max, long scheduleP99, long scheduleP999, boolean intact, @Nullable String failure) {

        /// Whether the step passed: every request answered as expected, the sender on schedule, and the
        /// p99 from the schedule within the target.
        ///
        /// @param p99TargetNanos the target
        /// @return `true` if it did
        boolean passed(final long p99TargetNanos) {
            return failure == null && scheduleP99 <= p99TargetNanos;
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT,
                    "protocol=%s phase=%s rate=%d requests=%d achieved=%.0f p50=%sus p99=%sus p99.9=%sus max=%sus"
                            + " schedule-p99=%sus schedule-p99.9=%sus%s",
                    protocol, phase, rate, requests, achieved, micros(p50), micros(p99), micros(p999), micros(max),
                    micros(scheduleP99), micros(scheduleP999), failure == null ? "" : " failed: " + failure);
        }
    }
}

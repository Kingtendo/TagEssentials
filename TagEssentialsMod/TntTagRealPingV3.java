import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Real ping from your own hits: time from sending an attack (C02PacketUseEntity ATTACK) until the server's
 * hurt status (S19PacketEntityStatus, opcode 2) for that target comes back. That's the round trip plus the wait
 * for the server's next tick, the delay you actually feel on a hit.
 * Read-only: every packet is passed on unchanged.
 *
 * Working out which click a hurt answers:
 *  - The server handles attacks at the start of its ticks, 50 ms apart, so hurt statuses arrive in step with its
 *    ticks. The tick timing is read off the arrival times of recent hurts (anyone's). A click is answered in the
 *    first server tick it can reach: the first tick at least R after it is sent, where R is the network round
 *    trip. Its delay is R plus the wait for that tick, so clicks a few ms apart can register a whole tick apart.
 *  - R is found by scoring every candidate on each burst of clicks. A target can't be hurt again until its
 *    damage cooldown is over (1 or 2 ticks on Hypixel, 10 in vanilla 1.8, about 9 on Prime Tag); the cooldown is
 *    learned from the gaps between hurts of the targets you fight. A click that reaches the target while it can
 *    be hurt should get a hurt in its tick: + if it does, - if not. Clicks that land inside the cooldown say
 *    nothing. Every hurt from the burst's first click until its replies are in should have a click in its tick:
 *    + if it does, - if not. These are the same hurts for every candidate, so none can dodge the evidence. Only
 *    the right R gets the first click of a burst right (target hurtable, hurt in exactly that tick) and explains
 *    every one of your hurts; one tick off, those fail. Other players' hits fall on every R alike, so they don't
 *    move the peak. The scores of recent bursts add up (older ones fade). A whole range of R predicts the same
 *    ticks, so the fit is the middle of the best-scoring range, and it must beat every other tick clearly. Very
 *    long round trips need extra evidence: with a long cooldown, a fit one whole cooldown too long explains a
 *    steady fight almost as well as the right one.
 *  - When the client's ticks drift across the server's tick boundary (their clocks run at slightly different
 *    rates), the delay jumps by a whole tick but R stays, so readings follow at once. When the ping itself
 *    changes, recent bursts that clearly prefer another R twice in a row take over. Readings are taken off the
 *    screen ("--") when the evidence turns against the fit they came from.
 *  - If hurts don't arrive in step with ticks (a server that handles hits as they come), the delay is the same
 *    for every click and is scored directly instead. Nothing is scored until a few hurts tell which it is.
 *  - Readings are the real delays of clicks matched one-to-one to a hurt in the tick they reach (or within
 *    -20/+30 ms of the delay when there are no ticks). Any hurt in that tick gives the same delay yours would have.
 * Min/avg/max leave out readings far from the median.
 *
 * The DLL resolves the game's fields for the running client (vanilla, Forge or Lunar names) and passes them
 * to setup(), so nothing here depends on obfuscated names. Embedded in TagEssentialsMod.cpp through
 * RealPingHelperClass.h; recompile with `javac --release 8 -cp netty-all-4.0.23.Final.jar` after changes.
 * Keep this a single class (no lambdas or inner classes): the DLL defines only this one class.
 */
public final class TntTagRealPingV3 extends ChannelDuplexHandler {
    private static final String NAME = "tnttag_real_ping";
    private static final long MS = 1000000L;
    private static final long TICK_NS = 50 * MS;
    // Longest possible hit delay; a burst is scored once its last click is this old (all replies are in).
    private static final long MAX_WAIT_NS = 600 * MS;
    private static final long SETTLE_NS = MAX_WAIT_NS + 20 * MS;
    // Long bursts are scored in pieces at least this long, so readings keep coming while you fight.
    private static final long CHUNK_NS = 1500 * MS;
    private static final long POLL_NS = 100 * MS;
    // Clicks closer than this were sent in the same client tick and reach the server in the same tick.
    private static final long SAME_TICK_NS = 25 * MS;
    // Hurts are kept this long per target (the cooldown of a burst's first clicks depends on earlier hurts).
    private static final long HISTORY_NS = 6000 * MS;
    private static final int HISTORY_MAX = 256;

    // Server ticks in hurt arrival times: the phase (mod 50 ms) of the last PHASES hurts. Hurts are in step with
    // ticks when at least LATTICE_ON of them arrive within -5/+20 ms of the common phase (LATTICE_OFF to stop).
    // A hurt up to LATTICE_EARLY before a tick's phase still belongs to that tick (network jitter is late, not early).
    private static final int PHASES = 32;
    private static final int MIN_PHASES = 5;
    private static final double LATTICE_ON = 0.7, LATTICE_OFF = 0.55;
    private static final long LATTICE_EARLY_NS = 10 * MS;
    // When the last RELOCK hurts agree (RELOCK_SHARE of them) on a phase more than RELOCK_NS off, the ticks moved.
    private static final int RELOCK = 10;
    private static final double RELOCK_SHARE = 0.8;
    private static final long RELOCK_NS = 6 * MS;

    // Damage cooldown, in ticks, learned from gaps between hurts on targets we fight (gaps of up to MAX ticks).
    private static final int MAX_COOLDOWN_TICKS = 30;
    private static final int DEFAULT_COOLDOWN_TICKS = 10;
    private static final double GAP_DECAY = 0.995;
    private static final double MIN_GAPS = 6;
    private static final double GAP_SHARE = 0.5;
    private static final long ENGAGED_NS = 3000 * MS;

    // Candidate round trips (or delays, without ticks): 1 ms steps. Without ticks, a click and a hurt count fully
    // when exactly D apart, fading to nothing KERNEL away, and a click reaching the target within VULN_TOL of the
    // cooldown's end counts as hurtable.
    private static final long STEP_NS = MS;
    private static final long MIN_DELAY_NS = MS;
    private static final int STEPS = (int) ((MAX_WAIT_NS - MIN_DELAY_NS) / STEP_NS) + 1;
    private static final long KERNEL_NS = 20 * MS;
    private static final long VULN_TOL_NS = 25 * MS;
    // Weights: hurtable click with / without its hurt; hurt with / without its click.
    private static final double HIT = 1.0, MISS = 1.0, EXPLAINED = 1.0, UNEXPLAINED = 1.0;
    // When picking, candidates above PRIOR_FROM lose PRIOR per tick (50 ms) above it: long round trips are rare,
    // and with a long damage cooldown a fit a whole cooldown too long explains a steady fight almost as well.
    private static final double PRIOR = 1.0;
    private static final long PRIOR_FROM_NS = 150 * MS;
    // Each click scored fades older scores by this.
    private static final double SCORE_DECAY = 0.99;
    // The peak must beat every other tick (candidates more than TOOTH away) by this many clicks' worth.
    private static final double PEAK_MARGIN = 2.0;
    private static final long TOOTH_NS = 25 * MS;
    private static final long LATTICE_TOOTH_NS = 35 * MS;
    // With ticks, a range of round trips predicts the same ticks: the fit is the middle of the best-scoring range,
    // judged by each candidate's average with SMOOTH steps either side.
    private static final int SMOOTH = 12;
    // Readings are taken off the screen when another fit beats the one they came from by this much.
    private static final double WITHDRAW = 1.0;
    // Recent bursts only (faster fade): when these prefer a fit more than SWITCH_STEPS away by SWITCH_MARGIN, for
    // SWITCH_VOTES scored pieces in a row, it takes over.
    private static final double RECENT_DECAY = 0.93;
    private static final double SWITCH_MARGIN = 8.0;
    private static final int SWITCH_STEPS = 15;
    private static final int SWITCH_VOTES = 2;
    // Without ticks, a click matches a hurt within this band around the hit delay.
    private static final long MATCH_BELOW_NS = 20 * MS;
    private static final long MATCH_ABOVE_NS = 30 * MS;
    // Min/avg/max leave out readings this far from the median.
    private static final long BELOW_MEDIAN_NS = 50 * MS;
    private static final long ABOVE_MEDIAN_NS = 60 * MS;
    private static final int SAMPLES = 20;

    public static final int STAT_MEDIAN = 0, STAT_AVERAGE = 1, STAT_LAST = 2, STAT_MIN = 3, STAT_MAX = 4, STAT_COUNT = 5,
        STAT_AGE_SECONDS = 6;

    private static Field mcInstance, mcNetwork, handlerNetwork, nmChannel, c02Id, c02Action, s19Id, s19Op;
    private static Method getNetHandler;
    private static Class<?> c02Class, s19Class;
    private static Object attackAction;
    private static volatile boolean ready;
    private static Channel installed;

    // Readings (ns), oldest overwritten first; stats are recomputed from them. Guarded by the class lock.
    private static final long[] samples = new long[SAMPLES];
    private static int count, index;
    private static boolean hasStats;
    private static final int[] stats = { -1, -1, -1, -1, -1, 0 };
    private static volatile long lastSampleNs;
    // Best round trip (with ticks) or delay (without); 0 until the scores have a clear peak.
    private static volatile long fitNs;
    private static volatile double peakScore, peakMargin, latticeShare;
    private static volatile boolean peakClear, onLattice, scoredOnLattice;
    private static volatile long secondNs, latticeNs = -1;
    private static volatile int cooldownTicks = -1;
    private static volatile boolean resetRequested;
    private static volatile long writes, attacks, reads, hurts, bursts, readings, unmatchedClicks, unclearPeaks, toothChanges,
        fastSwitches, modeChanges, phaseShifts, withdrawn;
    private static volatile int outliers, minHurtGapMs = -1;
    private static volatile String lastEnsure = "not run";

    // Only touched on the connection's event loop thread (reads and writes of one channel share it).
    private static final double[] scores = new double[STEPS];
    private static final double[] recent = new double[STEPS];
    private static final double[] burstScore = new double[STEPS];
    private static final double[] gapCounts = new double[MAX_COOLDOWN_TICKS + 1];
    private static final long[] phases = new long[PHASES];
    private static int phaseCount;
    private static double lastShare;
    private static final HashMap<Integer, ArrayDeque<Long>> pendingClicks = new HashMap<Integer, ArrayDeque<Long>>();
    private static final HashMap<Integer, ArrayDeque<Long>> hurtLog = new HashMap<Integer, ArrayDeque<Long>>();
    private static final HashMap<Integer, Long> lastClickNs = new HashMap<Integer, Long>();
    // The previous scored piece of a burst: its clicks can still explain hurts of the next piece.
    private static final HashMap<Integer, long[]> contextClicks = new HashMap<Integer, long[]>();
    private static long lastPollNs;
    private static int switchVotes, switchTo;

    private static Field open(Field f) {
        if (f != null) f.setAccessible(true);
        return f;
    }

    /**
     * Minecraft.theMinecraft, Minecraft.myNetworkManager (singleplayer, may be null), Minecraft.getNetHandler(),
     * NetHandlerPlayClient.netManager, NetworkManager.channel, C02 entityId/action, ATTACK, S19 entityId/opcode.
     * The last two (S0B swing entityId/type) are accepted for the DLL's call but no longer needed.
     */
    public static boolean setup(Field minecraft, Field networkManager, Method netHandler, Field netHandlerManager,
                                Field channel, Field attackEntityId, Field attackActionField, Object attack,
                                Field statusEntityId, Field statusOpcode, Field swingEntityId, Field swingType) {
        try {
            mcInstance = open(minecraft);
            mcNetwork = open(networkManager);
            getNetHandler = netHandler;
            if (getNetHandler != null) getNetHandler.setAccessible(true);
            handlerNetwork = open(netHandlerManager);
            nmChannel = open(channel);
            c02Id = open(attackEntityId);
            c02Action = open(attackActionField);
            attackAction = attack;
            s19Id = open(statusEntityId);
            s19Op = open(statusOpcode);
            c02Class = attackEntityId.getDeclaringClass();
            s19Class = statusEntityId.getDeclaringClass();
            ready = attack != null && (mcNetwork != null || (getNetHandler != null && handlerNetwork != null));
        } catch (Throwable t) {
            ready = false;
        }
        return ready;
    }

    /** The multiplayer connection (from the play handler), falling back to the singleplayer one. */
    private static Object connection(Object mc) throws Exception {
        if (getNetHandler != null && handlerNetwork != null) {
            Object handler = getNetHandler.invoke(mc);
            Object nm = handler == null ? null : handlerNetwork.get(handler);
            if (nm != null) return nm;
        }
        return mcNetwork == null ? null : mcNetwork.get(mc);
    }

    /** Adds the watcher to the current connection if it isn't there yet. Returns true when it's on. */
    public static boolean ensure() {
        if (!ready) return false;
        try {
            Object mc = mcInstance.get(null);
            Object nm = mc == null ? null : connection(mc);
            Object raw = nm == null ? null : nmChannel.get(nm);
            if (!(raw instanceof Channel)) { lastEnsure = mc == null ? "no minecraft" : nm == null ? "no connection" : "no channel"; return false; }
            Channel ch = (Channel) raw;
            if (!ch.isOpen()) { lastEnsure = "channel closed"; return false; }
            Object current = ch.pipeline().get(NAME);
            if (current == null) {
                if (ch.pipeline().get("packet_handler") != null) ch.pipeline().addBefore("packet_handler", NAME, new TntTagRealPingV3());
                else ch.pipeline().addLast(NAME, new TntTagRealPingV3());
            } else if (!(current instanceof TntTagRealPingV3)) {
                // A watcher left by an earlier injection (older helper class): swap in this one.
                ch.pipeline().replace(NAME, NAME, new TntTagRealPingV3());
            }
            lastEnsure = "on " + ch.pipeline().names();
            if (ch != installed) {
                reset();
                installed = ch;
            }
            return true;
        } catch (Throwable t) {
            lastEnsure = "error " + t;
            return false;
        }
    }

    /** One line for the DLL's debug log. */
    public static synchronized String status() {
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) raw.append(',');
            raw.append(ms(samples[(index - count + i + SAMPLES) % SAMPLES]));
        }
        return "ensure=" + lastEnsure + " writes=" + writes + " reads=" + reads + " attacks=" + attacks
            + " hurts=" + hurts + " bursts=" + bursts + " readings=" + readings + " unmatchedClicks=" + unmatchedClicks
            + " unclearPeaks=" + unclearPeaks + " toothChanges=" + toothChanges + " fastSwitches=" + fastSwitches
            + " modeChanges=" + modeChanges + " phaseShifts=" + phaseShifts + " withdrawn=" + withdrawn + " outliers=" + outliers + " minHurtGapMs=" + minHurtGapMs
            + " cooldownTicks=" + cooldownTicks
            + String.format(" ticks=%b tickPhase=%.1f inStep=%.2f", scoredOnLattice, latticeNs < 0 ? -1.0 : latticeNs / (double) MS, latticeShare)
            + (scoredOnLattice ? " roundTrip=" : " hitDelay=") + (fitNs == 0 ? -1 : ms(fitNs))
            + String.format(" peak=%.1f margin=%.1f clear=%b", peakScore, peakMargin, peakClear)
            + " next=" + (secondNs == 0 ? -1 : ms(secondNs))
            + " ping=" + stat(STAT_MEDIAN) + " avg=" + stat(STAT_AVERAGE) + " min=" + stat(STAT_MIN)
            + " max=" + stat(STAT_MAX) + " age=" + stat(STAT_AGE_SECONDS) + " samples=[" + raw + "] peaks=[" + peaks(scores)
            + "] recent=[" + peaks(recent) + "]";
    }

    private static long delayAt(int step) {
        return MIN_DELAY_NS + step * STEP_NS;
    }

    private static int toothSteps() {
        return (int) ((scoredOnLattice ? LATTICE_TOOTH_NS : TOOTH_NS) / STEP_NS);
    }

    /** The highest local maxima of a score array, "candidate:score", for the log (a racy snapshot is fine). */
    private static String peaks(double[] s) {
        StringBuilder out = new StringBuilder();
        boolean[] taken = new boolean[STEPS];
        int tooth = toothSteps();
        for (int round = 0; round < 4; round++) {
            int best = -1;
            for (int b = 0; b < STEPS; b++) if (!taken[b] && (best < 0 || s[b] > s[best])) best = b;
            if (best < 0) break;
            for (int b = Math.max(0, best - tooth); b <= Math.min(STEPS - 1, best + tooth); b++) taken[b] = true;
            if (out.length() > 0) out.append(',');
            out.append(ms(delayAt(best))).append(':').append(Math.round(s[best]));
        }
        return out.toString();
    }

    /** Median ping of recent hits in ms, or -1 when there's no reading yet. */
    public static int ping() {
        return stat(STAT_MEDIAN);
    }

    /**
     * One of the STAT_ values over the recent hits (ms). -1 (0 for the count) before the first reading on this
     * connection; afterwards the last values stay, and STAT_AGE_SECONDS says how old they are.
     */
    public static synchronized int stat(int kind) {
        if (kind < 0 || kind > STAT_AGE_SECONDS) return -1;
        if (!hasStats) return kind == STAT_COUNT ? 0 : -1;
        if (kind == STAT_AGE_SECONDS) return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - lastSampleNs) / (1000 * MS));
        return stats[kind];
    }

    private static synchronized void reset() {
        count = 0;
        index = 0;
        hasStats = false;
        Arrays.fill(stats, -1);
        stats[STAT_COUNT] = 0;
        outliers = 0;
        fitNs = 0;
        secondNs = 0;
        peakScore = 0;
        peakMargin = 0;
        peakClear = false;
        resetRequested = true; // the rest is cleared on the connection's own thread
    }

    /** Forgets the readings and takes the stats off the screen ("--" until new readings). */
    private static synchronized void clearStats() {
        count = 0;
        index = 0;
        hasStats = false;
        Arrays.fill(stats, -1);
        stats[STAT_COUNT] = 0;
    }

    /** Forgets readings taken at a different tick; the stats on screen stay until new readings replace them. */
    private static synchronized void dropSamples() {
        count = 0;
        index = 0;
    }

    private static int ms(long ns) {
        return (int) Math.round(ns / (double) MS);
    }

    /** Adds a burst's readings and recomputes the stats once. */
    private static synchronized void record(long[] values, int n) {
        if (n <= 0) return;
        for (int i = 0; i < n; i++) {
            samples[index] = values[i];
            index = (index + 1) % SAMPLES;
            if (count < SAMPLES) count++;
        }
        readings += n;

        long[] inOrder = new long[count];
        for (int i = 0; i < count; i++) inOrder[i] = samples[(index - count + i + SAMPLES) % SAMPLES];
        long[] sorted = inOrder.clone();
        Arrays.sort(sorted);
        long median = sorted[count / 2];
        long low = median - BELOW_MEDIAN_NS, high = median + ABOVE_MEDIAN_NS;

        long sum = 0, min = Long.MAX_VALUE, max = Long.MIN_VALUE, last = median;
        int kept = 0;
        long[] keptValues = new long[count];
        for (long v : inOrder) {
            if (v < low || v > high) continue;
            keptValues[kept++] = v;
            sum += v;
            if (v < min) min = v;
            if (v > max) max = v;
            last = v;
        }
        long[] keptSorted = Arrays.copyOf(keptValues, kept);
        Arrays.sort(keptSorted);

        outliers = count - kept;
        stats[STAT_MEDIAN] = ms(keptSorted[kept / 2]);
        stats[STAT_AVERAGE] = ms(sum / kept);
        stats[STAT_LAST] = ms(last);
        stats[STAT_MIN] = ms(min);
        stats[STAT_MAX] = ms(max);
        stats[STAT_COUNT] = kept;
        hasStats = true;
        lastSampleNs = System.nanoTime();
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        try {
            writes++;
            if (msg != null && msg.getClass() == c02Class && c02Action.get(msg) == attackAction) {
                onClick(c02Id.getInt(msg), System.nanoTime());
            }
        } catch (Throwable ignored) {
        }
        super.write(ctx, msg, promise);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        try {
            reads++;
            long now = System.nanoTime();
            if (msg != null && msg.getClass() == s19Class && s19Op.getByte(msg) == 2) {
                onHurtStatus(s19Id.getInt(msg), now);
            }
            poll(now);
        } catch (Throwable ignored) {
        }
        super.channelRead(ctx, msg);
    }

    private static void clearIfRequested() {
        if (!resetRequested) return;
        resetRequested = false;
        Arrays.fill(scores, 0);
        Arrays.fill(recent, 0);
        pendingClicks.clear();
        hurtLog.clear();
        lastClickNs.clear();
        contextClicks.clear();
        phaseCount = 0;
        latticeNs = -1;
        onLattice = false;
        Arrays.fill(gapCounts, 0);
        cooldownTicks = -1;
        switchVotes = 0;
    }

    /** Our attack on `id` was sent at `now`. Package-private for the simulator. */
    static void onClick(int id, long now) {
        clearIfRequested();
        attacks++;
        Long previous = lastClickNs.get(id);
        if (previous != null && now - previous < SAME_TICK_NS) return; // same client tick: one hit as far as the server goes
        if (lastClickNs.size() > 256) lastClickNs.clear();
        lastClickNs.put(id, now);
        ArrayDeque<Long> clicks = pendingClicks.get(id);
        if (clicks == null) {
            if (pendingClicks.size() > 64) pendingClicks.clear();
            clicks = new ArrayDeque<Long>();
            pendingClicks.put(id, clicks);
        } else if (!clicks.isEmpty() && now - clicks.peekLast() > SETTLE_NS && phaseCount >= MIN_PHASES) {
            // The last burst on this target is complete but wasn't scored yet.
            scoreBurst(id, clicks, now - SETTLE_NS, now);
        }
        clicks.addLast(now);
    }

    /** A hurt status for `id` arrived at `now`. Package-private for the simulator. */
    static void onHurtStatus(int id, long now) {
        clearIfRequested();
        hurts++;
        updateLattice(now);
        ArrayDeque<Long> log = hurtLog.get(id);
        if (log == null) {
            if (hurtLog.size() > 256) pruneHurtLogs(now);
            log = new ArrayDeque<Long>();
            hurtLog.put(id, log);
        }
        Long previousHurt = log.peekLast();
        Long lastClick = lastClickNs.get(id);
        if (previousHurt != null && lastClick != null && now - lastClick < ENGAGED_NS) {
            // Gap between two hurts of a target we're fighting: teaches the damage cooldown.
            long gap = now - previousHurt;
            int ticks = (int) ((gap + TICK_NS / 2) / TICK_NS);
            if (ticks >= 1 && ticks <= MAX_COOLDOWN_TICKS) {
                for (int i = 0; i <= MAX_COOLDOWN_TICKS; i++) gapCounts[i] *= GAP_DECAY;
                gapCounts[ticks] += 1;
                cooldownTicks = learnedCooldown();
            }
            int gapMs = ms(gap);
            if (minHurtGapMs < 0 || gapMs < minHurtGapMs) minHurtGapMs = gapMs;
        }
        log.addLast(now);
        while (log.size() > HISTORY_MAX || now - log.peekFirst() > HISTORY_NS) log.pollFirst();
    }

    private static void pruneHurtLogs(long now) {
        for (Iterator<Map.Entry<Integer, ArrayDeque<Long>>> it = hurtLog.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, ArrayDeque<Long>> e = it.next();
            ArrayDeque<Long> log = e.getValue();
            if (!pendingClicks.containsKey(e.getKey()) && (log.isEmpty() || now - log.peekLast() > HISTORY_NS)) it.remove();
        }
        if (hurtLog.size() > 256) {
            for (Iterator<Integer> it = hurtLog.keySet().iterator(); it.hasNext(); ) {
                if (!pendingClicks.containsKey(it.next())) it.remove();
            }
        }
    }

    /** `offset` folded into [-25 ms, 25 ms). */
    private static long fold(long offset) {
        long f = Math.floorMod(offset, TICK_NS);
        return f >= TICK_NS / 2 ? f - TICK_NS : f;
    }

    /**
     * Where most of the phases from `from` on sit (mod 50 ms): the densest 7 ms, refined to the mean within 4 ms.
     * Sets lastShare to the fraction of them within -5/+20 ms of it.
     */
    private static long commonPhase(int from) {
        int bins = (int) (TICK_NS / MS);
        int[] hist = new int[bins];
        for (int i = from; i < phaseCount; i++) hist[(int) (phases[i] / MS)]++;
        int mode = 0, modeCount = -1;
        for (int b = 0; b < bins; b++) {
            int s = 0;
            for (int d = -3; d <= 3; d++) s += hist[(b + d + bins) % bins];
            if (s > modeCount) {
                modeCount = s;
                mode = b;
            }
        }
        long center = mode * MS + MS / 2, sum = 0;
        int n = 0;
        for (int i = from; i < phaseCount; i++) {
            long off = fold(phases[i] - center);
            if (Math.abs(off) <= 4 * MS) {
                sum += off;
                n++;
            }
        }
        long phase = Math.floorMod(center + (n > 0 ? sum / n : 0), TICK_NS);
        int near = 0;
        for (int i = from; i < phaseCount; i++) {
            long off = fold(phases[i] - phase);
            if (off >= -5 * MS && off <= 20 * MS) near++;
        }
        lastShare = near / (double) (phaseCount - from);
        return phase;
    }

    /** Tracks the server's tick phase from the arrival times of the last PHASES hurts (oldest first). */
    private static void updateLattice(long now) {
        if (phaseCount == PHASES) {
            System.arraycopy(phases, 1, phases, 0, PHASES - 1);
            phaseCount--;
        }
        phases[phaseCount++] = Math.floorMod(now, TICK_NS);
        if (phaseCount < MIN_PHASES) return;
        long phase = commonPhase(0);
        double share = lastShare;
        if (phaseCount > RELOCK) {
            long recentPhase = commonPhase(phaseCount - RELOCK);
            if (lastShare >= RELOCK_SHARE && Math.abs(fold(recentPhase - phase)) > RELOCK_NS) {
                // The latest hurts agree on another phase: the ticks moved (the ping or the server changed).
                System.arraycopy(phases, phaseCount - RELOCK, phases, 0, RELOCK);
                phaseCount = RELOCK;
                phase = recentPhase;
                share = lastShare;
                phaseShifts++;
            }
        }
        latticeNs = phase;
        latticeShare = share;
        if (!onLattice && share >= LATTICE_ON) onLattice = true;
        else if (onLattice && share < LATTICE_OFF) onLattice = false;
    }

    /**
     * The damage cooldown in ticks: where the common gaps between hurts start. Walks down from the most common gap
     * while the gap one tick shorter is still common; rare shorter gaps (hits that bypass the cooldown) are skipped.
     * Too long only weakens the evidence, too short would misjudge clicks, so it leans long.
     */
    private static int learnedCooldown() {
        double total = 0;
        int top = 1;
        for (int i = 1; i <= MAX_COOLDOWN_TICKS; i++) {
            total += gapCounts[i];
            if (gapCounts[i] > gapCounts[top]) top = i;
        }
        if (total < MIN_GAPS) return -1;
        int c = top;
        while (c > 1 && gapCounts[c - 1] >= GAP_SHARE * gapCounts[top]) c--;
        return c;
    }

    /** Scores bursts (or long bursts' older parts) whose replies have all arrived. Package-private for the simulator. */
    static void poll(long now) {
        clearIfRequested();
        if (now - lastPollNs < POLL_NS) return;
        lastPollNs = now;
        long cutoff = now - SETTLE_NS;
        if (phaseCount < MIN_PHASES) {
            // Too few hurts yet to tell whether they come in step with server ticks: hold the clicks a while.
            for (Iterator<Map.Entry<Integer, ArrayDeque<Long>>> it = pendingClicks.entrySet().iterator(); it.hasNext(); ) {
                ArrayDeque<Long> clicks = it.next().getValue();
                while (!clicks.isEmpty() && now - clicks.peekFirst() > HISTORY_NS - SETTLE_NS) clicks.pollFirst();
                if (clicks.isEmpty()) it.remove();
            }
            return;
        }
        for (Iterator<Map.Entry<Integer, ArrayDeque<Long>>> it = pendingClicks.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, ArrayDeque<Long>> e = it.next();
            ArrayDeque<Long> clicks = e.getValue();
            if (!clicks.isEmpty() && (clicks.peekLast() <= cutoff || clicks.peekFirst() <= cutoff - CHUNK_NS)) {
                scoreBurst(e.getKey(), clicks, cutoff, now);
            }
            if (clicks.isEmpty()) {
                it.remove();
                contextClicks.remove(e.getKey());
            }
        }
    }

    /** The clicks of a burst up to `cutoff` are settled: score them, update the fit, take readings. */
    private static void scoreBurst(int id, ArrayDeque<Long> clickQueue, long cutoff, long now) {
        int n = 0;
        for (Long c : clickQueue) {
            if (c > cutoff) break;
            n++;
        }
        if (n == 0) return;
        long[] clicks = new long[n];
        for (int i = 0; i < n; i++) clicks[i] = clickQueue.pollFirst();

        // Clicks of the previous piece of this burst that can still explain hurts of this one.
        long[] context = contextClicks.get(id);
        int nc = 0;
        if (context != null) for (long c : context) if (c < clicks[0] && clicks[0] - c <= MAX_WAIT_NS) nc++;
        long[] all = new long[nc + n];
        int a = 0;
        if (context != null) for (long c : context) if (c < clicks[0] && clicks[0] - c <= MAX_WAIT_NS) all[a++] = c;
        System.arraycopy(clicks, 0, all, nc, n);
        // The hurts this piece answers for, the same for every candidate: from its first click on, up to the next
        // piece's first click (the burst goes on) or until its last click's replies are all in.
        long ownFrom = clicks[0] + MIN_DELAY_NS;
        long ownTo = clickQueue.isEmpty() ? clicks[n - 1] + MAX_WAIT_NS + KERNEL_NS : clickQueue.peekFirst() + MIN_DELAY_NS;
        int keep = 0;
        for (int i = 0; i < n; i++) if (clicks[n - 1] - clicks[i] <= MAX_WAIT_NS) keep++;
        if (clickQueue.isEmpty()) contextClicks.remove(id);
        else {
            if (contextClicks.size() > 64) contextClicks.clear();
            contextClicks.put(id, Arrays.copyOfRange(clicks, n - keep, n));
        }

        // Every hurt that can matter: from a cooldown before the first click up to the last click's replies.
        ArrayDeque<Long> log = hurtLog.get(id);
        long from = clicks[0] - (long) (MAX_COOLDOWN_TICKS + 1) * TICK_NS, to = Math.max(ownTo, clicks[n - 1] + MAX_WAIT_NS + KERNEL_NS);
        int m = 0;
        if (log != null) for (Long h : log) if (h >= from && h <= to) m++;
        long[] hurtTimes = new long[m];
        int k = 0;
        if (log != null) for (Long h : log) if (h >= from && h <= to) hurtTimes[k++] = h;

        boolean lattice = onLattice;
        long phase = latticeNs;
        if (lattice != scoredOnLattice) {
            // Candidates mean something else now (round trip vs delay): start over.
            Arrays.fill(scores, 0);
            Arrays.fill(recent, 0);
            scoredOnLattice = lattice;
            fitNs = 0;
            peakClear = false;
            modeChanges++;
        }
        int cooldown = cooldownTicks > 0 ? cooldownTicks : DEFAULT_COOLDOWN_TICKS;
        if (lattice) scoreTicks(clicks, all, hurtTimes, ownFrom, ownTo, cooldown, phase);
        else scoreDelays(clicks, all, hurtTimes, ownFrom, ownTo, cooldown * TICK_NS);
        double fade = Math.pow(SCORE_DECAY, n), fadeRecent = Math.pow(RECENT_DECAY, n);
        for (int i = 0; i < STEPS; i++) {
            scores[i] = scores[i] * fade + burstScore[i];
            recent[i] = recent[i] * fadeRecent + burstScore[i];
        }
        bursts++;
        updateFit();
        if (lattice) takeTickReadings(clicks, hurtTimes, phase);
        else takeReadings(clicks, hurtTimes);
    }

    /** Index of the server tick a hurt that arrived at `t` belongs to. */
    private static long hurtTick(long t, long phase) {
        return Math.floorDiv(t - phase + LATTICE_EARLY_NS, TICK_NS);
    }

    /** Index of the first server tick a click sent at `t` can reach with round trip `r`. */
    private static long clickTick(long t, long r, long phase) {
        return Math.floorDiv(t + r - phase + TICK_NS - 1, TICK_NS);
    }

    /**
     * burstScore[step] for round trip R, with server ticks at `phase`: each click whose tick finds the target out
     * of its damage cooldown scores HIT if a hurt came in that tick, -MISS if not; each tick with a hurt in it that
     * this piece answers for (from ownFrom up to ownTo, the same for every R) scores EXPLAINED if one of the clicks
     * (or of the previous piece's, `all`) reached it, -UNEXPLAINED if not.
     */
    private static void scoreTicks(long[] clicks, long[] all, long[] hurtTimes, long ownFrom, long ownTo, int cooldown, long phase) {
        int n = clicks.length, na = all.length, first = na - n;
        long[] hurtTicks = new long[hurtTimes.length];
        int mt = 0;
        for (long h : hurtTimes) {
            long t = hurtTick(h, phase);
            if (mt == 0 || t != hurtTicks[mt - 1]) hurtTicks[mt++] = t;
        }
        // The ticks this piece answers for (hurts owned): the same for every candidate.
        long ownFirst = hurtTick(ownFrom, phase), ownLast = hurtTick(ownTo, phase) - 1;
        long[] ck = new long[na];
        for (int b = 0; b < STEPS; b++) {
            long r = delayAt(b);
            for (int i = 0; i < na; i++) ck[i] = clickTick(all[i], r, phase);
            double score = 0;
            int j = 0;
            for (int i = first; i < na; i++) {
                long t = ck[i];
                if (i > 0 && t == ck[i - 1]) continue; // two clicks in one server tick: one hit
                while (j < mt && hurtTicks[j] < t) j++;
                boolean hit = j < mt && hurtTicks[j] == t;
                boolean hurtable = j == 0 || t - hurtTicks[j - 1] >= cooldown;
                if (hurtable) score += hit ? HIT : -MISS;
            }
            int c = 0;
            for (int q = 0; q < mt; q++) {
                long t = hurtTicks[q];
                if (t < ownFirst) continue;
                if (t > ownLast) break;
                while (c < na && ck[c] < t) c++;
                score += c < na && ck[c] == t ? EXPLAINED : -UNEXPLAINED;
            }
            burstScore[b] = score;
        }
    }

    private static double kernel(long offset) {
        long a = Math.abs(offset);
        return a >= KERNEL_NS ? 0 : 1.0 - a / (double) KERNEL_NS;
    }

    /**
     * Without server ticks, burstScore[step] for delay D: each click that reaches the target outside its damage
     * cooldown scores how well a hurt sits at click + D (HIT) or doesn't (MISS); each hurt this piece answers for
     * (from ownFrom up to ownTo) scores how well a click sits at hurt - D (EXPLAINED) or doesn't (UNEXPLAINED).
     */
    private static void scoreDelays(long[] clicks, long[] all, long[] hurtTimes, long ownFrom, long ownTo, long cooldownNs) {
        int n = clicks.length, m = hurtTimes.length, na = all.length;
        long hurtableAfter = cooldownNs - VULN_TOL_NS;
        for (int b = 0; b < STEPS; b++) {
            long d = delayAt(b);
            double score = 0;
            int j = 0, prev = -1;
            for (int i = 0; i < n; i++) {
                long want = clicks[i] + d;
                // Latest hurt clearly before this click reaches the target: is the cooldown over?
                while (prev + 1 < m && hurtTimes[prev + 1] < want - VULN_TOL_NS) prev++;
                boolean hurtable = prev < 0 || want - hurtTimes[prev] >= hurtableAfter;
                if (!hurtable) continue;
                while (j < m && hurtTimes[j] < want - KERNEL_NS) j++;
                double best = 0;
                for (int q = j; q < m && hurtTimes[q] <= want + KERNEL_NS; q++) best = Math.max(best, kernel(hurtTimes[q] - want));
                score += best * HIT - (1.0 - best) * MISS;
            }
            int c = 0;
            for (int q = 0; q < m; q++) {
                long h = hurtTimes[q];
                if (h < ownFrom) continue;
                if (h >= ownTo) break;
                long source = h - d;
                while (c < na && all[c] < source - KERNEL_NS) c++;
                double best = 0;
                for (int i = c; i < na && all[i] <= source + KERNEL_NS; i++) best = Math.max(best, kernel(all[i] - source));
                score += best * EXPLAINED - (1.0 - best) * UNEXPLAINED;
            }
            burstScore[b] = score;
        }
    }

    /** Each score averaged with its SMOOTH neighbours either side. */
    private static double[] smooth(double[] s) {
        double[] out = new double[STEPS];
        double sum = 0;
        int w = SMOOTH;
        for (int b = 0; b < Math.min(STEPS, w); b++) sum += s[b];
        for (int b = 0; b < STEPS; b++) {
            if (b + w < STEPS) sum += s[b + w];
            if (b - w - 1 >= 0) sum -= s[b - w - 1];
            out[b] = sum / (Math.min(STEPS - 1, b + w) - Math.max(0, b - w) + 1);
        }
        return out;
    }

    private static int argmax(double[] s) {
        int best = 0;
        for (int b = 1; b < STEPS; b++) if (s[b] > s[best]) best = b;
        return best;
    }

    /** Picks the fit from the summed scores once one tick clearly beats the rest. */
    private static void updateFit() {
        int tooth = toothSteps();
        long toothNs = tooth * STEP_NS;
        // Recent bursts clearly prefer another fit than the one in use: the ping moved, follow at once.
        if (fitNs > 0) {
            int current = (int) Math.max(0, Math.min(STEPS - 1, (fitNs - MIN_DELAY_NS) / STEP_NS));
            double[] rs = scoredOnLattice ? smooth(recent) : recent;
            int r = argmax(rs);
            int away = scoredOnLattice ? SWITCH_STEPS : tooth;
            double atCurrent = rs[current];
            if (!scoredOnLattice) {
                for (int b = Math.max(0, current - tooth); b <= Math.min(STEPS - 1, current + tooth); b++) atCurrent = Math.max(atCurrent, rs[b]);
            }
            if (Math.abs(r - current) > away && rs[r] - atCurrent >= SWITCH_MARGIN) {
                // Only when it holds for SWITCH_VOTES scored pieces in a row, pointing the same way.
                switchVotes = switchVotes > 0 && Math.abs(r - switchTo) <= away ? switchVotes + 1 : 1;
                switchTo = r;
                if (switchVotes >= SWITCH_VOTES) {
                    System.arraycopy(recent, 0, scores, 0, STEPS);
                    fastSwitches++;
                    switchVotes = 0;
                    dropSamples();
                }
            } else {
                switchVotes = 0;
            }
        }

        double[] s = scores.clone();
        for (int b = 0; b < STEPS; b++) {
            long over = delayAt(b) - PRIOR_FROM_NS;
            if (over > 0) s[b] -= PRIOR * over / (double) TICK_NS;
        }
        int best = argmax(s), center = best;
        double top = s[best];
        if (scoredOnLattice) {
            // A range of round trips predicts the same ticks. Take the middle of a range that scores well
            // throughout (the best average over SMOOTH either side), not its edge: near the edge, clicks sent a
            // little later than usual would be put a tick late.
            int w = SMOOTH;
            center = argmax(smooth(s));
            best = center;
            for (int b = Math.max(0, center - w); b <= Math.min(STEPS - 1, center + w); b++) if (s[b] > s[best]) best = b;
            top = s[best];
        }
        int second = -1;
        for (int b = 0; b < STEPS; b++) {
            if (Math.abs(b - center) <= tooth) continue;
            if (second < 0 || s[b] > s[second]) second = b;
        }
        double margin = second < 0 ? top : top - s[second];
        peakScore = top;
        peakMargin = margin;
        secondNs = second < 0 ? 0 : delayAt(second);
        if (fitNs > 0 && margin < -WITHDRAW) {
            // Another fit now clearly scores better than the one the readings came from: take them off the screen.
            clearStats();
            fitNs = 0;
            withdrawn++;
        }
        if (margin < PEAK_MARGIN) {
            // Not enough evidence for one tick (or the ping just moved): no readings until it's clear again.
            unclearPeaks++;
            peakClear = false;
            return;
        }
        peakClear = true;
        double offset = 0;
        if (!scoredOnLattice && best > 0 && best < STEPS - 1) {
            double y0 = s[best - 1], y1 = s[best], y2 = s[best + 1];
            double denom = y0 - 2 * y1 + y2;
            if (denom < 0) offset = Math.max(-1, Math.min(1, 0.5 * (y0 - y2) / denom));
        }
        long fit = MIN_DELAY_NS + (long) ((center + offset) * STEP_NS);
        long old = fitNs;
        if (old > 0 && Math.abs(fit - old) > toothNs) {
            toothChanges++;
            dropSamples();
        }
        fitNs = fit;
    }

    /** With server ticks: matches each click to a hurt in the tick it reaches (one hurt per click). */
    private static void takeTickReadings(long[] clicks, long[] hurtTimes, long phase) {
        long r = fitNs;
        if (r <= 0 || !peakClear) return;
        int m = hurtTimes.length;
        long[] hurtTicks = new long[m];
        for (int q = 0; q < m; q++) hurtTicks[q] = hurtTick(hurtTimes[q], phase);
        boolean[] used = new boolean[m];
        long[] found = new long[clicks.length];
        int n = 0, j = 0;
        for (long click : clicks) {
            long t = clickTick(click, r, phase);
            while (j < m && hurtTicks[j] < t) j++;
            int pick = -1;
            for (int q = j; q < m && hurtTicks[q] == t; q++) {
                if (!used[q]) {
                    pick = q;
                    break;
                }
            }
            if (pick < 0) {
                unmatchedClicks++;
                continue;
            }
            used[pick] = true;
            found[n++] = hurtTimes[pick] - click;
        }
        record(found, n);
    }

    /** Without ticks: matches each click to its own hurt near the hit delay (one hurt per click). */
    private static void takeReadings(long[] clicks, long[] hurtTimes) {
        long d = fitNs;
        if (d <= 0 || !peakClear) return;
        boolean[] used = new boolean[hurtTimes.length];
        long[] found = new long[clicks.length];
        int n = 0, j = 0;
        for (long click : clicks) {
            long low = click + d - MATCH_BELOW_NS, high = click + d + MATCH_ABOVE_NS;
            while (j < hurtTimes.length && hurtTimes[j] < low) j++;
            int pick = -1;
            for (int q = j; q < hurtTimes.length && hurtTimes[q] <= high; q++) {
                if (used[q]) continue;
                if (pick < 0 || Math.abs(hurtTimes[q] - click - d) < Math.abs(hurtTimes[pick] - click - d)) pick = q;
            }
            if (pick < 0) {
                unmatchedClicks++;
                continue;
            }
            used[pick] = true;
            found[n++] = hurtTimes[pick] - click;
        }
        record(found, n);
    }
}

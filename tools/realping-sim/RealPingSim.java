import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.*;

/**
 * Packet-timing simulator for the Real Ping helper.
 *
 * Models a 1.8 client (ticks every 50 ms of its own clock, run at frame boundaries, clicks handled on the next tick),
 * a network (one-way delays, jitter, spikes, FIFO per direction), and a server (ticks every 50 ms of its own clock,
 * attack packets processed at the start of the first tick after they arrive, hurt status sent right then, a
 * per-target damage cooldown in ticks, other players hitting the same targets, optional lag and server switches).
 *
 * It feeds the helper exactly what its netty handler would see (attack writes, hurt-status reads, other reads) and
 * compares the shown ping with the true delay of each attack (send -> the hurt status that the server would send for
 * it arriving back).
 */
public class RealPingSim {
    static final long BASE_NS = 1_000_000_000_000L;

    // ---------------------------------------------------------------- helper adapter
    static final class Helper {
        final Class<?> cls;
        final Method click, hurt, read, stat, serverSwitch;
        final Field readings;

        Helper(File classDir, File netty, String className) throws Exception {
            URLClassLoader loader = new URLClassLoader(new URL[]{classDir.toURI().toURL(), netty.toURI().toURL()},
                ClassLoader.getPlatformClassLoader());
            cls = Class.forName(className, true, loader);
            click = find("simClick", "onClick");
            hurt = find("simHurt", "onHurtStatus");
            read = find("simRead", "poll");
            stat = find("stat");
            serverSwitch = findOptional("simServerSwitch");
            readings = cls.getDeclaredField("readings");
            readings.setAccessible(true);
        }

        Method find(String... names) throws Exception {
            Method m = findOptional(names);
            if (m == null) throw new NoSuchMethodException(Arrays.toString(names));
            return m;
        }

        Method findOptional(String... names) {
            for (String n : names) for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals(n)) { m.setAccessible(true); return m; }
            }
            return null;
        }

        void click(int id, double ms) { call(click, id, ns(ms)); }
        void hurt(int id, double ms) { call(hurt, id, ns(ms)); }
        void read(double ms) { call(read, ns(ms)); }
        void serverSwitch(double ms) { if (serverSwitch != null) call(serverSwitch, ns(ms)); }
        int stat(int k) { try { return (Integer) stat.invoke(null, k); } catch (Exception e) { throw new RuntimeException(e); } }
        String status() { try { Method m = cls.getDeclaredMethod("status"); m.setAccessible(true); return (String) m.invoke(null); } catch (Exception e) { return "?"; } }
        long readings() { try { return ((Number) readings.get(null)).longValue(); } catch (Exception e) { throw new RuntimeException(e); } }

        static long ns(double ms) { return BASE_NS + Math.round(ms * 1e6); }

        static void call(Method m, Object... args) {
            try {
                Class<?>[] p = m.getParameterTypes();
                Object[] a = new Object[p.length];
                for (int i = 0; i < p.length; i++) a[i] = args[i];
                m.invoke(null, a);
            } catch (Exception e) { throw new RuntimeException(e); }
        }
    }

    // ---------------------------------------------------------------- scenario
    static final class P implements Cloneable {
        String name = "";
        long seed = 1;
        double durationS = 240;
        double rtt = 50;            // network round trip, ms
        double upShare = 0.5;
        double jitter = 1.0;        // mean extra one-way delay (exponential), ms
        double spikeProb = 0.002;   // per packet
        double spikeMs = 40;
        double driftPpm = 25;       // client tick clock rate vs server
        double serverPhase = -1;    // ms, -1 = random
        double wait = -1;           // forced server-tick wait for attacks, ms (-1 = random client tick phase)
        double fps = 144;
        double lagProb = 0.0;       // per server tick: a slow tick
        double lagMs = 120;
        int invulTicks = 2;         // server ticks between hurts on one target (when maxNdt = 0)
        int maxNdt = 0;             // 1.8 maxNoDamageTicks model instead (20 vanilla, 17 Prime Tag)
        boolean buffer = false;     // Prime Tag's one-tick boundary hit buffer
        double stackProb = 0;       // Prime Tag stacked hits: chance an attack inside the window bypasses it
        double worldOffset = 4;     // ms from tick start to the players' tick (where buffered hits run)
        double cps = 11;
        double aim = 0.85;
        double land = 0.9;
        double othersPerSec = 0.0;  // other players' hit attempts per second on each target
        double engageS = 2.0, gapS = 2.5;
        int targets = 4;
        double switchAtS = -1;      // same connection, new server (new tick phase)
        double rttChangeAtS = -1, rtt2 = 0;
        boolean otherHurtsAll = false; // other attackers also hit targets we are not fighting
        boolean async = false;      // server handles attacks as they arrive (no tick wait)

        P copy() { try { return (P) clone(); } catch (CloneNotSupportedException e) { throw new RuntimeException(e); } }
        P with(String key, double v) {
            P p = copy();
            switch (key) {
                case "rtt": p.rtt = v; break;
                case "jitter": p.jitter = v; break;
                case "drift": p.driftPpm = v; break;
                case "fps": p.fps = v; break;
                case "invul": p.invulTicks = (int) v; break;
                case "cps": p.cps = v; break;
                case "others": p.othersPerSec = v; break;
                case "lag": p.lagProb = v; break;
                case "land": p.land = v; break;
                case "aim": p.aim = v; break;
                case "seed": p.seed = (long) v; break;
                case "phase": p.serverPhase = v; break;
                case "switch": p.switchAtS = v; break;
                case "wait": p.wait = v; break;
                case "ndt": p.maxNdt = (int) v; break;
                case "buffer": p.buffer = v != 0; break;
                case "stack": p.stackProb = v; break;
                case "world": p.worldOffset = v; break;
                case "targets": p.targets = (int) v; break;
                case "duration": p.durationS = v; break;
                case "rttat": p.rttChangeAtS = v; break;
                case "rtt2": p.rtt2 = v; break;
                case "async": p.async = v != 0; break;
                case "spike": p.spikeProb = v; break;
                case "spikems": p.spikeMs = v; break;
                case "engage": p.engageS = v; break;
                case "gap": p.gapS = v; break;
                case "up": p.upShare = v; break;
                default: throw new IllegalArgumentException(key);
            }
            return p;
        }
        @Override public String toString() {
            return String.format("rtt=%.0f jit=%.1f drift=%.0f fps=%.0f %s cps=%.0f others=%.1f lag=%.3f land=%.2f%s%s",
                rtt, jitter, driftPpm, fps,
                maxNdt > 0 ? "ndt=" + maxNdt + (buffer ? "+buf" : "") + (stackProb > 0 ? "+stack" + stackProb : "") : "inv=" + invulTicks,
                cps, othersPerSec, lagProb, land,
                switchAtS > 0 ? " switch@" + switchAtS : "", rttChangeAtS > 0 ? " rtt2=" + rtt2 + "@" + rttChangeAtS : "");
        }
    }

    // ---------------------------------------------------------------- events
    static final int EV_CLICK = 0, EV_HURT = 1, EV_READ = 2, EV_SWITCH = 3;
    static final class Ev implements Comparable<Ev> {
        final double t; final int type; final int id; final long seq;
        Ev(double t, int type, int id, long seq) { this.t = t; this.type = type; this.id = id; this.seq = seq; }
        public int compareTo(Ev o) { int c = Double.compare(t, o.t); return c != 0 ? c : Long.compare(seq, o.seq); }
    }

    static final class Attack {
        double send, arrive, processed, truth; int id; boolean hurt; double hurtArrive = -1;
    }

    static final class Result {
        P p;
        int attacks, hurtsOurs, hurtsOthers, buffered;
        double firstAttackS = -1, firstReadingS = -1;
        int samples, shown, within3, within8, wrongTooth, freshSamples;
        double sumAbs;
        long readings;
        List<String> trace = new ArrayList<>();
        double accuracy() { return shown == 0 ? 0 : within3 / (double) shown; }
        double wrongRate() { return shown == 0 ? 0 : wrongTooth / (double) shown; }
        double coverage() { return samples == 0 ? 0 : shown / (double) samples; }
    }

    static double expo(Random r, double mean) { return mean <= 0 ? 0 : -mean * Math.log(1 - r.nextDouble()); }

    // ---------------------------------------------------------------- simulation
    static Result run(Helper h, P p, boolean keepTrace) {
        Random r = new Random(p.seed);
        double dur = p.durationS * 1000;
        double phase = p.serverPhase >= 0 ? p.serverPhase : r.nextDouble() * 50;

        // Server tick start times (server clock = sim clock), with slow ticks and catch-up.
        List<Double> ticks = new ArrayList<>();
        {
            double sched = phase, last = -1e9;
            boolean switched = false;
            while (sched < dur + 2000) {
                if (!switched && p.switchAtS > 0 && sched >= p.switchAtS * 1000) {
                    // New server behind the same connection: a fresh tick phase.
                    switched = true;
                    sched += 5 + r.nextDouble() * 45;
                }
                double cost = 1 + r.nextDouble() * 4;
                if (r.nextDouble() < p.lagProb) cost = p.lagMs * (0.5 + r.nextDouble());
                double start = Math.max(sched, last);
                ticks.add(start);
                last = start + cost;
                sched += 50;
            }
        }

        // Client tick execution times: scheduled on the client's clock, run at the next frame.
        double frame = 1000.0 / p.fps;
        double clientPeriod = 50.0 * (1 + p.driftPpm * 1e-6);
        List<Double> cticks = new ArrayList<>();
        {
            double c0 = p.wait >= 0 ? (((phase - p.rtt * p.upShare - p.jitter - p.wait - 0.35) % 50) + 50) % 50 : r.nextDouble() * 50, lastExec = -1e9;
            for (int k = 0; ; k++) {
                double sched = c0 + k * clientPeriod;
                if (sched > dur + 1000) break;
                double exec = sched + r.nextDouble() * frame;
                exec = Math.max(exec, lastExec + 0.01);
                cticks.add(exec);
                lastExec = exec;
            }
        }

        // Human: engagements on a target with clicks; gaps between.
        List<double[]> clicks = new ArrayList<>(); // {physical time, target}
        {
            double t = 1000 + expo(r, p.gapS * 1000);
            int target = 100;
            while (t < dur - 1500) {
                double end = t + Math.max(300, expo(r, p.engageS * 1000));
                target = 100 + r.nextInt(Math.max(1, p.targets));
                double c = t;
                while (c < end && c < dur - 1500) {
                    clicks.add(new double[]{c, target});
                    double mean = 1000.0 / p.cps;
                    c += Math.max(15, mean * Math.exp(0.35 * r.nextGaussian()) * 0.95);
                }
                t = end + Math.max(200, expo(r, p.gapS * 1000));
            }
        }

        // Clicks -> attacks sent on the client tick that handles them.
        List<Attack> attacks = new ArrayList<>();
        {
            int ti = 0;
            double lastSend = -1e9;
            for (double[] c : clicks) {
                while (ti < cticks.size() && cticks.get(ti) < c[0]) ti++;
                if (ti >= cticks.size()) break;
                if (r.nextDouble() > p.aim) continue; // swung at air
                Attack a = new Attack();
                a.send = Math.max(cticks.get(ti) + 0.2 + r.nextDouble() * 0.3, lastSend + 0.01);
                lastSend = a.send;
                a.id = (int) c[1];
                attacks.add(a);
            }
        }

        // Uplink.
        double upLast = -1e9;
        for (Attack a : attacks) {
            double rtt = (p.rttChangeAtS > 0 && a.send >= p.rttChangeAtS * 1000) ? p.rtt2 : p.rtt;
            double d = rtt * p.upShare + expo(r, p.jitter) + (r.nextDouble() < p.spikeProb ? r.nextDouble() * p.spikeMs : 0);
            a.arrive = Math.max(a.send + d, upLast + 0.01);
            upLast = a.arrive;
        }

        // Server: process attacks at tick starts; damage cooldown per target; other attackers.
        PriorityQueue<Ev> evs = new PriorityQueue<>();
        long seq = 0;
        Map<Integer, Integer> lastHurtTick = new HashMap<>();
        Map<Integer, int[]> states = new HashMap<>(); // id -> {noDamageTicks, buffered tick or -1, buffered is ours}
        double downLast = -1e9;
        int ai = 0;
        Result res = new Result();
        res.p = p;
        int switchTick = -1;
        if (p.switchAtS > 0) for (int j = 0; j < ticks.size(); j++) if (ticks.get(j) >= p.switchAtS * 1000) { switchTick = j; break; }
        Set<Integer> engagedRecently = new HashSet<>();
        for (int j = 0; j < ticks.size(); j++) {
            double ts = ticks.get(j);
            if (ts > dur + 1500) break;
            if (j == switchTick) {
                lastHurtTick.clear();
                states.clear();
                double rtt = (p.rttChangeAtS > 0 && ts >= p.rttChangeAtS * 1000) ? p.rtt2 : p.rtt;
                double arr = Math.max(ts + rtt * (1 - p.upShare) + expo(r, p.jitter), downLast + 0.01);
                downLast = arr;
                evs.add(new Ev(arr, EV_SWITCH, 0, seq++));
            }
            double rttNow = (p.rttChangeAtS > 0 && ts >= p.rttChangeAtS * 1000) ? p.rtt2 : p.rtt;
            double downBase = rttNow * (1 - p.upShare);
            List<Object[]> hurtsThisTick = new ArrayList<>(); // {id, ours}
            // Other players' attacks this tick, before or after ours.
            List<Integer> othersBefore = new ArrayList<>(), othersAfter = new ArrayList<>();
            if (p.othersPerSec > 0) {
                for (int t = 100; t < 100 + Math.max(1, p.targets); t++) {
                    if (!p.otherHurtsAll && !engagedRecently.contains(t)) continue;
                    if (r.nextDouble() < p.othersPerSec * 0.05) (r.nextBoolean() ? othersBefore : othersAfter).add(t);
                }
            }
            List<Double> hurtAt = new ArrayList<>();
            for (int t : othersBefore) { attackAt(states, lastHurtTick, t, j, p, r, 1.0, hurtsThisTick, false); while (hurtAt.size() < hurtsThisTick.size()) hurtAt.add(ts - 50 * r.nextDouble()); }
            while (ai < attacks.size() && attacks.get(ai).arrive <= ts) {
                Attack a = attacks.get(ai++);
                a.processed = ts;
                engagedRecently.add(a.id);
                a.truth = ts + 0.2 + downBase + p.jitter * Math.log(2) - a.send; // expected arrival of a reply sent now
                if (attackAt(states, lastHurtTick, a.id, j, p, r, p.land, hurtsThisTick, true)) a.hurt = true;
                while (hurtAt.size() < hurtsThisTick.size()) hurtAt.add(a.arrive);
                if (p.async) a.truth = a.arrive + 0.2 + downBase + p.jitter * Math.log(2) - a.send;
            }
            for (int t : othersAfter) { attackAt(states, lastHurtTick, t, j, p, r, 1.0, hurtsThisTick, false); while (hurtAt.size() < hurtsThisTick.size()) hurtAt.add(ts - 50 * r.nextDouble()); }
            // Hurt statuses go out right away (in processing order), then the end-of-tick updates.
            double out = ts + 0.2;
            for (int hi = 0; hi < hurtsThisTick.size(); hi++) {
                Object[] hs = hurtsThisTick.get(hi);
                double base = p.async ? hurtAt.get(hi) + 0.2 : out;
                double arr = Math.max(base + downBase + expo(r, p.jitter) + (r.nextDouble() < p.spikeProb ? r.nextDouble() * p.spikeMs : 0), downLast + 0.01);
                downLast = arr;
                evs.add(new Ev(arr, EV_HURT, (Integer) hs[0], seq++));
                if ((Boolean) hs[1]) res.hurtsOurs++; else res.hurtsOthers++;
                out += 0.05;
            }
            // World phase: players tick (noDamageTicks--), then the server's one-tick hit buffer runs.
            if (p.maxNdt > 0) {
                double world = ts + p.worldOffset * (0.5 + r.nextDouble());
                for (Map.Entry<Integer, int[]> se : states.entrySet()) {
                    int[] st = se.getValue();
                    if (st[0] > 0) st[0]--;
                    if (st[1] >= 0 && j - st[1] > 0) {
                        int age = j - st[1];
                        boolean ours = st[2] == 1;
                        st[1] = -1;
                        if (age <= 2 && st[0] <= p.maxNdt / 2) {
                            st[0] = p.maxNdt;
                            double a2 = Math.max(world + downBase + expo(r, p.jitter), downLast + 0.01);
                            downLast = a2;
                            evs.add(new Ev(a2, EV_HURT, se.getKey(), seq++));
                            if (ours) { res.hurtsOurs++; res.buffered++; } else res.hurtsOthers++;
                        }
                    }
                }
            }
            double arr = Math.max(ts + 3 + downBase + expo(r, p.jitter), downLast + 0.01);
            downLast = arr;
            evs.add(new Ev(arr, EV_READ, 0, seq++));
        }
        for (Attack a : attacks) evs.add(new Ev(a.send, EV_CLICK, a.id, seq++));

        // Replay into the helper, sampling what it shows twice a second.
        double nextSample = 0;
        long lastReadings = 0;
        double lastFreshAt = -1;
        int attackIdx = 0;
        List<Attack> sentSoFar = new ArrayList<>();
        Attack[] byTime = attacks.toArray(new Attack[0]);
        res.attacks = attacks.size();
        if (!attacks.isEmpty()) res.firstAttackS = attacks.get(0).send / 1000;
        while (!evs.isEmpty()) {
            Ev e = evs.poll();
            while (nextSample <= e.t) {
                sample(h, res, nextSample, byTime, lastFreshAt, keepTrace);
                nextSample += 500;
            }
            switch (e.type) {
                case EV_CLICK: h.click(e.id, e.t); break;
                case EV_HURT: h.hurt(e.id, e.t); h.read(e.t); break;
                case EV_READ: h.read(e.t); break;
                case EV_SWITCH: h.serverSwitch(e.t); h.read(e.t); break;
            }
            long rd = h.readings();
            if (rd != lastReadings) {
                lastReadings = rd;
                lastFreshAt = e.t;
                if (res.firstReadingS < 0) res.firstReadingS = e.t / 1000;
            }
            if (e.t > dur) break;
        }
        res.readings = lastReadings;
        return res;
    }

    /**
     * One attack processed at the start of server tick `tick`. With maxNdt set this follows 1.8 (hit allowed while
     * noDamageTicks <= max/2, then noDamageTicks = max), plus optional stacked hits (bypass while noDamageTicks <=
     * max-2) and the one-tick boundary buffer (noDamageTicks == max/2+1: replayed next tick in the world phase unless a
     * newer packet lands first). Without maxNdt: at least invulTicks ticks between hurts.
     */
    static boolean attackAt(Map<Integer, int[]> states, Map<Integer, Integer> lastHurtTick, int id, int tick, P p, Random r,
                            double land, List<Object[]> out, boolean ours) {
        if (p.maxNdt <= 0) return tryHurt(lastHurtTick, id, tick, p, r, land, out, ours);
        int[] st = states.get(id);
        if (st == null) { st = new int[]{0, -1, 0}; states.put(id, st); }
        if (r.nextDouble() >= land) return false;
        int m = p.maxNdt;
        if (st[0] <= m / 2 || (p.stackProb > 0 && st[0] <= m - 2 && r.nextDouble() < p.stackProb)) {
            st[0] = m;
            st[1] = -1;
            out.add(new Object[]{id, ours});
            return true;
        }
        if (p.buffer && m >= 3 && st[0] == m / 2 + 1 && st[1] < 0) {
            st[1] = tick;
            st[2] = ours ? 1 : 0;
        }
        return false;
    }

    static boolean tryHurt(Map<Integer, Integer> lastHurtTick, int id, int tick, P p, Random r, double land,
                           List<Object[]> out, boolean ours) {
        Integer last = lastHurtTick.get(id);
        if (last != null && tick - last < p.invulTicks) return false;
        if (r.nextDouble() >= land) return false;
        lastHurtTick.put(id, tick);
        out.add(new Object[]{id, ours});
        return true;
    }

    // What should be on screen at time t: the median true delay of the attacks behind the last 20 readings the helper
    // could have taken (attacks sent at least ~1 s ago, within the last 15 s).
    static void sample(Helper h, Result res, double t, Attack[] attacks, double lastFreshAt, boolean keepTrace) {
        List<Double> recent = new ArrayList<>();
        for (int i = attacks.length - 1; i >= 0 && recent.size() < 20; i--) {
            Attack a = attacks[i];
            if (a.send > t - 900) continue;
            if (a.send < t - 15000) break;
            if (a.processed > 0) recent.add(a.truth);
        }
        int shown = h.stat(0);
        if (keepTrace && ((long) t) % 5000 == 0) res.trace.add(String.format("%7.1fs STATUS %s", t / 1000, h.status().replaceAll("ensure=[^ ]+ ", "").replaceAll("writes=[0-9]+ reads=[0-9]+ ", "")));
        boolean fresh = lastFreshAt >= 0 && t - lastFreshAt < 30000;
        if (recent.size() < 3) {
            if (keepTrace && shown >= 0) res.trace.add(String.format("%7.1fs shown=%d (idle)", t / 1000, shown));
            return; // not fighting: nothing to judge
        }
        Collections.sort(recent);
        double truth = recent.get(recent.size() / 2);
        res.samples++;
        if (shown < 0 || !fresh) {
            if (keepTrace) res.trace.add(String.format("%7.1fs truth=%.1f shown=%s", t / 1000, truth, shown < 0 ? "--" : shown + " (stale)"));
            return;
        }
        res.shown++;
        // Accept the value if it matches the median or any of the recent true delays (the delay can wrap by a tick
        // inside the window, then both are right).
        double best = Math.abs(shown - truth);
        for (double v : recent) best = Math.min(best, Math.abs(shown - v));
        res.sumAbs += best;
        if (best <= 3) res.within3++;
        if (best <= 8) res.within8++;
        if (best >= 25) res.wrongTooth++;
        if (keepTrace) res.trace.add(String.format("%7.1fs truth=%.1f shown=%d err=%.1f%s", t / 1000, truth, shown, best, best >= 25 ? "  <-- WRONG" : ""));
    }

    // ---------------------------------------------------------------- sweep
    public static void main(String[] args) throws Exception {
        File classDir = new File(args[0]);
        File netty = new File(args[1]);
        String className = args[2];
        String mode = args.length > 3 ? args[3] : "sweep";
        int seeds = args.length > 4 ? Integer.parseInt(args[4]) : 4;

        List<P> scenarios = scenarios(mode);
        int total = 0, badRuns = 0;
        double sumAcc = 0, sumWrong = 0, sumCov = 0, sumFirst = 0;
        int firstN = 0;
        Map<String, double[]> groups = new LinkedHashMap<>();
        for (P base : scenarios) {
            for (int s = 0; s < seeds; s++) {
                P p = base.with("seed", base.seed * 1000 + s);
                Helper h = new Helper(classDir, netty, className);
                Result res = run(h, p, mode.startsWith("trace"));
                total++;
                sumAcc += res.accuracy();
                sumWrong += res.wrongRate();
                sumCov += res.coverage();
                if (res.firstReadingS > 0 && res.firstAttackS >= 0) { sumFirst += res.firstReadingS - res.firstAttackS; firstN++; }
                boolean bad = res.wrongRate() > 0.05 || res.accuracy() < 0.8 || res.coverage() < 0.5;
                if (bad) badRuns++;
                double[] g = groups.computeIfAbsent(base.name, k -> new double[6]);
                g[0]++; g[1] += res.accuracy(); g[2] += res.wrongRate(); g[3] += res.coverage(); g[4] += bad ? 1 : 0;
                g[5] += res.firstReadingS > 0 ? res.firstReadingS - res.firstAttackS : 999;
                if (mode.startsWith("trace") || (mode.equals("verbose") && bad)) {
                    System.out.printf("%-28s %s seed=%d  acc=%.2f wrong=%.2f cov=%.2f first=%.1fs atk=%d ours=%d (buffered %d) others=%d readings=%d%n",
                        base.name, p, p.seed, res.accuracy(), res.wrongRate(), res.coverage(),
                        res.firstReadingS - res.firstAttackS, res.attacks, res.hurtsOurs, res.buffered, res.hurtsOthers, res.readings);
                    if (mode.startsWith("trace")) for (String line : res.trace) System.out.println("    " + line);
                }
            }
        }
        System.out.println();
        System.out.printf("%-28s %5s %6s %6s %6s %5s %7s%n", "scenario", "runs", "acc3", "wrong", "cover", "bad", "first");
        for (Map.Entry<String, double[]> e : groups.entrySet()) {
            double[] g = e.getValue();
            System.out.printf("%-28s %5.0f %6.2f %6.3f %6.2f %5.0f %6.1fs%n", e.getKey(), g[0], g[1] / g[0], g[2] / g[0], g[3] / g[0], g[4], g[5] / g[0]);
        }
        System.out.printf("%nTOTAL runs=%d acc3=%.3f wrongTooth=%.4f coverage=%.3f firstReading=%.1fs badRuns=%d%n",
            total, sumAcc / total, sumWrong / total, sumCov / total, firstN == 0 ? -1 : sumFirst / firstN, badRuns);
    }

    static List<P> scenarios(String mode) {
        List<P> out = new ArrayList<>();
        P base = new P();
        if (mode.startsWith("trace")) {
            // trace:key=value,key=value
            P p = base.copy();
            p.name = "trace";
            String spec = mode.contains(":") ? mode.substring(mode.indexOf(':') + 1) : "";
            for (String kv : spec.split(",")) {
                if (kv.isEmpty()) continue;
                String[] parts = kv.split("=");
                p = p.with(parts[0], Double.parseDouble(parts[1]));
            }
            p.name = "trace";
            out.add(p);
            return out;
        }
        double[] rtts = {1, 4, 12, 25, 40, 55, 70, 90, 120, 160, 220, 300};
        for (double rtt : rtts) { P p = base.with("rtt", rtt); p.name = "rtt " + (int) rtt; p.seed = (long) rtt + 1; out.add(p); }
        for (int inv : new int[]{1, 10}) for (double rtt : new double[]{4, 60, 150}) {
            P p = base.with("invul", inv).with("rtt", rtt); p.name = "invul " + inv + " rtt " + (int) rtt; p.seed = 50 + inv * 7 + (long) rtt; out.add(p);
        }
        for (double o : new double[]{0.5, 2, 5}) for (double rtt : new double[]{4, 80}) {
            P p = base.with("others", o).with("rtt", rtt); p.name = "others " + o + " rtt " + (int) rtt; p.seed = 90 + (long) (o * 10) + (long) rtt; out.add(p);
        }
        for (double d : new double[]{0, 80, 200}) { P p = base.with("drift", d).with("rtt", 30); p.name = "drift " + (int) d; p.seed = 130 + (long) d; out.add(p); }
        for (double f : new double[]{30, 60, 400}) { P p = base.with("fps", f).with("rtt", 45); p.name = "fps " + (int) f; p.seed = 170 + (long) f; out.add(p); }
        for (double c : new double[]{5, 8, 16, 22}) { P p = base.with("cps", c).with("rtt", 60); p.name = "cps " + (int) c; p.seed = 210 + (long) c; out.add(p); }
        for (double j : new double[]{3, 8, 15}) { P p = base.with("jitter", j).with("rtt", 70); p.name = "jitter " + (int) j; p.seed = 250 + (long) j; out.add(p); }
        for (double rtt : new double[]{2, 4, 8, 30, 70, 120, 200}) {
            P p = base.with("ndt", 17).with("buffer", 1).with("stack", 0.15).with("rtt", rtt).with("others", 1);
            p.name = "primetag rtt " + (int) rtt; p.seed = 400 + (long) rtt; out.add(p);
        }
        for (double w : new double[]{1, 4, 8, 15, 30, 44, 48}) {
            P p = base.with("ndt", 17).with("buffer", 1).with("stack", 0.15).with("rtt", 4).with("wait", w).with("drift", 0).with("others", 1);
            p.name = "primetag rtt 4 wait " + (int) w; p.seed = 450 + (long) w; out.add(p);
        }
        for (double rtt : new double[]{4, 40, 90, 150, 250}) {
            P p = base.with("ndt", 20).with("rtt", rtt).with("others", 0.5);
            p.name = "vanilla ndt20 rtt " + (int) rtt; p.seed = 500 + (long) rtt; out.add(p);
        }
        { P p = base.with("ndt", 17).with("buffer", 1).with("stack", 0.15).with("rtt", 4).with("drift", 18).with("others", 2); p.durationS = 600; p.name = "primetag 10min drift"; p.seed = 560; out.add(p); }
        { P p = base.with("ndt", 17).with("buffer", 1).with("stack", 0.3).with("rtt", 4).with("drift", 120).with("others", 3).with("cps", 14); p.durationS = 600; p.name = "primetag wraps crowded"; p.seed = 561; out.add(p); }
        { P p = base.with("lag", 0.02).with("rtt", 50); p.name = "server lag 2%"; p.seed = 300; out.add(p); }
        { P p = base.with("lag", 0.08).with("rtt", 50); p.name = "server lag 8%"; p.seed = 301; out.add(p); }
        { P p = base.with("land", 0.5).with("rtt", 60); p.name = "half of hits land"; p.seed = 310; out.add(p); }
        { P p = base.with("aim", 0.5).with("rtt", 60); p.name = "poor aim"; p.seed = 311; out.add(p); }
        { P p = base.with("switch", 90).with("rtt", 40); p.durationS = 200; p.name = "server switch"; p.seed = 320; out.add(p); }
        { P p = base.with("switch", 90).with("rtt", 110); p.durationS = 200; p.name = "server switch rtt 110"; p.seed = 321; out.add(p); }
        { P p = base.with("rtt", 30); p.rttChangeAtS = 100; p.rtt2 = 110; p.name = "rtt 30->110"; p.seed = 330; out.add(p); }
        { P p = base.with("rtt", 140); p.rttChangeAtS = 100; p.rtt2 = 60; p.name = "rtt 140->60"; p.seed = 331; out.add(p); }
        { P p = base.with("rtt", 4).with("others", 2).with("drift", 60); p.name = "LAN crowded drifting"; p.seed = 340; out.add(p); }
        { P p = base.with("rtt", 90).with("others", 3).with("jitter", 6).with("invul", 10); p.name = "pvp server busy"; p.seed = 341; out.add(p); }
        { P p = base.with("rtt", 40).with("async", 1); p.name = "async server rtt 40"; p.seed = 350; out.add(p); }
        { P p = base.with("rtt", 120).with("invul", 1).with("others", 2).with("jitter", 3); p.name = "every-tick hits crowded"; p.seed = 360; out.add(p); }
        { P p = base.with("ndt", 17).with("buffer", 1).with("stack", 0.3).with("rtt", 40).with("others", 3).with("cps", 14); p.name = "primetag busy rtt 40"; p.seed = 361; out.add(p); }
        { P p = base.with("rtt", 60).with("spike", 0.05).with("spikems", 60); p.name = "spiky network"; p.seed = 362; out.add(p); }
        { P p = base.with("rtt", 80).with("fps", 20); p.name = "fps 20"; p.seed = 363; out.add(p); }
        { P p = base.with("rtt", 50).with("targets", 8).with("engage", 0.8).with("gap", 0.6); p.name = "target hopping"; p.seed = 364; out.add(p); }
        { P p = base.with("rtt", 70).with("cps", 3); p.name = "cps 3"; p.seed = 365; out.add(p); }
        { P p = base.with("ndt", 20).with("rtt", 100).with("cps", 4).with("others", 0.3); p.name = "vanilla slow clicker"; p.seed = 366; out.add(p); }
        { P p = base.with("rtt", 60).with("up", 0.8); p.name = "slow uplink"; p.seed = 367; out.add(p); }
        { P p = base.with("rtt", 120).with("async", 1).with("others", 1); p.name = "async server busy"; p.seed = 351; out.add(p); }
        return out;
    }
}

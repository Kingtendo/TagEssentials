# Real Ping simulator

A maintainer test bench for `TagEssentialsMod/TntTagRealPingV3.java`, the helper
behind the Real Ping overlay. It is not needed to build or run TagEssentials.

The simulator models a 1.8.9 client, the network (delay, jitter, spikes, ping
changes) and a server (20 ticks a second, damage cooldowns, other players hitting
the same targets, lag, clock drift between client and server). It feeds the
helper the same attack writes and hurt-status reads its netty handler would see,
then compares the value on screen with the true time from each attack being sent
to its hurt status arriving back.

## Run

You need JDK 11 or later and `netty-all-4.0.23.Final.jar` (for example from
`~/.m2/repository/io/netty/netty-all/4.0.23.Final/`).

```sh
javac --release 8 -cp netty-all-4.0.23.Final.jar -d out ../../TagEssentialsMod/TntTagRealPingV3.java
javac -d . RealPingSim.java
java -cp . RealPingSim out netty-all-4.0.23.Final.jar TntTagRealPingV3 sweep 10
```

Modes:

- `sweep <seeds>`: every scenario, `seeds` runs each, one table row per scenario.
- `verbose <seeds>`: the same, plus a line for each bad run.
- `trace:key=value,... <seeds>`: one custom run with a line per second
  (shown value against the true delay). For example
  `trace:rtt=40,rttat=60,rtt2=120,duration=120` changes the ping from 40 to 120 ms
  after 60 s.

Columns: `acc3` is the share of shown values within 3 ms of the true delay,
`wrong` the share off by 25 ms or more (a whole server tick), `cover` the share
of fighting seconds with a value on screen, `bad` the runs with more than 5%
wrong, under 80% `acc3` or under 50% `cover`, and `first` the seconds from the
first hit to the first value.

After changing the helper, rebuild `RealPingHelperClass.h` from the compiled
class (20 bytes a line) and check the sweep has not got worse. With the current
helper, `sweep 10` gives `acc3=0.997 wrongTooth=0.0005 coverage=0.988
firstReading=3.5s badRuns=2`.

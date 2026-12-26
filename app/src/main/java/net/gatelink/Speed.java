package net.gatelink;

/** One immutable sample for the dashboard and the foreground notification. */
final class Speed {
    static final Speed ZERO = of(0, 0);
    final String down, up;
    private final long rx, tx;

    static Speed of(double downMbps, double upMbps) {
        return new Speed(Math.round(downMbps * 100), Math.round(upMbps * 100));
    }

    private Speed(long rx, long tx) {
        this.rx = rx;
        this.tx = tx;
        down = decimal(rx);
        up = decimal(tx);
    }

    private static String decimal(long value) {
        return value / 100 + (value % 100 < 10 ? ".0" : ".") + value % 100;
    }

    /** Main thread only. A new meter starts with each VPN session. */
    static final class Meter {
        private long lastTime, lastRx, lastTx;
        private Speed previous = ZERO;

        void baseline(long now, long rx, long tx) {
            lastTime = now;
            lastRx = rx;
            lastTx = tx;
            previous = ZERO;
        }

        Speed sample(long now, long rx, long tx) {
            long elapsed = now - lastTime;
            if (elapsed <= 0 || rx < lastRx || tx < lastTx) {
                baseline(now, rx, tx);
                return ZERO;
            }
            // 8 bits per byte × 100 display units per Mbps / 1000 ms conversion.
            long down = Math.round((rx - lastRx) * 0.8 / elapsed);
            long up = Math.round((tx - lastTx) * 0.8 / elapsed);
            lastTime = now;
            lastRx = rx;
            lastTx = tx;
            if (previous.rx == down && previous.tx == up) return previous;
            previous = down == 0 && up == 0 ? ZERO : new Speed(down, up);
            return previous;
        }
    }
}

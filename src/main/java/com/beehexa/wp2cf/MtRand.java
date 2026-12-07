package com.beehexa.wp2cf;

/** PHP 7.1+ mt_srand($seed) / mt_rand($min, $max): MT19937 plus PHP's unbiased range reduction, so the extra
 *  screenshot pages that compare picks are the same as in the PHP edition. */
final class MtRand {
    private final int[] s = new int[624];
    private int left, next;

    MtRand(long seed) {
        s[0] = (int) seed;
        for (int i = 1; i < 624; i++) s[i] = 1812433253 * (s[i - 1] ^ (s[i - 1] >>> 30)) + i;
        reload();
    }
    private static int twist(int m, int u, int v) {
        return m ^ (((u & 0x80000000) | (v & 0x7fffffff)) >>> 1) ^ (-(v & 1) & 0x9908b0df);
    }
    private void reload() {
        for (int i = 0; i < 624 - 397; i++) s[i] = twist(s[i + 397], s[i], s[i + 1]);
        for (int i = 624 - 397; i < 623; i++) s[i] = twist(s[i - 227], s[i], s[i + 1]);
        s[623] = twist(s[396], s[623], s[0]);
        left = 624; next = 0;
    }
    long u32() {
        if (left == 0) reload();
        left--;
        int y = s[next++];
        y ^= y >>> 11;
        y ^= (y << 7) & 0x9d2c5680;
        y ^= (y << 15) & 0xefc60000;
        return (y ^ (y >>> 18)) & 0xffffffffL;
    }
    /** mt_rand(lo, hi) */
    long range(long lo, long hi) {
        long umax = hi - lo, r = u32();
        if (umax == 0xffffffffL) return r + lo;
        umax++;
        if ((umax & (umax - 1)) != 0) {
            long limit = 0xffffffffL - (0xffffffffL % umax) - 1;
            while (r > limit) r = u32();
        }
        return r % umax + lo;
    }

    /** Self-check against PHP: java -cp ... com.beehexa.wp2cf.MtRand 7 1500 → one mt_rand(0, n) per line. */
    public static void main(String[] a) {
        MtRand m = new MtRand(Long.parseLong(a[0]));
        int n = Integer.parseInt(a[1]);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(m.range(0, i % 7 == 0 ? 0xffffffffL : 1 + i % 1000)).append('\n');
        System.out.print(sb);
    }
}

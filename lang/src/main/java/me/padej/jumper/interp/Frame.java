package me.padej.jumper.interp;

import me.padej.jumper.runtime.Ops;

/**
 * Function call frame: local variables in arrays (no HashMap),
 * a reference to the closure frame, a slot for the return value.
 *
 * slots holds dynamic (dyn) and String variables; p holds primitive int/long/double/boolean
 * as bits (double via doubleToRawLongBits). No boxing in typed code.
 */
public final class Frame {
    private static final long[] NO_PRIMS = new long[0];
    private static final Object[] NO_SLOTS = new Object[0];

    public final Object[] slots;
    public final long[] p;
    public final Frame parent;
    public Object ret;

    public Frame(int nslots, int nprims, Frame parent) {
        this.slots = nslots == 0 ? NO_SLOTS : new Object[nslots];
        this.p = nprims == 0 ? NO_PRIMS : new long[nprims];
        this.parent = parent;
    }

    private static final class LongSum {
        long value;
        LongSum(long value) { this.value = value; }
    }

    /** Materialize a captured sum when observed by either tier or the host. */
    public Object read(int slot) {
        Object v = slots[slot];
        if (v instanceof LongSum sum) slots[slot] = v = sum.value;
        return v;
    }

    /** Discarded += with a side-effect-free local RHS. Plain writes replace the sum. */
    public void addCaptured(int slot, Object rhs) {
        Object old = slots[slot];
        if (rhs instanceof Integer || rhs instanceof Long) {
            long delta = ((Number) rhs).longValue();
            if (old instanceof LongSum sum) {
                sum.value += delta;
                return;
            }
            if (old instanceof Long n) {
                slots[slot] = new LongSum(n + delta);
                return;
            }
        }
        slots[slot] = Ops.add(read(slot), rhs);
    }

    public Frame up(int depth) {
        Frame f = this;
        for (int i = 0; i < depth; i++) f = f.parent;
        return f;
    }
}

package me.padej.jumper.jit;

import me.padej.jumper.ast.VarType;
import me.padej.jumper.runtime.JTable;
import me.padej.jumper.runtime.Shape;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;

/**
 * One guarded region's view of one table receiver: which fields it touches and in what
 * representation, and the shapes the region is currently linked against.
 *
 * <p>The predecessor ({@code TableSite.idxFor}) returned the field indices as an {@code int[]} and the
 * generated code read {@code prims[idx[i]]}: two array loads with bounds checks per field, and
 * nothing C2 could fold, because the indices were data. Here the region's guard and every field
 * access are {@code invokedynamic} sites whose targets are built <b>after</b> the shape is known:
 * the shape and the slot index are bound into the method handles as constants, so an access
 * compiles to {@code prims[3]} (or, for a layout class, to a plain {@code getfield}). C2 inlines a
 * {@link MutableCallSite} target and registers a dependency on it, so relinking is safe and free
 * on the hot path.
 *
 * <p>The guard and each lazy access use the same bounded list of class/shape
 * pairs. Every access checks its own receiver before using the slot index.
 * Failed probes keep existing hits live. On overflow we sample new shapes
 * with backoff so changing workloads can recover without constant relinking.
 */
public final class RegionSite {
    private static final int LIMIT = me.padej.jumper.runtime.Opts.on("regionpic") ? 4 : 1;
    private static final boolean RETRY = me.padej.jumper.runtime.Opts.on("regionretry");
    private static final int MAX_BACKOFF = 4096;

    private static final MethodHandle MISS, IS, TRUE, DEOPT;
    private static final MethodHandle GET_I, GET_L, GET_D, GET_Z, SET_I, SET_L, SET_D, SET_Z;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            MISS = l.findVirtual(RegionSite.class, "miss", MethodType.methodType(boolean.class, Object.class));
            IS = l.findStatic(RegionSite.class, "is", MethodType.methodType(boolean.class, Class.class, Shape.class, Object.class));
            TRUE = MethodHandles.dropArguments(MethodHandles.constant(boolean.class, true), 0, Object.class);
            DEOPT = l.findStatic(RegionSite.class, "deopt", MethodType.methodType(void.class));
            GET_I = l.findStatic(RegionSite.class, "getI", MethodType.methodType(int.class, int.class, Object.class));
            GET_L = l.findStatic(RegionSite.class, "getL", MethodType.methodType(long.class, int.class, Object.class));
            GET_D = l.findStatic(RegionSite.class, "getD", MethodType.methodType(double.class, int.class, Object.class));
            GET_Z = l.findStatic(RegionSite.class, "getZ", MethodType.methodType(boolean.class, int.class, Object.class));
            SET_I = l.findStatic(RegionSite.class, "setI", MethodType.methodType(void.class, int.class, Object.class, int.class));
            SET_L = l.findStatic(RegionSite.class, "setL", MethodType.methodType(void.class, int.class, Object.class, long.class));
            SET_D = l.findStatic(RegionSite.class, "setD", MethodType.methodType(void.class, int.class, Object.class, double.class));
            SET_Z = l.findStatic(RegionSite.class, "setZ", MethodType.methodType(void.class, int.class, Object.class, boolean.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final String[] keys;
    /** Expected slot representation of every key; the compiler guesses it from the code around the access. */
    private final VarType[] kinds;
    private record Entry(Class<?> cls, Shape shape, int[] indices, MethodHandle test) {}
    private final Entry[] entries = new Entry[LIMIT];
    private int count, victim, skip;
    private int backoff = 32;
    private Shape rejected;

    private final MutableCallSite guard = new MutableCallSite(MethodType.methodType(boolean.class, Object.class));
    /** Access sites by field number, created when the generated code first reaches them. */
    private final MutableCallSite[] gets, sets;

    public RegionSite(String[] keys, VarType[] kinds) {
        this.keys = keys;
        this.kinds = kinds;
        this.gets = new MutableCallSite[keys.length];
        this.sets = new MutableCallSite[keys.length];
        guard.setTarget(MISS.bindTo(this));
    }

    // ---------- bootstraps: the site object sits in the caller's K under kIdx ----------

    private static RegionSite of(MethodHandles.Lookup lookup, int kIdx) throws Throwable {
        Object[] k = (Object[]) lookup.findStaticGetter(lookup.lookupClass(), "K", Object[].class).invoke();
        return (RegionSite) k[kIdx];
    }

    public static CallSite bootstrapGuard(MethodHandles.Lookup lookup, String name, MethodType type, int kIdx) throws Throwable {
        return of(lookup, kIdx).guard;
    }

    public static CallSite bootstrapGet(MethodHandles.Lookup lookup, String name, MethodType type, int kIdx, int field) throws Throwable {
        return of(lookup, kIdx).access(field, type, false);
    }

    public static CallSite bootstrapSet(MethodHandles.Lookup lookup, String name, MethodType type, int kIdx, int field) throws Throwable {
        return of(lookup, kIdx).access(field, type, true);
    }

    private synchronized CallSite access(int field, MethodType type, boolean set) {
        MutableCallSite[] arr = set ? sets : gets;
        MutableCallSite s = arr[field];
        if (s == null) {
            s = new MutableCallSite(type);
            s.setTarget(target(field, set, type));
            arr[field] = s;
        }
        return s;
    }

    /**
     * Target of an access site for the current shape: its own class-and-shape test, then the slot -
     * {@code prims[i]} of a Plain with a constant index, or a layout class's own {@code get<i>}/
     * {@code set<i>} ({@link LayoutGen#genFieldAccessors}) - a single generated static method either
     * way, never a method handle composed from two, so both paths inline the same way.
     */
    private MethodHandle target(int field, boolean set, MethodType type) {
        MethodHandle chain = deoptOf(type);
        for (int n = count - 1; n >= 0; n--) {
            Entry entry = entries[n];
            int i = entry.indices[field];
            VarType k = kinds[field];
            MethodHandle body;
            try {
                body = entry.cls == JTable.Plain.class
                        ? MethodHandles.insertArguments(set ? plainSetter(k) : plainGetter(k), 0, i)
                        : set ? LayoutGen.setter(entry.cls, i) : LayoutGen.getter(entry.cls, i);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            chain = MethodHandles.guardWithTest(entry.test, body.asType(type), chain);
        }
        return chain;
    }

    private static MethodHandle plainGetter(VarType k) {
        return switch (k) { case INT -> GET_I; case LONG -> GET_L; case DOUBLE -> GET_D; case BOOLEAN -> GET_Z; default -> throw new IllegalStateException(k.toString()); };
    }

    private static MethodHandle plainSetter(VarType k) {
        return switch (k) { case INT -> SET_I; case LONG -> SET_L; case DOUBLE -> SET_D; case BOOLEAN -> SET_Z; default -> throw new IllegalStateException(k.toString()); };
    }

    /** A handle of the given type that throws: the access ran without its guard having passed for this shape. */
    private static MethodHandle deoptOf(MethodType type) {
        MethodHandle h = DEOPT;
        Class<?> r = type.returnType();
        if (r != void.class) h = MethodHandles.filterReturnValue(h, MethodHandles.constant(r, r == double.class ? 0.0 : r == long.class ? 0L : r == boolean.class ? false : 0)
                .asType(MethodType.methodType(r)));
        return MethodHandles.dropArguments(h, 0, type.parameterList());
    }

    // ---------- linking ----------

    boolean miss(Object o) {
        // The countdown is advisory. All changes to the linked entries are synchronized.
        if (skip > 0) { skip--; return false; }
        if (!(o instanceof JTable.Plain || o instanceof JTable.Fixed)) return false;
        Shape shape = ((JTable) o).shape;
        if (shape == null || shape == rejected || shape.sealed() || shape.store != null) return false;
        synchronized (this) {
            for (int i = 0; i < count; i++)
                if (is(entries[i].cls, entries[i].shape, o)) return true;
            if (count == LIMIT && !RETRY) return false;
            int[] indices = null;
            for (int i = 0; i < keys.length; i++) {
                int k = shape.indexOf(keys[i]);
                if (k < 0 || shape.typeAt(k) != kinds[i]) {
                    // A mismatch is specific to this immutable shape. Do not
                    // suppress the next receiver, which may be compatible.
                    rejected = shape;
                    return false;
                }
                if (indices == null) indices = new int[keys.length];
                indices[i] = k;
            }
            int slot;
            if (count < LIMIT) slot = count++;
            else {
                slot = victim;
                victim = (victim + 1) % LIMIT;
                skip = backoff;
                backoff = Math.min(backoff * 2, MAX_BACKOFF);
            }
            entries[slot] = new Entry(o.getClass(), shape, indices,
                    MethodHandles.insertArguments(IS, 0, o.getClass(), shape));
            if (Jit.DEBUG) System.err.println("[region] linked " + shape + " in slot " + slot);
            relink();
            return true;
        }
    }

    private void relink() {
        for (int f = 0; f < keys.length; f++) {
            if (gets[f] != null) gets[f].setTarget(target(f, false, gets[f].type()));
            if (sets[f] != null) sets[f].setTarget(target(f, true, sets[f].type()));
        }
        MethodHandle chain = MISS.bindTo(this);
        for (int n = count - 1; n >= 0; n--)
            chain = MethodHandles.guardWithTest(entries[n].test, TRUE, chain);
        guard.setTarget(chain);
    }

    // ---------- the pieces the handles are built from ----------

    /**
     * The receiver is of the linked class and shape. The class is checked too because a shape does
     * not determine the class: a Plain and a layout table can share a shape (a table grown from a
     * smaller literal, a literal built before its layout existed).
     */
    static boolean is(Class<?> c, Shape s, Object o) {
        return o != null && o.getClass() == c && ((JTable) o).shape == s;
    }

    static void deopt() {
        throw new IllegalStateException("table shape changed between a region guard and a field access: an Interpreter must not be shared between threads");
    }

    static int getI(int i, Object o) { return (int) ((JTable.Plain) o).prims[i]; }
    static long getL(int i, Object o) { return ((JTable.Plain) o).prims[i]; }
    static double getD(int i, Object o) { return Double.longBitsToDouble(((JTable.Plain) o).prims[i]); }
    static boolean getZ(int i, Object o) { return ((JTable.Plain) o).prims[i] != 0; }
    static void setI(int i, Object o, int v) { ((JTable.Plain) o).prims[i] = v; }
    static void setL(int i, Object o, long v) { ((JTable.Plain) o).prims[i] = v; }
    static void setD(int i, Object o, double v) { ((JTable.Plain) o).prims[i] = Double.doubleToRawLongBits(v); }
    static void setZ(int i, Object o, boolean v) { ((JTable.Plain) o).prims[i] = v ? 1 : 0; }
}

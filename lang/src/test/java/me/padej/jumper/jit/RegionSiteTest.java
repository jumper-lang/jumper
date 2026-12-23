package me.padej.jumper.jit;

import me.padej.jumper.ast.VarType;
import me.padej.jumper.runtime.JTable;
import me.padej.jumper.runtime.Opts;
import me.padej.jumper.runtime.Shape;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import static org.junit.jupiter.api.Assertions.*;

class RegionSiteTest {
    // Same bootstrap contract as a generated function.
    private static final Object[] K = {new RegionSite(new String[]{"x"}, new VarType[]{VarType.INT})};

    @Test
    void differentOffsetsLazyAccessAndRecovery() throws Throwable {
        if (!Opts.on("tableprims") || !Opts.on("regionpic") || !Opts.on("regionretry")) return;
        var lookup = MethodHandles.lookup();
        var guard = RegionSite.bootstrapGuard(lookup, "guard", MethodType.methodType(boolean.class, Object.class), 0)
                .dynamicInvoker();
        Shape xy = Shape.ROOT.child("x").child("y");
        Shape yx = Shape.ROOT.child("y").child("x");
        JTable[] tables = {
                JTable.literal(xy, new Object[]{0, 90}),
                JTable.literal(yx, new Object[]{90, 1}),
                JTable.literalPlain(xy, new Object[]{2, 90}),
                JTable.literalPlain(yx, new Object[]{90, 3})
        };
        Object incompatible = JTable.literal(xy, new Object[]{"s", 90});
        for (int i = 0; i < 50; i++) assertFalse((boolean) guard.invokeExact(incompatible));
        for (Object t : tables) assertTrue((boolean) guard.invokeExact(t));
        var get = RegionSite.bootstrapGet(lookup, "get", MethodType.methodType(int.class, Object.class), 0, 0)
                .dynamicInvoker();
        var set = RegionSite.bootstrapSet(lookup, "set", MethodType.methodType(void.class, Object.class, int.class), 0, 0)
                .dynamicInvoker();
        for (int i = 0; i < 100; i++) {
            Object t = tables[i % 4];
            assertTrue((boolean) guard.invokeExact(t));
            assertEquals(i, (int) get.invokeExact(t));
            set.invokeExact(t, i + 4);
            assertEquals(90, ((JTable) t).get("y"));
        }
        for (int i = 0; i < 8; i++) {
            Object fresh = JTable.literal(Shape.ROOT.child("id" + i).child("x"), new Object[]{90, i});
            int attempts = 0;
            while (!(boolean) guard.invokeExact(fresh)) assertTrue(++attempts <= 4096);
            assertEquals(i, (int) get.invokeExact(fresh));
            set.invokeExact(fresh, i + 1);
            assertEquals(i + 1, ((JTable) fresh).get("x"));
        }
        assertFalse((boolean) guard.invokeExact(incompatible));
    }
}

package me.padej.jumper;

import org.junit.jupiter.api.Test;
import me.padej.jumper.interp.Config;
import me.padej.jumper.runtime.JArray;
import me.padej.jumper.runtime.JTable;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Config.format / Config.write / Config.table: what a Java value looks like as a .jmc file, and that it reads back. */
class ConfigWriteTest {

    private static final String[] KEYS = {"port", "class", "my key", "1x", "", "a-b", "ключ", "true", "null",
            "x_1", "String", "dyn", "é", "a\"b", "new\nline", "default", "int", "table", "print"};
    private static final String[] CHARS = {"a", "Z", " ", "\"", "\\", "'", "\n", "\r", "\t", "\0", "\u0001",
            "\u007f", "é", "漢", "😀", "\uD800", "{", "}", "[", "]", ":", ",", "//", "/*", "\\u0041"};

    // ------------------------------------------------------------------ the text

    @Test
    void plainNamesBecomeDeclarationsWithTheirTypes() {
        String text = Config.format(Config.table(
                "port", 25565,
                "dev", false,
                "motd", List.of("Welcome", "to the server"),
                "db", Config.table("url", "jdbc:mysql://localhost/mc", "pool", Config.table("min", 2, "max", 10))));
        assertEquals(String.join("\n",
                "int port = 25565;",
                "boolean dev = false;",
                "dyn motd = [\"Welcome\", \"to the server\"];",
                "dyn db = {",
                "    url: \"jdbc:mysql://localhost/mc\",",
                "    pool: { min: 2, max: 10 }",
                "};") + "\n", text);
    }

    @Test
    void typesOfTopLevelDeclarations() {
        assertEquals("long a = 5L;\ndouble b = 1.5;\nString c = \"x\";\n",
                Config.format(Config.table("a", 5L, "b", 1.5, "c", 'x')));
    }

    @Test
    void keysThatAreNotPlainNamesMakeAReturnForm() {
        Map<String, Object> cfg = Config.table("my key", 1, "class", 2, "ok", 3);
        String text = Config.format(cfg);
        assertTrue(text.startsWith("return {"), text);
        assertEquals("{my key: 1, class: 2, ok: 3}", me.padej.jumper.runtime.Ops.str(Config.parse(text)));
    }

    @Test
    void topLevelThatIsNotATableIsReturned() {
        assertEquals("return [1, 2, 3];\n", Config.format(List.of(1, 2, 3)));
        assertEquals("return \"text\";\n", Config.format("text"));
        assertEquals("return null;\n", Config.format(null));
        assertEquals("return {};\n", Config.format(Map.of()));
        assertEquals("return [];\n", Config.format(new ArrayList<>()));
    }

    @Test
    void theTextIsReadableNotJustRoundTrippable() {
        // one flat line when it fits; an array holding tables goes over lines, one table per line
        assertEquals("dyn servers = [\n"
                        + "    { name: \"a\", port: 1 },\n"
                        + "    { name: \"b\", port: 2 }\n"
                        + "];\n",
                Config.format(Config.table("servers", List.of(Config.table("name", "a", "port", 1), Config.table("name", "b", "port", 2)))));
    }

    @Test
    void nullsAreLeftOutOfTablesAndKeptInArrays() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("a", null);
        m.put("b", 1);
        m.put("c", Arrays.asList(1, null, 3));
        assertEquals("int b = 1;\ndyn c = [1, null, 3];\n", Config.format(m));
        assertEquals("{b: 1, c: [1, null, 3]}", me.padej.jumper.runtime.Ops.str(Config.parse(Config.format(m))));
        assertEquals("return {};\n", Config.format(singleNullEntry("a")));
    }

    private static Map<String, Object> singleNullEntry(String k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(k, null);
        return m;
    }

    // ------------------------------------------------------------------ reading back

    @Test
    void extremesOfNumbersAndStringsReadBackExactly() {
        Map<String, Object> cfg = Config.table(
                "imin", Integer.MIN_VALUE, "imax", Integer.MAX_VALUE,
                "lmin", Long.MIN_VALUE, "lmax", Long.MAX_VALUE, "l0", 0L,
                "dmin", Double.MIN_VALUE, "dmax", Double.MAX_VALUE, "negz", -0.0, "d", 0.1, "big", 1e300,
                "text", "quote\" backslash\\ nl\n tab\t nul\0 ctl\u0001 del\u007f pair😀 lone\uD800 end");
        assertSameValue(cfg, Config.parse(Config.format(cfg)));
        assertSameValue(cfg, Config.parseFull(Config.format(cfg)));
    }

    @Test
    void randomConfigsReadBackAsTheSameValues() {
        Random r = new Random(20261021L);
        for (int i = 0; i < 400; i++) {
            Object v = randomTop(r);
            String text = Config.format(v);
            assertSameValue(v, Config.parse(text));
            assertSameValue(v, Config.parseFull(text));
        }
    }

    @Test
    void formattingAParsedConfigGivesTheSameText() {
        Random r = new Random(7L);
        for (int i = 0; i < 200; i++) {
            Object v = randomTable(r, 3);
            String text = Config.format(v);
            assertEquals(text, Config.format(Config.parse(text)), text);
        }
    }

    // ------------------------------------------------------------------ files

    @Test
    void writeReplacesTheFileAndLoadReadsItBack() throws Exception {
        Path dir = Files.createTempDirectory("jmc-write");
        Path file = dir.resolve("sub").resolve("server.jmc");   // the folder is created
        Config.write(file, Config.table("port", 25565, "motd", List.of("hi")));
        assertEquals("{port: 25565, motd: [hi]}", me.padej.jumper.runtime.Ops.str(Config.load(file)));

        JTable cfg = (JTable) Config.load(file);
        cfg.put("port", 25566);                                  // a loaded config may be changed and written back
        Config.write(file, cfg);
        assertEquals("{port: 25566, motd: [hi]}", me.padej.jumper.runtime.Ops.str(Config.load(file)));

        try (var names = Files.list(file.getParent())) {
            assertEquals(List.of("server.jmc"), names.map(p -> p.getFileName().toString()).toList(), "no temporary file is left");
        }
    }

    @Test
    void aValueThatCannotBeWrittenLeavesTheOldFileAsItWas() throws Exception {
        Path dir = Files.createTempDirectory("jmc-write");
        Path file = dir.resolve("server.jmc");
        Config.write(file, Config.table("port", 1));
        assertThrows(IllegalArgumentException.class, () -> Config.write(file, Config.table("port", Double.NaN)));
        assertEquals("{port: 1}", me.padej.jumper.runtime.Ops.str(Config.load(file)));
    }

    // ------------------------------------------------------------------ what cannot be written

    @Test
    void valuesThatCannotBeWrittenAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> Config.format(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> Config.format(Map.of("x", Double.POSITIVE_INFINITY)));
        assertThrows(IllegalArgumentException.class, () -> Config.format(new Object()));
        assertThrows(IllegalArgumentException.class, () -> Config.format(BigInteger.ONE));
        List<Object> self = new ArrayList<>();
        self.add(self);
        assertThrows(IllegalArgumentException.class, () -> Config.format(self));
        Map<Object, Object> keyNull = new LinkedHashMap<>();
        keyNull.put(null, 1);
        assertThrows(IllegalArgumentException.class, () -> Config.format(keyNull));
        Map<Object, Object> clash = new LinkedHashMap<>();
        clash.put(1, "a");
        clash.put("1", "b");
        assertThrows(IllegalArgumentException.class, () -> Config.format(clash));
    }

    @Test
    void tableTakesPairsWithoutRepeats() {
        assertThrows(IllegalArgumentException.class, () -> Config.table("a", 1, "b"));
        assertThrows(IllegalArgumentException.class, () -> Config.table("a", 1, "a", 2));
        assertThrows(IllegalArgumentException.class, () -> Config.table(1, 2));
        assertEquals(List.of("b", "a"), new ArrayList<>(Config.table("b", 1, "a", 2).keySet()), "keeps the order given");
    }

    // ------------------------------------------------------------------ helpers

    /** Compares a Java value (as the writer reads it: nulls left out of tables) with a config value. */
    private static void assertSameValue(Object expected, Object got) {
        assertSameValue(normal(expected), got, "");
    }

    private static void assertSameValue(Object expected, Object got, String path) {
        if (expected == null) {
            assertNull(got, path);
        } else if (expected instanceof Map<?, ?> m) {
            assertTrue(got instanceof JTable, path + " should be a table, got " + got);
            JTable t = (JTable) got;
            List<Object> keys = new ArrayList<>(t.keys());
            assertEquals(new ArrayList<>(m.keySet()), keys, path + " keys");
            for (Map.Entry<?, ?> e : m.entrySet()) assertSameValue(e.getValue(), t.get(e.getKey()), path + "." + e.getKey());
        } else if (expected instanceof List<?> l) {
            assertTrue(got instanceof JArray, path + " should be an array, got " + got);
            List<?> g = (List<?>) got;
            assertEquals(l.size(), g.size(), path + " size");
            for (int i = 0; i < l.size(); i++) assertSameValue(l.get(i), g.get(i), path + "[" + i + "]");
        } else {
            assertEquals(expected, got, path);
        }
    }

    /** The value a writer produces the text of, as the config reads it back. */
    private static Object normal(Object v) {
        if (v == null) return null;
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getValue() != null) out.put(String.valueOf(e.getKey()), normal(e.getValue()));
            }
            return out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object x : l) out.add(normal(x));
            return out;
        }
        if (v instanceof Short || v instanceof Byte) return ((Number) v).intValue();
        if (v instanceof Float f) return Double.parseDouble(f.toString());
        return v;
    }

    private static Object randomTop(Random r) {
        switch (r.nextInt(5)) {
            case 0: return randomScalar(r);
            case 1: return randomArray(r, 2);
            default: return randomTable(r, 3);
        }
    }

    private static Map<String, Object> randomTable(Random r, int depth) {
        Map<String, Object> m = new LinkedHashMap<>();
        int n = r.nextInt(5);
        for (int i = 0; i < n; i++) m.put(KEYS[r.nextInt(KEYS.length)], randomValue(r, depth - 1));
        return m;
    }

    private static List<Object> randomArray(Random r, int depth) {
        List<Object> l = new ArrayList<>();
        int n = r.nextInt(5);
        for (int i = 0; i < n; i++) l.add(randomValue(r, depth - 1));
        return l;
    }

    private static Object randomValue(Random r, int depth) {
        int k = r.nextInt(depth <= 0 ? 6 : 9);
        return switch (k) {
            case 0, 1, 2, 3 -> randomScalar(r);
            case 4 -> r.nextInt(12) == 0 ? null : randomScalar(r);
            case 5 -> randomString(r);
            case 6, 7 -> randomTable(r, depth);
            default -> randomArray(r, depth);
        };
    }

    private static Object randomScalar(Random r) {
        switch (r.nextInt(8)) {
            case 0: return r.nextInt();
            case 1: return r.nextLong();
            case 2: return randomDouble(r);
            case 3: return r.nextBoolean();
            case 4: return randomString(r);
            case 5: return new Object[]{Integer.MIN_VALUE, Integer.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE,
                    -0.0, 0.0, 1e300, Double.MIN_VALUE, -1.5E-7}[r.nextInt(9)];
            case 6: return (int) (r.nextInt(2000) - 1000);
            default: return (long) r.nextInt() * 3L;
        }
    }

    private static double randomDouble(Random r) {
        if (r.nextBoolean()) {
            double d = Double.longBitsToDouble(r.nextLong());
            if (!Double.isNaN(d) && !Double.isInfinite(d)) return d;
        }
        return r.nextGaussian() * 1e6;
    }

    private static String randomString(Random r) {
        StringBuilder sb = new StringBuilder();
        int n = r.nextInt(9);
        for (int i = 0; i < n; i++) sb.append(CHARS[r.nextInt(CHARS.length)]);
        return sb.toString();
    }
}

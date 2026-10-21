package me.padej.jumper;

import org.junit.jupiter.api.Test;
import me.padej.jumper.interp.Config;
import me.padej.jumper.runtime.JArray;
import me.padej.jumper.runtime.JTable;
import me.padej.jumper.runtime.JmpError;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Records and classes as configs (Config.load with a type, write of a record, loadOrCreate), in-place update, typed reads. */
class ConfigObjectsTest {

    enum Mode { SURVIVAL, CREATIVE }

    @Config.Comment("Server settings. Edit and /reload.")
    record ServerConfig(
            @Config.Comment("The port players connect to") int port,
            boolean dev,
            @Config.Comment("Shown in the server list\nOne line per entry") List<String> motd,
            Mode mode,
            Db db,
            Map<String, Integer> limits,
            long seed,
            double ratio) {}

    record Db(String url, int poolMax) {}

    static final ServerConfig DEFAULTS = new ServerConfig(25565, false, List.of("Welcome", "to the server"), Mode.SURVIVAL,
            new Db("jdbc:h2:mem:mc", 10), Map.of("players", 100), 42L, 0.75);

    public static class Fields {
        @Config.Comment("how many") public int count = 3;
        public String name = "x";
        public int[] ids = {1, 2};
        public Set<String> tags = Set.of("a");
        transient public int ignored = 9;
    }

    // ------------------------------------------------------------------ writing objects

    @Test
    void aRecordIsWrittenAsDeclarationsWithItsComments() {
        assertEquals(String.join("\n",
                "// Server settings. Edit and /reload.",
                "",
                "// The port players connect to",
                "int port = 25565;",
                "",
                "boolean dev = false;",
                "",
                "// Shown in the server list",
                "// One line per entry",
                "dyn motd = [\"Welcome\", \"to the server\"];",
                "",
                "String mode = \"SURVIVAL\";",
                "dyn db = { url: \"jdbc:h2:mem:mc\", poolMax: 10 };",
                "dyn limits = { players: 100 };",
                "long seed = 42L;",
                "double ratio = 0.75;") + "\n", Config.format(DEFAULTS, "Server settings. Edit and /reload."));
        // the type's own comment is the header when none is given
        assertTrue(Config.format(DEFAULTS).startsWith("// Server settings. Edit and /reload.\n\n// The port"));
    }

    @Test
    void aClassWithPublicFieldsIsWrittenToo() {
        assertEquals("// how many\nint count = 3;\n\nString name = \"x\";\ndyn ids = [1, 2];\ndyn tags = [\"a\"];\n", Config.format(new Fields()));
    }

    @Test
    void nestedRecordsAreTablesInsideTheFile() {
        record Outer(String name, Db db, List<Db> all) {}
        assertEquals("String name = \"n\";\ndyn db = { url: \"u\", poolMax: 1 };\ndyn all = [\n    { url: \"a\", poolMax: 1 },\n    { url: \"b\", poolMax: 2 }\n];\n",
                Config.format(new Outer("n", new Db("u", 1), List.of(new Db("a", 1), new Db("b", 2)))));
    }

    // ------------------------------------------------------------------ reading objects

    @Test
    void aConfigIsReadIntoARecord() {
        ServerConfig c = Config.parse("""
                boolean dev = true;
                int port = dev ? 25566 : 25565;      // an expression: the record sees its value
                dyn motd = ["a", "b"];
                String mode = "CREATIVE";
                dyn db = { url: "jdbc:x", poolMax: 3 };
                dyn limits = { players: 5, mobs: 7 };
                dyn seed = 7;                        // an int where a long is wanted: widens
                dyn ratio = 1;                       // and into a double
                dyn helper = "ignored: not a component";
                """, ServerConfig.class);
        assertEquals(new ServerConfig(25566, true, List.of("a", "b"), Mode.CREATIVE, new Db("jdbc:x", 3),
                Map.of("players", 5, "mobs", 7), 7L, 1.0), c);
        assertEquals(List.of("players", "mobs"), new ArrayList<>(c.limits().keySet()), "a map keeps the file's order");
    }

    @Test
    void aConfigIsReadIntoAClassWithPublicFields() {
        Fields f = Config.parse("int count = 5; dyn ids = [3, 4]; dyn tags = [\"x\", \"y\", \"x\"];", Fields.class);
        assertEquals(5, f.count);
        assertEquals("x", f.name, "a field the config lacks keeps its initializer");
        assertArrayEquals(new int[]{3, 4}, f.ids);
        assertEquals(Set.of("x", "y"), f.tags);
    }

    record Refs(String name, List<String> tags, Db db) {}

    @Test
    void whatTheConfigLacksIsNullOrAnErrorForAPrimitive() {
        Refs r = Config.bind(Config.parse("String name = \"n\";"), Refs.class);
        assertEquals("n", r.name());
        assertNull(r.tags());
        assertNull(r.db());
        String m = assertThrows(IllegalArgumentException.class, () -> Config.parse("int port = 1;", ServerConfig.class)).getMessage();
        assertEquals("dev: the config has no value for this boolean", m);
        String nested = assertThrows(IllegalArgumentException.class, () -> Config.parse("String name = \"n\"; dyn db = { url: \"u\" };", Refs.class)).getMessage();
        assertEquals("db.poolMax: the config has no value for this int", nested);
    }

    @Test
    void readingErrorsNameTheKeyAndTheTypes() {
        String m1 = assertThrows(IllegalArgumentException.class, () -> Config.parse("dyn port = \"ten\";", ServerConfig.class)).getMessage();
        assertEquals("port: expected an int, got the String \"ten\"", m1);
        String m2 = assertThrows(IllegalArgumentException.class, () -> Config.parse("int port = 1; boolean dev = false; dyn db = { url: \"u\", poolMax: 1.5 };", ServerConfig.class)).getMessage();
        assertEquals("db.poolMax: expected an int, got the double 1.5", m2);
        String m3 = assertThrows(IllegalArgumentException.class, () -> Config.parse("dyn db = 1;", ServerConfig.class)).getMessage();
        assertEquals("port: the config has no value for this int", m3, "components in order: port is checked first");
        String m4 = assertThrows(IllegalArgumentException.class, () -> Config.parse("int port = 1; boolean dev = false; String mode = \"PEACEFUL\";", ServerConfig.class)).getMessage();
        assertEquals("mode: \"PEACEFUL\" is not one of SURVIVAL, CREATIVE", m4);
        String m5 = assertThrows(IllegalArgumentException.class, () -> Config.parse("int port = 1; boolean dev = false; dyn motd = \"one\";", ServerConfig.class)).getMessage();
        assertEquals("motd: expected an array, got the String \"one\"", m5);
        String m6 = assertThrows(IllegalArgumentException.class, () -> Config.parse("int port = 1; boolean dev = false; dyn motd = [\"a\", 2];", ServerConfig.class)).getMessage();
        assertEquals("motd[1]: expected a String, got the int 2", m6);
        String m7 = assertThrows(IllegalArgumentException.class, () -> Config.parse("int port = 70000;", ShortPort.class)).getMessage();
        assertEquals("port: expected a short, got the int 70000", m7);
    }

    record ShortPort(short port) {}

    @Test
    void writtenRecordsReadBackEqual() throws Exception {
        Path f = Files.createTempDirectory("jmc-rec").resolve("s.jmc");
        Config.write(f, DEFAULTS);
        assertEquals(DEFAULTS, Config.load(f, ServerConfig.class));
        Fields in = new Fields();
        in.count = 7;
        in.ids = new int[]{};
        Fields out = Config.parse(Config.format(in), Fields.class);
        assertEquals(7, out.count);
        assertEquals(0, out.ids.length);
    }

    // ------------------------------------------------------------------ loadOrCreate

    @Test
    void loadOrCreateWritesTheDefaultsOnceAndAppendsWhatIsMissingLater() throws Exception {
        Path f = Files.createTempDirectory("jmc-loc").resolve("sub").resolve("server.jmc");
        assertEquals(DEFAULTS, Config.loadOrCreate(f, DEFAULTS));
        assertEquals(Config.format(DEFAULTS), Files.readString(f), "a missing file is the defaults, comments included");

        // the user trims the file to what they care about and adds a comment of their own
        Files.writeString(f, "// my server\nint port = 25570;   // moved\nboolean dev = true;\n");
        ServerConfig c = Config.loadOrCreate(f, DEFAULTS);
        assertEquals(25570, c.port());
        assertTrue(c.dev());
        assertEquals(DEFAULTS.motd(), c.motd());
        assertEquals(DEFAULTS.db(), c.db());
        String text = Files.readString(f);
        assertTrue(text.startsWith("// my server\nint port = 25570;   // moved\nboolean dev = true;\n\n// Shown in the server list\n// One line per entry\ndyn motd = [\"Welcome\", \"to the server\"];\n\nString mode = \"SURVIVAL\";\n"), text);
        assertTrue(text.endsWith("double ratio = 0.75;\n"), text);
        assertEquals(c, Config.load(f, ServerConfig.class), "the completed file reads back the same without defaults");
        assertEquals(text, Files.readString(f), "reading again writes nothing");
        Config.loadOrCreate(f, DEFAULTS);
        assertEquals(text, Files.readString(f));
    }

    @Test
    void loadWithDefaultsFillsGapsWithoutWriting() throws Exception {
        Path f = Files.createTempDirectory("jmc-def").resolve("s.jmc");
        assertSame(DEFAULTS, Config.load(f, DEFAULTS), "no file: the defaults");
        assertFalse(Files.exists(f));
        Files.writeString(f, "int port = 1; dyn db = { url: \"u\" };");
        ServerConfig c = Config.load(f, DEFAULTS);
        assertEquals(1, c.port());
        assertEquals(new Db("u", 10), c.db(), "a nested record is completed from the defaults too");
        assertEquals("int port = 1; dyn db = { url: \"u\" };", Files.readString(f));
    }

    // ------------------------------------------------------------------ update in place

    static final String FILE = """
            // Server settings
            boolean isDev = false;
            int port = isDev ? 25566 : 25565;   // computed

            // what players see
            dyn motd = ["Welcome"];
            String name = "old";
            long big = 5;
            """;

    @Test
    void updateChangesOneValueAndNothingElse() {
        String out = Config.update(FILE, Map.of("name", "new"));
        assertEquals(FILE.replace("String name = \"old\";", "String name = \"new\";"), out);
        assertEquals("new", ((JTable) Config.parse(out)).get("name"));
    }

    @Test
    void updateAdjustsTheDeclaredTypeOnlyWhenItMust() {
        assertTrue(Config.update(FILE, Map.of("name", 7)).contains("int name = 7;"));
        assertTrue(Config.update(FILE, Map.of("name", List.of(1))).contains("dyn name = [1];"));
        assertTrue(Config.update(FILE, Map.of("big", 6)).contains("long big = 6;"), "an int fits a long declaration");
        assertTrue(Config.update(FILE, Map.of("big", 6.5)).contains("double big = 6.5;"));
        assertTrue(Config.update(FILE, Map.of("motd", "text")).contains("dyn motd = \"text\";"), "dyn stays dyn");
        assertTrue(Config.update(FILE, Map.of("isDev", true)).contains("boolean isDev = true;"));
    }

    @Test
    void updateAppendsANewVariableAndRemovesWithNull() {
        Map<String, Object> ch = new LinkedHashMap<>();
        ch.put("maxPlayers", 50);
        ch.put("motd", null);
        String out = Config.update(FILE, ch);
        assertEquals("""
                // Server settings
                boolean isDev = false;
                int port = isDev ? 25566 : 25565;   // computed

                String name = "old";
                long big = 5;

                int maxPlayers = 50;
                """, out, "the comment right above a removed declaration goes with it");
        assertEquals(50, ((JTable) Config.parse(out)).get("maxPlayers"));
    }

    @Test
    void updateWritesNestedValuesInTheFileStyle() {
        String out = Config.update("dyn db = { url: \"u\" };\n", Map.of("db", Config.table("url", "v", "pool", Config.table("min", 1, "max", 2))));
        assertEquals("dyn db = {\n    url: \"v\",\n    pool: { min: 1, max: 2 }\n};\n", out);
    }

    @Test
    void updateKeepsWindowsLineEndings() {
        String out = Config.update("int a = 1;\r\nint b = 2;\r\n", Map.of("c", 3));
        assertEquals("int a = 1;\r\nint b = 2;\r\n\r\nint c = 3;\r\n", out);
    }

    @Test
    void updateRefusesWhatItCannotMakeTrue() {
        String again = "int port = 1;\nif (true) { port = 2; }\n";
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> Config.update(again, Map.of("port", 3)));
        assertTrue(e.getMessage().startsWith("'port' is set again further down"), e.getMessage());
        assertThrows(IllegalStateException.class, () -> Config.update("return { port: 1 };\n", Map.of("port", 2)));
        assertThrows(IllegalArgumentException.class, () -> Config.update(FILE, Map.of("my key", 2)));
        assertEquals("int a = 5;\na = 5;\n", Config.update("int a = 1;\na = 5;\n", Map.of("a", 5)), "the file ends up saying 5 anyway: accepted");
    }

    @Test
    void updateOnAFile() throws Exception {
        Path f = Files.createTempDirectory("jmc-upd").resolve("s.jmc");
        Config.update(f, "port", 1);   // no file yet: created
        assertEquals("int port = 1;\n", Files.readString(f));
        Files.writeString(f, FILE);
        Config.update(f, Map.of("name", "n", "port", 9));
        String t = Files.readString(f);
        assertTrue(t.contains("// Server settings") && t.contains("int port = 9;   // computed") && t.contains("String name = \"n\";"), t);
        Config.update(f, "port", "x");   // a type change is fine
        assertTrue(Files.readString(f).contains("String port = \"x\";   // computed"));
    }

    // ------------------------------------------------------------------ typed reads

    @Test
    void typedReadsGiveDefaultsForMissingKeysAndNameWrongTypes() {
        JTable t = (JTable) Config.parse("int port = 1; long big = 5L; String s = \"x\"; dyn arr = [1]; dyn tab = { a: 1 }; boolean b = true; double d = 2.5;");
        assertEquals(1, t.getInt("port", 9));
        assertEquals(9, t.getInt("nope", 9));
        assertEquals(1L, t.getLong("port", 0), "an int reads as a long");
        assertEquals(5L, t.getLong("big", 0));
        assertEquals(1.0, t.getDouble("port", 0));
        assertEquals(2.5, t.getDouble("d", 0));
        assertEquals("x", t.getString("s", "?"));
        assertTrue(t.getBoolean("b", false));
        assertEquals(1, t.getTable("tab").getInt("a", 0));
        assertNull(t.getTable("nope"));
        assertEquals(List.of(1), t.getArray("arr"));
        assertEquals("'s' is the String \"x\", not an int", assertThrows(JmpError.class, () -> t.getInt("s", 0)).getMessage());
        assertEquals("'big' is the long 5, not an int", assertThrows(JmpError.class, () -> t.getInt("big", 0)).getMessage());
        assertEquals("'arr' is an array, not a table", assertThrows(JmpError.class, () -> t.getTable("arr")).getMessage());
        assertEquals("'d' is the double 2.5, not a long", assertThrows(JmpError.class, () -> t.getLong("d", 0)).getMessage());
    }
}

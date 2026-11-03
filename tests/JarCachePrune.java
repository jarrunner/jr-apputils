// Test of JarCache's prune on a scratch folder (nothing of this user's real ~/.jr is touched). From the repo root:
//   javac -d target/classes src/main/java/jarrunner/jr/apputils/*.java
//   javac -cp target/classes -d target/rt tests/JarCachePrune.java
//   java --enable-native-access=ALL-UNNAMED -cp "target/classes;target/rt" jarrunner.jr.apputils.JarCachePrune
package jarrunner.jr.apputils;

import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

public class JarCachePrune {
    static int pass, fail;

    static void ok(String what, boolean b) {
        System.out.println((b ? "PASS " : "FAIL ") + what);
        if (b) pass++; else fail++;
    }

    static int n;

    /** A slot as jr leaves it: sha-named folder, jar, sidecar, aot, owner file dated daysAgo. */
    static Path slot(Path root, String owner, String jarName, int daysAgo, boolean withOwner) throws Exception {
        var dir = root.resolve(String.format("%064x", ++n));
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(jarName), "jar" + n);
        Files.writeString(dir.resolve(jarName + ".jr-sha256"), "x\n");
        Files.writeString(dir.resolve(jarName.replace(".jar", "") + ".AbC.qHx.aot"), "aot" + n);
        if (withOwner) {
            var o = dir.resolve(jarName + ".jr-owner");
            Files.writeString(o, owner + "\n");
            Files.setLastModifiedTime(o, FileTime.from(Instant.now().minusSeconds(daysAgo * 86400L)));
        }
        return dir;
    }

    static Path fresh() throws Exception {
        var root = Files.createTempDirectory("jarcache-test");
        n = 0;
        return root;
    }

    public static void main(String[] a) throws Exception {
        var owner = "io.github.x:app";
        // 1. three versions of the app, running the newest: keep 1 previous
        var root = fresh();
        var old = slot(root, owner, "app-1.jar", 30, true);
        var mid = slot(root, owner, "app-2.jar", 20, true);
        var cur = slot(root, owner, "app-3.jar", 10, true);
        var other = slot(root, "io.github.y:other", "other.jar", 40, true);
        var legacy = slot(root, owner, "app-0.jar", 50, false);
        var notSha = root.resolve("scratch-folder");
        Files.createDirectories(notSha);
        Files.writeString(notSha.resolve("app-9.jar"), "x");
        Files.writeString(old.resolve("app-1.AbC.qHx.aot.config"), "left by an interrupted training run");
        var r = JarCache.prune(root, owner, cur.resolve("app-3.jar"), 1, false);
        ok("keep 1 previous: oldest removed (an interrupted AOT's .aot.config goes with it)", !Files.exists(old) && r.removed().contains(old));
        ok("keep 1 previous: previous kept", Files.exists(mid.resolve("app-2.jar")));
        ok("running kept", Files.exists(cur.resolve("app-3.jar")));
        ok("another app's slot untouched", Files.exists(other.resolve("other.jar")));
        ok("a slot with no owner file untouched", Files.exists(legacy.resolve("app-0.jar")));
        ok("a folder that is not a sha slot untouched", Files.exists(notSha.resolve("app-9.jar")));
        ok("bytes freed counted", r.bytes() > 0);

        // 2. afterUpdate-style: nothing besides the running one kept
        r = JarCache.prune(root, owner, cur.resolve("app-3.jar"), 0, false);
        ok("keep 0: previous removed, whole folder gone", !Files.exists(mid));
        ok("keep 0: running still there", Files.exists(cur.resolve("app-3.jar")));
        r = JarCache.prune(root, owner, cur.resolve("app-3.jar"), 0, false);
        ok("second run changes nothing", r.removed().isEmpty() && r.skipped().isEmpty());

        // 3. dry run deletes nothing
        root = fresh();
        old = slot(root, owner, "app-1.jar", 30, true);
        cur = slot(root, owner, "app-3.jar", 10, true);
        r = JarCache.prune(root, owner, cur.resolve("app-3.jar"), 0, true);
        ok("dry run reports the slot", r.removed().contains(old));
        ok("dry run deletes nothing", Files.exists(old.resolve("app-1.jar")));

        // 4. an unexpected file keeps the whole slot, jar included
        Files.writeString(old.resolve("notes.txt"), "mine");
        r = JarCache.prune(root, owner, cur.resolve("app-3.jar"), 0, false);
        ok("unknown file: slot stays whole", Files.exists(old.resolve("app-1.jar")) && Files.exists(old.resolve("app-1.jar.jr-owner")));
        ok("unknown file: says why", r.skipped().size() == 1 && r.skipped().get(0).contains("notes.txt"));

        // 5. running jar not in the cache (IDE, plain java -jar): nothing is touched
        var elsewhere = Files.createTempFile("elsewhere", ".jar");
        r = JarCache.prune(root, owner, elsewhere, 0, false);
        ok("running outside the cache: nothing happens", r.removed().isEmpty() && Files.exists(old.resolve("app-1.jar")));

        // 6. a slot whose jar is gone (an earlier prune stopped half way) is a leftover, removed even with keep
        root = fresh();
        var half = slot(root, owner, "app-1.jar", 5, true);
        Files.delete(half.resolve("app-1.jar"));
        cur = slot(root, owner, "app-3.jar", 10, true);
        r = JarCache.prune(root, owner, cur.resolve("app-3.jar"), 3, false);
        ok("leftover without a jar removed", !Files.exists(half));

        // 7. a jar in use (Windows locks it) stays, with everything else in its slot
        root = fresh();
        old = slot(root, owner, "app-1.jar", 30, true);
        cur = slot(root, owner, "app-3.jar", 10, true);
        if (System.getProperty("os.name").toLowerCase().contains("win")) {
            try (var in = new FileInputStream(old.resolve("app-1.jar").toFile())) {
                r = JarCache.prune(root, owner, cur.resolve("app-3.jar"), 0, false);
                ok("jar in use: slot left exactly as it was", Files.exists(old.resolve("app-1.jar.jr-owner")) && Files.exists(old.resolve("app-1.jar.jr-sha256")));
                ok("jar in use: reported, not an error", r.skipped().size() == 1);
            }
            r = JarCache.prune(root, owner, cur.resolve("app-3.jar"), 0, false);
            ok("jar released: next prune removes it", !Files.exists(old));
        }

        // 8. never under jr / no owner: the public entry point does nothing
        ok("not under jr: prune() is a no-op", JarCache.prune().removed().isEmpty());
        JarCache.keepPrevious(-1);
        ok("negative keepPrevious turns pruning off", JarCache.prune() == JarCache.Result.NOTHING);

        System.out.println(pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }
}

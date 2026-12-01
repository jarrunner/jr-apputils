// Test of NativeCache's prune on a scratch folder (nothing of this user's real ~/.jr is touched). From the repo root:
//   javac -d target/classes src/main/java/jarrunner/jr/apputils/*.java
//   javac -cp target/classes -d target/rt tests/NativeCachePrune.java
//   java --enable-native-access=ALL-UNNAMED -cp "target/classes;target/rt" jarrunner.jr.apputils.NativeCachePrune
package jarrunner.jr.apputils;

import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

public class NativeCachePrune {
    static int pass, fail, n;

    static void ok(String what, boolean b) {
        System.out.println((b ? "PASS " : "FAIL ") + what);
        if (b) pass++; else fail++;
    }

    /** A slot as jr leaves it: sha-named folder, dll, record, owner file dated daysAgo. */
    static Path slot(Path root, String owner, String dll, int daysAgo, boolean complete) throws Exception {
        var dir = root.resolve(String.format("%064x", ++n));
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(dll), "dll" + n);
        if (complete) Files.writeString(dir.resolve(".jr-native"), dll + " 4\n");
        var o = dir.resolve(".jr-owner");
        Files.writeString(o, owner + "\n");
        Files.setLastModifiedTime(o, FileTime.from(Instant.now().minusSeconds(daysAgo * 86400L)));
        return dir;
    }

    static Path fresh() throws Exception {
        n = 0;
        return Files.createTempDirectory("nativecache-test");
    }

    public static void main(String[] a) throws Exception {
        var owner = "io.github.x:app";
        var root = fresh();
        var old = slot(root, owner, "app-1.dll", 30, true);
        var mid = slot(root, owner, "app-2.dll", 20, true);
        var cur = slot(root, owner, "app-3.dll", 10, true);
        var other = slot(root, "io.github.y:other", "other.dll", 40, true);
        var unfinished = slot(root, owner, "app-0.dll", 50, false);
        Files.writeString(old.resolve("extra.dll"), "sibling from the zip");
        Files.createDirectories(root.resolve(".tmp-abcd1234-99"));
        Files.writeString(root.resolve(".tmp-abcd1234-99").resolve("half.dll"), "x");
        var r = NativeCache.prune(root, owner, cur.resolve("app-3.dll"), 1, false);
        ok("keep 1 previous: oldest removed with its sibling files", !Files.exists(old) && r.removed().contains(old));
        ok("keep 1 previous: previous kept", Files.exists(mid.resolve("app-2.dll")));
        ok("running kept", Files.exists(cur.resolve("app-3.dll")));
        ok("another app's slot untouched", Files.exists(other.resolve("other.dll")));
        ok("a slot jr did not complete untouched", Files.exists(unfinished.resolve("app-0.dll")));
        ok("a temp folder untouched", Files.exists(root.resolve(".tmp-abcd1234-99").resolve("half.dll")));
        ok("bytes freed counted", r.bytes() > 0);

        r = NativeCache.prune(root, owner, cur.resolve("app-3.dll"), 0, false);
        ok("keep 0: previous removed", !Files.exists(mid));
        r = NativeCache.prune(root, owner, cur.resolve("app-3.dll"), 0, false);
        ok("second run changes nothing", r.removed().isEmpty() && r.skipped().isEmpty());

        root = fresh();
        old = slot(root, owner, "app-1.dll", 30, true);
        cur = slot(root, owner, "app-3.dll", 10, true);
        r = NativeCache.prune(root, owner, cur.resolve("app-3.dll"), 0, true);
        ok("dry run reports the slot", r.removed().contains(old));
        ok("dry run deletes nothing", Files.exists(old.resolve("app-1.dll")));

        Files.createDirectories(old.resolve("sub"));
        r = NativeCache.prune(root, owner, cur.resolve("app-3.dll"), 0, false);
        ok("a subfolder keeps the whole slot", Files.exists(old.resolve("app-1.dll")) && r.skipped().size() == 1 && r.skipped().get(0).contains("sub"));
        Files.delete(old.resolve("sub"));

        var elsewhere = Files.createTempFile("elsewhere", ".dll");
        r = NativeCache.prune(root, owner, elsewhere, 0, false);
        ok("running outside the cache: nothing happens", r.removed().isEmpty() && Files.exists(old.resolve("app-1.dll")));

        if (System.getProperty("os.name").toLowerCase().contains("win")) {
            try (var in = new FileInputStream(old.resolve("app-1.dll").toFile())) {
                r = NativeCache.prune(root, owner, cur.resolve("app-3.dll"), 0, false);
                ok("dll in use: slot left exactly as it was", Files.exists(old.resolve(".jr-owner")) && Files.exists(old.resolve(".jr-native")));
                ok("dll in use: reported, not an error", r.skipped().size() == 1);
            }
            r = NativeCache.prune(root, owner, cur.resolve("app-3.dll"), 0, false);
            ok("dll released: next prune removes it", !Files.exists(old));
        }

        ok("not under jr: prune() is a no-op", NativeCache.prune().removed().isEmpty());
        JarCache.keepPrevious(-1);
        ok("negative keepPrevious turns pruning off", NativeCache.prune() == JarCache.Result.NOTHING);

        System.out.println(pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }
}

package jarrunner.jr.apputils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** An app's own tidy-up of jr's jar cache ({@code ~/.jr/cache/jars/<sha256>/}, or {@code JR_JAR_CACHE_DIR}). Every update
 *  leaves the old version's jar and AOT cache behind, and nothing else removes them, so they pile up. jr only records who
 *  owns each slot (a {@code <jar>.jr-owner} file); what to keep is the app's decision, made here:
 *  <pre>
 *  JarCache.keepPrevious(2);          // optional; the default is 1, and a negative number turns pruning off
 *  var r = Updater.update();          // an update that took effect prunes by itself (see Updater)
 *  JarCache.prune();                  // or at startup, to tidy what an update done some other way left
 *  </pre>
 *  The rules, all of them so that a mistake can only leave a file behind, never remove one that matters:
 *  <ul>
 *  <li>Only this app's slots: those whose owner file names this app (app.id, else the exe's name). A slot with no owner
 *      file (made before jr wrote them), another app's slot, a run.maven jar in ~/.m2: never touched.
 *  <li>Only if the running jar is itself one of this app's slots, so it can be told from the old ones. Run from an IDE,
 *      a plain {@code java -jar}, or a jar path in the config: nothing happens.
 *  <li>The running version is never removed. Of the others, the {@code keepPrevious} newest (by when each first ran) stay.
 *  <li>A slot is removed only if it holds nothing but what jr and the JVM put there (the jar, its {@code .jr-sha256},
 *      {@code .jr-owner}, {@code .part} and {@code .aot} files). Any other file or folder: the whole slot stays.
 *  <li>The jar goes first. If it cannot be deleted (another copy of the app is running it), the slot is left exactly as
 *      it was and the next prune tries again. Nothing is deleted recursively, symbolic links and junctions are skipped.
 *  </ul> */
public final class JarCache {
    private JarCache() {}

    public static final int DEFAULT_KEEP_PREVIOUS = 1;
    private static volatile int keepPrevious = DEFAULT_KEEP_PREVIOUS;

    /** How many old versions of this app to keep besides the running one; negative: never prune automatically. */
    public static void keepPrevious(int n) {
        keepPrevious = n;
    }

    public static int keepPrevious() {
        return keepPrevious;
    }

    /** What a prune did (or, for a dry run, would do). {@code removed}/{@code kept} are slot folders; {@code skipped} says why a slot stayed. */
    public record Result(List<Path> removed, List<Path> kept, List<String> skipped, long bytes) {
        public static final Result NOTHING = new Result(List.of(), List.of(), List.of(), 0);
    }

    /** At startup (or any time): keep the running version and the {@code keepPrevious} newest others. */
    public static Result prune() {
        return prune(false);
    }

    public static Result prune(boolean dryRun) {
        return forThisApp(keepPrevious, dryRun);
    }

    /** Right after an update took effect: the running version is about to become the previous one, so it counts as one of
     *  the kept versions. Called by {@link Updater} itself; an app that updates some other way calls it after that. */
    public static Result afterUpdate() {
        return forThisApp(keepPrevious - 1, false);
    }

    private static Result forThisApp(int keepOthers, boolean dryRun) {
        if (keepPrevious < 0) return Result.NOTHING;
        var owner = JrApp.appId().or(JrApp::exeName).orElse(null);
        var running = runningJar();
        if (owner == null || running == null) return Result.NOTHING;
        try {
            return prune(root(), owner, running, Math.max(keepOthers, 0), dryRun);
        } catch (IOException | RuntimeException e) {
            return Result.NOTHING; // tidying up must never take the app down
        }
    }

    /** jr's jar cache folder: JR_JAR_CACHE_DIR, else ~/.jr/cache/jars. */
    public static Path root() {
        var env = System.getenv("JR_JAR_CACHE_DIR");
        return env != null && !env.isBlank() ? Path.of(env) : Path.of(System.getProperty("user.home"), ".jr", "cache", "jars");
    }

    private static Path runningJar() {
        var cp = System.getProperty("java.class.path", "");
        if (cp.isEmpty() || cp.contains(java.io.File.pathSeparator)) return null; // jr runs -jar <one jar>
        var p = Path.of(cp);
        return Files.isRegularFile(p) ? p : null;
    }

    private record Slot(Path dir, Path jar, java.nio.file.attribute.FileTime firstRan) {}

    /** The whole algorithm, with every input explicit so it can be tested on a scratch folder. keepOthers: how many of the
     *  owner's other slots stay besides the one {@code running} lives in. */
    static Result prune(Path root, String owner, Path running, int keepOthers, boolean dryRun) throws IOException {
        if (!Files.isDirectory(root)) return Result.NOTHING;
        var runningReal = running.toRealPath();
        var mine = new ArrayList<Slot>();
        try (var dirs = Files.newDirectoryStream(root)) {
            for (var dir : dirs) {
                var s = slotOf(dir, owner);
                if (s != null) mine.add(s);
            }
        }
        var runningSlot = mine.stream().filter(s -> s.jar() != null && sameFile(s.jar(), runningReal)).findFirst().orElse(null);
        if (runningSlot == null) return Result.NOTHING; // cannot tell the old from the current: leave everything
        var removed = new ArrayList<Path>();
        var kept = new ArrayList<Path>();
        var skipped = new ArrayList<String>();
        var bytes = 0L;
        var others = new ArrayList<>(mine);
        others.remove(runningSlot);
        others.sort(Comparator.comparing(Slot::firstRan).reversed());
        kept.add(runningSlot.dir());
        var live = 0;
        for (var s : others) {
            var jarGone = s.jar() == null || !Files.exists(s.jar());
            if (!jarGone && live++ < keepOthers) { kept.add(s.dir()); continue; } // a slot that lost its jar is only a leftover
            var size = size(s.dir());
            var why = remove(s, dryRun);
            if (why == null) { removed.add(s.dir()); bytes += size; } else { kept.add(s.dir()); skipped.add(s.dir().getFileName() + ": " + why); }
        }
        return new Result(removed, kept, skipped, bytes);
    }

    /** The slot in {@code dir} if it is a plain folder holding one owner file that names {@code owner}, else null. */
    private static Slot slotOf(Path dir, String owner) throws IOException {
        var a = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isDirectory() || a.isSymbolicLink() || a.isOther()) return null;
        var name = dir.getFileName().toString();
        if (name.length() != 64 || !name.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
        Path ownerFile = null;
        try (var files = Files.newDirectoryStream(dir, "*.jr-owner")) {
            for (var f : files) {
                if (ownerFile != null) return null; // two owners in one slot: not ours to judge
                ownerFile = f;
            }
        }
        if (ownerFile == null || !Files.isRegularFile(ownerFile, LinkOption.NOFOLLOW_LINKS)) return null;
        var lines = Files.readAllLines(ownerFile);
        if (lines.isEmpty() || !lines.get(0).strip().equals(owner)) return null;
        var jarName = ownerFile.getFileName().toString();
        var jar = dir.resolve(jarName.substring(0, jarName.length() - ".jr-owner".length()));
        return new Slot(dir, jar, Files.getLastModifiedTime(ownerFile));
    }

    private static boolean sameFile(Path a, Path b) {
        try {
            return Files.isSameFile(a, b);
        } catch (IOException e) {
            return false;
        }
    }

    /** Null when the slot was removed (or would be); otherwise why it stayed. */
    private static String remove(Slot s, boolean dryRun) {
        var jarName = s.jar().getFileName().toString();
        var stem = jarName.endsWith(".jar") ? jarName.substring(0, jarName.length() - 4) : jarName;
        var known = new ArrayList<Path>();
        try (var files = Files.newDirectoryStream(s.dir())) {
            for (var f : files) {
                var n = f.getFileName().toString();
                var plain = Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS);
                var ours = n.equals(jarName) || n.equals(jarName + ".jr-sha256") || n.equals(jarName + ".jr-owner")
                        || n.equals(jarName + ".part") || (n.startsWith(stem + ".") && (n.endsWith(".aot") || n.endsWith(".aot.config"))); // .aot.config: left by an interrupted AOT training
                if (!plain || !ours) return "holds something that is not ours (" + n + ")";
                known.add(f);
            }
        } catch (IOException e) {
            return "could not be read (" + e.getMessage() + ")";
        }
        if (dryRun) return null;
        known.sort(Comparator.comparing((Path f) -> !f.equals(s.jar())).thenComparing(f -> f.getFileName().toString().endsWith(".jr-owner")));
        try {
            for (var f : known) Files.deleteIfExists(f); // the jar first: if it is in use nothing else was touched
            Files.delete(s.dir()); // not recursive: fails, harmlessly, if anything unexpected appeared meanwhile
        } catch (IOException e) {
            return "in use or not removable (" + e.getClass().getSimpleName() + ")";
        }
        return null;
    }

    private static long size(Path dir) {
        try (var files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).mapToLong(f -> {
                try { return Files.size(f); } catch (IOException e) { return 0; }
            }).sum();
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }
}

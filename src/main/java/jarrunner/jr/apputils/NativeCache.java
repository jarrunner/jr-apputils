package jarrunner.jr.apputils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;

/** The native-image twin of {@link JarCache}: an app's own tidy-up of jr's native cache
 *  ({@code ~/.jr/cache/native/<sha256>/}, or {@code JR_NATIVE_CACHE_DIR}). A slot holds the app's native library (and
 *  what its zip carried, flat), {@code .jr-native} (jr's record that the slot is complete) and {@code .jr-owner} (the
 *  app it belongs to, app.id else the exe's name; its file date is when this version first ran). The running slot is
 *  found from the environment variable {@code JR_NATIVE_DLL} that jr sets for the app. The keep-previous setting is
 *  {@link JarCache#keepPrevious(int)}, one for both caches (default 1, negative: never prune).
 *  The rules are those of JarCache: only this app's slots; only when the running library is itself one of them; the
 *  running version and the {@code keepPrevious} newest others stay; a slot is removed only if it holds nothing but
 *  plain files (and the record and owner files are there), the library first so that a slot in use is left exactly as
 *  it was; nothing is deleted recursively, links are skipped. */
public final class NativeCache {
    private NativeCache() {}

    public static JarCache.Result prune() {
        return prune(false);
    }

    public static JarCache.Result prune(boolean dryRun) {
        return forThisApp(JarCache.keepPrevious(), dryRun);
    }

    /** Right after an update took effect: the running version counts as one of the kept ones. */
    public static JarCache.Result afterUpdate() {
        return forThisApp(JarCache.keepPrevious() - 1, false);
    }

    private static JarCache.Result forThisApp(int keepOthers, boolean dryRun) {
        if (JarCache.keepPrevious() < 0) return JarCache.Result.NOTHING;
        var owner = JrApp.appId().or(JrApp::exeName).orElse(null);
        var env = System.getenv("JR_NATIVE_DLL");
        if (owner == null || env == null || env.isBlank()) return JarCache.Result.NOTHING;
        try {
            return prune(root(), owner, Path.of(env), Math.max(keepOthers, 0), dryRun);
        } catch (IOException | RuntimeException e) {
            return JarCache.Result.NOTHING; // tidying up must never take the app down
        }
    }

    /** jr's native cache folder: JR_NATIVE_CACHE_DIR, else ~/.jr/cache/native. */
    public static Path root() {
        var env = System.getenv("JR_NATIVE_CACHE_DIR");
        return env != null && !env.isBlank() ? Path.of(env) : Path.of(System.getProperty("user.home"), ".jr", "cache", "native");
    }

    private record Slot(Path dir, FileTime firstRan) {}

    /** The whole algorithm with every input explicit, so it can be tested on a scratch folder. */
    static JarCache.Result prune(Path root, String owner, Path runningDll, int keepOthers, boolean dryRun) throws IOException {
        if (!Files.isDirectory(root)) return JarCache.Result.NOTHING;
        var runningDir = runningDll.toRealPath().getParent();
        var mine = new ArrayList<Slot>();
        try (var dirs = Files.newDirectoryStream(root)) {
            for (var dir : dirs) {
                var s = slotOf(dir, owner);
                if (s != null) mine.add(s);
            }
        }
        var runningSlot = mine.stream().filter(s -> sameFile(s.dir(), runningDir)).findFirst().orElse(null);
        if (runningSlot == null) return JarCache.Result.NOTHING; // cannot tell the old from the current: leave everything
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
            if (live++ < keepOthers) { kept.add(s.dir()); continue; }
            var size = size(s.dir());
            var why = remove(s.dir(), dryRun);
            if (why == null) { removed.add(s.dir()); bytes += size; } else { kept.add(s.dir()); skipped.add(s.dir().getFileName() + ": " + why); }
        }
        return new JarCache.Result(removed, kept, skipped, bytes);
    }

    /** The slot in {@code dir} if it is a plain sha-named folder that jr completed and whose owner file names {@code owner}. */
    private static Slot slotOf(Path dir, String owner) throws IOException {
        var a = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isDirectory() || a.isSymbolicLink() || a.isOther()) return null;
        var name = dir.getFileName().toString();
        if (name.length() != 64 || !name.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
        var ownerFile = dir.resolve(".jr-owner");
        if (!Files.isRegularFile(ownerFile, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(dir.resolve(".jr-native"), LinkOption.NOFOLLOW_LINKS)) return null;
        var lines = Files.readAllLines(ownerFile);
        if (lines.isEmpty() || !lines.get(0).strip().equals(owner)) return null;
        return new Slot(dir, Files.getLastModifiedTime(ownerFile));
    }

    private static boolean sameFile(Path a, Path b) {
        try {
            return b != null && Files.isSameFile(a, b);
        } catch (IOException e) {
            return false;
        }
    }

    /** Null when the slot was removed (or would be); otherwise why it stayed. */
    private static String remove(Path dir, boolean dryRun) {
        var files = new ArrayList<Path>();
        try (var all = Files.newDirectoryStream(dir)) {
            for (var f : all) {
                if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return "holds something that is not a plain file (" + f.getFileName() + ")";
                files.add(f);
            }
        } catch (IOException e) {
            return "could not be read (" + e.getMessage() + ")";
        }
        if (dryRun) return null;
        // libraries first (a loaded one cannot be deleted: then nothing else was touched), the record and owner last
        files.sort(Comparator.comparingInt((Path f) -> rank(f.getFileName().toString())).thenComparing(f -> f.getFileName().toString()));
        try {
            for (var f : files) Files.deleteIfExists(f);
            Files.delete(dir); // not recursive: fails, harmlessly, if anything unexpected appeared meanwhile
        } catch (IOException e) {
            return "in use or not removable (" + e.getClass().getSimpleName() + ")";
        }
        return null;
    }

    private static int rank(String name) {
        return name.equals(".jr-owner") ? 2 : name.equals(".jr-native") ? 1 : 0;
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

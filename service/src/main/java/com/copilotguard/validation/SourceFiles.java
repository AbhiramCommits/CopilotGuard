package com.copilotguard.validation;

import com.copilotguard.diff.FilePatch;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Moves source files between a review request, its workspace and the prompt. */
public final class SourceFiles {

    private static final long MAX_FILE_BYTES = 200_000;
    private static final Pattern PACKAGE =
            Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_][\\w.]*)\\s*;");

    private SourceFiles() {}

    public static boolean isSafePath(String path) {
        try {
            Path relative = Path.of(path);
            return !path.isBlank()
                    && !relative.isAbsolute()
                    && path.indexOf('\\') < 0
                    && relative.equals(relative.normalize())
                    && !relative.startsWith("..");
        } catch (InvalidPathException ex) {
            return false;
        }
    }

    public static void write(Path workspace, Map<String, String> files) {
        try {
            for (Map.Entry<String, String> file : files.entrySet()) {
                if (!isSafePath(file.getKey())) {
                    throw new ValidationException("unsafe source path " + file.getKey());
                }
                Path target = workspace.resolve(file.getKey());
                Files.createDirectories(target.getParent());
                Files.writeString(target, file.getValue());
            }
        } catch (IOException ex) {
            throw new ValidationException("failed to write source files", ex);
        }
    }

    /** Current content of the Java files that the diff changes, for those the workspace has. */
    public static Map<String, String> readChanged(Path workspace, List<FilePatch> patches) {
        Map<String, String> sources = new LinkedHashMap<>();
        if (workspace == null) {
            return sources;
        }
        try {
            Path root = workspace.toRealPath();
            for (FilePatch patch : patches) {
                String path = patch.newPath();
                if (!isJava(path)
                        || !isSafePath(path)
                        || !Files.isRegularFile(root.resolve(path))) {
                    continue;
                }
                // A repository can hold a link to a file of the host: only read inside the clone.
                Path real = root.resolve(path).toRealPath();
                if (real.startsWith(root) && Files.size(real) <= MAX_FILE_BYTES) {
                    sources.put(path, Files.readString(real));
                }
            }
        } catch (IOException ex) {
            throw new ValidationException("failed to read changed files", ex);
        }
        return sources;
    }

    /** Fully qualified names of the changed production classes. */
    public static Set<String> changedClasses(List<FilePatch> patches, Map<String, String> sources) {
        Set<String> names = new LinkedHashSet<>();
        for (FilePatch patch : patches) {
            String path = patch.newPath();
            if (!isJava(path) || path.contains("src/test/")) {
                continue;
            }
            String simple = path.substring(path.lastIndexOf('/') + 1, path.length() - 5);
            String source = sources.get(path);
            String packageName = source != null ? packageOf(source) : packageFromPath(path);
            names.add(packageName.isEmpty() ? simple : packageName + "." + simple);
        }
        return names;
    }

    public static String packageOf(String source) {
        Matcher matcher = PACKAGE.matcher(source);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static String packageFromPath(String path) {
        int root = path.indexOf("java/");
        int slash = path.lastIndexOf('/');
        return root < 0 || slash < root + 5
                ? ""
                : path.substring(root + 5, slash).replace('/', '.');
    }

    private static boolean isJava(String path) {
        return path != null && path.endsWith(".java");
    }
}

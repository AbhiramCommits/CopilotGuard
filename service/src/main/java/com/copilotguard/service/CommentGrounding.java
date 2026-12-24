package com.copilotguard.service;

import com.copilotguard.diff.FilePatch;
import com.copilotguard.diff.HunkLine;
import com.copilotguard.llm.ReviewCommentSuggestion;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Checks that a model's comments point at something the diff really contains. */
final class CommentGrounding {

    record Result(List<ReviewCommentSuggestion> kept, List<String> discarded) {}

    private CommentGrounding() {}

    static Result check(List<ReviewCommentSuggestion> comments, List<FilePatch> patches) {
        List<ReviewCommentSuggestion> kept = new ArrayList<>();
        List<String> discarded = new ArrayList<>();
        for (ReviewCommentSuggestion comment : comments) {
            FilePatch patch = find(comment.file(), patches);
            if (patch == null) {
                discarded.add("file not in the diff: " + comment.file());
                continue;
            }
            // A wrong line makes a comment misplaced, not wrong: keep it for the whole file.
            Integer line = isInDiff(patch, comment.line()) ? comment.line() : null;
            kept.add(
                    new ReviewCommentSuggestion(
                            pathOf(patch),
                            line,
                            comment.severity(),
                            comment.category(),
                            comment.body(),
                            comment.suggestedFix()));
        }
        return new Result(List.copyOf(kept), List.copyOf(discarded));
    }

    private static FilePatch find(String file, List<FilePatch> patches) {
        List<FilePatch> matches =
                patches.stream()
                        .filter(
                                patch ->
                                        file.equals(pathOf(patch))
                                                || pathOf(patch).endsWith("/" + file))
                        .toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private static String pathOf(FilePatch patch) {
        return patch.newPath() == null || "/dev/null".equals(patch.newPath())
                ? patch.oldPath()
                : patch.newPath();
    }

    private static boolean isInDiff(FilePatch patch, Integer line) {
        return line != null
                && patch.hunks().stream()
                        .flatMap(hunk -> hunk.lines().stream())
                        .map(HunkLine::newLine)
                        .filter(Objects::nonNull)
                        .anyMatch(line::equals);
    }
}
